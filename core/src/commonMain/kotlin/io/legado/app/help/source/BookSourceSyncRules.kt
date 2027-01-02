package io.legado.app.help.source

import io.legado.app.data.entities.BookSource

/**
 * 书源自动增加/替换的判定规则（纯函数，无 IO、无 DAO、无平台依赖）。
 *
 * 口径与整库刷新脚本一致（用户确认过的三级标准）：
 * 1. **同一实现的不同版本** 优先于 2. **同一作者** 优先于 3. **同一网址**。
 * 网址只用来分组（同一个站点），真正判"是不是同一条源的更新版"靠规则相似度：
 * - 规则字段归一后取 4-gram 集合，Jaccard ≥ [SAME_IMPL_THRESHOLD] 判同实现；
 * - 有作者信息时放宽到 [SAME_AUTHOR_THRESHOLD]（上游绝大多数源没有作者，所以作者只是优惠条件，
 *   不是硬门槛——用硬门槛会把 97% 无作者源全部判成不同实现）；
 * - 同站点相似度不足 = 不同实现，必须并存，不允许互相覆盖。
 */
object BookSourceSyncRules {

    /** 同实现判定阈值（Jaccard）。 */
    const val SAME_IMPL_THRESHOLD = 0.85

    /** 同作者时的同实现判定阈值（Jaccard）。 */
    const val SAME_AUTHOR_THRESHOLD = 0.70

    /**
     * 站点键：切掉 `##变量` 尾巴后取 URL 的 host（去掉协议/userinfo/端口/路径，转小写，去 `www.`）。
     *
     * 必须只到 host 粒度：同站不同入口（`/`、`/api`、`/search.html`、`/index.php`）要落在同一组里，
     * 否则「同站点不同实现必须并存」永远判不到，等于退回按网址去重（用户已明确否决的口径）。
     */
    fun siteKey(raw: String): String {
        var key = raw.substringBefore("##").trim()
        val schemeEnd = key.indexOf("://")
        if (schemeEnd >= 0) key = key.substring(schemeEnd + 3)
        key = key.substringBefore('/')
        key = key.substringBefore('?')
        key = key.substringBefore('#')
        key = key.substringAfterLast('@')
        key = key.substringBefore(':')
        return key.trim().lowercase().removePrefix("www.")
    }

    /** 参与"是不是同一实现"判定的规则字段（与刷新脚本一致）。 */
    private fun ruleFieldValues(source: BookSource): List<String?> = listOf(
        source.searchUrl,
        source.exploreUrl,
        source.ruleSearch,
        source.ruleExplore,
        source.ruleBookInfo,
        source.ruleToc,
        source.ruleContent,
        source.jsLib,
        source.header,
        source.loginUrl,
    )

    private fun normalize(value: String?): String =
        value.orEmpty().filterNot { it.isWhitespace() }

    /**
     * 规则文本：所有规则字段归一（去空白）后用 \u0001 连接。
     * 指纹与相似度都基于它计算，保证两者同源。
     */
    fun ruleText(source: BookSource): String =
        buildString {
            val values = ruleFieldValues(source)
            for (index in values.indices) {
                if (index > 0) append('\u0001')
                append(normalize(values[index]))
            }
        }

    /** FNV-1a 64 位指纹（hex 16 位）。同文本必同指纹，用于快速判定"逐字相同"。 */
    fun fingerprint(source: BookSource): String {
        var hash: ULong = 14695981039346656037uL
        val text = ruleText(source)
        for (char in text) {
            hash = hash xor char.code.toULong()
            hash *= 1099511628211uL
        }
        return hash.toString(16).padStart(16, '0')
    }

    private const val SHINGLE_SIZE = 4

    /** 4-gram 集合；文本极短时退化为整串。 */
    fun shingles(text: String): Set<String> {
        if (text.isEmpty()) return emptySet()
        if (text.length <= SHINGLE_SIZE) return setOf(text)
        val result = HashSet<String>(text.length)
        var index = 0
        val end = text.length - SHINGLE_SIZE
        while (index <= end) {
            result.add(text.substring(index, index + SHINGLE_SIZE))
            index++
        }
        return result
    }

    /** Jaccard 相似度；任一空集合返回 0，两边完全相同返回 1。 */
    fun jaccard(left: Set<String>, right: Set<String>): Double {
        if (left.isEmpty() || right.isEmpty()) return 0.0
        if (left === right) return 1.0
        val smaller = if (left.size <= right.size) left else right
        val larger = if (left.size <= right.size) right else left
        var intersection = 0
        for (item in smaller) {
            if (item in larger) intersection++
        }
        val union = left.size + right.size - intersection
        return if (union <= 0) 0.0 else intersection.toDouble() / union
    }

