package com.agymobile.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.agymobile.model.DiffLine
import com.agymobile.model.DiffLineType
import com.agymobile.model.GitDiffFile
import com.agymobile.model.UnifiedDiffParser
import com.agymobile.ui.theme.AgyTheme

/**
 * Status badge for Git file states (A / M / D / R / ?).
 */
@Composable
fun DiffStatusBadge(
    status: String,
    modifier: Modifier = Modifier
) {
    val agyColors = AgyTheme.colors
    val normalized = status.trim().uppercase().take(1).ifEmpty { "M" }
    val (bg, fg) = when (normalized) {
        "A", "?" -> agyColors.diffAddBackground to agyColors.diffAddText
        "D" -> agyColors.diffDeleteBackground to agyColors.diffDeleteText
        "R" -> agyColors.sandboxContainer to agyColors.sandbox
        else -> agyColors.warningContainer to agyColors.onWarningContainer
    }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(4.dp))
            .background(bg)
            .padding(horizontal = 5.dp, vertical = 1.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = normalized,
            style = AgyTheme.codeTypography.badgeMono,
            color = fg
        )
    }
}

/**
 * Compact "+N -M" addition/deletion summary counts.
 */
@Composable
fun DiffStatsText(
    additions: Int,
    deletions: Int,
    modifier: Modifier = Modifier
) {
    val agyColors = AgyTheme.colors
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (additions > 0 || deletions == 0) {
            Text(
                text = "+$additions",
                style = AgyTheme.codeTypography.badgeMono,
                color = agyColors.diffAddText
            )
        }
        if (deletions > 0) {
            Text(
                text = "-$deletions",
                style = AgyTheme.codeTypography.badgeMono,
                color = agyColors.diffDeleteText
            )
        }
    }
}

private sealed interface DiffDisplayRow {
    data class FileHeader(val file: GitDiffFile) : DiffDisplayRow
    data class Line(
        val line: DiffLine,
        val wordSpans: List<WordDiffSpan>? = null
    ) : DiffDisplayRow
    data class EmptyPatch(val path: String) : DiffDisplayRow
}

/**
 * High-performance LazyColumn-backed Unified Diff viewer for the full-screen Diff tab.
 * Supports toggling between soft-wrap mode and lockstep horizontal-scroll mode.
 */
@Composable
fun UnifiedDiffLazyList(
    files: List<GitDiffFile>,
    wrapLines: Boolean,
    showFileHeaders: Boolean = true,
    modifier: Modifier = Modifier
) {
    val rows = remember(files, showFileHeaders) {
        buildList {
            for (file in files) {
                if (showFileHeaders) {
                    add(DiffDisplayRow.FileHeader(file))
                }
                if (file.hunks.isEmpty()) {
                    add(DiffDisplayRow.EmptyPatch(file.path))
                } else {
                    for (hunk in file.hunks) {
                        val wordDiffMap = WordDiff.computeLineBlockWordDiffs(hunk.lines)
                        hunk.lines.forEachIndexed { lineIdx, line ->
                            add(DiffDisplayRow.Line(line = line, wordSpans = wordDiffMap[lineIdx]))
                        }
                    }
                }
            }
        }
    }

    val maxLineChars = remember(rows) {
        rows.maxOfOrNull { row ->
            when (row) {
                is DiffDisplayRow.Line -> row.line.content.length
                is DiffDisplayRow.FileHeader -> row.file.path.length + 12
                is DiffDisplayRow.EmptyPatch -> 36
            }
        }?.coerceIn(40, 260) ?: 60
    }

    if (wrapLines) {
        SelectionContainer(modifier = modifier.fillMaxSize()) {
            LazyColumn(
                modifier = Modifier.fillMaxSize()
            ) {
                itemsIndexed(
                    items = rows,
                    key = { idx, row ->
                        when (row) {
                            is DiffDisplayRow.FileHeader -> "fh_${row.file.path}_$idx"
                            is DiffDisplayRow.EmptyPatch -> "ep_${row.path}_$idx"
                            is DiffDisplayRow.Line -> "ln_${idx}_${row.line.oldLineNumber}_${row.line.newLineNumber}"
                        }
                    },
                    contentType = { _, row ->
                        when (row) {
                            is DiffDisplayRow.FileHeader -> "diff_file_header"
                            is DiffDisplayRow.EmptyPatch -> "diff_empty_patch"
                            is DiffDisplayRow.Line -> "diff_line_${row.line.type.name}"
                        }
                    }
                ) { _, row ->
                    DiffDisplayRowItem(row = row, wrapLines = true)
                }
            }
        }
    } else {
        val hScrollState = rememberScrollState()
        BoxWithConstraints(modifier = modifier.fillMaxSize()) {
            val gutterAndPadding = 104.dp
            val estimatedWidth = gutterAndPadding + (maxLineChars * 7.6f).dp
            val contentWidth = if (estimatedWidth > maxWidth) estimatedWidth else maxWidth

            SelectionContainer(
                modifier = Modifier
                    .fillMaxSize()
                    .horizontalScroll(hScrollState)
            ) {
                LazyColumn(
                    modifier = Modifier
                        .width(contentWidth)
                        .fillMaxHeight()
                ) {
                    itemsIndexed(
                        items = rows,
                        key = { idx, row ->
                            when (row) {
                                is DiffDisplayRow.FileHeader -> "fh_${row.file.path}_$idx"
                                is DiffDisplayRow.EmptyPatch -> "ep_${row.path}_$idx"
                                is DiffDisplayRow.Line -> "ln_${idx}_${row.line.oldLineNumber}_${row.line.newLineNumber}"
                            }
                        },
                        contentType = { _, row ->
                            when (row) {
                                is DiffDisplayRow.FileHeader -> "diff_file_header"
                                is DiffDisplayRow.EmptyPatch -> "diff_empty_patch"
                                is DiffDisplayRow.Line -> "diff_line_${row.line.type.name}"
                            }
                        }
                    ) { _, row ->
                        DiffDisplayRowItem(row = row, wrapLines = false)
                    }
                }
            }
        }
    }
}

