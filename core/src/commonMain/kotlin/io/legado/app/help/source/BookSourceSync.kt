package io.legado.app.help.source

import io.legado.app.data.entities.BookSource
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonArray
import io.legado.app.utils.fromJsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.yield
import kotlinx.serialization.Serializable

/**
 * 书源自动增加/替换的编排层（commonMain，纯逻辑：HTTP 与 DAO 都由调用方注入）。
 *
 * 一轮同步做四件事：
 * 1. 从上游合集拉源（多个合集，单个失败不影响其它）；
 * 2. 与本地库比对：同实现的新版本替换、本地没有的新增、同站点不同实现并存、已被标记失效的上游已修复则恢复；
 * 3. 替换时保留用户自己的状态（启用开关、分组、排序、权重）与人工备注；
 * 4. 返回可核对/可回滚的报告（不删除任何本地源）。
 *
 * 与刷新脚本（`evidence\legado-sources\refresh-20270101\*.py`）的区别：那批脚本只生成一次产物文件，
 * 本对象是程序内常驻能力——每次自动触发都按同一口径重新算，且直接写库。
 */

/** 单个合集的拉取结果。 */
@Serializable
data class SourceSyncCollectionResult(
    val url: String,
    val count: Int = 0,
    val error: String? = null,
)

/** 单条处置明细（报告只保留前 maxDetails 条，避免响应体过大）。 */
@Serializable
data class SourceSyncDetail(
    val action: String,
    val url: String,
    val name: String = "",
    val localUrl: String = "",
    val localName: String = "",
    val similarityPercent: Int = 0,
)

/** 一轮同步的汇总报告。 */
@Serializable
data class SourceSyncReport(
    val collections: List<SourceSyncCollectionResult> = emptyList(),
    val upstreamTotal: Int = 0,
    val upstreamDistinct: Int = 0,
    val localTotal: Int = 0,
    val added: Int = 0,
    val replaced: Int = 0,
    val reenabled: Int = 0,
    val keptDifferentImpl: Int = 0,
    val skippedWorse: Int = 0,
    val skippedSameRule: Int = 0,
    /** 同一 bookSourceUrl 的上游重复版本（同主键只留最优，其余计在这里）。 */
    val skippedDuplicate: Int = 0,
    val dryRun: Boolean = false,
    val durationMs: Long = 0,
    val backupPath: String? = null,
    val backupError: String? = null,
    val details: List<SourceSyncDetail> = emptyList(),
    val detailsTruncated: Boolean = false,
)

/** 同步选项。 */
data class SourceSyncOptions(
    val collectionUrls: List<String>,
    /** 只算不写：返回同样的报告，但不改库。 */
    val dryRun: Boolean = false,
    /** 新增源是否直接启用（默认 false = 待验证）。 */
    val enableNew: Boolean = false,
    /** 已被标记失效的源，上游有更优版本时是否重新启用。 */
    val reenableFailed: Boolean = true,
    /** 新增源的兜底分组（null = 沿用上游分组）。 */
    val defaultGroup: String? = null,
    /** 替换时是否改用上游地址（默认 false：保留本地地址，避免书架引用失效）。 */
    val adoptUpstreamUrl: Boolean = false,
    val maxDetails: Int = 200,
)

/** 本地库的最小读写面（生产实现见 RoomBookSourceStore，测试用内存实现）。 */
interface BookSourceStore {
    suspend fun all(): List<BookSource>
    suspend fun insert(sources: List<BookSource>)
    suspend fun update(sources: List<BookSource>)
    suspend fun delete(urls: List<String>)
}

@Serializable
private data class SourceCollectionWrapper(
    val data: List<BookSource>? = null,
)

private const val ACTION_ADDED = "added"
private const val ACTION_REPLACED = "replaced"
private const val ACTION_REENABLED = "reenabled"
private const val ACTION_KEPT_DIFFERENT = "keptDifferentImpl"
private const val ACTION_SKIPPED_WORSE = "skippedWorse"
private const val ACTION_SKIPPED_SAME = "skippedSameRule"

private const val DB_BATCH = 999

/**
 * 执行一轮同步。
 *
 * @param fetchCollection 拉取单个合集文本（HTTP 由调用方注入，便于离线测试）
 * @param now 本轮时间基准（写进 lastUpdateTime，便于测试断言）
 */
