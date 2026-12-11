package com.agymobile.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.AlternateEmail
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.outlined.Difference
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agymobile.model.FileMentionMatcher
import com.agymobile.model.IndexedFile
import com.agymobile.model.IndexedFileMatch
import com.agymobile.model.VirtualMentionKind
import com.agymobile.state.FileMentionState
import com.agymobile.state.MentionSearchStatus
import com.agymobile.ui.theme.AgyTheme

/**
 * Monochrome floating popover displayed directly above the chat composer when the user types `@`.
 * Keeps prior rows visible while debouncing/fetching to eliminate height jump and blocks tapping
 * stale rows until the active query settles (OpenCode `mention-search-machine.ts` pattern).
 */
@Composable
fun FileMentionPopover(
    state: FileMentionState,
    onSelect: (IndexedFile) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onSelectVirtual: ((VirtualMentionKind) -> Unit)? = null
) {
    if (!state.isOpen) return

    val agyColors = AgyTheme.colors
    val isFetching = state.status == MentionSearchStatus.DEBOUNCING ||
        state.status == MentionSearchStatus.LOADING
    val isStale = state.isStale
    val virtualMentions = remember(state.activeQuery, onSelectVirtual) {
        if (onSelectVirtual != null) {
            FileMentionMatcher.filterVirtualMentions(state.activeQuery)
        } else {
            emptyList()
        }
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = agyColors.popoverBackground,
        shadowElevation = 10.dp,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Compact header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 6.dp, top = 7.dp, bottom = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.AlternateEmail,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = buildString {
                        append("引用文件")
                        if (state.items.isNotEmpty()) {
                            append("（${state.items.size}")
                            if (state.isTruncated) append("+")
                            append("）")
                        }
                    },
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                if (state.isFallbackRootTree) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Text(
                            text = "根目录",
                            style = AgyTheme.codeTypography.badgeMono,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                        )
                    }
                }
                if (isFetching) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .padding(end = 4.dp)
                            .size(13.dp),
                        strokeWidth = 1.6.dp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(24.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "关闭文件引用补全",
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            HorizontalDivider(
                thickness = 0.5.dp,
                color = MaterialTheme.colorScheme.outlineVariant
            )

            when {
                state.error != null && state.items.isEmpty() && virtualMentions.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp)
                    ) {
                        Text(
                            text = state.error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
                state.items.isEmpty() && virtualMentions.isEmpty() && isFetching -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 1.8.dp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "正在索引工作区文件…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                state.items.isEmpty() && virtualMentions.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp)
                    ) {
                        Text(
                            text = if (state.activeQuery.isBlank()) {
                                "当前工作区暂无可引用文件"
                            } else {
                                "未找到匹配「@${state.activeQuery}」的文件"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp)
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        if (virtualMentions.isNotEmpty() && onSelectVirtual != null) {
                            items(
                                items = virtualMentions,
                                key = { "virtual_${it.trigger}" },
                                contentType = { "virtual_mention" }
                            ) { virtual ->
                                VirtualMentionRow(
                                    kind = virtual,
                                    onClick = { onSelectVirtual(virtual) }
                                )
                            }
                            if (state.items.isNotEmpty()) {
                                item(key = "virtual_divider", contentType = "divider") {
                                    HorizontalDivider(
                                        thickness = 0.5.dp,
                                        color = MaterialTheme.colorScheme.outlineVariant,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                    )
                                }
                            }
                        }
                        items(
                            items = state.items,
                            key = { it.file.path },
                            contentType = { "file_mention" }
                        ) { match ->
                            Box(modifier = Modifier.alpha(if (isStale) 0.55f else 1f)) {
                                FileMentionRow(
                                    match = match,
                                    enabled = !isStale,
                                    onClick = {
                                        if (!isStale) {
                                            onSelect(match.file)
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VirtualMentionRow(
    kind: VirtualMentionKind,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        Icon(
            imageVector = Icons.Outlined.Difference,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.primary
        )
        Text(
            text = kind.label,
            style = AgyTheme.codeTypography.inlineCode.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1
        )
        Text(
            text = kind.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun FileMentionRow(
    match: IndexedFileMatch,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val file = match.file
    val basename = file.effectiveName
    val dir = file.effectiveDir
    val path = file.path
    val highlightColor = MaterialTheme.colorScheme.primary
    val highlightIndices = remember(path, basename, match.matchedPathIndices) {
        val offset = if (path.endsWith(basename)) path.length - basename.length else 0
        match.matchedPathIndices
            .map { it - offset }
            .filter { it in basename.indices }
            .toSet()
    }
    val highlightedName: AnnotatedString = remember(basename, highlightIndices, highlightColor) {
        buildAnnotatedString {
            append(basename)
            for (idx in highlightIndices) {
                addStyle(
                    style = SpanStyle(
                        fontWeight = FontWeight.Bold,
                        color = highlightColor
                    ),
                    start = idx,
                    end = idx + 1
                )
            }
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        Icon(
            imageVector = if (file.isDir) Icons.Filled.Folder else Icons.AutoMirrored.Filled.InsertDriveFile,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(1.dp)
        ) {
            Text(
                text = highlightedName,
                style = AgyTheme.codeTypography.inlineCode.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (dir.isNotBlank()) {
                Text(
                    text = dir,
                    style = AgyTheme.codeTypography.badgeMono,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