/**
 * Compact Unified Diff preview for PermissionApprovalSheet, ToolCallCard, and ChatItem.DiffSnippet.
 * Falls back to direct line-by-line red/green rendering when snippets omit git file headers.
 */
@Composable
fun UnifiedDiffPreview(
    unifiedDiff: String,
    modifier: Modifier = Modifier,
    wrapLines: Boolean = false,
    maxHeight: Dp = 260.dp,
    maxLines: Int = 140
) {
    val agyColors = AgyTheme.colors
    val parsedLines = remember(unifiedDiff) {
        val parsed = UnifiedDiffParser.parse(unifiedDiff)
        if (parsed.isNotEmpty() && parsed.any { it.hunks.isNotEmpty() }) {
            parsed.flatMap { file ->
                file.hunks.flatMap { it.lines }
            }
        } else {
            parseFallbackDiffLines(unifiedDiff)
        }
    }

    val visibleLines = remember(parsedLines, maxLines) {
        if (parsedLines.size > maxLines) parsedLines.take(maxLines) else parsedLines
    }
    val previewWordDiffs = remember(visibleLines) {
        WordDiff.computeLineBlockWordDiffs(visibleLines)
    }
    val hiddenCount = (parsedLines.size - visibleLines.size).coerceAtLeast(0)

    val vScroll = rememberScrollState()
    val hScroll = rememberScrollState()

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(agyColors.codeBackground)
            .border(1.dp, agyColors.codeBorder, RoundedCornerShape(8.dp))
    ) {
        SelectionContainer {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxHeight)
                    .verticalScroll(vScroll)
                    .let { base ->
                        if (wrapLines) base else base.horizontalScroll(hScroll)
                    }
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    visibleLines.forEachIndexed { lineIdx, line ->
                        DiffLineRow(
                            line = line,
                            wrapLines = wrapLines,
                            wordSpans = previewWordDiffs[lineIdx]
                        )
                    }
                    if (hiddenCount > 0) {
                        Text(
                            text = "… 还有 $hiddenCount 行未在预览中展开",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }
            }
        }
    }
}

private fun parseFallbackDiffLines(raw: String): List<DiffLine> {
    if (raw.isBlank()) return emptyList()
    return raw.replace("\r\n", "\n").lines().map { line ->
        when {
            line.startsWith("@@") || line.startsWith("diff ") ||
                line.startsWith("--- ") || line.startsWith("+++ ") -> {
                DiffLine(DiffLineType.HEADER, null, null, line)
            }
            line.startsWith("+") -> {
                DiffLine(DiffLineType.ADD, null, null, line.drop(1))
            }
            line.startsWith("-") -> {
                DiffLine(DiffLineType.DELETE, null, null, line.drop(1))
            }
            line.startsWith(" ") -> {
                DiffLine(DiffLineType.CONTEXT, null, null, line.drop(1))
            }
            else -> {
                DiffLine(DiffLineType.CONTEXT, null, null, line)
            }
        }
    }
}