suspend fun syncBookSources(
    options: SourceSyncOptions,
    store: BookSourceStore,
    now: Long,
    fetchCollection: suspend (String) -> String,
): SourceSyncReport {
    val startedAt = now
    val collections = ArrayList<SourceSyncCollectionResult>()
    val upstream = ArrayList<BookSource>()

    for (url in options.collectionUrls.map { it.trim() }.filter { it.isNotEmpty() }.distinct()) {
        try {
            val text = fetchCollection(url)
            val parsed = parseCollection(text)
            collections.add(SourceSyncCollectionResult(url = url, count = parsed.size))
            upstream.addAll(parsed)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            collections.add(
                SourceSyncCollectionResult(
                    url = url,
                    error = (error.message ?: error::class.simpleName ?: "未知错误").take(300),
                )
            )
        }
    }

    val localList = store.all()
    val localByUrl = HashMap<String, BookSource>(localList.size)
    val localBySite = HashMap<String, MutableList<BookSource>>(localList.size)
    for (source in localList) {
        localByUrl[source.bookSourceUrl] = source
        localBySite.getOrPut(BookSourceSyncRules.siteKey(source.bookSourceUrl)) { ArrayList(2) }
            .add(source)
    }
    var nextOrder = (localList.maxOfOrNull { it.customOrder } ?: 0) + 1

    val inserted = ArrayList<BookSource>()
    val updated = ArrayList<BookSource>()
    val deleted = ArrayList<String>()
    val touchedLocalUrls = HashSet<String>()
    val seenUpstream = HashSet<String>()
    val details = ArrayList<SourceSyncDetail>(options.maxDetails + 1)

    var added = 0
    var replaced = 0
    var reenabled = 0
    var keptDifferent = 0
    var skippedWorse = 0
    var skippedSame = 0
    var skippedDuplicates = 0
    var upstreamDistinct = 0

    fun record(action: String, upstreamSource: BookSource, local: BookSource?, percent: Int) {
        if (details.size >= options.maxDetails) return
        details.add(
            SourceSyncDetail(
                action = action,
                url = upstreamSource.bookSourceUrl,
                name = upstreamSource.bookSourceName,
                localUrl = local?.bookSourceUrl.orEmpty(),
                localName = local?.bookSourceName.orEmpty(),
                similarityPercent = percent,
            )
        )
    }

    // 按站点分组处理：shingles 只在当前站点组内构建，避免整库两两比较把内存打爆
    val upstreamBySite = LinkedHashMap<String, MutableList<BookSource>>()
    for (source in upstream) {
        if (source.bookSourceUrl.isBlank()) continue
        val distinctKey = source.bookSourceUrl + "#" + BookSourceSyncRules.fingerprint(source)
        if (!seenUpstream.add(distinctKey)) continue
        upstreamDistinct++
        upstreamBySite.getOrPut(BookSourceSyncRules.siteKey(source.bookSourceUrl)) { ArrayList(2) }
            .add(source)
    }

    for ((siteKey, upstreamGroup) in upstreamBySite) {
        val locals = localBySite[siteKey].orEmpty()
        val localShingles = locals.map { BookSourceSyncRules.shingles(BookSourceSyncRules.ruleText(it)) }
        val localFingerprints = locals.map { BookSourceSyncRules.fingerprint(it) }

        // 同一 bookSourceUrl 的上游多版本先收拢，只让"最优"那条参与判定：
        // 库主键就是 bookSourceUrl，同 URL 多条候选写库只会互相覆盖，added 还会虚高
        // （实测 44480 条上游 = 18566 个 (URL,规则) 组合，同 URL 平均 2.4 个版本）。
        val upstreamByUrl = LinkedHashMap<String, MutableList<BookSource>>()
        for (candidate in upstreamGroup) {
            upstreamByUrl.getOrPut(candidate.bookSourceUrl) { ArrayList(2) }.add(candidate)
        }

        for ((candidateUrl, candidates) in upstreamByUrl) {
            var picked = candidates.first()
            for (index in 1 until candidates.size) {
                if (BookSourceSyncRules.isBetterCandidate(candidates[index], picked)) {
                    picked = candidates[index]
                }
            }
            if (candidates.size > 1) skippedDuplicates += candidates.size - 1
            val upstreamSource = picked

            // 1) 同地址优先（同地址不同实现不能新增，主键会冲突）
            val sameUrlLocal = localByUrl[candidateUrl]
            val upstreamText = BookSourceSyncRules.ruleText(upstreamSource)
            var upstreamShingles: Set<String>? = null

            fun similarityTo(local: BookSource, localShingleIndex: Int): Double {
                if (upstreamShingles == null) {
                    upstreamShingles = BookSourceSyncRules.shingles(upstreamText)
                }
                return BookSourceSyncRules.jaccard(upstreamShingles!!, localShingles[localShingleIndex])
            }

            if (sameUrlLocal != null) {
                val sameUrlIndex = locals.indexOfFirst { it.bookSourceUrl == sameUrlLocal.bookSourceUrl }
                val localFingerprint = localFingerprints.getOrNull(sameUrlIndex)
                // 组内只要有一条与本地规则完全一致，就说明"库里这条已经是最新版之一"，不动它
                // （否则会因为挑了另一条更完整的候选，把用户当前能用的那条换掉）。
                if (localFingerprint != null && candidates.any { BookSourceSyncRules.fingerprint(it) == localFingerprint }) {
                    skippedSame++
                    record(ACTION_SKIPPED_SAME, upstreamSource, sameUrlLocal, 100)
                    continue
                }
                val similarity = if (sameUrlIndex >= 0) similarityTo(sameUrlLocal, sameUrlIndex) else 0.0
                if (!BookSourceSyncRules.isBetterCandidate(upstreamSource, sameUrlLocal)) {
                    skippedWorse++
                    record(ACTION_SKIPPED_WORSE, upstreamSource, sameUrlLocal, (similarity * 100).toInt())
                    continue
                }
                val wasFailed = BookSourceSyncRules.isMarkedFailed(sameUrlLocal) && !sameUrlLocal.enabled
                val merged = mergeSource(
                    upstreamSource = upstreamSource,
                    local = sameUrlLocal,
                    now = now,
                    adoptUpstreamUrl = false,
                )
                if (wasFailed && options.reenableFailed) {
                    merged.enabled = true
                    reenabled++
                }
                replaced++
                if (touchedLocalUrls.add(merged.bookSourceUrl)) updated.add(merged)
                record(ACTION_REPLACED, upstreamSource, sameUrlLocal, (similarity * 100).toInt())
                continue
            }

            // 2) 同站点找最像的本地条目
            var bestIndex = -1
            var bestSimilarity = -1.0
            for (index in locals.indices) {
                val similarity = similarityTo(locals[index], index)
                if (similarity > bestSimilarity) {
                    bestSimilarity = similarity
                    bestIndex = index
                }
            }
            val bestLocal = if (bestIndex >= 0) locals[bestIndex] else null
            val sameImplementation = bestLocal != null && isSameImplementationBySimilarity(
                upstreamSource, bestLocal, bestSimilarity
            )

            if (sameImplementation && bestLocal != null) {
                if (BookSourceSyncRules.fingerprint(upstreamSource) ==
                    BookSourceSyncRules.fingerprint(bestLocal)
                ) {
                    skippedSame++
                    record(ACTION_SKIPPED_SAME, upstreamSource, bestLocal, 100)
                    continue
                }
                if (!BookSourceSyncRules.isBetterCandidate(upstreamSource, bestLocal)) {
                    skippedWorse++
                    record(ACTION_SKIPPED_WORSE, upstreamSource, bestLocal, (bestSimilarity * 100).toInt())
                    continue
                }
                val wasFailed = BookSourceSyncRules.isMarkedFailed(bestLocal) && !bestLocal.enabled
                if (!touchedLocalUrls.add(bestLocal.bookSourceUrl)) {
                    skippedWorse++
                    record(ACTION_SKIPPED_WORSE, upstreamSource, bestLocal, (bestSimilarity * 100).toInt())
                    continue
                }
                val merged = mergeSource(
                    upstreamSource = upstreamSource,
                    local = bestLocal,
                    now = now,
                    adoptUpstreamUrl = options.adoptUpstreamUrl,
                )
                if (wasFailed && options.reenableFailed) {
                    merged.enabled = true
                    reenabled++
                }
                if (merged.bookSourceUrl != bestLocal.bookSourceUrl) {
                    deleted.add(bestLocal.bookSourceUrl)
                    inserted.add(merged)
                } else {
                    updated.add(merged)
                }
                replaced++
                record(ACTION_REPLACED, upstreamSource, bestLocal, (bestSimilarity * 100).toInt())
                continue
            }

            // 3) 不同实现 / 本地没有 -> 新增（同一站点不同实现必须并存）
            if (bestLocal != null) {
                keptDifferent++
                record(ACTION_KEPT_DIFFERENT, upstreamSource, bestLocal, (bestSimilarity * 100).toInt())
            }
            val newSource = upstreamSource.copy(
                enabled = options.enableNew,
                customOrder = nextOrder++,
                lastUpdateTime = now,
                bookSourceGroup = options.defaultGroup ?: upstreamSource.bookSourceGroup,
            )
            inserted.add(newSource)
            added++
            record(ACTION_ADDED, upstreamSource, null, 0)

            if (inserted.size >= 200) yield()
        }
    }

    val durationMs = 0L // 由调用方按真实耗时覆盖（commonMain 不引时钟，保持纯函数可测）

    if (!options.dryRun) {
        // 先删后插再更新：地址变更时主键不冲突
        for (chunk in deleted.distinct().chunked(DB_BATCH)) {
            store.delete(chunk)
        }
        for (chunk in inserted.chunked(DB_BATCH)) {
            store.insert(chunk)
            yield()
        }
        for (chunk in updated.chunked(DB_BATCH)) {
            store.update(chunk)
            yield()
        }
    }

    return SourceSyncReport(
        collections = collections,
        upstreamTotal = upstream.size,
        upstreamDistinct = upstreamDistinct,
        localTotal = localList.size,
        added = added,
        replaced = replaced,
        reenabled = reenabled,
        keptDifferentImpl = keptDifferent,
        skippedWorse = skippedWorse,
        skippedSameRule = skippedSame,
        skippedDuplicate = skippedDuplicates,
        dryRun = options.dryRun,
        durationMs = durationMs,
        details = details,
        detailsTruncated = details.size >= options.maxDetails,
    )
}

