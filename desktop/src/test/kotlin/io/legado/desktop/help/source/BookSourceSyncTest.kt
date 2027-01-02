package io.legado.desktop.help.source

import io.legado.app.data.entities.BookSource
import io.legado.app.help.source.BookSourceStore
import io.legado.app.help.source.BookSourceSyncRules
import io.legado.app.help.source.SourceSyncOptions
import io.legado.app.help.source.syncBookSources
import io.legado.app.utils.GSON
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 书源自动增加/替换的判定与合并行为（纯 JVM，不碰 Room / 网络 / 配置 provider）。
 *
 * 覆盖用户关心的几件事：同站点不同实现必须并存、同实现才替换、替换不能覆盖用户设置、
 * 上游更差就不动、已标失效的源在上游修好后要恢复、干跑不能写库、单个合集失败不拖垮整轮。
 */
class BookSourceSyncTest {

    private class MemStore(initial: List<BookSource> = emptyList()) : BookSourceStore {
        private val map = LinkedHashMap<String, BookSource>()

        var insertCalls = 0
        var updateCalls = 0
        var deleteCalls = 0

        init {
            initial.forEach { map[it.bookSourceUrl] = it }
        }

        override suspend fun all(): List<BookSource> = map.values.toList()

        override suspend fun insert(sources: List<BookSource>) {
            insertCalls++
            sources.forEach { map[it.bookSourceUrl] = it }
        }

        override suspend fun update(sources: List<BookSource>) {
            updateCalls++
            sources.forEach { map[it.bookSourceUrl] = it }
        }

        override suspend fun delete(urls: List<String>) {
            deleteCalls++
            urls.forEach { map.remove(it) }
        }

        fun byUrl(url: String): BookSource? = map[url]

        val size: Int get() = map.size
    }

    /** 生成足够长且 gram 唯一的规则文本，便于验证相似度阈值。 */
    private fun longRule(seed: String, count: Int = 200): String =
        (1..count).joinToString("|") { "$seed$it@tag@text" }

    private fun source(
        url: String,
        name: String = "源",
        rule: String = longRule("f"),
        enabled: Boolean = true,
        group: String? = null,
        explore: Boolean = true,
        comment: String? = null,
        order: Int = 0,
        updateTime: Long = 0L,
    ): BookSource = BookSource(
        bookSourceUrl = url,
        bookSourceName = name,
        bookSourceGroup = group,
        enabled = enabled,
        enabledExplore = explore,
        customOrder = order,
        searchUrl = "/search?q={{key}}",
        exploreUrl = if (explore) "/explore" else null,
        ruleSearch = rule,
        ruleBookInfo = rule,
        ruleToc = rule,
        ruleContent = rule,
        bookSourceComment = comment,
        lastUpdateTime = updateTime,
    )

    private fun options(
        enableNew: Boolean = false,
        dryRun: Boolean = false,
        adoptUpstreamUrl: Boolean = false,
        reenableFailed: Boolean = true,
    ): SourceSyncOptions = SourceSyncOptions(
        collectionUrls = listOf(COLLECTION_URL),
        dryRun = dryRun,
        enableNew = enableNew,
        reenableFailed = reenableFailed,
        adoptUpstreamUrl = adoptUpstreamUrl,
    )

    private fun json(sources: List<BookSource>): String =
        GSON.encodeToString(ListSerializer(BookSource.serializer()), sources)

    @Test
    fun siteKeyIsHostLevelSoDifferentEntrancesShareOneGroup() {
        assertEquals("s.com", BookSourceSyncRules.siteKey("HTTPS://S.com/a/"))
        assertEquals("s.com", BookSourceSyncRules.siteKey("http://s.com/a##变量"))
        assertEquals("s.com", BookSourceSyncRules.siteKey("s.com/"))
        // 同站不同入口必须同组，否则「同站不同实现并存」判不到
        assertEquals("s.com", BookSourceSyncRules.siteKey("https://s.com/api/v1"))
        assertEquals("s.com", BookSourceSyncRules.siteKey("https://www.s.com/index.php"))
        assertEquals("s.com", BookSourceSyncRules.siteKey("https://user:pw@s.com:8443/search.html?q=1"))
        // 子域不合并：移动版/镜像域名常是另一套模板
        assertTrue(BookSourceSyncRules.siteKey("https://m.s.com/a") != BookSourceSyncRules.siteKey("https://s.com/a"))
    }

    @Test
    fun fingerprintIsStableAndSensitiveToRules() {
        val a = source("https://s.com/a")
        val b = source("https://s.com/a")
        val c = source("https://s.com/a", rule = longRule("f") + "|extra")
        assertEquals(BookSourceSyncRules.fingerprint(a), BookSourceSyncRules.fingerprint(b))
        assertTrue(BookSourceSyncRules.fingerprint(a) != BookSourceSyncRules.fingerprint(c))
    }

