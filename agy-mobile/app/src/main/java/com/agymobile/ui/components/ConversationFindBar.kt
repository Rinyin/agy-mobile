package com.agymobile.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agymobile.model.ChatItem
import com.agymobile.ui.theme.AgyTheme

/**
 * Pure transcript search helpers for in-conversation find (MOB-C05).
 */
object TranscriptFindHelper {
    fun extractSearchableText(item: ChatItem): String = when (item) {
        is ChatItem.UserMessage -> item.text
        is ChatItem.AgentMessage -> item.text
        is ChatItem.ThoughtBlock -> item.text
        is ChatItem.ToolCallCard -> buildString {
            append(item.title)
            if (item.toolName.isNotBlank()) append('\n').append(item.toolName)
            if (item.inputSummary.isNotBlank()) append('\n').append(item.inputSummary)
            if (item.output.isNotBlank()) append('\n').append(item.output)
        }
        is ChatItem.PlanCard -> item.steps.joinToString("\n") { it.title }
        is ChatItem.DiffSnippet -> "${item.path}\n${item.unifiedDiff}"
        is ChatItem.ErrorNotice -> "${item.errorCode}\n${item.message}"
        is ChatItem.SystemNotice -> item.message
    }

    fun extractSearchableText(entry: ChatTimelineEntry): String = when (entry) {
        is ChatTimelineEntry.Single -> extractSearchableText(entry.item)
        is ChatTimelineEntry.OperationGroup -> entry.items.joinToString("\n") { extractSearchableText(it) }
    }

    /** Returns ordered indices into [entries] whose content matches [query] (case-insensitive). */
    fun findMatchingEntryIndices(entries: List<ChatTimelineEntry>, query: String): List<Int> {
        val needle = query.trim()
        if (needle.isEmpty() || entries.isEmpty()) return emptyList()
        val matches = mutableListOf<Int>()
        entries.forEachIndexed { idx, entry ->
            if (extractSearchableText(entry).contains(needle, ignoreCase = true)) {
                matches.add(idx)
            }
        }
        return matches
    }

    /**
     * Cycles match cursor across `[0, totalMatches)` with wrap-around.
     * Returns `-1` when [totalMatches] is 0.
     */
    fun stepMatchIndex(currentIndex: Int, totalMatches: Int, delta: Int): Int {
        if (totalMatches <= 0) return -1
        val base = if (currentIndex in 0 until totalMatches) currentIndex else 0
        return ((base + delta) % totalMatches + totalMatches) % totalMatches
    }
}

/**
 * Collapsible sleek in-conversation search bar anchored inside ChatScreen.
 */
@Composable
fun ConversationFindBar(
    query: String,
    matchCount: Int,
    activeMatchPosition: Int,
    onQueryChange: (String) -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val agyColors = AgyTheme.colors
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    val counterLabel = when {
        query.isBlank() -> ""
        matchCount == 0 -> "无匹配"
        else -> "${(activeMatchPosition + 1).coerceIn(1, matchCount)}/$matchCount"
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = agyColors.popoverBackground,
        shadowElevation = 6.dp,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.Search,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 4.dp, vertical = 6.dp)
            ) {
                if (query.isEmpty()) {
                    Text(
                        text = "在当前对话中查找…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall.copy(
                        color = MaterialTheme.colorScheme.onSurface
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.onSurface),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { if (matchCount > 0) onNext() }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester)
                )
            }

            if (counterLabel.isNotEmpty()) {
                Text(
                    text = counterLabel,
                    style = AgyTheme.codeTypography.badgeMono,
                    color = if (matchCount == 0) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
            }

            IconButton(
                onClick = onPrevious,
                enabled = matchCount > 0,
                modifier = Modifier.size(30.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.KeyboardArrowUp,
                    contentDescription = "上一个",
                    modifier = Modifier.size(18.dp),
                    tint = if (matchCount > 0) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                    }
                )
            }

            IconButton(
                onClick = onNext,
                enabled = matchCount > 0,
                modifier = Modifier.size(30.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.KeyboardArrowDown,
                    contentDescription = "下一个",
                    modifier = Modifier.size(18.dp),
                    tint = if (matchCount > 0) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                    }
                )
            }

            IconButton(
                onClick = onClose,
                modifier = Modifier.size(30.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "关闭查找",
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
