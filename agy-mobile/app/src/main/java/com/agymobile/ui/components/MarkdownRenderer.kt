package com.agymobile.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agymobile.ui.theme.AgySemanticColors
import com.agymobile.ui.theme.AgyTheme
import kotlinx.coroutines.delay

/**
 * Streaming-safe, 60fps-optimized ChatGPT-style editorial Markdown renderer:
 * - Memoizes block parsing and inline AnnotatedString construction via `remember`
 * - Skips SelectionContainer registration churn while actively streaming
 * - Renders dark-header syntax-highlighted fenced code blocks with cached highlights & one-tap Copy
 */
@Composable
fun MarkdownRenderer(
    markdown: String,
    modifier: Modifier = Modifier,
    isStreaming: Boolean = false,
    onLinkClick: ((String) -> Unit)? = null
) {
    val blocks = if (isStreaming) {
        val split = remember(markdown) { splitStreamingMarkdown(markdown) }
        val stableBlocks = remember(split.stablePrefix) { parseMarkdownBlocks(split.stablePrefix) }
        val tailBlocks = remember(split.activeTail) { parseMarkdownBlocks(split.activeTail) }
        remember(stableBlocks, tailBlocks) { stableBlocks + tailBlocks }
    } else {
        remember(markdown) { parseMarkdownBlocks(markdown) }
    }
    val uriHandler = LocalUriHandler.current
    val currentOnLinkClick by rememberUpdatedState(onLinkClick)
    val onOpenUrl = remember(uriHandler) {
        { url: String ->
            val customHandler = currentOnLinkClick
            if (customHandler != null) {
                customHandler(url)
            } else if (FileLinkResolver.isSafeExternalUrl(url)) {
                runCatching { uriHandler.openUri(url.trim()) }
            }
            Unit
        }
    }
    val agyColors = AgyTheme.colors
    val linkColor = agyColors.link
    val inlineCodeBg = MaterialTheme.colorScheme.surfaceContainer
    val inlineCodeFg = MaterialTheme.colorScheme.onSurface
    val textColor = MaterialTheme.colorScheme.onSurface
    val quoteBorderColor = MaterialTheme.colorScheme.outline

    val content: @Composable () -> Unit = {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            blocks.forEachIndexed { idx, block ->
                val isLast = idx == blocks.lastIndex
                when (block) {
                    is MdBlock.Heading -> {
                        val style = when (block.level) {
                            1 -> MaterialTheme.typography.titleLarge
                            2 -> MaterialTheme.typography.titleMedium
                            3 -> MaterialTheme.typography.titleSmall
                            else -> MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold)
                        }
                        val annotated = remember(block.text, linkColor, inlineCodeBg, inlineCodeFg) {
                            parseInlineMarkdown(
                                text = block.text,
                                linkColor = linkColor,
                                inlineCodeBg = inlineCodeBg,
                                inlineCodeFg = inlineCodeFg,
                                onOpenUrl = onOpenUrl
                            )
                        }
                        Text(
                            text = annotated,
                            style = style,
                            color = textColor,
                            modifier = Modifier.padding(top = if (idx > 0) 4.dp else 0.dp)
                        )
                    }
                    is MdBlock.Paragraph -> {
                        val displaySource = if (isStreaming && isLast) "${block.text} ▍" else block.text
                        val annotated = remember(displaySource, linkColor, inlineCodeBg, inlineCodeFg) {
                            parseInlineMarkdown(
                                text = displaySource,
                                linkColor = linkColor,
                                inlineCodeBg = inlineCodeBg,
                                inlineCodeFg = inlineCodeFg,
                                onOpenUrl = onOpenUrl
                            )
                        }
                        Text(
                            text = annotated,
                            style = MaterialTheme.typography.bodyLarge,
                            color = textColor
                        )
                    }
                    is MdBlock.CodeBlock -> {
                        MarkdownCodeBlock(
                            code = block.code,
                            language = block.language,
                            isUnclosed = isStreaming && isLast && block.unclosed
                        )
                    }
                    is MdBlock.BlockQuote -> {
                        val annotated = remember(block.text, linkColor, inlineCodeBg, inlineCodeFg) {
                            parseInlineMarkdown(
                                text = block.text,
                                linkColor = linkColor,
                                inlineCodeBg = inlineCodeBg,
                                inlineCodeFg = inlineCodeFg,
                                onOpenUrl = onOpenUrl
                            )
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .drawBehind {
                                    drawLine(
                                        color = quoteBorderColor,
                                        start = Offset(3.dp.toPx(), 2.dp.toPx()),
                                        end = Offset(3.dp.toPx(), size.height - 2.dp.toPx()),
                                        strokeWidth = 2.5.dp.toPx()
                                    )
                                }
                                .padding(start = 14.dp, top = 2.dp, bottom = 2.dp)
                        ) {
                            Text(
                                text = annotated,
                                style = MaterialTheme.typography.bodyMedium.copy(fontStyle = FontStyle.Italic),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    is MdBlock.BulletItem -> {
                        val indentDp = (block.indent.coerceAtMost(3) * 14).dp
                        val annotated = remember(block.text, linkColor, inlineCodeBg, inlineCodeFg) {
                            parseInlineMarkdown(
                                text = block.text,
                                linkColor = linkColor,
                                inlineCodeBg = inlineCodeBg,
                                inlineCodeFg = inlineCodeFg,
                                onOpenUrl = onOpenUrl
                            )
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = indentDp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Text(
                                text = block.marker,
                                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.width(if (block.marker.length > 2) 26.dp else 18.dp)
                            )
                            Text(
                                text = annotated,
                                style = MaterialTheme.typography.bodyLarge,
                                color = textColor,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                    is MdBlock.Table -> {
                        MarkdownTable(
                            headers = block.headers,
                            rows = block.rows,
                            linkColor = linkColor,
                            inlineCodeBg = inlineCodeBg,
                            inlineCodeFg = inlineCodeFg,
                            onOpenUrl = onOpenUrl
                        )
                    }
                    MdBlock.HorizontalRule -> {
                        HorizontalDivider(
                            thickness = 1.dp,
                            color = MaterialTheme.colorScheme.outlineVariant,
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                    }
                }
            }
        }
    }

    if (isStreaming) {
        Box(modifier = modifier.fillMaxWidth()) {
            content()
        }
    } else {
        SelectionContainer(modifier = modifier.fillMaxWidth()) {
            content()
        }
    }
}

/**
 * ChatGPT-style dark-header code block with memoized syntax highlighting and one-tap Copy button.
 */
@Composable
private fun MarkdownCodeBlock(
    code: String,
    language: String,
    isUnclosed: Boolean
) {
    val agyColors = AgyTheme.colors
    val codeTypo = AgyTheme.codeTypography
    val clipboard = LocalClipboardManager.current
    val haptics = LocalHapticFeedback.current
    var copied by remember(code) { mutableStateOf(false) }

    if (copied) {
        LaunchedEffect(Unit) {
            delay(1800)
            copied = false
        }
    }

    val darkSyntaxPalette = remember(agyColors) {
        agyColors.toDarkSyntaxColors()
    }
    // Defer highlighting on huge actively-streaming fences and cap synchronous highlighting length
    val shouldHighlight = (!isUnclosed || code.length <= 3500) &&
        code.length <= SyntaxHighlighter.MAX_SYNC_HIGHLIGHT_CHARS
    val highlighted = remember(code, language, shouldHighlight, darkSyntaxPalette, agyColors.markdownCodeText) {
        if (shouldHighlight) {
            SyntaxHighlighter.highlight(
                code = code,
                language = language,
                colors = darkSyntaxPalette,
                defaultTextColor = agyColors.markdownCodeText
            )
        } else {
            AnnotatedString(code)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(agyColors.markdownCodeBackground)
            .border(1.dp, agyColors.markdownCodeBorder, RoundedCornerShape(12.dp))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(agyColors.markdownCodeHeaderBackground)
                .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = language.ifBlank { "code" },
                    style = codeTypo.badgeMono,
                    color = agyColors.markdownCodeHeaderText
                )
                if (isUnclosed) {
                    Text(
                        text = "生成中…",
                        style = MaterialTheme.typography.labelSmall,
                        color = agyColors.markdownCodeHeaderText.copy(alpha = 0.8f)
                    )
                }
            }

            TextButton(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    clipboard.setText(AnnotatedString(code))
                    copied = true
                }
            ) {
                Icon(
                    imageVector = if (copied) Icons.Filled.Check else Icons.Filled.ContentCopy,
                    contentDescription = "复制代码",
                    modifier = Modifier.size(14.dp),
                    tint = if (copied) agyColors.online else agyColors.markdownCodeHeaderText
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = if (copied) "已复制" else "复制",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (copied) agyColors.online else agyColors.markdownCodeHeaderText
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            Text(
                text = highlighted,
                style = codeTypo.codeBlock,
                color = agyColors.markdownCodeText,
                softWrap = false
            )
        }
    }
}

private fun AgySemanticColors.toDarkSyntaxColors(): AgySemanticColors = copy(
    syntaxKeyword = darkSyntaxKeyword,
    syntaxString = darkSyntaxString,
    syntaxComment = darkSyntaxComment,
    syntaxNumber = darkSyntaxNumber,
    syntaxType = darkSyntaxType,
    syntaxAnnotation = darkSyntaxAnnotation
)

@Composable
private fun MarkdownTable(
    headers: List<String>,
    rows: List<List<String>>,
    linkColor: Color,
    inlineCodeBg: Color,
    inlineCodeFg: Color,
    onOpenUrl: (String) -> Unit
) {
    val agyColors = AgyTheme.colors
    val colCount = remember(headers, rows) {
        maxOf(headers.size, rows.maxOfOrNull { it.size } ?: 0).coerceAtLeast(1)
    }
    val parsedHeaders = remember(headers, linkColor, inlineCodeBg, inlineCodeFg) {
        headers.map { parseInlineMarkdown(it, linkColor, inlineCodeBg, inlineCodeFg, onOpenUrl) }
    }
    val parsedRows = remember(rows, linkColor, inlineCodeBg, inlineCodeFg) {
        rows.map { row ->
            row.map { parseInlineMarkdown(it, linkColor, inlineCodeBg, inlineCodeFg, onOpenUrl) }
        }
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp))
    ) {
        Column(modifier = Modifier.horizontalScroll(rememberScrollState())) {
            if (parsedHeaders.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .background(agyColors.codeHeaderBackground)
                        .padding(vertical = 8.dp, horizontal = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    for (c in 0 until colCount) {
                        Text(
                            text = parsedHeaders.getOrElse(c) { AnnotatedString("") },
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.width(120.dp)
                        )
                    }
                }
                HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
            }
            parsedRows.forEachIndexed { rowIdx, row ->
                Row(
                    modifier = Modifier.padding(vertical = 8.dp, horizontal = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    for (c in 0 until colCount) {
                        Text(
                            text = row.getOrElse(c) { AnnotatedString("") },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.width(120.dp)
                        )
                    }
                }
                if (rowIdx < parsedRows.lastIndex) {
                    HorizontalDivider(
                        thickness = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                    )
                }
            }
        }
    }
}

@Immutable
private sealed interface MdBlock {
    @Immutable
    data class Heading(val level: Int, val text: String) : MdBlock
    @Immutable
    data class Paragraph(val text: String) : MdBlock
    @Immutable
    data class CodeBlock(val language: String, val code: String, val unclosed: Boolean) : MdBlock
    @Immutable
    data class BlockQuote(val text: String) : MdBlock
    @Immutable
    data class BulletItem(val indent: Int, val marker: String, val text: String) : MdBlock
    @Immutable
    data class Table(val headers: List<String>, val rows: List<List<String>>) : MdBlock
    @Immutable
    data object HorizontalRule : MdBlock
}

private val headingRegex = Regex("""^(#{1,6})\s+(.*)$""")
private val bulletRegex = Regex("""^(\s*)([-*+])\s+(.*)$""")
private val orderedRegex = Regex("""^(\s*)(\d+\.)\s+(.*)$""")
private val hrRegex = Regex("""^\s*([-*_])\1{2,}\s*$""")
private val tableSeparatorRegex = Regex("""^\s*\|?\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)+\|?\s*$""")

internal data class SplitStreamingMarkdown(
    val stablePrefix: String,
    val activeTail: String
)

/**
 * Splits growing streaming Markdown at the last completed top-level block boundary
 * (blank line outside a fenced code block, or right after a closing code fence) so
 * completed blocks stay memoized instead of being re-parsed on every 40ms token frame.
 */
internal fun splitStreamingMarkdown(input: String): SplitStreamingMarkdown {
    if (input.isEmpty()) return SplitStreamingMarkdown("", "")
    val normalized = input.replace("\r\n", "\n")
    val len = normalized.length
    var offset = 0
    var inFence = false
    var fenceChar = '`'
    var fenceLen = 0
    var lastBoundary = 0

    while (offset < len) {
        val nl = normalized.indexOf('\n', offset)
        val lineEnd = if (nl >= 0) nl else len
        val nextOffset = if (nl >= 0) nl + 1 else len
        val line = normalized.substring(offset, lineEnd)
        val trimmedStart = line.trimStart()

        if (!inFence) {
            if (trimmedStart.startsWith("```") || trimmedStart.startsWith("~~~")) {
                fenceChar = trimmedStart[0]
                fenceLen = trimmedStart.takeWhile { it == fenceChar }.length
                inFence = true
            } else if (line.isBlank()) {
                lastBoundary = nextOffset
            }
        } else {
            val trimmed = line.trim()
            if (trimmed.length >= fenceLen && trimmed.all { it == fenceChar }) {
                inFence = false
                lastBoundary = nextOffset
            }
        }
        offset = nextOffset
    }

    return if (lastBoundary > 0) {
        SplitStreamingMarkdown(
            stablePrefix = normalized.substring(0, lastBoundary),
            activeTail = normalized.substring(lastBoundary)
        )
    } else {
        SplitStreamingMarkdown(stablePrefix = "", activeTail = normalized)
    }
}

private fun parseMarkdownBlocks(input: String): List<MdBlock> {
    if (input.isEmpty()) return emptyList()
    val lines = input.replace("\r\n", "\n").lines()
    val blocks = mutableListOf<MdBlock>()
    val paragraphBuffer = mutableListOf<String>()

    fun flushParagraph() {
        if (paragraphBuffer.isNotEmpty()) {
            blocks.add(MdBlock.Paragraph(paragraphBuffer.joinToString("\n")))
            paragraphBuffer.clear()
        }
    }

    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trimStart()

        if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
            flushParagraph()
            val fenceChar = trimmed[0]
            val fenceLen = trimmed.takeWhile { it == fenceChar }.length
            val language = trimmed.drop(fenceLen).trim().substringBefore(' ')
            val codeLines = mutableListOf<String>()
            var closed = false
            i++
            while (i < lines.size) {
                val curTrimmed = lines[i].trim()
                if (curTrimmed.length >= fenceLen && curTrimmed.all { it == fenceChar }) {
                    closed = true
                    i++
                    break
                }
                codeLines.add(lines[i])
                i++
            }
            blocks.add(
                MdBlock.CodeBlock(
                    language = language,
                    code = codeLines.joinToString("\n"),
                    unclosed = !closed
                )
            )
            continue
        }

        if (line.isBlank()) {
            flushParagraph()
            i++
            continue
        }

        if (hrRegex.matches(line)) {
            flushParagraph()
            blocks.add(MdBlock.HorizontalRule)
            i++
            continue
        }

        val headingMatch = headingRegex.matchEntire(trimmed)
        if (headingMatch != null) {
            flushParagraph()
            blocks.add(
                MdBlock.Heading(
                    level = headingMatch.groupValues[1].length,
                    text = headingMatch.groupValues[2].trim()
                )
            )
            i++
            continue
        }

        if (trimmed.startsWith(">")) {
            flushParagraph()
            val quoteLines = mutableListOf<String>()
            while (i < lines.size && lines[i].trimStart().startsWith(">")) {
                quoteLines.add(lines[i].trimStart().removePrefix(">").removePrefix(" "))
                i++
            }
            blocks.add(MdBlock.BlockQuote(quoteLines.joinToString("\n")))
            continue
        }

        if (line.contains("|") && i + 1 < lines.size && tableSeparatorRegex.matches(lines[i + 1])) {
            flushParagraph()
            val headers = splitTableCells(line)
            i += 2
            val tableRows = mutableListOf<List<String>>()
            while (i < lines.size && lines[i].isNotBlank() && lines[i].contains("|")) {
                tableRows.add(splitTableCells(lines[i]))
                i++
            }
            blocks.add(MdBlock.Table(headers = headers, rows = tableRows))
            continue
        }

        val bulletMatch = bulletRegex.matchEntire(line)
        if (bulletMatch != null) {
            flushParagraph()
            val indent = bulletMatch.groupValues[1].length / 2
            blocks.add(MdBlock.BulletItem(indent = indent, marker = "•", text = bulletMatch.groupValues[3]))
            i++
            continue
        }

        val orderedMatch = orderedRegex.matchEntire(line)
        if (orderedMatch != null) {
            flushParagraph()
            val indent = orderedMatch.groupValues[1].length / 2
            blocks.add(
                MdBlock.BulletItem(
                    indent = indent,
                    marker = orderedMatch.groupValues[2],
                    text = orderedMatch.groupValues[3]
                )
            )
            i++
            continue
        }

        paragraphBuffer.add(line)
        i++
    }

    flushParagraph()
    return blocks
}

private fun splitTableCells(line: String): List<String> {
    var s = line.trim()
    if (s.startsWith("|")) s = s.drop(1)
    if (s.endsWith("|")) s = s.dropLast(1)
    return s.split("|").map { it.trim() }
}

private fun parseInlineMarkdown(
    text: String,
    linkColor: Color,
    inlineCodeBg: Color,
    inlineCodeFg: Color,
    onOpenUrl: (String) -> Unit
): AnnotatedString = buildAnnotatedString {
    appendInlineMarkdown(
        text = text,
        linkColor = linkColor,
        inlineCodeBg = inlineCodeBg,
        inlineCodeFg = inlineCodeFg,
        onOpenUrl = onOpenUrl,
        depth = 0
    )
}

private fun AnnotatedString.Builder.appendInlineMarkdown(
    text: String,
    linkColor: Color,
    inlineCodeBg: Color,
    inlineCodeFg: Color,
    onOpenUrl: (String) -> Unit,
    depth: Int
) {
    if (depth >= 4) {
        append(text)
        return
    }
    var i = 0
    val len = text.length

    while (i < len) {
        if (text[i] == '\\' && i + 1 < len) {
            append(text[i + 1])
            i += 2
            continue
        }

        if (text[i] == '`') {
            var tickCount = 1
            while (i + tickCount < len && text[i + tickCount] == '`') {
                tickCount++
            }
            val delimiter = "`".repeat(tickCount)
            val end = text.indexOf(delimiter, i + tickCount)
            if (end > i + tickCount) {
                val rawCode = text.substring(i + tickCount, end)
                val codeText = if (tickCount > 1 && rawCode.startsWith(' ') && rawCode.endsWith(' ') && rawCode.length >= 2) {
                    rawCode.substring(1, rawCode.length - 1)
                } else {
                    rawCode
                }
                val startIdx = length
                append(" ")
                append(codeText)
                append(" ")
                addStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                        background = inlineCodeBg,
                        color = inlineCodeFg
                    ),
                    startIdx,
                    length
                )
                i = end + tickCount
                continue
            }
        }

        if (text[i] == '[') {
            val closeBracket = text.indexOf(']', i + 1)
            if (closeBracket > i && closeBracket + 1 < len && text[closeBracket + 1] == '(') {
                val closeParen = findClosingLinkParen(text, closeBracket + 2)
                if (closeParen > closeBracket + 2) {
                    val label = text.substring(i + 1, closeBracket)
                    val rawDest = text.substring(closeBracket + 2, closeParen).trim()
                    val url = extractMarkdownLinkDestination(rawDest)
                    if (url.isNotEmpty()) {
                        val linkStyles = TextLinkStyles(
                            style = SpanStyle(
                                color = linkColor,
                                textDecoration = TextDecoration.Underline,
                                fontWeight = FontWeight.Medium
                            )
                        )
                        val listener = LinkInteractionListener {
                            onOpenUrl(url)
                        }
                        val link: LinkAnnotation = if (FileLinkResolver.isSafeExternalUrl(url)) {
                            LinkAnnotation.Url(
                                url = url,
                                styles = linkStyles,
                                linkInteractionListener = listener
                            )
                        } else {
                            // Non-external links (file://, relative paths, etc.) use Clickable so
                            // Compose never falls through to Android LocalUriHandler.
                            LinkAnnotation.Clickable(
                                tag = url,
                                styles = linkStyles,
                                linkInteractionListener = listener
                            )
                        }
                        pushLink(link)
                        appendInlineMarkdown(
                            text = label,
                            linkColor = linkColor,
                            inlineCodeBg = inlineCodeBg,
                            inlineCodeFg = inlineCodeFg,
                            onOpenUrl = onOpenUrl,
                            depth = depth + 1
                        )
                        pop()
                        i = closeParen + 1
                        continue
                    }
                }
            }
        }

        if ((text.startsWith("**", i) || text.startsWith("__", i)) && i + 2 < len) {
            val marker = text.substring(i, i + 2)
            val end = text.indexOf(marker, i + 2)
            if (end > i + 2) {
                val startIdx = length
                appendInlineMarkdown(
                    text = text.substring(i + 2, end),
                    linkColor = linkColor,
                    inlineCodeBg = inlineCodeBg,
                    inlineCodeFg = inlineCodeFg,
                    onOpenUrl = onOpenUrl,
                    depth = depth + 1
                )
                addStyle(SpanStyle(fontWeight = FontWeight.Bold), startIdx, length)
                i = end + 2
                continue
            }
        }

        if (text.startsWith("~~", i) && i + 2 < len) {
            val end = text.indexOf("~~", i + 2)
            if (end > i + 2) {
                val startIdx = length
                appendInlineMarkdown(
                    text = text.substring(i + 2, end),
                    linkColor = linkColor,
                    inlineCodeBg = inlineCodeBg,
                    inlineCodeFg = inlineCodeFg,
                    onOpenUrl = onOpenUrl,
                    depth = depth + 1
                )
                addStyle(SpanStyle(textDecoration = TextDecoration.LineThrough), startIdx, length)
                i = end + 2
                continue
            }
        }

        if (text[i] == '*' && i + 1 < len && text[i + 1] != ' ' && text[i + 1] != '*') {
            val end = text.indexOf('*', i + 1)
            if (end > i + 1 && text[end - 1] != ' ') {
                val startIdx = length
                appendInlineMarkdown(
                    text = text.substring(i + 1, end),
                    linkColor = linkColor,
                    inlineCodeBg = inlineCodeBg,
                    inlineCodeFg = inlineCodeFg,
                    onOpenUrl = onOpenUrl,
                    depth = depth + 1
                )
                addStyle(SpanStyle(fontStyle = FontStyle.Italic), startIdx, length)
                i = end + 1
                continue
            }
        }

        append(text[i])
        i++
    }
}

