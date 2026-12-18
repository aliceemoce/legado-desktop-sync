package io.legado.desktop

import com.sun.net.httpserver.HttpServer
import io.legado.app.constant.AppConst
import io.legado.app.constant.PreferKey
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.BookSource
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.MultiSourceCompareExportWriter
import io.legado.app.help.book.MultiSourceCompareExportWriters
import io.legado.app.help.book.MultiSourceCompareResult
import io.legado.app.help.book.MultiSourceCompareWriteOutput
import io.legado.app.help.book.MultiSourceSourceTextPayload
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.coroutine.registerJvmDebugState
import io.legado.app.help.source.JvmTocFailureLogSink
import io.legado.app.help.source.SourceVerificationHelpShared
import io.legado.app.help.source.TocFailureRecorder
import io.legado.app.help.source.VerificationUiProvider
import io.legado.app.help.source.VerificationUiProviders
import io.legado.app.utils.UrlCanonicalProviders
import io.legado.app.utils.decodeAnyMapOrNull
import io.legado.app.utils.OkHttpUrlCanonicalizer
import io.legado.app.web.api.WebApi
import io.legado.app.web.api.WebApiRequest
import io.legado.app.web.api.WebApiResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class CustomFeaturesVerificationTest {

    companion object {
        private lateinit var tempRoot: File
        private lateinit var exportRoot: File
        private lateinit var server: HttpServer
        private var port: Int = 0
        private val verificationUiCalls = AtomicInteger(0)

        @BeforeClass
        @JvmStatic
        fun setUpClass() {
            tempRoot = Files.createTempDirectory("legado-custom-verify").toFile()
            exportRoot = File(tempRoot, "export")
            registerJvmDebugState(true)
            DesktopCore.initRuntimeEnvironment(tempRoot, null)
            UrlCanonicalProviders.register(OkHttpUrlCanonicalizer)
            DesktopCore.registerCoreProviders()
            runBlocking {
                DesktopCore.registerSecondaryCoreProviders()
            }
            VerificationUiProviders.register(object : VerificationUiProvider {
                override fun showVerificationCodeDialog(url: String, source: BaseSource) {
                    verificationUiCalls.incrementAndGet()
                }

                override fun startBrowser(
                    source: BaseSource,
                    url: String,
                    title: String,
                    saveResult: Boolean?,
                    refetchAfterSuccess: Boolean?,
                    asBottomSheet: Boolean,
                ) {
                    verificationUiCalls.incrementAndGet()
                }
            })
            MultiSourceCompareExportWriters.register(object : MultiSourceCompareExportWriter {
                override fun writeExport(
                    bookName: String,
                    summaryJsonProvider: (sourcePaths: Map<Int, String>) -> String,
                    compareMdProvider: (sourcePaths: Map<Int, String>) -> String,
                    sourceFiles: List<MultiSourceSourceTextPayload>,
                ): MultiSourceCompareWriteOutput {
                    val outDir = File(exportRoot, "${bookName}_${System.nanoTime()}")
                    val srcDir = File(outDir, "sources")
                    srcDir.mkdirs()
                    val rel = LinkedHashMap<Int, String>()
                    for (item in sourceFiles) {
                        val fn = "${item.fileIndex}.txt"
                        File(srcDir, fn).writeText(item.fileContent, Charsets.UTF_8)
                        rel[item.fileIndex] = "sources/$fn"
                    }
                    val sumFile = File(outDir, "summary.json")
                    sumFile.writeText(summaryJsonProvider(rel), Charsets.UTF_8)
                    val mdFile = File(outDir, "compare.md")
                    mdFile.writeText(compareMdProvider(rel), Charsets.UTF_8)
                    return MultiSourceCompareWriteOutput(
                        exportDir = outDir.absolutePath,
                        summaryJsonPath = sumFile.absolutePath,
                        compareMdPath = mdFile.absolutePath,
                        sourceRelativePaths = rel,
                    )
                }
            })

            server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            port = server.address.port
            startMockEndpoints(server)
            server.start()
        }

        @AfterClass
        @JvmStatic
        fun tearDownClass() {
            runCatching { server.stop(0) }
            runCatching { AppDbProviders.get() }
            runCatching {
                io.legado.app.data.AppDatabaseProviders.get().appDb.close()
            }
            runCatching { tempRoot.deleteRecursively() }
        }

        private fun startMockEndpoints(srv: HttpServer) {
            fun htmlReply(ex: com.sun.net.httpserver.HttpExchange, html: String) {
                val bytes = html.toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }

            // Source A: clean content + extra preface chapter shifting chapter indices
            srv.createContext("/srcA/search") { ex ->
                htmlReply(
                    ex,
                    """<html><body><div class="item"><a href="/srcA/book1">测试圣经</a><span>测试作者</span></div></body></html>"""
                )
            }
            srv.createContext("/srcA/book1") { ex ->
                htmlReply(
                    ex,
                    """<html><body><div id="toc">
                        <a href="/srcA/c0">上架感言</a>
                        <a href="/srcA/c1">第一章 初遇</a>
                        <a href="/srcA/c2">第二章 进阶</a>
                    </div></body></html>"""
                )
            }
            srv.createContext("/srcA/c0") { ex -> htmlReply(ex, "<div id='content'>感谢大家支持！</div>") }
            srv.createContext("/srcA/c1") { ex ->
                htmlReply(
                    ex,
                    "<div id='content'>这里是清晰无广告的完整正文内容，包含了充足的故事细节与人物对话，确保大于一百二十个字以便通过洁净文本检测。风声鹤唳，云卷云舒，少年站在山巅俯瞰苍穹，心中燃起万丈豪情，从此踏上波澜壮阔的修行之路，绝不退缩一步。云海翻涌之间，古老石碑上的铭文缓缓亮起，映照出千年前遗落的一段秘辛，少年握紧手中长剑，决意揭开尘封已久的历史真相。</div>"
                )
            }
            srv.createContext("/srcA/c2") { ex ->
                htmlReply(
                    ex,
                    "<div id='content'>第二章干净正文内容：长夜将尽，晨曦微露，少年推开石门迈向新的试炼殿堂。</div>"
                )
            }

            // Source B: no preface chapter + anti-crawl placeholder on ch1
            srv.createContext("/srcB/search") { ex ->
                htmlReply(
                    ex,
                    """<html><body><div class="item"><a href="/srcB/book1">测试圣经</a><span>测试作者</span></div></body></html>"""
                )
            }
            srv.createContext("/srcB/book1") { ex ->
                htmlReply(
                    ex,
                    """<html><body><div id="toc">
                        <a href="/srcB/c1">第一章 初遇</a>
                        <a href="/srcB/c2">第二章 进阶</a>
                    </div></body></html>"""
                )
            }
            srv.createContext("/srcB/c1") { ex ->
                htmlReply(
                    ex,
                    "<div id='content'>本章内容正在手打中，请稍候片刻再刷新重试。</div>"
                )
            }
            srv.createContext("/srcB/c2") { ex ->
                htmlReply(ex, "<div id='content'>来源B第二章正常内容。</div>")
            }

            // Source C: empty broken TOC -> triggers autoDisableOnTocFail
            srv.createContext("/srcC/search") { ex ->
                htmlReply(
                    ex,
                    """<html><body><div class="item"><a href="/srcC/book1">测试圣经</a><span>测试作者</span></div></body></html>"""
                )
            }
            srv.createContext("/srcC/book1") { ex ->
                htmlReply(ex, "<html><body><div id='toc'></div></body></html>")
            }
        }
    }

    @Test
    fun verifyThreadUnclampPopupBlockTocAutoDisableAndMultiSourceCompare() = runBlocking {
        // 1. Thread count limit unclamped from 9 -> 128
        assertTrue("MAX_THREAD should allow >= 100", AppConst.MAX_THREAD >= 100)
        PreferenceProviders.get().putInt(PreferKey.threadCount, 64)
        assertEquals(64, AppConfigProviders.get().threadCount)

        // 2. Verification & background login popups blocked fast
        PreferenceProviders.get().putBoolean(PreferKey.blockVerificationPopup, true)
        assertTrue(AppConfigProviders.get().blockVerificationPopup)

        val dummySource = BookSource(
            bookSourceUrl = "http://127.0.0.1:$port/popup",
            bookSourceName = "弹窗测试源",
            loginUrl = "http://127.0.0.1:$port/login",
        )
        verificationUiCalls.set(0)
        withContext(Dispatchers.IO) {
            val t0 = System.currentTimeMillis()
            var threw = false
            try {
                SourceVerificationHelpShared.getVerificationResult(
                    dummySource, "http://127.0.0.1:$port/cap", "验证码", false
                )
            } catch (_: NoStackTraceException) {
                threw = true
            }
            assertTrue("getVerificationResult should throw when blocked", threw)
            dummySource.showLoginDialog() // must return immediately without hanging
            val elapsed = System.currentTimeMillis() - t0
            assertTrue("Blocked popups should fail fast (<1500ms), was $elapsed", elapsed < 1500)
        }
        assertEquals("Verification UI should never be invoked when blocked", 0, verificationUiCalls.get())

        // 3. Seed 3 mock book sources into Room DB
        val dao = AppDbProviders.get().bookSourceDao
        val commonRuleSearch = """{"bookList":"div.item","name":"a@text","author":"span@text","bookUrl":"a@href"}"""
        val commonRuleToc = """{"chapterList":"div#toc a","chapterName":"text","chapterUrl":"href"}"""
        val commonRuleContent = """{"content":"div#content@text"}"""

        val srcA = BookSource(
            bookSourceUrl = "http://127.0.0.1:$port/srcA",
            bookSourceName = "洁净源A",
            enabled = true,
            searchUrl = "/srcA/search?key={{key}}",
            ruleSearch = commonRuleSearch,
            ruleToc = commonRuleToc,
            ruleContent = commonRuleContent,
        )
        val srcB = BookSource(
            bookSourceUrl = "http://127.0.0.1:$port/srcB",
            bookSourceName = "手打防盗源B",
            enabled = true,
            searchUrl = "/srcB/search?key={{key}}",
            ruleSearch = commonRuleSearch,
            ruleToc = commonRuleToc,
            ruleContent = commonRuleContent,
        )
        val srcC = BookSource(
            bookSourceUrl = "http://127.0.0.1:$port/srcC",
            bookSourceName = "坏目录源C",
            enabled = true,
            searchUrl = "/srcC/search?key={{key}}",
            ruleSearch = commonRuleSearch,
            ruleToc = commonRuleToc,
            ruleContent = commonRuleContent,
        )
        dao.insert(srcA, srcB, srcC)

        PreferenceProviders.get().putBoolean(PreferKey.autoDisableOnTocFail, true)
        assertTrue(AppConfigProviders.get().autoDisableOnTocFail)

        // 4. Test WebApi /exportMultiSourceCompare single chapter with title hint
        val singleResp = WebApi.handle(
            WebApiRequest(
                method = "GET",
                path = "/exportMultiSourceCompare",
                query = mapOf(
                    "name" to listOf("测试圣经"),
                    "author" to listOf("测试作者"),
                    "scope" to listOf("chapter"),
                    "chapter" to listOf("1"),
                    "chapterTitle" to listOf("第一章 初遇"),
                    "concurrency" to listOf("32"),
                ),
            )
        )
        assertTrue("Expected WebApiResponse.Json", singleResp is WebApiResponse.Json)
        val returnData = (singleResp as WebApiResponse.Json).returnData
        assertTrue("WebApi export single chapter failed: ${returnData.errorMsg}", returnData.isSuccess)
        val singleResult = returnData.data as MultiSourceCompareResult

        assertEquals(3, singleResult.summary.totalCandidates)
        assertEquals(2, singleResult.summary.okSources)
        assertEquals(1, singleResult.summary.tocFailedSources)

        val repA = singleResult.summary.sources.first { it.sourceUrl == srcA.bookSourceUrl }
        assertEquals("ok", repA.status)
        assertEquals(3, repA.chapterCount)
        assertEquals(2, repA.chapters.first().actualIndex) // skipped preface chapter at index 1!
        assertEquals("title_exact", repA.chapters.first().matchedBy)
        assertTrue(repA.chapters.first().suspiciousFlags.isEmpty())

        val repB = singleResult.summary.sources.first { it.sourceUrl == srcB.bookSourceUrl }
        assertEquals("ok", repB.status)
        assertEquals(1, repB.chapters.first().actualIndex)
        assertTrue(repB.chapters.first().suspiciousFlags.contains("possible_anti_crawl_or_incomplete"))

        val repC = singleResult.summary.sources.first { it.sourceUrl == srcC.bookSourceUrl }
        assertEquals("toc_failed", repC.status)

        // Verify source C was auto-disabled in DB and logged to toc_failed_sources.jsonl
        val dbSrcC = dao.getBookSource(srcC.bookSourceUrl)
        assertNotNull(dbSrcC)
        assertFalse("Broken TOC source C should be auto-disabled", dbSrcC!!.enabled)
        assertTrue("Source C should have 目录失效 group", dbSrcC.hasGroup("目录失效"))
        assertTrue(dbSrcC.bookSourceComment.orEmpty().contains("目录失效"))

        val jsonlFile = JvmTocFailureLogSink.logFile()
        assertTrue("toc_failed_sources.jsonl should exist", jsonlFile.isFile)
        val jsonlLines = jsonlFile.readLines().filter { it.isNotBlank() }
        assertTrue("JSONL should contain source C record", jsonlLines.any { it.contains(srcC.bookSourceUrl) })

        val mdText = File(singleResult.compareMdPath).readText()
        assertTrue("compare.md should include clean text from A", mdText.contains("清晰无广告的完整正文内容"))
        assertTrue("compare.md should mention toc_failed for C", mdText.contains("toc_failed"))
        assertTrue("Clean source A should outscore anti-crawl source B", repA.qualityScore > repB.qualityScore)
        assertEquals(repA.sourceOrder, singleResult.summary.recommendedSourceOrder)

        // Verify local LLM judge integration via mock Ollama /api/chat endpoint
        val llmMock = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        llmMock.createContext("/api/chat") { ex ->
            val reqBody = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val replyJson = if (reqBody.contains("清晰无广告的完整正文内容")) {
                """{"message":{"role":"assistant","content":"{\"verdict\":\"PASS\",\"score\":9,\"reason\":\"正文完整通顺\"}"}}"""
            } else {
                """{"message":{"role":"assistant","content":"{\"verdict\":\"REJECT\",\"score\":1,\"reason\":\"命中防盗手打提示\"}"}}"""
            }
            val bytes = replyJson.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        llmMock.start()
        try {
            val llmResp = WebApi.handle(
                WebApiRequest(
                    method = "GET",
                    path = "/exportMultiSourceCompare",
                    query = mapOf(
                        "name" to listOf("测试圣经"),
                        "scope" to listOf("chapter"),
                        "chapter" to listOf("1"),
                        "chapterTitle" to listOf("第一章 初遇"),
                        "llmUrl" to listOf("http://127.0.0.1:${llmMock.address.port}"),
                        "llmModel" to listOf("qwen2.5:7b"),
                    ),
                )
            )
            val llmData = (llmResp as WebApiResponse.Json).returnData
            assertTrue("LLM export failed: ${llmData.errorMsg}", llmData.isSuccess)
            val llmResult = llmData.data as MultiSourceCompareResult
            val llmRepA = llmResult.summary.sources.first { it.sourceUrl == srcA.bookSourceUrl }
            val llmRepB = llmResult.summary.sources.first { it.sourceUrl == srcB.bookSourceUrl }
            assertEquals("PASS", llmRepA.llmVerdict)
            assertEquals(9, llmRepA.llmScore)
            assertEquals("REJECT", llmRepB.llmVerdict)
            assertEquals(1, llmRepB.llmScore)
            assertEquals("qwen2.5:7b", llmResult.summary.llmModelUsed)
        } finally {
            llmMock.stop(0)
        }

        // Verify full_book mode also exports multi-chapter txt files cleanly
        // Note: source C is now disabled so full_book runs against remaining enabled sources A & B
        val fullResp = WebApi.handle(
            WebApiRequest(
                method = "GET",
                path = "/exportMultiSourceCompare",
                query = mapOf(
                    "name" to listOf("测试圣经"),
                    "scope" to listOf("full"),
                ),
            )
        )
        val fullData = (fullResp as WebApiResponse.Json).returnData
        assertTrue("Full book export failed: ${fullData.errorMsg}", fullData.isSuccess)
        val fullResult = fullData.data as MultiSourceCompareResult
        assertEquals(2, fullResult.summary.okSources)
        val fullRepA = fullResult.summary.sources.first { it.sourceUrl == srcA.bookSourceUrl }
        val txtA = File(fullResult.exportDir, fullRepA.textFileRelativePath!!).readText()
        assertTrue("Full book txt should contain chapter 0", txtA.contains("上架感言"))
        assertTrue("Full book txt should contain chapter 2", txtA.contains("第二章干净正文内容"))
    }
}
