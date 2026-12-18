package io.legado.app.ui.book.changesource

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.LinearProgressIndicator
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.data.entities.Book
import io.legado.app.help.book.MultiSourceCompareProgress
import io.legado.app.help.book.MultiSourceCompareRequest
import io.legado.app.help.book.MultiSourceCompareResult
import io.legado.app.help.book.MultiSourceCompareScope
import io.legado.app.help.book.MultiSourceCompareService
import io.legado.app.help.config.AppConfigProviders
import io.legado.app.ui.compose.component.AlertButton
import io.legado.app.ui.compose.component.AppAlertDialog
import io.legado.app.ui.compose.component.AppRadioButton
import io.legado.app.ui.compose.component.AppUnderlineTextField
import io.legado.app.ui.compose.theme.AppTheme
import io.legado.app.ui.compose.theme.AppTheme.DesignTokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Multi-source chapter / full-book export dialog host for AI verification & text cleanup.
 */
@Composable
fun MultiSourceCompareDialogHost(
    visible: Boolean,
    book: Book,
    viewModel: ChangeBookSourceViewModelShared,
    scope: CoroutineScope,
    onDismissRequest: () -> Unit,
) {
    var runningJob by remember { mutableStateOf<Job?>(null) }
    var progress by remember { mutableStateOf<MultiSourceCompareProgress?>(null) }
    var exportResult by remember { mutableStateOf<MultiSourceCompareResult?>(null) }
    var exportError by remember { mutableStateOf<String?>(null) }

    var selectedScope by remember { mutableStateOf(MultiSourceCompareScope.SINGLE_CHAPTER) }
    var chapterText by remember(book.bookUrl) {
        mutableStateOf((book.durChapterIndex.coerceAtLeast(0) + 1).toString())
    }
    var endChapterText by remember(book.bookUrl) {
        mutableStateOf((book.durChapterIndex.coerceAtLeast(0) + 3).toString())
    }
    var titleHintText by remember(book.bookUrl) {
        mutableStateOf(book.durChapterTitle.orEmpty())
    }
    var maxSourcesText by remember { mutableStateOf("0") }
    var llmUrlText by remember { mutableStateOf("") }
    var llmModelText by remember { mutableStateOf("") }

    if (visible && runningJob == null && exportResult == null && exportError == null) {
        val candidateCount = viewModel.currentCandidatesSnapshot().size
        val defaultThreads = AppConfigProviders.get().threadCount
        AppAlertDialog(
            onDismissRequest = onDismissRequest,
            title = "导出全源正文 (AI对比)",
            okButton = AlertButton("开始导出") {
                val startOneBased = (chapterText.trim().toIntOrNull() ?: 1).coerceAtLeast(1)
                val endOneBased = (endChapterText.trim().toIntOrNull() ?: startOneBased)
                    .coerceAtLeast(startOneBased)
                val maxSrc = (maxSourcesText.trim().toIntOrNull() ?: 0).coerceAtLeast(0)
                val req = MultiSourceCompareRequest(
                    bookName = book.name,
                    author = book.author,
                    scope = selectedScope,
                    startChapterIndex = startOneBased - 1,
                    endChapterIndex = endOneBased - 1,
                    chapterTitleHint = if (selectedScope == MultiSourceCompareScope.SINGLE_CHAPTER) {
                        titleHintText.trim()
                    } else {
                        ""
                    },
                    maxSources = maxSrc,
                    llmBaseUrl = llmUrlText.trim(),
                    llmModel = llmModelText.trim(),
                )
                val candidates = viewModel.currentCandidatesSnapshot()
                val cachedBooks = viewModel.cachedBooksSnapshot()
                val cachedTocs = viewModel.cachedTocSnapshot()
                progress = MultiSourceCompareProgress(
                    stage = "init",
                    completed = 0,
                    total = candidates.size,
                    okCount = 0,
                    tocFailedCount = 0,
                    currentSourceName = "准备中...",
                )
                exportResult = null
                exportError = null
                runningJob = scope.launch {
                    try {
                        val res = MultiSourceCompareService.export(
                            request = req,
                            candidates = candidates,
                            cachedBooks = cachedBooks,
                            cachedTocMap = cachedTocs,
                            onProgress = { progress = it },
                        )
                        exportResult = res
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        exportError = e.message ?: e::class.simpleName ?: "导出失败"
                    } finally {
                        runningJob = null
                    }
                }
            },
            cancelButton = AlertButton("取消") { onDismissRequest() },
        ) {
            val colors = AppTheme.colors
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = DesignTokens.spacingDefault),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = if (candidateCount > 0) {
                        "将基于当前搜到的 $candidateCount 个匹配书源并行抓取 (当前并发线程 $defaultThreads)"
                    } else {
                        "当前列表尚无候选，将自动全库搜索并导出全部匹配源 (并发线程 $defaultThreads)"
                    },
                    color = colors.secondaryText,
                    fontSize = 13.sp,
                )
                ScopeOptionRow(
                    label = "单个章节 (推荐: 按标题优先匹配、序号兜底)",
                    selected = selectedScope == MultiSourceCompareScope.SINGLE_CHAPTER,
                    onClick = { selectedScope = MultiSourceCompareScope.SINGLE_CHAPTER },
                )
                ScopeOptionRow(
                    label = "章节范围 (连续抽取多章)",
                    selected = selectedScope == MultiSourceCompareScope.CHAPTER_RANGE,
                    onClick = { selectedScope = MultiSourceCompareScope.CHAPTER_RANGE },
                )
                ScopeOptionRow(
                    label = "整本全量 (所有匹配源全部章节)",
                    selected = selectedScope == MultiSourceCompareScope.FULL_BOOK,
                    onClick = { selectedScope = MultiSourceCompareScope.FULL_BOOK },
                )

                if (selectedScope == MultiSourceCompareScope.SINGLE_CHAPTER) {
                    AppUnderlineTextField(
                        value = chapterText,
                        onValueChange = { chapterText = it },
                        label = "起始章节号 (从1开始)",
                        modifier = Modifier.fillMaxWidth(),
                    )
                    AppUnderlineTextField(
                        value = titleHintText,
                        onValueChange = { titleHintText = it },
                        label = "章节标题匹配提示 (可空，优先按标题匹配各源章节)",
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else if (selectedScope == MultiSourceCompareScope.CHAPTER_RANGE) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppUnderlineTextField(
                            value = chapterText,
                            onValueChange = { chapterText = it },
                            label = "起始章(1起)",
                            modifier = Modifier.weight(1f),
                        )
                        AppUnderlineTextField(
                            value = endChapterText,
                            onValueChange = { endChapterText = it },
                            label = "结束章(含)",
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                AppUnderlineTextField(
                    value = maxSourcesText,
                    onValueChange = { maxSourcesText = it },
                    label = "最多抓取源数 (0 = 全部匹配源)",
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppUnderlineTextField(
                        value = llmUrlText,
                        onValueChange = { llmUrlText = it },
                        label = "本地模型地址(可空,如http://127.0.0.1:11434)",
                        modifier = Modifier.weight(1.3f),
                    )
                    AppUnderlineTextField(
                        value = llmModelText,
                        onValueChange = { llmModelText = it },
                        label = "模型名(如qwen2.5:7b)",
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }

    val activeProgress = progress
    if (runningJob != null && activeProgress != null) {
        val ratio = if (activeProgress.total > 0) {
            (activeProgress.completed.toFloat() / activeProgress.total.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        AppAlertDialog(
            onDismissRequest = {
                runningJob?.cancel()
                runningJob = null
                progress = null
            },
            title = "正在并行抓取多源正文",
            cancelButton = AlertButton("停止导出") {
                runningJob?.cancel()
                runningJob = null
                progress = null
            },
        ) {
            val colors = AppTheme.colors
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = DesignTokens.spacingDefault),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (activeProgress.total > 0) {
                    LinearProgressIndicator(progress = ratio, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Text(
                    text = "阶段: ${activeProgress.stage} | 进度 ${activeProgress.completed} / ${activeProgress.total}",
                    color = colors.primaryText,
                    fontSize = 14.sp,
                )
                Text(
                    text = "成功 ${activeProgress.okCount} | 目录失效自动禁用 ${activeProgress.tocFailedCount} | 当前: ${activeProgress.currentSourceName}",
                    color = colors.secondaryText,
                    fontSize = 13.sp,
                )
            }
        }
    }

    val doneResult = exportResult
    if (doneResult != null) {
        val s = doneResult.summary
        AppAlertDialog(
            onDismissRequest = {
                exportResult = null
                progress = null
                onDismissRequest()
            },
            title = "AI 多源对比包已导出",
            message = buildString {
                appendLine("书名: ${s.bookName}")
                appendLine("候选源: ${s.totalCandidates} | 成功: ${s.okSources} | 目录失效自动禁用: ${s.tocFailedSources} | 其他失败: ${s.otherFailedSources}")
                if (s.recommendedSourceName != null) {
                    appendLine()
                    appendLine("推荐最优源: #${s.recommendedSourceOrder} ${s.recommendedSourceName}")
                    appendLine(s.recommendedReason.orEmpty())
                }
                appendLine()
                appendLine("导出目录:")
                appendLine(doneResult.exportDir)
                appendLine()
                appendLine("AI对比Markdown:")
                appendLine(doneResult.compareMdPath)
                appendLine()
                appendLine("结构化JSON:")
                appendLine(doneResult.summaryJsonPath)
            },
            okButton = AlertButton("关闭") {
                exportResult = null
                progress = null
                onDismissRequest()
            },
        )
    }

    val err = exportError
    if (err != null) {
        AppAlertDialog(
            onDismissRequest = {
                exportError = null
                progress = null
            },
            title = "导出多源正文失败",
            message = err,
            okButton = AlertButton("确定") {
                exportError = null
                progress = null
            },
        )
    }
}

@Composable
private fun ScopeOptionRow(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = AppTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppRadioButton(selected = selected, onClick = onClick)
        Spacer(Modifier.width(8.dp))
        Text(text = label, color = colors.primaryText, fontSize = 14.sp)
    }
}
