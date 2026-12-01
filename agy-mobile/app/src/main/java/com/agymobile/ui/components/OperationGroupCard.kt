package com.agymobile.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agymobile.model.ChatItem
import com.agymobile.ui.theme.AgyTheme

/**
 * Grouped chat timeline entry allowing consecutive operation items
 * ([ChatItem.ThoughtBlock], [ChatItem.ToolCallCard], [ChatItem.PlanCard])
 * to stay expanded while live-running and auto-collapse into a clean 1-line summary
 * once the turn/task finishes (Antigravity-style operation folding).
 */
@Immutable
sealed interface ChatTimelineEntry {
    val stableKey: String
    val contentType: String

    @Immutable
    data class Single(val item: ChatItem) : ChatTimelineEntry {
        override val stableKey: String get() = item.id
        override val contentType: String get() = singleItemContentType(item)
    }

    @Immutable
    data class OperationGroup(
        val groupId: String,
        val items: List<ChatItem>,
        val isActive: Boolean
    ) : ChatTimelineEntry {
        override val stableKey: String get() = groupId
        override val contentType: String
            get() = if (isActive) "op_group_active" else "op_group_completed"
    }
}

private fun isOperationItem(item: ChatItem): Boolean =
    item is ChatItem.ThoughtBlock || item is ChatItem.ToolCallCard || item is ChatItem.PlanCard

private fun singleItemContentType(item: ChatItem): String = when (item) {
    is ChatItem.UserMessage -> "user_message"
    is ChatItem.AgentMessage -> "agent_message"
    is ChatItem.ThoughtBlock -> "thought_block"
    is ChatItem.PlanCard -> "plan_card"
    is ChatItem.ToolCallCard -> "tool_call_card"
    is ChatItem.DiffSnippet -> "diff_snippet"
    is ChatItem.ErrorNotice -> "error_notice"
    is ChatItem.SystemNotice -> "system_notice"
}

/**
 * Pure O(N) transform grouping consecutive operation items per turn.
 * - Multi-step operation runs (`size >= 2`) and completed `PlanCard` items become [ChatTimelineEntry.OperationGroup].
 * - Single standalone `ThoughtBlock` / `ToolCallCard` items stay [ChatTimelineEntry.Single] since they already
 *   render as single-line collapsed disclosures (avoiding double-tap nested folding).
 * - Only the trailing operation group of a currently active (`RUNNING` / `WAITING_PERMISSION`) session
 *   is marked `isActive = true`; all earlier and finished groups have `isActive = false` and auto-collapse.
 */
fun buildChatTimelineEntries(
    items: List<ChatItem>,
    isSessionActive: Boolean
): List<ChatTimelineEntry> {
    if (items.isEmpty()) return emptyList()
    val result = ArrayList<ChatTimelineEntry>(items.size)
    var i = 0
    while (i < items.size) {
        val current = items[i]
        if (!isOperationItem(current)) {
            result.add(ChatTimelineEntry.Single(current))
            i++
            continue
        }

        val start = i
        while (i < items.size && isOperationItem(items[i])) {
            i++
        }
        val groupItems = items.subList(start, i)
        val isTrailingGroup = i == items.size
        val isActiveGroup = isSessionActive && isTrailingGroup

        if (groupItems.size >= 2 || (!isActiveGroup && groupItems.first() is ChatItem.PlanCard)) {
            result.add(
                ChatTimelineEntry.OperationGroup(
                    groupId = "opgroup_${groupItems.first().id}",
                    items = groupItems.toList(),
                    isActive = isActiveGroup
                )
            )
        } else {
            result.add(ChatTimelineEntry.Single(groupItems.first()))
        }
    }
    return result
}

/**
 * Antigravity-style collapsible operation log card:
 * - While [group.isActive] is true: expanded live on the clean canvas without height-animation jank.
 * - Once completed ([group.isActive] == false): auto-collapsed into a quiet 1-line summary disclosure
 *   (e.g. `已完成 5 步操作（思考 · 4 次工具调用） ▸`), expandable smoothly via `tween(150)`.
 */
