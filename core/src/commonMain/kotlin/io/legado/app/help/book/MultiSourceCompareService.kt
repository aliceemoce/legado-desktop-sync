package io.legado.app.help.book

import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.SearchBook
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.source.TocFailureRecorder
import io.legado.app.model.webBook.WebBook
import io.legado.app.model.webBook.pluginFilterSessionOf
import io.legado.app.utils.mapParallel
import io.legado.app.utils.systemCurrentTimeMillis
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile
import kotlin.math.roundToInt

enum class MultiSourceCompareScope {
    SINGLE_CHAPTER,
    CHAPTER_RANGE,
    FULL_BOOK,
}

@Serializable
data class MultiSourceCompareRequest(
    val bookName: String,
    val author: String = "",
    val scope: MultiSourceCompareScope = MultiSourceCompareScope.SINGLE_CHAPTER,
    /** 0-based start chapter index (UI shows 1-based). */
    val startChapterIndex: Int = 0,
    /** 0-based inclusive end chapter index when scope == CHAPTER_RANGE. */
    val endChapterIndex: Int = 2,
    /** Optional chapter title hint for matching when sources have extra prefaces. */
    val chapterTitleHint: String = "",
    /** Max matched sources to process (0 = all matched). */
    val maxSources: Int = 0,
    /** Worker concurrency. Default respects AppConfig.threadCount up to AppConst.MAX_THREAD. */
    val concurrency: Int = AppConfigProviders.get().threadCount.coerceIn(1, AppConst.MAX_THREAD),
    /** Skip WebView sources during global batch search by default to avoid WebView2 STA queueing stalls. */
    val allowWebViewInSearch: Boolean = false,
    /** Optional Ollama / OpenAI-compatible endpoint (e.g. http://127.0.0.1:11434). */
    val llmBaseUrl: String = "",
    /** Optional local model name (e.g. qwen2.5:7b). */
    val llmModel: String = "",
    /** Max chapter excerpt characters sent per source to local LLM. */
    val llmMaxChars: Int = 1800,
)

@Serializable
data class MultiSourceExtractedChapter(
    val requestedIndex: Int,
    val actualIndex: Int,
    val title: String,
    val matchedBy: String,
    val charCount: Int,
    val nonSpaceCharCount: Int,
    val replacementCharCount: Int,
    val suspiciousFlags: List<String> = emptyList(),
    val error: String? = null,
    val text: String = "",
)

@Serializable
data class MultiSourceCompareSourceReport(
    val sourceOrder: Int,
    val sourceName: String,
    val sourceUrl: String,
    val sourceGroup: String? = null,
    val bookName: String,
    val bookAuthor: String,
    val bookUrl: String,
    val status: String, // ok | toc_failed | chapter_missing | content_failed | skipped
    val chapterCount: Int = 0,
    val errorMessage: String? = null,
    val textFileRelativePath: String? = null,
    val totalChars: Int = 0,
    val consensusClusterId: Int = 0,
    val consensusClusterSize: Int = 0,
    val consensusSimilarity: Double = 0.0,
    val qualityScore: Int = 0,
    val qualityVerdict: String = "",
    val llmVerdict: String? = null,
    val llmScore: Int? = null,
    val llmReason: String? = null,
    val chapters: List<MultiSourceExtractedChapter> = emptyList(),
)

@Serializable
data class MultiSourceCompareSummary(
    val bookName: String,
    val author: String,
    val scope: String,
    val generatedAtMs: Long,
    val requestedStartChapter: Int,
    val requestedEndChapter: Int,
    val chapterTitleHint: String,
    val totalCandidates: Int,
    val okSources: Int,
    val tocFailedSources: Int,
    val otherFailedSources: Int,
    val searchedSources: Int = 0,
    val searchElapsedMs: Long = 0L,
    val recommendedSourceOrder: Int? = null,
    val recommendedSourceName: String? = null,
    val recommendedReason: String? = null,
    val llmModelUsed: String? = null,
    val sources: List<MultiSourceCompareSourceReport>,
)

@Serializable
data class MultiSourceCompareResult(
    val exportDir: String,
    val summaryJsonPath: String,
    val compareMdPath: String,
    val summary: MultiSourceCompareSummary,
)

data class MultiSourceCompareProgress(
    val stage: String,
    val completed: Int,
    val total: Int,
    val okCount: Int,
    val tocFailedCount: Int,
    val currentSourceName: String = "",
)

data class MultiSourceSourceTextPayload(
    val fileIndex: Int,
    val sourceName: String,
    val fileContent: String,
)

data class MultiSourceCompareWriteOutput(
    val exportDir: String,
    val summaryJsonPath: String,
    val compareMdPath: String,
    val sourceRelativePaths: Map<Int, String>,
)

interface MultiSourceCompareExportWriter {
    fun writeExport(
        bookName: String,
        summaryJsonProvider: (sourcePaths: Map<Int, String>) -> String,
        compareMdProvider: (sourcePaths: Map<Int, String>) -> String,
        sourceFiles: List<MultiSourceSourceTextPayload>,
    ): MultiSourceCompareWriteOutput
}

data class MultiSourceLlmJudgment(
    val verdict: String,
    val score: Int,
    val reason: String,
)

interface MultiSourceLlmJudge {
    suspend fun evaluate(
        baseUrl: String,
        model: String,
        bookName: String,
        author: String,
        targetChapterHint: String,
        sourceName: String,
        chapterTitle: String,
        excerpt: String,
    ): MultiSourceLlmJudgment
}

object MultiSourceLlmJudges {
    @Volatile
    private var judge: MultiSourceLlmJudge? = null

    fun register(impl: MultiSourceLlmJudge) {
        judge = impl
    }

    fun get(): MultiSourceLlmJudge? = judge
}

object MultiSourceCompareExportWriters {
    @Volatile
    private var writer: MultiSourceCompareExportWriter? = null

    fun register(impl: MultiSourceCompareExportWriter) {
        writer = impl
    }

    fun requireWriter(): MultiSourceCompareExportWriter =
        writer ?: throw IllegalStateException("MultiSourceCompareExportWriter 尚未注册")
}

