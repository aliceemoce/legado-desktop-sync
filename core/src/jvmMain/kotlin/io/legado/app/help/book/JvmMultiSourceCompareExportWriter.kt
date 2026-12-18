package io.legado.app.help.book

import io.legado.app.help.file.desktopUserExportDir
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Writes AI multi-source comparison bundles under `{desktopUserExportDir()}/ai_compare/<book>_<timestamp>/`.
 */
object JvmMultiSourceCompareExportWriter : MultiSourceCompareExportWriter {

    private val dirTimeFmt = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")

    override fun writeExport(
        bookName: String,
        summaryJsonProvider: (sourcePaths: Map<Int, String>) -> String,
        compareMdProvider: (sourcePaths: Map<Int, String>) -> String,
        sourceFiles: List<MultiSourceSourceTextPayload>,
    ): MultiSourceCompareWriteOutput {
        val safeBook = sanitizeFileName(bookName).ifBlank { "book" }
        val stamp = LocalDateTime.now().format(dirTimeFmt)
        val baseDir = File(File(desktopUserExportDir(), "ai_compare"), "${safeBook}_$stamp")
        val sourcesDir = File(baseDir, "sources")
        sourcesDir.mkdirs()

        val relPaths = LinkedHashMap<Int, String>(sourceFiles.size)
        for (payload in sourceFiles) {
            val safeSource = sanitizeFileName(payload.sourceName).ifBlank { "source" }.take(40)
            val fileName = "${payload.fileIndex.toString().padStart(3, '0')}_${safeSource}.txt"
            val outFile = File(sourcesDir, fileName)
            outFile.writeText(payload.fileContent, Charsets.UTF_8)
            relPaths[payload.fileIndex] = "sources/$fileName"
        }

        val summaryFile = File(baseDir, "summary.json")
        summaryFile.writeText(summaryJsonProvider(relPaths), Charsets.UTF_8)

        val compareMdFile = File(baseDir, "compare.md")
        compareMdFile.writeText(compareMdProvider(relPaths), Charsets.UTF_8)

        return MultiSourceCompareWriteOutput(
            exportDir = baseDir.absolutePath,
            summaryJsonPath = summaryFile.absolutePath,
            compareMdPath = compareMdFile.absolutePath,
            sourceRelativePaths = relPaths,
        )
    }

    private fun sanitizeFileName(raw: String): String =
        raw.trim().replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").trim('_').take(50)
}
