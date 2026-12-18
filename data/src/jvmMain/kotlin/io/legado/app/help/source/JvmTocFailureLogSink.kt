package io.legado.app.help.source

import io.legado.app.constant.AppLog
import io.legado.app.help.file.desktopAppRootDir
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Instant

@Serializable
private data class JvmTocFailureJsonLine(
    val timestamp: String,
    val timestampMs: Long,
    val bookSourceUrl: String,
    val bookSourceName: String,
    val bookSourceGroup: String? = null,
    val bookName: String,
    val bookUrl: String,
    val tocUrl: String,
    val stage: String,
    val errorType: String,
    val errorMessage: String,
)

/**
 * JVM file sink writing one JSON line per TOC failure to `{desktopAppRootDir()}/toc_failed_sources.jsonl`.
 */
object JvmTocFailureLogSink : TocFailureLogSink {

    private val lock = SynchronizedObject()
    private val json = Json { encodeDefaults = true }

    fun logFile(): File = File(desktopAppRootDir(), "toc_failed_sources.jsonl")

    override fun record(entry: TocFailureEntry) {
        val line = json.encodeToString(
            JvmTocFailureJsonLine(
                timestamp = Instant.ofEpochMilli(entry.timestampMs).toString(),
                timestampMs = entry.timestampMs,
                bookSourceUrl = entry.bookSourceUrl,
                bookSourceName = entry.bookSourceName,
                bookSourceGroup = entry.bookSourceGroup,
                bookName = entry.bookName,
                bookUrl = entry.bookUrl,
                tocUrl = entry.tocUrl,
                stage = entry.stage,
                errorType = entry.errorType,
                errorMessage = entry.errorMessage,
            )
        )
        synchronized(lock) {
            runCatching {
                val file = logFile()
                file.parentFile?.mkdirs()
                file.appendText(line + "\n", Charsets.UTF_8)
            }.onFailure {
                AppLog.put("写 toc_failed_sources.jsonl 失败: ${it.message}", it)
            }
        }
    }
}