private val markdownTitleSuffixRegex = Regex("""^(.+?)\s+(?:"[^"]*"|'[^']*')$""")

/**
 * Finds the matching `)` for a Markdown link destination starting at [startIndex] (right after `(`),
 * supporting `<...>` angle-bracket destinations and balanced parentheses such as `(x86)` in Windows paths.
 */
internal fun findClosingLinkParen(text: String, startIndex: Int): Int {
    val len = text.length
    var i = startIndex
    while (i < len && text[i] == ' ') i++
    val firstNonSpace = i
    var inAngle = false
    var parenDepth = 0
    while (i < len) {
        val ch = text[i]
        if (ch == '\\' && i + 1 < len) {
            i += 2
            continue
        }
        when {
            ch == '<' && i == firstNonSpace -> inAngle = true
            ch == '>' && inAngle -> inAngle = false
            !inAngle && ch == '(' -> parenDepth++
            !inAngle && ch == ')' -> {
                if (parenDepth == 0) return i
                parenDepth--
            }
            ch == '\n' -> return -1
        }
        i++
    }
    return -1
}

/**
 * Extracts the clean link destination from inside `[label](...)`, stripping optional CommonMark
 * `<...>` angle brackets and optional trailing `"title"` / `'title'` metadata while preserving
 * spaces in unencoded file paths.
 */
internal fun extractMarkdownLinkDestination(rawDestination: String): String {
    val trimmed = rawDestination.trim()
    if (trimmed.isEmpty()) return ""
    if (trimmed.startsWith("<")) {
        val closeAngle = trimmed.indexOf('>')
        if (closeAngle > 1) {
            return trimmed.substring(1, closeAngle).trim()
        }
    }
    val withoutTitle = markdownTitleSuffixRegex.matchEntire(trimmed)?.groupValues?.get(1)?.trim()
        ?: trimmed
    return if (withoutTitle.length >= 2 && withoutTitle.startsWith('<') && withoutTitle.endsWith('>')) {
        withoutTitle.substring(1, withoutTitle.length - 1).trim()
    } else {
        withoutTitle
    }
}