/**
 * Extracts one chapter, a chapter range, or full-book content across all matching book sources
 * and exports structured JSON + AI-ready Markdown + per-source TXT bundles for text verification.
 */
object MultiSourceCompareService {

    private val prettyJson = Json {
        prettyPrint = true
        encodeDefaults = true
    }

    suspend fun export(
        request: MultiSourceCompareRequest,
        candidates: List<SearchBook> = emptyList(),
        cachedBooks: Map<String, Book> = emptyMap(),
        cachedTocMap: Map<String, List<BookChapter>> = emptyMap(),
        onProgress: (MultiSourceCompareProgress) -> Unit = {},
    ): MultiSourceCompareResult = withContext(IoDispatcher) {
        val cleanName = request.bookName.trim()
        require(cleanName.isNotEmpty()) { "书名不能为空" }
        val cleanAuthor = request.author.trim()
        val concurrency = request.concurrency.coerceIn(1, AppConst.MAX_THREAD)
        val poolDispatcher = IoDispatcher.limitedParallelism(concurrency)

        val searchResult = if (candidates.isNotEmpty()) {
            SearchCandidatesResult(candidates, searchedSources = candidates.size, elapsedMs = 0L)
        } else {
            println("[MultiSourceCompare] start search book='$cleanName' concurrency=$concurrency maxSources=${request.maxSources}")
            withContext(poolDispatcher) {
                searchCandidates(cleanName, cleanAuthor, request, concurrency, onProgress)
            }.also {
                println("[MultiSourceCompare] search done book='$cleanName': scanned=${it.searchedSources} matched=${it.candidates.size} elapsed=${it.elapsedMs}ms")
            }
        }
        val effectiveCandidates = searchResult.candidates

        val limitedCandidates = if (request.maxSources > 0) {
            effectiveCandidates.take(request.maxSources)
        } else {
            effectiveCandidates
        }

        val total = limitedCandidates.size
        val doneCounter = atomic(0)
        val okCounter = atomic(0)
        val tocFailCounter = atomic(0)
        val reportsLock = Mutex()
        val indexedReports = ArrayList<Pair<Int, MultiSourceCompareSourceReport>>(total)
        val indexedPayloads = ArrayList<Pair<Int, MultiSourceSourceTextPayload>>(total)

        onProgress(
            MultiSourceCompareProgress(
                stage = "extract",
                completed = 0,
                total = total,
                okCount = 0,
                tocFailedCount = 0,
                currentSourceName = if (total == 0) "未找到匹配书源" else "准备抓取...",
            )
        )

        if (total > 0) {
            val perSourceTimeoutMs = if (request.scope == MultiSourceCompareScope.SINGLE_CHAPTER) {
                45_000L
            } else {
                // 多章 / 整本需按章节数逐章抓取，单源耗时远超单章 45s；否则超时会取消整个 flow 丢失全部报告。
                600_000L
            }
            withContext(poolDispatcher) {
                flow {
                    limitedCandidates.forEachIndexed { idx, candidate ->
                        emit(idx to candidate)
                    }
                }.mapParallel(concurrency) { (idx, candidate) ->
                    val resultPair = try {
                        withTimeout(perSourceTimeoutMs) {
                            extractSingleSource(
                                order = idx + 1,
                                candidate = candidate,
                                request = request,
                                cachedBook = cachedBooks[candidate.origin + "|" + candidate.bookUrl]
                                    ?: cachedBooks.values.firstOrNull {
                                        it.origin == candidate.origin && it.bookUrl == candidate.bookUrl
                                    },
                                cachedTocMap = cachedTocMap,
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        MultiSourceCompareSourceReport(
                            sourceOrder = idx + 1,
                            sourceName = candidate.originName.ifBlank { candidate.origin },
                            sourceUrl = candidate.origin,
                            bookName = candidate.name,
                            bookAuthor = candidate.author,
                            bookUrl = candidate.bookUrl,
                            status = "content_failed",
                            errorMessage = e.message ?: e::class.simpleName ?: "抓取超时/失败",
                        ) to null
                    }

                    val (report, payload) = resultPair
                    val done = doneCounter.incrementAndGet()
                    val okNow = if (report.status == "ok") okCounter.incrementAndGet() else okCounter.value
                    val tocFailNow = if (report.status == "toc_failed") tocFailCounter.incrementAndGet() else tocFailCounter.value

                    reportsLock.withLock {
                        indexedReports.add(idx to report)
                        if (payload != null) {
                            indexedPayloads.add(idx to payload)
                        }
                    }
                    onProgress(
                        MultiSourceCompareProgress(
                            stage = "extract",
                            completed = done,
                            total = total,
                            okCount = okNow,
                            tocFailedCount = tocFailNow,
                            currentSourceName = report.sourceName,
                        )
                    )
                }.collect()
            }
        }

        val rawOrderedReports = indexedReports.sortedBy { it.first }.map { it.second }
        val orderedPayloads = indexedPayloads.sortedBy { it.first }.map { it.second }
        println("[MultiSourceCompare] extract done book='$cleanName': candidates=${rawOrderedReports.size} ok=${rawOrderedReports.count { it.status == "ok" }} tocFailed=${rawOrderedReports.count { it.status == "toc_failed" }}")

        val consensusReports = analyzeConsensusAndQuality(rawOrderedReports, orderedPayloads)
        println("[MultiSourceCompare] consensus+quality done book='$cleanName'; llm=${request.llmModel.ifBlank { "none" }}")
        val evaluatedReports = evaluateWithLocalLlm(consensusReports, orderedPayloads, request, onProgress)
        if (request.llmModel.isNotBlank() && request.llmBaseUrl.isNotBlank()) {
            println("[MultiSourceCompare] llm done book='$cleanName' pass=${evaluatedReports.count { it.llmVerdict == "PASS" }} suspect=${evaluatedReports.count { it.llmVerdict == "SUSPECT" }} reject=${evaluatedReports.count { it.llmVerdict == "REJECT" }}")
        }
        val recommended = pickRecommendedSource(evaluatedReports)
        val llmModelUsed = request.llmModel.trim().takeIf {
            it.isNotEmpty() && request.llmBaseUrl.isNotBlank() && MultiSourceLlmJudges.get() != null
        }

        val tocFailedCount = evaluatedReports.count { it.status == "toc_failed" }
        val okCount = evaluatedReports.count { it.status == "ok" }
        val otherFailedCount = evaluatedReports.count { it.status != "ok" && it.status != "toc_failed" }

        val writer = MultiSourceCompareExportWriters.requireWriter()
        val generatedAtMs = systemCurrentTimeMillis()

        val writeOutput = writer.writeExport(
            bookName = cleanName,
            summaryJsonProvider = { relPaths ->
                val reportsWithPaths = evaluatedReports.map { r ->
                    r.copy(textFileRelativePath = relPaths[r.sourceOrder])
                }
                val summary = MultiSourceCompareSummary(
                    bookName = cleanName,
                    author = cleanAuthor,
                    scope = request.scope.name,
                    generatedAtMs = generatedAtMs,
                    requestedStartChapter = request.startChapterIndex + 1,
                    requestedEndChapter = request.endChapterIndex + 1,
                    chapterTitleHint = request.chapterTitleHint,
                    totalCandidates = total,
                    okSources = okCount,
                    tocFailedSources = tocFailedCount,
                    otherFailedSources = otherFailedCount,
                    searchedSources = searchResult.searchedSources,
                    searchElapsedMs = searchResult.elapsedMs,
                    recommendedSourceOrder = recommended?.first?.sourceOrder,
                    recommendedSourceName = recommended?.first?.sourceName,
                    recommendedReason = recommended?.second,
                    llmModelUsed = llmModelUsed,
                    sources = reportsWithPaths,
                )
                prettyJson.encodeToString(summary)
            },
            compareMdProvider = { relPaths ->
                buildCompareMarkdown(
                    bookName = cleanName,
                    author = cleanAuthor,
                    request = request,
                    searchedSources = searchResult.searchedSources,
                    searchElapsedMs = searchResult.elapsedMs,
                    recommended = recommended,
                    llmModelUsed = llmModelUsed,
                    reports = evaluatedReports.map { r ->
                        r.copy(textFileRelativePath = relPaths[r.sourceOrder])
                    },
                )
            },
            sourceFiles = orderedPayloads,
        )

        val finalReports = evaluatedReports.map { r ->
            r.copy(textFileRelativePath = writeOutput.sourceRelativePaths[r.sourceOrder])
        }
        val finalSummary = MultiSourceCompareSummary(
            bookName = cleanName,
            author = cleanAuthor,
            scope = request.scope.name,
            generatedAtMs = generatedAtMs,
            requestedStartChapter = request.startChapterIndex + 1,
            requestedEndChapter = request.endChapterIndex + 1,
            chapterTitleHint = request.chapterTitleHint,
            totalCandidates = total,
            okSources = okCount,
            tocFailedSources = tocFailedCount,
            otherFailedSources = otherFailedCount,
            searchedSources = searchResult.searchedSources,
            searchElapsedMs = searchResult.elapsedMs,
            recommendedSourceOrder = recommended?.first?.sourceOrder,
            recommendedSourceName = recommended?.first?.sourceName,
            recommendedReason = recommended?.second,
            llmModelUsed = llmModelUsed,
            sources = finalReports,
        )

        AppLog.put(
            "多源正文对比导出完成 [$cleanName]: 共 $total 源, 成功 $okCount, 目录失效 $tocFailedCount -> ${writeOutput.exportDir}"
        )

        MultiSourceCompareResult(
            exportDir = writeOutput.exportDir,
            summaryJsonPath = writeOutput.summaryJsonPath,
            compareMdPath = writeOutput.compareMdPath,
            summary = finalSummary,
        )
    }

    private data class SearchCandidatesResult(
        val candidates: List<SearchBook>,
        val searchedSources: Int,
        val elapsedMs: Long,
    )

    private suspend fun searchCandidates(
        bookName: String,
        author: String,
        request: MultiSourceCompareRequest,
        concurrency: Int,
        onProgress: (MultiSourceCompareProgress) -> Unit,
    ): SearchCandidatesResult {
        val tStart = systemCurrentTimeMillis()
        val dao = AppDbProviders.get().bookSourceDao
        val allEnabled = dao.allEnabled()
        val textSources = allEnabled.filter { it.getBookType() == BookType.text }.ifEmpty { allEnabled }
        val totalSources = textSources.size
        val searchedCounter = atomic(0)
        val matchedLock = Mutex()
        val matchedByOrigin = LinkedHashMap<String, SearchBook>()
        val targetNormName = normalizeBookTitle(bookName)
        val alternateQuery = bookName.replace(Regex("[\\s\\p{P}\\p{S}]+"), "")
        val searchQueries = listOf(bookName, alternateQuery).filter { it.isNotBlank() }.distinct()
        val poolLimit = if (request.maxSources > 0) (request.maxSources * 3).coerceAtLeast(30) else 0
        val useWebView = if (totalSources > 20) request.allowWebViewInSearch else true

        onProgress(
            MultiSourceCompareProgress(
                stage = "search",
                completed = 0,
                total = totalSources,
                okCount = 0,
                tocFailedCount = 0,
                currentSourceName = "并发搜索 $totalSources 个书源...",
            )
        )

        coroutineScope {
            var searchJob: Job? = null
            val job = launch(start = CoroutineStart.LAZY) {
                textSources.asFlow().mapParallel(concurrency) { source ->
                    val found = try {
                        // 全网从零搜索需覆盖慢速/移动网络与手机端同等等待时间；12s 会丢弃大量本可命中的源。
                        withTimeoutOrNull(30_000L) {
                            var collected = emptyList<SearchBook>()
                            for (query in searchQueries) {
                                val result = try {
                                    WebBook.getBookListAwait(
                                        bookSource = source,
                                        key = query,
                                        allowWebView = useWebView,
                                        filter = { fName, fAuthor ->
                                            val normF = normalizeBookTitle(fName)
                                            val titleMatch = normF == targetNormName ||
                                                normF.contains(targetNormName) ||
                                                (normF.length >= 6 && targetNormName.contains(normF))
                                            titleMatch && (author.isBlank() ||
                                                fAuthor.contains(author, ignoreCase = true) ||
                                                fAuthor.isBlank())
                                        },
                                        pluginFilters = pluginFilterSessionOf(source),
                                    ).books
                                } catch (e: CancellationException) {
                                    // 单源HTTP/JS内部超时可能抛 CancellationException；仅外层任务真取消时才中止，不能吞掉该源计数。
                                    currentCoroutineContext().ensureActive()
                                    emptyList()
                                } catch (_: Throwable) {
                                    emptyList()
                                }
                                if (result.isNotEmpty()) {
                                    collected = result
                                    break
                                }
                            }
                            // ax81(格格党) 站内搜索接口返回“管理员已关闭此功能”，改用同站作者页按作者发现作品；
                            // 仍由桌面端从零请求站点页面并校验书名，不依赖手机书架书址。
                            if (collected.isEmpty() && author.isNotBlank() && source.bookSourceUrl.contains("ax81.com", ignoreCase = true)) {
                                val authorPageSource = source.copy(
                                    searchUrl = "/author/{{key}}/",
                                    ruleSearch = """{"bookList":"class.AIsectionTwo-content","name":"tag.p.0@tag.a@text","bookUrl":"tag.p.0@tag.a@href"}""",
                                )
                                collected = try {
                                    WebBook.getBookListAwait(
                                        bookSource = authorPageSource,
                                        key = author,
                                        allowWebView = false,
                                        filter = { fName, _ ->
                                            normalizeBookTitle(fName) == targetNormName
                                        },
                                        pluginFilters = pluginFilterSessionOf(authorPageSource),
                                    ).books.map { sb ->
                                        val toc = sb.tocUrl.ifBlank {
                                            if (sb.bookUrl.contains("/ggd/")) sb.bookUrl.replace("/ggd/", "/indexlist/") else ""
                                        }
                                        sb.copy(tocUrl = toc, author = sb.author.ifBlank { author })
                                    }
                                } catch (e: CancellationException) {
                                    // 单源HTTP/JS内部超时可能抛 CancellationException；仅外层任务真取消时才中止，不能吞掉该源计数。
                                    currentCoroutineContext().ensureActive()
                                    emptyList()
                                } catch (_: Throwable) {
                                    emptyList()
                                }
                            }
                            collected
                        }.orEmpty()
                    } catch (e: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        emptyList()
                    } catch (_: Throwable) {
                        emptyList()
                    }
                    if (found.isNotEmpty()) {
                        val best = found.firstOrNull {
                            author.isNotBlank() && it.author.contains(author, ignoreCase = true)
                        } ?: found.first()
                        var reachedPool = false
                        matchedLock.withLock {
                            matchedByOrigin.putIfAbsent(source.bookSourceUrl, best)
                            if (poolLimit > 0 && matchedByOrigin.size >= poolLimit) {
                                reachedPool = true
                            }
                        }
                        if (reachedPool) {
                            searchJob?.cancel(CancellationException("candidate_pool_reached"))
                        }
                    }
                    val done = searchedCounter.incrementAndGet()
                    if (done % 25 == 0 || done == totalSources || found.isNotEmpty()) {
                        onProgress(
                            MultiSourceCompareProgress(
                                stage = "search",
                                completed = done,
                                total = totalSources,
                                okCount = matchedByOrigin.size,
                                tocFailedCount = 0,
                                currentSourceName = source.bookSourceName,
                            )
                        )
                    }
                }.collect()
            }
            searchJob = job
            job.start()
            job.join()
        }
        currentCoroutineContext().ensureActive()

        val elapsed = (systemCurrentTimeMillis() - tStart).coerceAtLeast(0L)
        return SearchCandidatesResult(
            candidates = matchedByOrigin.values.toList(),
            searchedSources = searchedCounter.value,
            elapsedMs = elapsed,
        )
    }

    private suspend fun extractSingleSource(
        order: Int,
        candidate: SearchBook,
        request: MultiSourceCompareRequest,
        cachedBook: Book?,
        cachedTocMap: Map<String, List<BookChapter>>,
    ): Pair<MultiSourceCompareSourceReport, MultiSourceSourceTextPayload?> {
        val dao = AppDbProviders.get().bookSourceDao
        val source = dao.getBookSource(candidate.origin)
            ?: return MultiSourceCompareSourceReport(
                sourceOrder = order,
                sourceName = candidate.originName.ifBlank { candidate.origin },
                sourceUrl = candidate.origin,
                bookName = candidate.name,
                bookAuthor = candidate.author,
                bookUrl = candidate.bookUrl,
                status = "skipped",
                errorMessage = "书源已不存在",
            ) to null

        val book = (cachedBook?.copy() ?: candidate.toBook())
        if (book.tocUrl.isBlank()) {
            try {
                WebBook.getBookInfoAwait(source, book)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Allow chapter list loader to attempt with bookUrl / report error if TOC also fails.
            }
        }

        val chapters = cachedTocMap[book.primaryStr()]
            ?: WebBook.getChapterListAwait(source, book).getOrElse { e ->
                TocFailureRecorder.onTocLoadFailed(
                    source = source,
                    bookName = book.name,
                    bookUrl = book.bookUrl,
                    tocUrl = book.tocUrl,
                    stage = "MultiSourceCompare",
                    error = e,
                    persistToDb = true,
                )
                return MultiSourceCompareSourceReport(
                    sourceOrder = order,
                    sourceName = source.bookSourceName,
                    sourceUrl = source.bookSourceUrl,
                    sourceGroup = source.bookSourceGroup,
                    bookName = book.name,
                    bookAuthor = book.author,
                    bookUrl = book.bookUrl,
                    status = "toc_failed",
                    errorMessage = e.message ?: e::class.simpleName ?: "目录加载失败",
                ) to null
            }

        if (chapters.isEmpty()) {
            val emptyErr = IllegalStateException("目录章节数为 0")
            TocFailureRecorder.onTocLoadFailed(
                source = source,
                bookName = book.name,
                bookUrl = book.bookUrl,
                tocUrl = book.tocUrl,
                stage = "MultiSourceCompare",
                error = emptyErr,
                persistToDb = true,
            )
            return MultiSourceCompareSourceReport(
                sourceOrder = order,
                sourceName = source.bookSourceName,
                sourceUrl = source.bookSourceUrl,
                sourceGroup = source.bookSourceGroup,
                bookName = book.name,
                bookAuthor = book.author,
                bookUrl = book.bookUrl,
                status = "toc_failed",
                errorMessage = emptyErr.message,
            ) to null
        }

        val targets = resolveTargetChapters(chapters, request)
        if (targets.isEmpty()) {
            return MultiSourceCompareSourceReport(
                sourceOrder = order,
                sourceName = source.bookSourceName,
                sourceUrl = source.bookSourceUrl,
                sourceGroup = source.bookSourceGroup,
                bookName = book.name,
                bookAuthor = book.author,
                bookUrl = book.bookUrl,
                status = "chapter_missing",
                chapterCount = chapters.size,
                errorMessage = "未匹配到目标章节 (总章节数 ${chapters.size})",
            ) to null
        }

        val processor = ContentProcessorProviders.get()
        val extracted = ArrayList<MultiSourceExtractedChapter>(targets.size)
        val fileTxt = StringBuilder()
        fileTxt.appendLine("书名: ${book.name}")
        fileTxt.appendLine("作者: ${book.author}")
        fileTxt.appendLine("书源: ${source.bookSourceName} (${source.bookSourceUrl})")
        fileTxt.appendLine("书籍URL: ${book.bookUrl}")
        fileTxt.appendLine("总章节数: ${chapters.size}")
        fileTxt.appendLine("=".repeat(60))
        fileTxt.appendLine()

        for ((chapter, matchedBy) in targets) {
            currentCoroutineContext().ensureActive()
            val nextUrl = chapters.getOrNull(chapter.index + 1)?.url
            val chapterResult = try {
                val raw = WebBook.getContentAwait(source, book, chapter, nextUrl, false)
                val processed = runCatching {
                    processor.getContent(book, chapter, raw, includeTitle = false, useReplace = false).toString()
                }.getOrElse { raw }
                val cleanText = processed.trim()
                val nonSpaceCount = cleanText.count { !it.isWhitespace() }
                val replacementCount = cleanText.count { it == '\uFFFD' }
                val flags = detectSuspiciousFlags(cleanText, nonSpaceCount, replacementCount)
                fileTxt.appendLine("=== [${chapter.index + 1}] ${chapter.title} ===")
                fileTxt.appendLine(cleanText)
                fileTxt.appendLine()
                MultiSourceExtractedChapter(
                    requestedIndex = request.startChapterIndex + 1,
                    actualIndex = chapter.index + 1,
                    title = chapter.title,
                    matchedBy = matchedBy,
                    charCount = cleanText.length,
                    nonSpaceCharCount = nonSpaceCount,
                    replacementCharCount = replacementCount,
                    suspiciousFlags = flags,
                    text = if (request.scope == MultiSourceCompareScope.FULL_BOOK) "" else cleanText,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val msg = e.message ?: e::class.simpleName ?: "正文获取失败"
                fileTxt.appendLine("=== [${chapter.index + 1}] ${chapter.title} [FAILED: $msg] ===")
                fileTxt.appendLine()
                MultiSourceExtractedChapter(
                    requestedIndex = request.startChapterIndex + 1,
                    actualIndex = chapter.index + 1,
                    title = chapter.title,
                    matchedBy = matchedBy,
                    charCount = 0,
                    nonSpaceCharCount = 0,
                    replacementCharCount = 0,
                    suspiciousFlags = listOf("fetch_error"),
                    error = msg,
                )
            }
            extracted.add(chapterResult)
        }

        val okChapters = extracted.count { it.error == null && it.nonSpaceCharCount > 0 }
        val totalChars = extracted.sumOf { it.charCount }
        val status = if (okChapters > 0) "ok" else "content_failed"

        return MultiSourceCompareSourceReport(
            sourceOrder = order,
            sourceName = source.bookSourceName,
            sourceUrl = source.bookSourceUrl,
            sourceGroup = source.bookSourceGroup,
            bookName = book.name,
            bookAuthor = book.author,
            bookUrl = book.bookUrl,
            status = status,
            chapterCount = chapters.size,
            totalChars = totalChars,
            errorMessage = if (status == "ok") null else extracted.firstOrNull { it.error != null }?.error ?: "正文为空",
            chapters = extracted,
        ) to MultiSourceSourceTextPayload(
            fileIndex = order,
            sourceName = source.bookSourceName,
            fileContent = fileTxt.toString(),
        )
    }

    private fun resolveTargetChapters(
        chapters: List<BookChapter>,
        request: MultiSourceCompareRequest,
    ): List<Pair<BookChapter, String>> {
        return when (request.scope) {
            MultiSourceCompareScope.FULL_BOOK -> chapters.map { it to "full_book" }
            MultiSourceCompareScope.CHAPTER_RANGE -> {
                val from = request.startChapterIndex.coerceIn(0, (chapters.size - 1).coerceAtLeast(0))
                val to = request.endChapterIndex.coerceIn(from, (chapters.size - 1).coerceAtLeast(from))
                if (chapters.isEmpty()) emptyList()
                else (from..to).map { chapters[it] to "index_range" }
            }
            MultiSourceCompareScope.SINGLE_CHAPTER -> {
                val hint = normalizeChapterTitle(request.chapterTitleHint)
                if (hint.isNotEmpty()) {
                    val exact = chapters.firstOrNull { normalizeChapterTitle(it.title) == hint }
                    if (exact != null) return listOf(exact to "title_exact")
                    val fuzzy = chapters.firstOrNull {
                        val norm = normalizeChapterTitle(it.title)
                        norm.contains(hint) || hint.contains(norm)
                    }
                    if (fuzzy != null) return listOf(fuzzy to "title_fuzzy")
                    // 指定了章节标题但该源目录没有这个标题时，不能退回序号取别的章节。
                    return emptyList()
                }
                val idx = request.startChapterIndex.coerceIn(0, (chapters.size - 1).coerceAtLeast(0))
                val fallback = chapters.getOrNull(idx) ?: return emptyList()
                listOf(fallback to "index")
            }
        }
    }

    private fun normalizeChapterTitle(raw: String): String =
        raw.trim()
            .replace(Regex("[\\s\\p{P}\\p{S}]+"), "")
            .lowercase()

    private fun normalizeBookTitle(raw: String): String =
        raw.trim()
            .replace(Regex("[\\s\\p{P}\\p{S}]+"), "")
            .lowercase()

    private fun detectSuspiciousFlags(
        text: String,
        nonSpaceCount: Int,
        replacementCount: Int,
    ): List<String> {
        val flags = ArrayList<String>()
        if (nonSpaceCount == 0) flags.add("empty")
        else if (nonSpaceCount < 120) flags.add("very_short")
        if (replacementCount > 3) flags.add("garbled_replacement_chars")
        val antiCrawlMarkers = listOf(
            "正在手打中",
            "请稍候",
            "本章未完",
            "防盗章",
            "请刷新",
            "转码失败",
            "章节内容缺失",
            "最新网址",
            "请安装",
        )
        if (antiCrawlMarkers.any { text.contains(it) }) {
            flags.add("possible_anti_crawl_or_incomplete")
        }
        val htmlOrErrorMarkers = listOf(
            "<!doctype",
            "<html",
            "404 not found",
            "502 bad gateway",
            "cloudflare",
            "just a moment...",
            "attention required",
        )
        val lower = text.lowercase()
        if (htmlOrErrorMarkers.any { lower.contains(it) }) {
            flags.add("html_or_site_error_page")
        }
        return flags
    }

    private fun analyzeConsensusAndQuality(
        reports: List<MultiSourceCompareSourceReport>,
        payloads: List<MultiSourceSourceTextPayload>,
    ): List<MultiSourceCompareSourceReport> {
        val okReports = reports.filter { it.status == "ok" }
        if (okReports.isEmpty()) return reports

        val payloadByOrder = payloads.associateBy { it.fileIndex }
        val sampleByOrder = HashMap<Int, String>(okReports.size)
        val shinglesByOrder = HashMap<Int, Set<String>>(okReports.size)
        val nonSpaceByOrder = HashMap<Int, Int>(okReports.size)

        for (r in okReports) {
            val chapterText = r.chapters.firstOrNull { it.error == null && it.nonSpaceCharCount > 0 }?.text.orEmpty()
                .ifBlank { payloadByOrder[r.sourceOrder]?.fileContent.orEmpty() }
            val compact = chapterText.replace(Regex("\\s+"), "")
            sampleByOrder[r.sourceOrder] = compact
            nonSpaceByOrder[r.sourceOrder] = r.chapters.filter { it.error == null }.sumOf { it.nonSpaceCharCount }
                .takeIf { it > 0 } ?: compact.length
            shinglesByOrder[r.sourceOrder] = buildShingles(compact.take(4000), k = 5)
        }

        // Connected-components clustering via 5-gram similarity (Jaccard >= 0.35 or containment >= 0.50)
        val orders = okReports.map { it.sourceOrder }
        val visited = HashSet<Int>(orders.size)
        val rawClusters = ArrayList<List<Int>>()
        val pairSim = HashMap<Long, Double>()

        fun pairKey(a: Int, b: Int): Long =
            if (a < b) (a.toLong() shl 32) or (b.toLong() and 0xffffffffL)
            else (b.toLong() shl 32) or (a.toLong() and 0xffffffffL)

        for (i in orders.indices) {
            for (j in i + 1 until orders.size) {
                val a = orders[i]
                val b = orders[j]
                val sa = shinglesByOrder[a].orEmpty()
                val sb = shinglesByOrder[b].orEmpty()
                val jaccard = jaccardSimilarity(sa, sb)
                pairSim[pairKey(a, b)] = jaccard
            }
        }

        for (start in orders) {
            if (!visited.add(start)) continue
            val cluster = ArrayList<Int>()
            val queue = ArrayDeque<Int>()
            queue.addLast(start)
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                cluster.add(cur)
                val sa = shinglesByOrder[cur].orEmpty()
                for (other in orders) {
                    if (other in visited) continue
                    val sb = shinglesByOrder[other].orEmpty()
                    val sim = pairSim[pairKey(cur, other)] ?: 0.0
                    val contain = containmentSimilarity(sa, sb)
                    if (sim >= 0.35 || (minOf(sa.size, sb.size) >= 30 && contain >= 0.50)) {
                        visited.add(other)
                        queue.addLast(other)
                    }
                }
            }
            rawClusters.add(cluster)
        }

        // Sort clusters so Cluster #1 is the largest healthy cluster (tie-broken by median length)
        val sortedClusters = rawClusters.sortedWith(
            compareByDescending<List<Int>> { cl ->
                cl.count { ord ->
                    val flags = okReports.first { it.sourceOrder == ord }.chapters.flatMap { it.suspiciousFlags }
                    "html_or_site_error_page" !in flags && "possible_anti_crawl_or_incomplete" !in flags
                }
            }.thenByDescending { it.size }
                .thenByDescending { cl -> medianInt(cl.map { nonSpaceByOrder[it] ?: 0 }) }
        )

        val clusterIdByOrder = HashMap<Int, Int>()
        val clusterSizeByOrder = HashMap<Int, Int>()
        val primaryMedianLen = sortedClusters.firstOrNull()?.let { cl ->
            medianInt(cl.map { nonSpaceByOrder[it] ?: 0 })
        } ?: 0
        val largestClusterSize = sortedClusters.firstOrNull()?.size ?: 0

        sortedClusters.forEachIndexed { idx, cl ->
            val cid = idx + 1
            for (ord in cl) {
                clusterIdByOrder[ord] = cid
                clusterSizeByOrder[ord] = cl.size
            }
        }

        val peersByCluster = sortedClusters.mapIndexed { idx, cl -> (idx + 1) to cl }.toMap()

        return reports.map { r ->
            if (r.status != "ok") {
                return@map r.copy(qualityScore = 0, qualityVerdict = "REJECT")
            }
            val ord = r.sourceOrder
            val cid = clusterIdByOrder[ord] ?: 0
            val csize = clusterSizeByOrder[ord] ?: 1
            val peers = peersByCluster[cid].orEmpty().filter { it != ord }
            val avgSim = if (peers.isEmpty()) 1.0 else {
                peers.map { p -> pairSim[pairKey(ord, p)] ?: 0.0 }.average()
            }
            val roundedSim = (avgSim * 1000.0).roundToInt() / 1000.0
            val len = nonSpaceByOrder[ord] ?: 0
            val flags = r.chapters.flatMap { it.suspiciousFlags }.toSet()
            val matchType = r.chapters.firstOrNull()?.matchedBy.orEmpty()

            var score = 50
            score += when {
                len >= 1200 -> 20
                len >= 400 -> 10
                len >= 120 -> -15
                else -> -35
            }
            if (largestClusterSize >= 2) {
                score += if (cid == 1) 20 else -30
                if (cid == 1 && primaryMedianLen >= 400 && len < (primaryMedianLen * 0.45).toInt()) {
                    score -= 20
                }
            }
            score += when (matchType) {
                "title_exact" -> 10
                "title_fuzzy" -> 5
                "full_book" -> 5
                else -> 0
            }
            if ("garbled_replacement_chars" in flags) score -= 25
            if ("possible_anti_crawl_or_incomplete" in flags) score -= 30
            if ("html_or_site_error_page" in flags) score -= 45

            val clamped = score.coerceIn(0, 100)
            val verdict = when {
                clamped >= 70 -> "PASS"
                clamped >= 40 -> "SUSPECT"
                else -> "REJECT"
            }
            r.copy(
                consensusClusterId = cid,
                consensusClusterSize = csize,
                consensusSimilarity = roundedSim,
                qualityScore = clamped,
                qualityVerdict = verdict,
            )
        }
    }

    private suspend fun evaluateWithLocalLlm(
        reports: List<MultiSourceCompareSourceReport>,
        payloads: List<MultiSourceSourceTextPayload>,
        request: MultiSourceCompareRequest,
        onProgress: (MultiSourceCompareProgress) -> Unit,
    ): List<MultiSourceCompareSourceReport> {
        val baseUrl = request.llmBaseUrl.trim()
        val model = request.llmModel.trim()
        val judge = MultiSourceLlmJudges.get()
        if (baseUrl.isEmpty() || model.isEmpty() || judge == null) return reports

        val okReports = reports.filter { it.status == "ok" }
        if (okReports.isEmpty()) return reports

        val payloadByOrder = payloads.associateBy { it.fileIndex }
        val judgedByOrder = HashMap<Int, MultiSourceLlmJudgment>(okReports.size)
        val lock = Mutex()
        val doneCounter = atomic(0)

        onProgress(
            MultiSourceCompareProgress(
                stage = "llm_verify",
                completed = 0,
                total = okReports.size,
                okCount = 0,
                tocFailedCount = 0,
                currentSourceName = "本地模型 ($model) 核验中...",
            )
        )

        okReports.asFlow().mapParallel(3) { r ->
            val ch = r.chapters.firstOrNull { it.error == null && it.nonSpaceCharCount > 0 }
            val fullText = ch?.text.orEmpty().ifBlank { payloadByOrder[r.sourceOrder]?.fileContent.orEmpty() }
            val maxChars = request.llmMaxChars.coerceIn(400, 6000)
            val excerpt = if (fullText.length <= maxChars) {
                fullText
            } else {
                val head = fullText.take((maxChars * 0.7).toInt())
                val tail = fullText.takeLast((maxChars * 0.25).toInt())
                "$head\n...[中间省略 ${fullText.length - maxChars} 字]...\n$tail"
            }
            val judgment = try {
                withTimeoutOrNull(90_000L) {
                    judge.evaluate(
                        baseUrl = baseUrl,
                        model = model,
                        bookName = request.bookName,
                        author = request.author,
                        targetChapterHint = request.chapterTitleHint.ifBlank { "第${request.startChapterIndex + 1}章" },
                        sourceName = r.sourceName,
                        chapterTitle = ch?.title.orEmpty().ifBlank { r.bookName },
                        excerpt = excerpt,
                    )
                } ?: MultiSourceLlmJudgment("SUSPECT", 5, "本地模型推理超时")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                MultiSourceLlmJudgment("SUSPECT", 5, "模型调用失败: ${e.message ?: e::class.simpleName}")
            }
            val done = doneCounter.incrementAndGet()
            val passNow = lock.withLock {
                judgedByOrder[r.sourceOrder] = judgment
                judgedByOrder.values.count { it.verdict == "PASS" }
            }
            onProgress(
                MultiSourceCompareProgress(
                    stage = "llm_verify",
                    completed = done,
                    total = okReports.size,
                    okCount = passNow,
                    tocFailedCount = judgedByOrder.values.count { it.verdict == "REJECT" },
                    currentSourceName = r.sourceName,
                )
            )
        }.collect()

        return reports.map { r ->
            val j = judgedByOrder[r.sourceOrder] ?: return@map r
            r.copy(
                llmVerdict = j.verdict,
                llmScore = j.score,
                llmReason = j.reason,
            )
        }
    }

    private fun pickRecommendedSource(
        reports: List<MultiSourceCompareSourceReport>,
    ): Pair<MultiSourceCompareSourceReport, String>? {
        val okReports = reports.filter { it.status == "ok" }
        if (okReports.isEmpty()) return null
        val best = okReports.maxWithOrNull(
            compareBy<MultiSourceCompareSourceReport>(
                {
                    when (it.llmVerdict) {
                        "PASS" -> 2
                        "SUSPECT" -> 1
                        "REJECT" -> 0
                        else -> 1
                    }
                },
                { it.llmScore ?: 0 },
                { it.qualityScore },
                { it.consensusClusterSize },
                { it.totalChars },
            )
        ) ?: return null
        val reason = buildString {
            append("质量分 ${best.qualityScore}/100 (${best.qualityVerdict})")
            if (best.consensusClusterSize > 1) {
                append(", 属于最大共识簇 #${best.consensusClusterId} (${best.consensusClusterSize}源一致, 相似度 ${best.consensusSimilarity})")
            } else {
                append(", 单源输出(${best.totalChars}字)")
            }
            if (best.llmVerdict != null) {
                append(", 本地模型判定 ${best.llmVerdict}(${best.llmScore}/10): ${best.llmReason.orEmpty()}")
            }
        }
        return best to reason
    }

    private fun buildShingles(text: String, k: Int): Set<String> {
        if (text.length <= k) return if (text.isEmpty()) emptySet() else setOf(text)
        val out = HashSet<String>((text.length - k + 1).coerceAtLeast(16))
        for (i in 0..text.length - k) {
            out.add(text.substring(i, i + k))
        }
        return out
    }

    private fun jaccardSimilarity(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val smaller = if (a.size <= b.size) a else b
        val larger = if (a.size <= b.size) b else a
        var inter = 0
        for (item in smaller) {
            if (item in larger) inter++
        }
        val union = a.size + b.size - inter
        return if (union <= 0) 0.0 else inter.toDouble() / union.toDouble()
    }

    private fun containmentSimilarity(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val smaller = if (a.size <= b.size) a else b
        val larger = if (a.size <= b.size) b else a
        var inter = 0
        for (item in smaller) {
            if (item in larger) inter++
        }
        return inter.toDouble() / smaller.size.toDouble()
    }

    private fun medianInt(values: List<Int>): Int {
        if (values.isEmpty()) return 0
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    private fun buildCompareMarkdown(
        bookName: String,
        author: String,
        request: MultiSourceCompareRequest,
        searchedSources: Int,
        searchElapsedMs: Long,
        recommended: Pair<MultiSourceCompareSourceReport, String>?,
        llmModelUsed: String?,
        reports: List<MultiSourceCompareSourceReport>,
    ): String {
        val sb = StringBuilder()
        sb.appendLine("# 多源正文对比包: $bookName" + if (author.isNotBlank()) " ($author)" else "")
        sb.appendLine()
        sb.appendLine("- 模式: `${request.scope.name}`")
        if (request.scope != MultiSourceCompareScope.FULL_BOOK) {
            sb.appendLine("- 请求章节: 第 ${request.startChapterIndex + 1} 章" +
                if (request.scope == MultiSourceCompareScope.CHAPTER_RANGE) " ~ 第 ${request.endChapterIndex + 1} 章" else "" +
                if (request.chapterTitleHint.isNotBlank()) " (标题提示: `${request.chapterTitleHint}`)" else "")
        }
        sb.appendLine("- 搜索统计: 已扫描书源 `$searchedSources`, 搜索耗时 `${searchElapsedMs}ms`, 候选 `${reports.size}`, 正文非空 `${reports.count { it.status == "ok" }}`, 目录失效已禁用 `${reports.count { it.status == "toc_failed" }}`, 其他失败 `${reports.count { it.status != "ok" && it.status != "toc_failed" }}`")
        if (llmModelUsed != null) {
            sb.appendLine("- 本地模型核验: `$llmModelUsed`")
        }
        if (recommended != null) {
            sb.appendLine("- 综合推荐最优源: **来源 #${recommended.first.sourceOrder} [${recommended.first.sourceName}]** — ${recommended.second}")
        }
        sb.appendLine()
        sb.appendLine("## 书源总览")
        sb.appendLine()
        sb.appendLine("| # | 书源名称 | 状态 | 质量分(无模型) | 共识簇 | 本地模型判定 | 目录章节数 | 抓取字数 | 标记/异常 | 文件 |")
        sb.appendLine("|---|---|---|---|---|---|---|---|---|---|")
        for (r in reports) {
            val flags = (r.chapters.flatMap { it.suspiciousFlags }.distinct() + listOfNotNull(r.errorMessage))
                .joinToString("; ")
                .replace("|", "\\|")
                .take(90)
            val safeSourceName = r.sourceName.replace("|", "\\|")
            val fileLink = r.textFileRelativePath ?: "-"
            val clusterNote = if (r.consensusClusterId > 0) "#${r.consensusClusterId}(n=${r.consensusClusterSize}, sim=${r.consensusSimilarity})" else "-"
            val qualityNote = if (r.status == "ok") "${r.qualityScore} (${r.qualityVerdict})" else "-"
            val llmNote = if (r.llmVerdict != null) {
                "${r.llmVerdict}(${r.llmScore}/10) ${r.llmReason.orEmpty().replace("|", "\\|").take(45)}"
            } else {
                "-"
            }
            sb.appendLine("| ${r.sourceOrder} | $safeSourceName | `${r.status}` | $qualityNote | $clusterNote | $llmNote | ${r.chapterCount} | ${r.totalChars} | $flags | `$fileLink` |")
        }
        sb.appendLine()

        if (request.scope != MultiSourceCompareScope.FULL_BOOK) {
            sb.appendLine("## 逐源正文对比")
            sb.appendLine()
            for (r in reports.filter { it.status == "ok" }) {
                sb.appendLine("### 来源 ${r.sourceOrder}: ${r.sourceName} (`${r.sourceUrl}`)")
                sb.appendLine()
                sb.appendLine("- 自动评估: 质量分=${r.qualityScore} (${r.qualityVerdict}), 共识簇=#${r.consensusClusterId} (同簇 ${r.consensusClusterSize} 源, 平均相似度=${r.consensusSimilarity})" +
                    if (r.llmVerdict != null) ", LLM=${r.llmVerdict} (${r.llmScore}/10): ${r.llmReason.orEmpty()}" else "")
                sb.appendLine()
                for (ch in r.chapters) {
                    val flagNote = if (ch.suspiciousFlags.isEmpty()) "" else " | 告警: `${ch.suspiciousFlags.joinToString(",")}`"
                    sb.appendLine("#### [第${ch.actualIndex}章] ${ch.title} (匹配=${ch.matchedBy}, 非空字数=${ch.nonSpaceCharCount}$flagNote)")
                    sb.appendLine()
                    if (ch.error != null) {
                        sb.appendLine("> 获取失败: ${ch.error}")
                    } else {
                        sb.appendLine("```text")
                        sb.appendLine(ch.text)
                        sb.appendLine("```")
                    }
                    sb.appendLine()
                }
            }
        } else {
            sb.appendLine("> 整本模式正文已按源分别保存至 `sources/` 目录（见上表“文件”列），请配合 `summary.json` 供 AI 批量比对。")
        }

        return sb.toString()
    }
}