    @Test
    fun appendedRuleStillCountsAsSameImplementation() {
        val a = source("https://s.com/a")
        val b = source("https://s.com/b", rule = longRule("f") + "|extra")
        val similarity = BookSourceSyncRules.jaccard(
            BookSourceSyncRules.shingles(BookSourceSyncRules.ruleText(a)),
            BookSourceSyncRules.shingles(BookSourceSyncRules.ruleText(b)),
        )
        assertTrue("相似度应达到同实现阈值: $similarity", similarity >= BookSourceSyncRules.SAME_IMPL_THRESHOLD)

        val different = source("https://s.com/c", rule = longRule("g"))
        val lowSimilarity = BookSourceSyncRules.jaccard(
            BookSourceSyncRules.shingles(BookSourceSyncRules.ruleText(a)),
            BookSourceSyncRules.shingles(BookSourceSyncRules.ruleText(different)),
        )
        assertTrue("完全换一套规则应低于同实现阈值: $lowSimilarity", lowSimilarity < BookSourceSyncRules.SAME_IMPL_THRESHOLD)
    }

    @Test
    fun addsMissingSourcesDisabledByDefault() = runBlocking {
        val store = MemStore()
        val upstream = listOf(source("https://a.com", "A"), source("https://b.com", "B"))
        val report = syncBookSources(options(), store, 1000L) { json(upstream) }

        assertEquals(2, report.added)
        assertEquals(0, report.replaced)
        assertEquals(2, store.size)
        assertFalse(store.byUrl("https://a.com")!!.enabled)
        assertTrue(store.byUrl("https://a.com")!!.customOrder > 0)
    }

    @Test
    fun enableNewTurnsNewSourcesOn() = runBlocking {
        val store = MemStore()
        val report = syncBookSources(options(enableNew = true), store, 1000L) {
            json(listOf(source("https://a.com", "A")))
        }
        assertEquals(1, report.added)
        assertTrue(store.byUrl("https://a.com")!!.enabled)
    }

    @Test
    fun differentImplementationOnSameSiteIsKeptAndBothRemain() = runBlocking {
        val local = source("https://s.com/old", "旧实现", rule = longRule("g"))
        val store = MemStore(listOf(local))
        val report = syncBookSources(options(), store, 1000L) {
            json(listOf(source("https://s.com/new", "新实现", rule = longRule("f"))))
        }

        assertEquals(1, report.keptDifferentImpl)
        assertEquals(1, report.added)
        assertEquals(2, store.size)
        assertNotNull(store.byUrl("https://s.com/old"))
        assertNotNull(store.byUrl("https://s.com/new"))
        // 旧实现没被替换，规则还留在库里
        assertEquals(longRule("g"), store.byUrl("https://s.com/old")!!.ruleSearch)
    }

    @Test
    fun sameImplementationUpgradeReplacesRulesButKeepsUserState() = runBlocking {
        val local = source(
            url = "https://s.com/a",
            name = "本地名",
            rule = longRule("f"),
            enabled = true,
            group = "我的分组",
            order = 7,
        )
        val store = MemStore(listOf(local))
        val upgraded = source(
            url = "https://s.com/a",
            name = "上游名",
            rule = longRule("f") + "|extra",
        )
        val report = syncBookSources(options(), store, 1000L) { json(listOf(upgraded)) }

        assertEquals(1, report.replaced)
        assertEquals(0, report.added)
        val merged = store.byUrl("https://s.com/a")!!
        assertTrue(merged.ruleSearch!!.endsWith("|extra"))
        assertEquals("我的分组", merged.bookSourceGroup)
        assertTrue(merged.enabled)
        assertEquals(7, merged.customOrder)
        assertEquals(1000L, merged.lastUpdateTime)
    }

    @Test
    fun worseUpstreamVersionIsSkipped() = runBlocking {
        val local = source("https://s.com/a", explore = true)
        val store = MemStore(listOf(local))
        val worse = source("https://s.com/a", rule = longRule("f") + "|tiny", explore = false)
        val report = syncBookSources(options(), store, 1000L) { json(listOf(worse)) }

        assertEquals(0, report.replaced)
        assertEquals(1, report.skippedWorse)
        assertFalse(store.byUrl("https://s.com/a")!!.ruleSearch!!.endsWith("|tiny"))
    }

    @Test
    fun failedSourceIsReenabledWhenUpstreamFixedIt() = runBlocking {
        val local = source(
            url = "https://s.com/a",
            rule = longRule("f"),
            enabled = false,
            group = "失效,目录失效",
            comment = "// 目录失效[refreshToc](书名): 超时",
        )
        val store = MemStore(listOf(local))
        val report = syncBookSources(options(), store, 1000L) {
            json(listOf(source("https://s.com/a", rule = longRule("f") + "|fixed")))
        }

        assertEquals(1, report.replaced)
        assertEquals(1, report.reenabled)
        val merged = store.byUrl("https://s.com/a")!!
        assertTrue(merged.enabled)
        // 人工/自动备注保留在上游备注之后
        assertTrue(merged.bookSourceComment!!.contains("// 目录失效"))
        assertTrue(merged.bookSourceComment!!.contains("fixed") || merged.ruleSearch!!.endsWith("|fixed"))
    }