@Composable
private fun DiffDisplayRowItem(
    row: DiffDisplayRow,
    wrapLines: Boolean
) {
    when (row) {
        is DiffDisplayRow.FileHeader -> DiffFileHeaderRow(file = row.file)
        is DiffDisplayRow.EmptyPatch -> {
            Text(
                text = "（无文本行级变更，可能为二进制或空文件）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }
        is DiffDisplayRow.Line -> DiffLineRow(
            line = row.line,
            wrapLines = wrapLines,
            wordSpans = row.wordSpans
        )
    }
}

@Composable
private fun DiffFileHeaderRow(file: GitDiffFile) {
    val agyColors = AgyTheme.colors
    Surface(
        color = agyColors.codeHeaderBackground,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column {
            HorizontalDivider(color = agyColors.codeBorder)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DiffStatusBadge(status = file.status)
                Text(
                    text = if (file.oldPath != null) "${file.oldPath} → ${file.path}" else file.path,
                    style = AgyTheme.codeTypography.filePath,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                DiffStatsText(additions = file.additions, deletions = file.deletions)
            }
            HorizontalDivider(color = agyColors.codeBorder)
        }
    }
}

@Composable
private fun DiffLineRow(
    line: DiffLine,
    wrapLines: Boolean,
    wordSpans: List<WordDiffSpan>? = null
) {
    val agyColors = AgyTheme.colors
    val isDark = AgyTheme.isDark
    val codeTypo = AgyTheme.codeTypography

    if (line.type == DiffLineType.HEADER) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(agyColors.diffHunkBackground)
                .padding(horizontal = 10.dp, vertical = 4.dp)
        ) {
            Text(
                text = line.content,
                style = codeTypo.diffLine.copy(fontWeight = FontWeight.Medium),
                color = agyColors.diffHunkText,
                softWrap = wrapLines,
                maxLines = if (wrapLines) Int.MAX_VALUE else 1
            )
        }
        return
    }

    val (rowBg, gutterBg, textColor, prefix) = when (line.type) {
        DiffLineType.ADD -> Quadruple(
            agyColors.diffAddBackground,
            agyColors.diffAddGutter,
            agyColors.diffAddText,
            "+"
        )
        DiffLineType.DELETE -> Quadruple(
            agyColors.diffDeleteBackground,
            agyColors.diffDeleteGutter,
            agyColors.diffDeleteText,
            "-"
        )
        DiffLineType.CONTEXT -> Quadruple(
            Color.Transparent,
            Color.Transparent,
            MaterialTheme.colorScheme.onSurface,
            " "
        )
        DiffLineType.HEADER -> Quadruple(
            agyColors.diffHunkBackground,
            agyColors.diffHunkBackground,
            agyColors.diffHunkText,
            ""
        )
    }

    val gutterTextColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
    val hasNumbers = line.oldLineNumber != null || line.newLineNumber != null

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(rowBg)
            .padding(vertical = 1.dp),
        verticalAlignment = Alignment.Top
    ) {
        if (hasNumbers) {
            Row(
                modifier = Modifier
                    .background(gutterBg)
                    .padding(horizontal = 4.dp)
            ) {
                Text(
                    text = line.oldLineNumber?.toString() ?: "",
                    style = codeTypo.lineNumber,
                    color = gutterTextColor,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    modifier = Modifier.width(34.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = line.newLineNumber?.toString() ?: "",
                    style = codeTypo.lineNumber,
                    color = gutterTextColor,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    modifier = Modifier.width(34.dp)
                )
            }
        }
        Text(
            text = prefix,
            style = codeTypo.diffLine.copy(fontWeight = FontWeight.Bold),
            color = textColor,
            textAlign = TextAlign.Center,
            maxLines = 1,
            modifier = Modifier.width(18.dp)
        )
        val inlineHighlightBg = when (line.type) {
            DiffLineType.ADD -> agyColors.diffAddText.copy(alpha = if (isDark) 0.28f else 0.18f)
            DiffLineType.DELETE -> agyColors.diffDeleteText.copy(alpha = if (isDark) 0.30f else 0.18f)
            else -> Color.Transparent
        }
        val effectiveSpans = wordSpans?.takeIf { spans -> spans.any { it.changed } }
        if (effectiveSpans != null) {
            val annotated = remember(effectiveSpans, inlineHighlightBg) {
                WordDiff.buildHighlightedAnnotatedString(effectiveSpans, inlineHighlightBg)
            }
            Text(
                text = annotated,
                style = codeTypo.diffLine,
                color = textColor,
                softWrap = wrapLines,
                maxLines = if (wrapLines) Int.MAX_VALUE else 1,
                modifier = Modifier.padding(end = 10.dp)
            )
        } else {
            Text(
                text = line.content,
                style = codeTypo.diffLine,
                color = textColor,
                softWrap = wrapLines,
                maxLines = if (wrapLines) Int.MAX_VALUE else 1,
                modifier = Modifier.padding(end = 10.dp)
            )
        }
    }
}

private data class Quadruple<A, B, C, D>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D
)
