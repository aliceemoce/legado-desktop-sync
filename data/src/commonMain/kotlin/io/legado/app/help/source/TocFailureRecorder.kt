package io.legado.app.help.source

import io.legado.app.constant.AppLog
import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.BookSource
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.utils.systemCurrentTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlin.concurrent.Volatile

/**
 * Structured record emitted whenever a book source fails to load TOC.
 */
@Serializable
data class TocFailureEntry(
    val timestampMs: Long,
    val bookSourceUrl: String,
    val bookSourceName: String,
    val bookSourceGroup: String? = null,
    val bookName: String = "",
    val bookUrl: String = "",
    val tocUrl: String = "",
    val stage: String = "",
    val errorType: String = "",
    val errorMessage: String = "",
)

/**
 * Platform sink that persists TOC failure records for later source repair.
 */
fun interface TocFailureLogSink {
    fun record(entry: TocFailureEntry)
}

/**
 * Process-wide registry for [TocFailureLogSink].
 */
object TocFailureLogSinks {
    @Volatile
    private var sink: TocFailureLogSink = TocFailureLogSink { }

    fun register(impl: TocFailureLogSink) {
        sink = impl
    }

    fun record(entry: TocFailureEntry) {
        runCatching { sink.record(entry) }
            .onFailure { AppLog.put("写入目录失效记录失败: ${it.message}", it) }
    }
}

/**
 * Auto-disables sources whose TOC fails to load and appends repair metadata + JSONL records.
 */
object TocFailureRecorder {

    private val updateMutex = Mutex()

    suspend fun onTocLoadFailed(
        source: BookSource,
        bookName: String,
        bookUrl: String,
        tocUrl: String,
        stage: String,
        error: Throwable,
        persistToDb: Boolean = true,
    ) {
        if (error is CancellationException) throw error
        if (!AppConfigProviders.get().autoDisableOnTocFail) return

        val reason = (error.message?.trim()?.takeIf { it.isNotEmpty() }
            ?: error::class.simpleName
            ?: "未知错误")
            .replace("\r", " ")
            .replace("\n", " ")
            .take(300)
        val tagPrefix = "// 目录失效[$stage]($bookName):"

        updateMutex.withLock {
            source.enabled = false
            source.addGroup("目录失效")
            source.addGroup("失效")
            val existingComment = source.bookSourceComment.orEmpty()
            if (!existingComment.startsWith(tagPrefix)) {
                source.bookSourceComment = if (existingComment.isBlank()) {
                    "$tagPrefix $reason"
                } else {
                    "$tagPrefix $reason\n\n$existingComment"
                }
            }
            if (persistToDb) {
                runCatching {
                    AppDbProviders.get().bookSourceDao.update(source)
                    SourceHelp.evict(source.bookSourceUrl)
                }.onFailure {
                    if (it is CancellationException) throw it
                    AppLog.put("自动禁用目录失效源写库失败 [${source.bookSourceName}]: ${it.message}", it)
                }
            }
        }

        TocFailureLogSinks.record(
            TocFailureEntry(
                timestampMs = systemCurrentTimeMillis(),
                bookSourceUrl = source.bookSourceUrl,
                bookSourceName = source.bookSourceName,
                bookSourceGroup = source.bookSourceGroup,
                bookName = bookName,
                bookUrl = bookUrl,
                tocUrl = tocUrl,
                stage = stage,
                errorType = error::class.simpleName ?: "Throwable",
                errorMessage = reason,
            )
        )
        AppLog.put("目录加载失败已自动禁用源 [${source.bookSourceName}] ($stage / $bookName): $reason")
    }
}
