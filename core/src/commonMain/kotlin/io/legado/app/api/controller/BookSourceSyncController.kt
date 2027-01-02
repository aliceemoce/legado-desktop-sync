package io.legado.app.api.controller

import io.legado.app.api.ReturnData
import io.legado.app.help.coroutine.IoDispatcher
import io.legado.app.help.http.KmpRequestBuilder
import io.legado.app.help.http.OkHttpClientProviders
import io.legado.app.help.source.BookSourceStore
import io.legado.app.help.source.RoomBookSourceStore
import io.legado.app.help.source.SourceSyncOptions
import io.legado.app.help.source.syncBookSources
import io.legado.app.help.source.withDuration
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.systemCurrentTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/**
 * 书源自动增加/替换的 Web 接口与统一入口。
 *
 * 与 [BookSourceController] 的分工: 后者是单条/整表 CRUD, 本控制器负责"从上游合集拉取 → 合并 →
 * 新增/替换/恢复"的整库同步, 并把结果落成可核对的报告。桌面端自动调度器也走 [runOnce],
 * 保证手动触发与自动触发是同一条代码路径、同一套判定口径。
 */
object BookSourceSyncController {

    /**
     * 默认上游合集（yck2026 源仓库单合集 JSON）。
     * 这些 id 的内容会被仓库持续更新, 所以"同一地址再拉一次"就是"进货更新"。
     * 地址可在请求参数或桌面配置里覆盖。
     */
    val DEFAULT_COLLECTION_URLS: List<String> = listOf(
        "1377", "1149", "889", "901", "690", "873", "858", "559", "594",
    ).map { id -> "https://www.yck2026.fun/yuedu/shuyuans/json/id/$id.json" }

    @Serializable
    private data class SourceSyncRequest(
        val urls: List<String>? = null,
        val dryRun: Boolean? = null,
        val enableNew: Boolean? = null,
        val reenableFailed: Boolean? = null,
        val group: String? = null,
        val adoptUpstreamUrl: Boolean? = null,
    )

    /** GET /syncBookSources?urls=a,b&dryRun=true&enableNew=false&reenableFailed=true&group=x */
    suspend fun sync(parameters: Map<String, List<String>>): ReturnData {
        val urls = parameters["urls"]?.firstOrNull()
            ?.split(',', '，')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_COLLECTION_URLS
        val options = SourceSyncOptions(
            collectionUrls = urls,
            dryRun = parameters["dryRun"]?.firstOrNull().toBooleanFlag(default = false),
            enableNew = parameters["enableNew"]?.firstOrNull().toBooleanFlag(default = false),
            reenableFailed = parameters["reenableFailed"]?.firstOrNull().toBooleanFlag(default = true),
            defaultGroup = parameters["group"]?.firstOrNull()?.takeIf { it.isNotBlank() },
            adoptUpstreamUrl = parameters["adoptUpstreamUrl"]?.firstOrNull()
                .toBooleanFlag(default = false),
        )
        return runOnce(options)
    }

    /** POST /syncBookSources body: {"urls":[...],"dryRun":true,...} */
    suspend fun syncPost(postData: String?): ReturnData {
        val request = if (postData.isNullOrBlank()) {
            null
        } else {
            GSON.fromJsonObject<SourceSyncRequest>(postData).getOrElse {
                return ReturnData().setErrorMsg("参数解析失败: ${it.message}")
            }
        }
        val urls = request?.urls?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_COLLECTION_URLS
        val options = SourceSyncOptions(
            collectionUrls = urls,
            dryRun = request?.dryRun ?: false,
            enableNew = request?.enableNew ?: false,
            reenableFailed = request?.reenableFailed ?: true,
            defaultGroup = request?.group?.takeIf { it.isNotBlank() },
            adoptUpstreamUrl = request?.adoptUpstreamUrl ?: false,
        )
        return runOnce(options)
    }

    /**
     * 执行一轮同步并返回报告（手动接口与桌面自动调度共用）。
     */
    suspend fun runOnce(
        options: SourceSyncOptions,
        store: BookSourceStore = RoomBookSourceStore(),
    ): ReturnData {
        val returnData = ReturnData()
        val startedAt = systemCurrentTimeMillis()
        return try {
            val report = syncBookSources(
                options = options,
                store = store,
                now = startedAt,
                fetchCollection = { url -> fetchText(url) },
            )
            returnData.setData(report.withDuration(systemCurrentTimeMillis() - startedAt))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            returnData.setErrorMsg("书源同步失败: ${error.message ?: error::class.simpleName}")
        }
    }

    /** 拉取合集文本（阻塞调用放到 IO 线程）。 */
    suspend fun fetchText(url: String): String = withContext(IoDispatcher) {
        val request = KmpRequestBuilder()
            .url(url)
            .get()
            .build()
        val response = OkHttpClientProviders.get().okHttpClient.newCall(request).execute()
        try {
            if (!response.isSuccessful) {
                error("HTTP ${response.code}: $url")
            }
            response.body.string()
        } finally {
            response.close()
        }
    }

    private fun String?.toBooleanFlag(default: Boolean): Boolean {
        val text = this?.trim()?.lowercase() ?: return default
        return when (text) {
            "" -> default
            "1", "true", "yes", "y", "on" -> true
            "0", "false", "no", "n", "off" -> false
            else -> default
        }
    }
}
