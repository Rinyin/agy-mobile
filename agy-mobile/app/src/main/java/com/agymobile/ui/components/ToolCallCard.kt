package com.agymobile.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agymobile.model.ChatItem
import com.agymobile.ui.theme.AgyTheme
import kotlinx.coroutines.delay

internal fun isToolCallFailedStatus(status: String): Boolean {
    return when (status.trim().lowercase()) {
        "failed", "error", "cancelled", "canceled", "denied", "rejected" -> true
        else -> false
    }
}

internal fun isToolCallCompletedStatus(status: String): Boolean {
    return when (status.trim().lowercase()) {
        "completed", "complete", "done", "success", "succeeded", "ok", "finished" -> true
        else -> false
    }
}

/**
 * ChatGPT-style quiet single-line tool call disclosure ("已调用 <tool> ✓").
 * Borderless on the clean canvas until tapped to reveal arguments, diff, and output.
 */
@Composable
fun ToolCallCard(
    item: ChatItem.ToolCallCard,
    forceSettled: Boolean = false,
    modifier: Modifier = Modifier
) {
    val agyColors = AgyTheme.colors
    val codeTypo = AgyTheme.codeTypography
    var expanded by rememberSaveable(item.id) { mutableStateOf(false) }
    val normalizedStatus = item.status.trim().lowercase()

    val isFailed = isToolCallFailedStatus(normalizedStatus)
    val rawCompleted = isToolCallCompletedStatus(normalizedStatus)
    val rawRunning = normalizedStatus == "running" || normalizedStatus == "in_progress" || normalizedStatus == "started"
    val rawPending = normalizedStatus == "pending" || normalizedStatus == "waiting_permission"

    val isCompleted = !isFailed && (rawCompleted || forceSettled)
    val isRunning = !isFailed && !isCompleted && rawRunning
    val isPending = !isFailed && !isCompleted && !isRunning && rawPending

    val statusColor = when {
        isRunning -> agyColors.running
        isPending -> agyColors.warning
        isFailed -> MaterialTheme.colorScheme.error
        isCompleted -> agyColors.online
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    val hasExpandableDetails = item.inputSummary.isNotBlank() ||
        item.output.isNotBlank() ||
        !item.diffPreview.isNullOrBlank()

    val labelPrefix = when {
        isRunning -> "正在调用"
        isPending -> "待审批"
        isFailed -> "调用失败"
        else -> "已调用"
    }

    val rawTitle = item.title.ifBlank { item.toolName.ifBlank { "工具" } }.trim()
    val displayTitle = if (labelPrefix == "已调用" && rawTitle.startsWith("调用 ")) {
        rawTitle.removePrefix("调用 ").trim().ifBlank { rawTitle }
    } else {
        rawTitle
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .clickable(enabled = hasExpandableDetails) { expanded = !expanded }
                .padding(vertical = 4.dp, horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            when {
                isRunning -> CircularProgressIndicator(
                    modifier = Modifier.size(13.dp),
                    strokeWidth = 1.6.dp,
                    color = statusColor
                )
                isCompleted -> Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = "已完成",
                    modifier = Modifier.size(15.dp),
                    tint = statusColor
                )
                isFailed -> Icon(
                    imageVector = Icons.Filled.ErrorOutline,
                    contentDescription = "失败",
                    modifier = Modifier.size(15.dp),
                    tint = statusColor
                )
                isPending -> Icon(
                    imageVector = Icons.Filled.Shield,
                    contentDescription = "待审批",
                    modifier = Modifier.size(14.dp),
                    tint = statusColor
                )
                else -> Icon(
                    imageVector = resolveToolIcon(item.toolName),
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Text(
                text = "$labelPrefix $displayTitle",
                style = MaterialTheme.typography.labelLarge,
                color = if (isFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            if (!expanded && item.inputSummary.isNotBlank()) {
                Text(
                    text = item.inputSummary.replace('\n', ' '),
                    style = codeTypo.filePath,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            } else {
                Box(modifier = Modifier.weight(1f))
            }

            val durationLabel = item.formattedDuration
            if (!durationLabel.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    Text(
                        text = durationLabel,
                        style = codeTypo.badgeMono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                    )
                }
            }

            if (hasExpandableDetails) {
                Icon(
                    imageVector = if (expanded) Icons.Filled.KeyboardArrowDown else Icons.Filled.ChevronRight,
                    contentDescription = if (expanded) "收起工具详情" else "展开工具详情",
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        AnimatedVisibility(
            visible = expanded && hasExpandableDetails,
            enter = expandVertically(animationSpec = tween(durationMillis = 150)),
            exit = shrinkVertically(animationSpec = tween(durationMillis = 120))
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(
                    width = 1.dp,
                    color = if (isFailed) {
                        MaterialTheme.colorScheme.error.copy(alpha = 0.4f)
                    } else {
                        MaterialTheme.colorScheme.outlineVariant
                    }
                )
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (item.inputSummary.isNotBlank()) {
                        ToolMonoSection(
                            label = "参数 / 目标",
                            content = item.inputSummary
                        )
                    }
                    if (!item.diffPreview.isNullOrBlank()) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "变更预览",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            UnifiedDiffPreview(
                                unifiedDiff = item.diffPreview,
                                maxHeight = 220.dp
                            )
                        }
                    }
                    if (item.output.isNotBlank()) {
                        ToolMonoSection(
                            label = "输出结果",
                            content = item.output
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolMonoSection(
    label: String,
    content: String
) {
    val agyColors = AgyTheme.colors
    val clipboard = LocalClipboardManager.current
    var copied by remember(content) { mutableStateOf(false) }

    if (copied) {
        LaunchedEffect(Unit) {
            delay(1600)
            copied = false
        }
    }

    val displayText = if (content.length > 8000) {
        content.take(8000) + "\n…（输出过长，已截断前 8000 字符）"
    } else {
        content
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            IconButton(
                onClick = {
                    clipboard.setText(AnnotatedString(content))
                    copied = true
                },
                modifier = Modifier.size(24.dp)
            ) {
                Icon(
                    imageVector = if (copied) Icons.Filled.Check else Icons.Filled.ContentCopy,
                    contentDescription = "复制",
                    modifier = Modifier.size(13.dp),
                    tint = if (copied) agyColors.online else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        SelectionContainer {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 200.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(agyColors.codeBackground)
                    .border(1.dp, agyColors.codeBorder, RoundedCornerShape(8.dp))
                    .verticalScroll(rememberScrollState())
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 8.dp)
            ) {
                Text(
                    text = displayText,
                    style = AgyTheme.codeTypography.codeBlock,
                    color = MaterialTheme.colorScheme.onSurface,
                    softWrap = false
                )
            }
        }
    }
}

private fun resolveToolIcon(toolName: String): ImageVector {
    val lower = toolName.lowercase()
    return when {
        lower.contains("shell") || lower.contains("bash") || lower.contains("exec") ||
            lower.contains("command") || lower.contains("terminal") -> Icons.Filled.Terminal
        lower.contains("edit") || lower.contains("write") || lower.contains("patch") ||
            lower.contains("replace") -> Icons.Filled.EditNote
        lower.contains("search") || lower.contains("grep") || lower.contains("find") ||
            lower.contains("glob") -> Icons.Filled.Search
        lower.contains("read") || lower.contains("file") || lower.contains("view") -> Icons.Filled.Description
        else -> Icons.Filled.Build
    }
}