    @Test
    fun reenableCanBeDisabled() = runBlocking {
        val local = source(
            url = "https://s.com/a",
            rule = longRule("f"),
            enabled = false,
            group = "目录失效",
        )
        val store = MemStore(listOf(local))
        val report = syncBookSources(options(reenableFailed = false), store, 1000L) {
            json(listOf(source("https://s.com/a", rule = longRule("f") + "|fixed")))
        }
        assertEquals(1, report.replaced)
        assertEquals(0, report.reenabled)
        assertFalse(store.byUrl("https://s.com/a")!!.enabled)
    }

    @Test
    fun dryRunReportsWithoutWriting() = runBlocking {
        val store = MemStore(listOf(source("https://s.com/a", rule = longRule("f"), order = 3)))
        val report = syncBookSources(options(dryRun = true), store, 1000L) {
            json(
                listOf(
                    source("https://s.com/a", rule = longRule("f") + "|extra"),
                    source("https://new.com/x", "新站"),
                )
            )
        }

        assertTrue(report.dryRun)
        assertEquals(1, report.added)
        assertEquals(1, report.replaced)
        assertEquals(0, store.insertCalls)
        assertEquals(0, store.updateCalls)
        assertEquals(1, store.size)
    }

    @Test
    fun brokenCollectionDoesNotAbortOthers() = runBlocking {
        val store = MemStore()
        val options = SourceSyncOptions(
            collectionUrls = listOf("https://bad.test/1.json", COLLECTION_URL),
            enableNew = true,
        )
        val report = syncBookSources(options, store, 1000L) { url ->
            if (url.startsWith("https://bad.test")) error("HTTP 503")
            json(listOf(source("https://a.com", "A")))
        }

        assertEquals(2, report.collections.size)
        assertNotNull(report.collections[0].error)
        assertEquals(1, report.collections[1].count)
        assertEquals(1, report.added)
    }

    @Test
    fun wrappedCollectionIsParsed() = runBlocking {
        val store = MemStore()
        val wrapped = """{"data":${json(listOf(source("https://a.com", "A")))}}"""
        val report = syncBookSources(options(), store, 1000L) { wrapped }
        assertEquals(1, report.added)
    }

    @Test
    fun duplicateUpstreamEntriesAreProcessedOnce() = runBlocking {
        val store = MemStore()
        val same = source("https://a.com", "A")
        val report = syncBookSources(options(), store, 1000L) { json(listOf(same, same.copy())) }
        assertEquals(1, report.added)
        assertEquals(1, store.size)
    }

    @Test
    fun sameUrlMultipleUpstreamVersionsAddOnlyOneRow() = runBlocking {
        // 上游同一地址带不同规则（实测 44480 条 = 18566 个 (URL,规则) 组合），
        // 主键是 bookSourceUrl，写库只能落一条：其余必须计 skippedDuplicate，不能虚增 added。
        val store = MemStore()
        val v1 = source("https://a.com", "A-v1", rule = longRule("f"))
        val v2 = source("https://a.com", "A-v2", rule = longRule("f") + "|extra")
        val v3 = source("https://a.com", "A-v3", rule = longRule("g"))
        val report = syncBookSources(options(), store, 1000L) { json(listOf(v1, v2, v3)) }

        assertEquals(1, report.added)
        assertEquals(2, report.skippedDuplicate)
        assertEquals(1, store.size)
        // 留下了最完整的那版（v2 比 v1 多一段规则）
        assertEquals("A-v2", store.byUrl("https://a.com")!!.bookSourceName)
    }

    @Test
    fun sameUrlKeepsLocalWhenAnyUpstreamVersionMatchesIt() = runBlocking {
        // 组内有一条和本地规则一模一样，就说明库里已是最新版之一；此时不能因为另一条候选
        // 更"完整"就把用户当前能用的那条换掉。
        val local = source("https://a.com", "本地", rule = longRule("f"), enabled = true)
        val store = MemStore(listOf(local))
        val sameAsLocal = source("https://a.com", "上游同规则", rule = longRule("f"))
        val richer = source("https://a.com", "上游更完整", rule = longRule("f") + "|extra")
        val report = syncBookSources(options(), store, 1000L) { json(listOf(sameAsLocal, richer)) }

        assertEquals(0, report.replaced)
        assertEquals(1, report.skippedSameRule)
        assertEquals("本地", store.byUrl("https://a.com")!!.bookSourceName)
        assertTrue(store.byUrl("https://a.com")!!.enabled)
    }

    private companion object {
        const val COLLECTION_URL = "https://collection.test/1.json"
    }
}