    /** 从书源备注里取作者；取不到返回 null（多数源没有）。 */
    fun authorOf(source: BookSource): String? {
        val comment = source.bookSourceComment.orEmpty()
        if (comment.isBlank()) return null
        val match = AUTHOR_REGEX.findAll(comment).firstOrNull() ?: return null
        val author = match.groupValues[1].trim()
        return author.takeIf { it.isNotEmpty() }
    }

    private val AUTHOR_REGEX = Regex("""作者\s*[:：]\s*([^\s,，;；、|/\\]{1,40})""")

    /**
     * 规则完整度评分：越完整越值得保留。
     * 搜索/发现入口权重最高（缺了就等于源不可用），其次各规则段，最后按规则文本长度兜底。
     */
    fun richness(source: BookSource): Int {
        var score = 0
        if (!source.searchUrl.isNullOrBlank()) score += 1000
        if (!source.exploreUrl.isNullOrBlank()) score += 1000
        if (!source.ruleSearch.isNullOrBlank()) score += 500
        if (!source.ruleExplore.isNullOrBlank()) score += 500
        if (!source.ruleBookInfo.isNullOrBlank()) score += 300
        if (!source.ruleToc.isNullOrBlank()) score += 300
        if (!source.ruleContent.isNullOrBlank()) score += 300
        if (!source.jsLib.isNullOrBlank()) score += 200
        score += (ruleText(source).length / 20).coerceAtMost(500)
        return score
    }

    /** 同实现下判断上游版本是否更值得用：完整度优先，其次更新时间。 */
    fun isBetterCandidate(upstream: BookSource, local: BookSource): Boolean {
        val upstreamScore = richness(upstream)
        val localScore = richness(local)
        if (upstreamScore != localScore) return upstreamScore > localScore
        if (upstream.lastUpdateTime != local.lastUpdateTime) {
            return upstream.lastUpdateTime > local.lastUpdateTime
        }
        // 完整度与时间都一样时，只有规则确实不同才算"新版本"（避免无意义写库）
        return fingerprint(upstream) != fingerprint(local)
    }

    /**
     * 同一个 bookSourceUrl 的上游多版本之间选一条写库（组内择优，不是"替换本地"判定）。
     *
     * 不能复用 [isBetterCandidate]：那个函数在完整度与时间都相同时仍返回"更值得用"（靠指纹不同兜底），
     * 用它做择优是非传递的——组里最后一条会无条件胜出，等于把更完整的版本丢掉。
     * 这里用严格全序：完整度 → 规则文本长度 → 更新时间，三者都相同则保留先出现的（确定性）。
     */
    fun pickBetter(candidate: BookSource, current: BookSource): Boolean {
        val candidateScore = richness(candidate)
        val currentScore = richness(current)
        if (candidateScore != currentScore) return candidateScore > currentScore
        // richness 里规则长度只按 /20 折算（长规则下几乎恒定），平局时用原始长度破局
        val candidateLength = ruleText(candidate).length
        val currentLength = ruleText(current).length
        if (candidateLength != currentLength) return candidateLength > currentLength
        if (candidate.lastUpdateTime != current.lastUpdateTime) {
            return candidate.lastUpdateTime > current.lastUpdateTime
        }
        return false
    }

    /**
     * 判定上游条目是否为本地条目的"同一实现"。
     * 指纹相同直接命中；否则按相似度，有同作者时用放宽阈值。
     */
    fun isSameImplementation(
        upstream: BookSource,
        local: BookSource,
        cachedSimilarity: (BookSource, BookSource) -> Double,
    ): Boolean {
        if (fingerprint(upstream) == fingerprint(local)) return true
        val similarity = cachedSimilarity(upstream, local)
        val threshold = if (
            authorOf(upstream) != null &&
            authorOf(upstream) == authorOf(local)
        ) {
            SAME_AUTHOR_THRESHOLD
        } else {
            SAME_IMPL_THRESHOLD
        }
        return similarity >= threshold
    }

    /** 该本地源是否已被标记为失效（目录失效自动禁用 / 人工标失效）。 */
    fun isMarkedFailed(source: BookSource): Boolean {
        val groups = source.bookSourceGroup.orEmpty()
        if (groups.contains("失效")) return true
        return source.bookSourceComment.orEmpty().trimStart().startsWith("// 目录失效")
    }
}
