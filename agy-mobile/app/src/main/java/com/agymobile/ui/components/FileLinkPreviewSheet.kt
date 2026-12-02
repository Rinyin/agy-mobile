package com.agymobile.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.WrapText
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.agymobile.model.FileContentResponse
import com.agymobile.state.FileLinkPreviewState
import com.agymobile.ui.theme.AgyCodeTypography
import com.agymobile.ui.theme.AgyTheme
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Full-height Material 3 modal bottom sheet rendered directly over [com.agymobile.ui.screens.ChatScreen]
 * when the user taps a clickable Markdown file link (`file://` or workspace-relative path).
 *
 * Closing the sheet returns the user immediately to the exact same scroll position in chat without
 * disturbing the Files tab state.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileLinkPreviewSheet(
    state: FileLinkPreviewState,
    onLinkClick: (rawLink: String, contextProjectId: String) -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val agyColors = AgyTheme.colors
    val codeTypo = AgyTheme.codeTypography
    val clipboard = LocalClipboardManager.current
    val coroutineScope = rememberCoroutineScope()

    val file = state.file
    val detectedLang = remember(state.relativePath, file?.path, file?.language) {
        file?.language?.trim()?.ifBlank { null }
            ?: SyntaxHighlighter.detectLanguageFromPath(file?.path?.ifBlank { state.relativePath } ?: state.relativePath)
    }
    val isMarkdownFile = remember(detectedLang, state.relativePath) {
        detectedLang.equals("markdown", ignoreCase = true) ||
            state.relativePath.endsWith(".md", ignoreCase = true) ||
            state.relativePath.endsWith(".markdown", ignoreCase = true)
    }

    val previewKey = "${state.projectId}::${state.relativePath}::${state.startLine ?: 0}::${state.endLine ?: 0}"
    // Default to source code view when a line anchor (#L10-L20) is targeted so highlights & scroll are immediately visible;
    // default to rendered Markdown for anchorless .md docs (with 1-tap toggle to source code).
    var renderMarkdown by rememberSaveable(previewKey) {
        mutableStateOf(isMarkdownFile && state.startLine == null)
    }
    var wrapLines by rememberSaveable(previewKey) { mutableStateOf(false) }
    var copiedContent by remember(previewKey, file?.content) { mutableStateOf(false) }
    var copiedPath by remember(previewKey) { mutableStateOf(false) }

    if (copiedContent) {
        LaunchedEffect(Unit) {
            delay(1600)
            copiedContent = false
        }
    }
    if (copiedPath) {
        LaunchedEffect(Unit) {
            delay(1600)
            copiedPath = false
        }
    }

    val codeListState = rememberLazyListState()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.92f)
                .navigationBarsPadding()
        ) {
            // 1. Primary Header: File icon + Basename + View/Wrap/Copy/Close controls
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 6.dp, top = 0.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = if (isMarkdownFile) Icons.Filled.Description else Icons.Filled.Code,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurface
                )

                Text(
                    text = state.fileName,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                if (file != null && !file.isBinary) {
                    if (isMarkdownFile) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .clickable { renderMarkdown = !renderMarkdown }
                        ) {
                            Text(
                                text = if (renderMarkdown) "源码" else "排版",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }

                    if (!isMarkdownFile || !renderMarkdown) {
                        IconButton(
                            onClick = { wrapLines = !wrapLines },
                            modifier = Modifier.size(34.dp)
                        ) {
                            Icon(
                                imageVector = if (wrapLines) {
                                    Icons.AutoMirrored.Filled.WrapText
                                } else {
                                    Icons.Filled.SwapHoriz
                                },
                                contentDescription = if (wrapLines) "切换横向滚动" else "切换自动换行",
                                modifier = Modifier.size(18.dp),
                                tint = if (wrapLines) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }

                    IconButton(
                        onClick = {
                            clipboard.setText(AnnotatedString(file.content))
                            copiedContent = true
                        },
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            imageVector = if (copiedContent) Icons.Filled.Check else Icons.Filled.ContentCopy,
                            contentDescription = "复制文件内容",
                            modifier = Modifier.size(17.dp),
                            tint = if (copiedContent) agyColors.online else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "关闭文件预览",
                        modifier = Modifier.size(19.dp),
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            // 2. Metadata badges: Project badge + optional Line Range badge + language/size/read-only
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Folder,
                            contentDescription = null,
                            modifier = Modifier.size(12.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = state.projectName.ifBlank { state.projectId },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1
                        )
                    }
                }

                state.lineRangeLabel?.let { lineBadge ->
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = agyColors.link.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, agyColors.link.copy(alpha = 0.35f)),
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable {
                                if (isMarkdownFile && renderMarkdown) {
                                    renderMarkdown = false
                                }
                                val target = state.startLine
                                if (target != null) {
                                    coroutineScope.launch {
                                        val scrollIdx = (target - 4).coerceAtLeast(0)
                                        codeListState.animateScrollToItem(scrollIdx)
                                    }
                                }
                            }
                    ) {
                        Text(
                            text = lineBadge,
                            style = codeTypo.badgeMono,
                            color = agyColors.link,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }

                val metaText = buildList {
                    if (detectedLang.isNotBlank()) add(detectedLang)
                    if (file != null && file.size > 0L) add(formatFilePreviewSize(file.size))
                    add("只读")
                }.joinToString(" · ")
                Text(
                    text = metaText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            // 3. Relative path breadcrumb bar with one-tap Copy Path
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .clickable {
                        clipboard.setText(AnnotatedString(state.relativePath))
                        copiedPath = true
                    }
                    .padding(horizontal = 16.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = state.relativePath,
                    style = codeTypo.filePath,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Icon(
                        imageVector = if (copiedPath) Icons.Filled.Check else Icons.Filled.ContentCopy,
                        contentDescription = "复制相对路径",
                        modifier = Modifier.size(13.dp),
                        tint = if (copiedPath) agyColors.online else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = if (copiedPath) "已复制路径" else "复制路径",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (copiedPath) agyColors.online else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)

            // 4. Main Preview Body
            when {
                state.isLoading -> {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.padding(horizontal = 24.dp)
                        ) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(26.dp),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "正在从远程工作区读取 ${state.fileName}…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }

                !state.error.isNullOrBlank() && file == null -> {
                    FilePreviewStatusPlaceholder(
                        icon = Icons.Filled.ErrorOutline,
                        iconTint = MaterialTheme.colorScheme.error,
                        title = "无法预览文件",
                        subtitle = state.error,
                        actionLabel = "重试",
                        onAction = onRetry,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    )
                }

                file == null -> {
                    FilePreviewStatusPlaceholder(
                        icon = Icons.AutoMirrored.Filled.InsertDriveFile,
                        iconTint = MaterialTheme.colorScheme.onSurfaceVariant,
                        title = "未获取到文件内容",
                        subtitle = "请检查服务器连接后重试。",
                        actionLabel = "重试",
                        onAction = onRetry,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    )
                }

                file.isBinary -> {
                    FilePreviewStatusPlaceholder(
                        icon = Icons.AutoMirrored.Filled.InsertDriveFile,
                        iconTint = MaterialTheme.colorScheme.onSurfaceVariant,
                        title = "不支持预览二进制文件",
                        subtitle = file.message.ifBlank {
                            "该文件为二进制格式（${formatFilePreviewSize(file.size)}），为防止乱码已拒绝纯文本预览。"
                        },
                        actionLabel = null,
                        onAction = null,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    )
                }

                else -> {
                    if (file.truncated) {
                        Surface(
                            color = agyColors.warningContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.WarningAmber,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = agyColors.warning
                                )
                                Text(
                                    text = file.message.ifBlank { "文件体积超过 1MB 上限，仅展示截断内容。" },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = agyColors.onWarningContainer
                                )
                            }
                        }
                        HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
                    }

                    if (isMarkdownFile && renderMarkdown) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.background)
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 18.dp, vertical = 14.dp)
                        ) {
                            MarkdownRenderer(
                                markdown = file.content,
                                isStreaming = false,
                                onLinkClick = { nestedLink ->
                                    onLinkClick(nestedLink, state.projectId)
                                }
                            )
                        }
                    } else {
                        FileCodeContentViewer(
                            file = file,
                            detectedLang = detectedLang,
                            highlightRange = state.highlightLineRange,
                            scrollTargetLine = state.startLine,
                            wrapLines = wrapLines,
                            listState = codeListState,
                            codeTypo = codeTypo,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FileCodeContentViewer(
    file: FileContentResponse,
    detectedLang: String,
    highlightRange: IntRange?,
    scrollTargetLine: Int?,
    wrapLines: Boolean,
    listState: LazyListState,
    codeTypo: AgyCodeTypography,
    modifier: Modifier = Modifier
) {
    val agyColors = AgyTheme.colors
    val defaultColor = MaterialTheme.colorScheme.onSurface
    val rawLines = remember(file.content) {
        file.content.replace("\r\n", "\n").lines()
    }
    val highlightedLines = remember(rawLines, detectedLang, agyColors, defaultColor) {
        rawLines.map { line ->
            SyntaxHighlighter.highlight(
                code = line,
                language = detectedLang,
                colors = agyColors,
                defaultTextColor = defaultColor
            )
        }
    }
    val maxLineChars = remember(rawLines) {
        rawLines.maxOfOrNull { it.length }?.coerceIn(40, 260) ?: 60
    }
    val gutterWidth = remember(rawLines.size) {
        when {
            rawLines.size >= 10_000 -> 54.dp
            rawLines.size >= 1_000 -> 46.dp
            else -> 38.dp
        }
    }

    LaunchedEffect(file.path, scrollTargetLine, rawLines.size) {
        if (rawLines.isEmpty()) return@LaunchedEffect
        val target = scrollTargetLine
        if (target != null) {
            val targetIdx = (target - 1).coerceIn(0, rawLines.lastIndex)
            val scrollIdx = (targetIdx - 3).coerceAtLeast(0)
            listState.scrollToItem(scrollIdx)
        } else {
            listState.scrollToItem(0)
        }
    }

    val highlightRowBg = agyColors.link.copy(alpha = 0.14f)
    val highlightAccent = agyColors.link

    if (wrapLines) {
        SelectionContainer(
            modifier = modifier.background(agyColors.codeBackground)
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(vertical = 8.dp)
            ) {
                itemsIndexed(
                    items = highlightedLines,
                    key = { index, _ -> index },
                    contentType = { _, _ -> "file_link_code_line" }
                ) { index, lineText ->
                    val lineNum = index + 1
                    FilePreviewCodeLineRow(
                        lineNumber = lineNum,
                        content = lineText,
                        isHighlighted = highlightRange != null && lineNum in highlightRange,
                        highlightBg = highlightRowBg,
                        highlightAccent = highlightAccent,
                        gutterWidth = gutterWidth,
                        wrapLines = true,
                        codeTypo = codeTypo
                    )
                }
            }
        }
    } else {
        val hScroll = rememberScrollState()
        BoxWithConstraints(
            modifier = modifier.background(agyColors.codeBackground)
        ) {
            val estimatedWidth = gutterWidth + 30.dp + (maxLineChars * 7.8f).dp
            val contentWidth = if (estimatedWidth > maxWidth) estimatedWidth else maxWidth
            SelectionContainer(
                modifier = Modifier
                    .fillMaxSize()
                    .horizontalScroll(hScroll)
            ) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .width(contentWidth)
                        .fillMaxHeight()
                        .padding(vertical = 8.dp)
                ) {
                    itemsIndexed(
                        items = highlightedLines,
                        key = { index, _ -> index },
                        contentType = { _, _ -> "file_link_code_line" }
                    ) { index, lineText ->
                        val lineNum = index + 1
                        FilePreviewCodeLineRow(
                            lineNumber = lineNum,
                            content = lineText,
                            isHighlighted = highlightRange != null && lineNum in highlightRange,
                            highlightBg = highlightRowBg,
                            highlightAccent = highlightAccent,
                            gutterWidth = gutterWidth,
                            wrapLines = false,
                            codeTypo = codeTypo
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FilePreviewCodeLineRow(
    lineNumber: Int,
    content: AnnotatedString,
    isHighlighted: Boolean,
    highlightBg: Color,
    highlightAccent: Color,
    gutterWidth: Dp,
    wrapLines: Boolean,
    codeTypo: AgyCodeTypography
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (isHighlighted) {
                    Modifier
                        .background(highlightBg)
                        .drawBehind {
                            val strokeW = 3.dp.toPx()
                            drawLine(
                                color = highlightAccent,
                                start = Offset(strokeW / 2f, 0f),
                                end = Offset(strokeW / 2f, size.height),
                                strokeWidth = strokeW
                            )
                        }
                } else {
                    Modifier
                }
            )
            .padding(horizontal = 8.dp, vertical = 1.5.dp),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = lineNumber.toString(),
            style = if (isHighlighted) {
                codeTypo.lineNumber.copy(fontWeight = FontWeight.Bold)
            } else {
                codeTypo.lineNumber
            },
            color = if (isHighlighted) {
                highlightAccent
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
            },
            textAlign = TextAlign.End,
            maxLines = 1,
            modifier = Modifier.width(gutterWidth)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = content,
            style = codeTypo.codeBlock,
            color = MaterialTheme.colorScheme.onSurface,
            softWrap = wrapLines,
            maxLines = if (wrapLines) Int.MAX_VALUE else 1,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun FilePreviewStatusPlaceholder(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    iconTint: Color,
    title: String,
    subtitle: String,
    actionLabel: String?,
    onAction: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier.padding(horizontal = 28.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(30.dp),
                tint = iconTint
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            if (!actionLabel.isNullOrBlank() && onAction != null) {
                Spacer(modifier = Modifier.height(4.dp))
                OutlinedButton(onClick = onAction) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(actionLabel)
                }
            }
        }
    }
}

private fun formatFilePreviewSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    return String.format(Locale.US, "%.1f MB", mb)
}