@Composable
fun OperationGroupCard(
    group: ChatTimelineEntry.OperationGroup,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    modifier: Modifier = Modifier
) {
    val agyColors = AgyTheme.colors
    val hasFailure = group.items.any { item ->
        item is ChatItem.ToolCallCard && isToolCallFailed(item.status)
    }
    val summaryText = formatOperationSummary(group.items, group.isActive, hasFailure)

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(
            width = 1.dp,
            color = if (hasFailure && !group.isActive) {
                MaterialTheme.colorScheme.error.copy(alpha = 0.35f)
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
        )
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpanded)
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when {
                    group.isActive -> CircularProgressIndicator(
                        modifier = Modifier.size(13.dp),
                        strokeWidth = 1.7.dp,
                        color = agyColors.running
                    )
                    hasFailure -> Icon(
                        imageVector = Icons.Filled.ErrorOutline,
                        contentDescription = "存在异常操作",
                        modifier = Modifier.size(15.dp),
                        tint = MaterialTheme.colorScheme.error
                    )
                    else -> Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = "操作已完成",
                        modifier = Modifier.size(15.dp),
                        tint = agyColors.online
                    )
                }

                Text(
                    text = summaryText,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (expanded || group.isActive) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                Icon(
                    imageVector = if (expanded) {
                        Icons.Filled.KeyboardArrowDown
                    } else {
                        Icons.Filled.ChevronRight
                    },
                    contentDescription = if (expanded) "收起操作记录" else "展开操作记录",
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (group.isActive) {
                if (expanded) {
                    OperationGroupBody(items = group.items, forceSettled = false)
                }
            } else {
                AnimatedVisibility(
                    visible = expanded,
                    enter = expandVertically(animationSpec = tween(durationMillis = 150)),
                    exit = shrinkVertically(animationSpec = tween(durationMillis = 120))
                ) {
                    OperationGroupBody(items = group.items, forceSettled = true)
                }
            }
        }
    }
}

@Composable
private fun OperationGroupBody(
    items: List<ChatItem>,
    forceSettled: Boolean
) {
    val lastThoughtIdx = items.indexOfLast { it is ChatItem.ThoughtBlock }
    Column(modifier = Modifier.fillMaxWidth()) {
        HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items.forEachIndexed { idx, item ->
                when (item) {
                    is ChatItem.ThoughtBlock -> ThoughtCard(
                        item = item,
                        forceSettled = forceSettled || idx < items.lastIndex
                    )
                    is ChatItem.PlanCard -> PlanCard(item = item)
                    is ChatItem.ToolCallCard -> ToolCallCard(
                        item = item,
                        forceSettled = forceSettled || (lastThoughtIdx >= 0 && idx < lastThoughtIdx)
                    )
                    else -> Unit
                }
            }
        }
    }
}

private fun formatOperationSummary(
    items: List<ChatItem>,
    isActive: Boolean,
    hasFailure: Boolean
): String {
    if (items.size == 1 && items.first() is ChatItem.PlanCard) {
        val plan = items.first() as ChatItem.PlanCard
        val total = plan.steps.size
        val done = plan.steps.count { step ->
            val s = step.status.trim().lowercase()
            s == "completed" || s == "done" || s == "finished" || s == "success"
        }
        return if (total > 0) "已完成执行计划（$done/$total）" else "已完成执行计划"
    }

    val thoughtCount = items.count { it is ChatItem.ThoughtBlock }
    val toolCount = items.count { it is ChatItem.ToolCallCard }
    val planCount = items.count { it is ChatItem.PlanCard }
    val totalSteps = items.size

    val breakdown = buildList {
        when {
            thoughtCount == 1 -> add("思考")
            thoughtCount > 1 -> add("${thoughtCount} 段思考")
        }
        if (toolCount > 0) add("${toolCount} 次工具调用")
        if (planCount > 0) add("执行计划")
    }

    val prefix = when {
        isActive -> "正在执行 $totalSteps 步操作"
        hasFailure -> "已执行 $totalSteps 步操作 · 含异常"
        else -> "已完成 $totalSteps 步操作"
    }
    return if (breakdown.isNotEmpty()) {
        "$prefix（${breakdown.joinToString(" · ")}）"
    } else {
        prefix
    }
}

private fun isToolCallFailed(status: String): Boolean = isToolCallFailedStatus(status)
