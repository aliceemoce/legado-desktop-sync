package io.legado.desktop.help.source

import io.legado.app.api.controller.BookSourceSyncController
import io.legado.app.constant.AppLog
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.BookSource
import io.legado.app.help.config.PreferenceProviders
import io.legado.app.help.file.desktopAppRootDir
import io.legado.app.help.source.RoomBookSourceStore
import io.legado.app.help.source.SourceSyncOptions
import io.legado.app.help.source.SourceSyncReport
import io.legado.app.help.source.withBackup
import io.legado.app.utils.GSON
import io.legado.app.utils.systemCurrentTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 桌面端「书源自动增加/替换」调度器。
 *
 * 与 Web 接口 `/syncBookSources` 共用 [BookSourceSyncController.runOnce]，所以手动与自动是同一口径。
 *
 * 配置（`PreferenceProviders`，缺省即内置值；运行期改配置下一轮生效）：
 * - [KEY_ENABLED]：是否自动跑，默认 true
 * - [KEY_INTERVAL_HOURS]：间隔小时，默认 24（1–720）
 * - [KEY_URLS]：合集地址，逗号分隔，默认 [BookSourceSyncController.DEFAULT_COLLECTION_URLS]
 * - [KEY_ENABLE_NEW]：新增源是否直接启用，默认 false（待验证）
 * - [KEY_DRY_RUN]：只算不写，默认 false
 * - [KEY_ADOPT_URL]：替换时是否改用上游地址，默认 false（保留本地地址，书架不失效）
 *
 * 系统属性（便于验收/排障，不写入用户配置）：
 * - `legado.sourceSync.disabled=true`：本次进程不自动跑
 * - `legado.sourceSync.initialDelayMs`：首次延迟，默认 180000（3 分钟）
 * - `legado.sourceSync.dryRun=true`：强制干跑
 */
object BookSourceSyncAutoRunner {

    const val KEY_ENABLED = "autoSyncBookSources"
    const val KEY_INTERVAL_HOURS = "autoSyncBookSourcesIntervalHours"
    const val KEY_URLS = "autoSyncBookSourcesUrls"
    const val KEY_ENABLE_NEW = "autoSyncBookSourcesEnableNew"
    const val KEY_DRY_RUN = "autoSyncBookSourcesDryRun"
    const val KEY_ADOPT_URL = "autoSyncBookSourcesAdoptUrl"

    private const val DEFAULT_INITIAL_DELAY_MS = 3 * 60 * 1000L
    private const val DEFAULT_INTERVAL_HOURS = 24
    private const val BACKUP_DIR = "files/source_sync_backup"

    private val started = AtomicBoolean(false)
    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.IO) }

    /** 幂等启动：GUI 与命令行模式都调用它，只有第一次生效。 */
    fun start() {
        if (System.getProperty("legado.sourceSync.disabled")?.toBoolean() == true) {
            AppLog.put("书源自动同步: 已被系统属性 legado.sourceSync.disabled 关闭")
            return
        }
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            val initialDelay = System.getProperty("legado.sourceSync.initialDelayMs")
                ?.toLongOrNull() ?: DEFAULT_INITIAL_DELAY_MS
            delay(initialDelay)
            while (isActive) {
                runCatching { runRound() }
                    .onFailure {
                        if (it is CancellationException) throw it
                        AppLog.put("书源自动同步失败: ${it.message}", it)
                    }
                val hours = runCatching { PreferenceProviders.get().getInt(KEY_INTERVAL_HOURS, DEFAULT_INTERVAL_HOURS) }
                    .getOrDefault(DEFAULT_INTERVAL_HOURS)
                    .coerceIn(1, 720)
                delay(hours * 3600_000L)
            }
        }
        AppLog.put("书源自动同步已启动 (首轮延迟 ${System.getProperty("legado.sourceSync.initialDelayMs") ?: DEFAULT_INITIAL_DELAY_MS} ms)")
    }

    /** 立即执行一轮（供验收脚本/手动排障直接调用，不看 enabled 开关）。 */
    suspend fun runOnceNow(): SourceSyncReport? = runRound(force = true)

    private suspend fun runRound(force: Boolean = false): SourceSyncReport? {
        val prefs = runCatching { PreferenceProviders.get() }.getOrElse {
            AppLog.put("书源自动同步跳过: 配置 provider 未注册")
            return null
        }
        if (!force && !prefs.getBoolean(KEY_ENABLED, true)) {
            AppLog.put("书源自动同步跳过: 配置已关闭 ($KEY_ENABLED=false)")
            return null
        }
        val urls = prefs.getString(KEY_URLS, "")
            .split(',', '，', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .takeIf { it.isNotEmpty() }
            ?: BookSourceSyncController.DEFAULT_COLLECTION_URLS
        val forcedDryRun = System.getProperty("legado.sourceSync.dryRun")?.toBoolean() == true
        val options = SourceSyncOptions(
            collectionUrls = urls,
            dryRun = forcedDryRun || prefs.getBoolean(KEY_DRY_RUN, false),
            enableNew = prefs.getBoolean(KEY_ENABLE_NEW, false),
            reenableFailed = true,
            adoptUpstreamUrl = prefs.getBoolean(KEY_ADOPT_URL, false),
        )

        val startedAt = systemCurrentTimeMillis()
        val backup = if (options.dryRun) {
            BackupResult(null, null)
        } else {
            writeBackup()
        }
        val returnData = BookSourceSyncController.runOnce(options, RoomBookSourceStore())
        val report = (returnData.data as? SourceSyncReport)?.withBackup(backup.path, backup.error)
        if (report == null) {
            AppLog.put("书源自动同步未返回报告: ${returnData.errorMsg}")
            return null
        }
        AppLog.put(
            "书源自动同步完成 (${systemCurrentTimeMillis() - startedAt}ms): " +
                "合集${report.collections.count { it.count > 0 }}/${report.collections.size} " +
                "上游${report.upstreamDistinct} 本地${report.localTotal} " +
                "新增${report.added} 替换${report.replaced} 恢复${report.reenabled} " +
                "并存${report.keptDifferentImpl} 跳过(不优)${report.skippedWorse} " +
                "跳过(同规则)${report.skippedSameRule} 干跑=${report.dryRun} " +
                "备份=${report.backupPath ?: "-"}"
        )
        return report
    }

    private data class BackupResult(val path: String?, val error: String?)

    /**
     * 写库前把当前书源全量存一份 JSON，便于回滚。
     * 拿不到数据根或写失败都只记日志，不阻断同步（报告里带 backupError）。
     */
    private suspend fun writeBackup(): BackupResult = runCatching {
        val root = desktopAppRootDir()
        val dir = File(root, BACKUP_DIR)
        if (!dir.isDirectory && !dir.mkdirs()) {
            return@runCatching BackupResult(null, "备份目录创建失败: ${dir.absolutePath}")
        }
        val sources = AppDbProviders.get().bookSourceDao.all()
        if (sources.isEmpty()) {
            return@runCatching BackupResult(null, "本地书源为空，跳过备份")
        }
        val json = GSON.encodeToString(ListSerializer(BookSource.serializer()), sources)
        val file = File(dir, "book_sources_${systemCurrentTimeMillis()}.json")
        file.writeText(json)
        BackupResult(file.absolutePath, null)
    }.getOrElse {
        BackupResult(null, (it.message ?: it::class.simpleName ?: "备份失败").take(300))
    }
}