/** 用真实耗时补全报告（干跑与实跑都适用）。 */
fun SourceSyncReport.withDuration(durationMs: Long): SourceSyncReport =
    copy(durationMs = durationMs)

/** 补全备份文件位置（桌面端在写库前落盘，云端/无盘环境可留空）。 */
fun SourceSyncReport.withBackup(path: String?, error: String?): SourceSyncReport =
    copy(backupPath = path, backupError = error)

private fun isSameImplementationBySimilarity(
    upstream: BookSource,
    local: BookSource,
    similarity: Double,
): Boolean {
    if (similarity >= BookSourceSyncRules.SAME_IMPL_THRESHOLD) return true
    if (similarity < BookSourceSyncRules.SAME_AUTHOR_THRESHOLD) return false
    val upstreamAuthor = BookSourceSyncRules.authorOf(upstream) ?: return false
    return upstreamAuthor == BookSourceSyncRules.authorOf(local)
}

/**
 * 把上游规则落到本地条目上：规则字段用上游，用户状态用本地。
 */
private fun mergeSource(
    upstreamSource: BookSource,
    local: BookSource,
    now: Long,
    adoptUpstreamUrl: Boolean,
): BookSource = upstreamSource.copy(
    bookSourceUrl = if (adoptUpstreamUrl) upstreamSource.bookSourceUrl else local.bookSourceUrl,
    enabled = local.enabled,
    bookSourceGroup = local.bookSourceGroup ?: upstreamSource.bookSourceGroup,
    customOrder = local.customOrder,
    weight = local.weight,
    respondTime = local.respondTime,
    lastUpdateTime = now,
    bookSourceComment = mergeComment(upstreamSource.bookSourceComment, local.bookSourceComment),
)

private fun mergeComment(upstreamComment: String?, localComment: String?): String? {
    val upstream = upstreamComment.orEmpty().trim()
    val local = localComment.orEmpty().trim()
    return when {
        local.isEmpty() -> upstreamComment
        upstream.isEmpty() -> localComment
        upstream == local -> upstreamComment
        upstream.contains(local) -> upstreamComment
        local.contains(upstream) -> localComment
        else -> "$upstream\n\n$local"
    }
}

/** 解析合集文本：数组，或 `{"data":[...]}` 包装。 */
private fun parseCollection(text: String): List<BookSource> {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return emptyList()
    if (trimmed.startsWith("[")) {
        return GSON.fromJsonArray<BookSource>(trimmed).getOrThrow()
    }
    val wrapper = GSON.fromJsonObject<SourceCollectionWrapper>(trimmed).getOrThrow()
    return wrapper.data.orEmpty()
}
