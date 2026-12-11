package com.agymobile.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agymobile.model.AgentActivity
import com.agymobile.model.SessionSummary
import com.agymobile.model.SubagentInfo
import com.agymobile.model.SwarmBoardMessage
import com.agymobile.model.SwarmMember
import com.agymobile.model.SwarmState
import com.agymobile.model.SwarmThread
import com.agymobile.state.ChildInspectorState
import com.agymobile.ui.theme.AgyTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class AgentPanelTab {
    OVERVIEW,
    BOARD
}

/**
 * Sleek minimalist pill shown in ChatScreen's quiet meta strip ONLY when the active session
 * has subagents or a Swarm. Keeps single-agent chats 100% uncluttered.
 */
@Composable
fun AgentActivityChip(
    activity: AgentActivity?,
    session: SessionSummary?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isSessionActive = session?.isActive == true
    val effectiveActivity = if (isSessionActive) activity else activity?.reconciledForIdle()

    val hasSwarm = effectiveActivity?.hasSwarm == true || session?.hasSwarm == true
    val subagentCount = maxOf(effectiveActivity?.subagents?.size ?: 0, session?.subagentCount ?: 0)
    if (!hasSwarm && subagentCount == 0) return

    val swarmWorking = if (isSessionActive) {
        effectiveActivity?.swarm?.workingCount ?: (session?.effectiveSwarmWorkingCount ?: 0)
    } else {
        0
    }
    val swarmMembers = effectiveActivity?.swarm?.activeMemberCount ?: (session?.swarmMemberCount ?: 0)
    val runningSubagents = if (isSessionActive) {
        effectiveActivity?.runningSubagentCount ?: (session?.effectiveRunningSubagentCount ?: 0)
    } else {
        0
    }
    val isActiveNow = isSessionActive && (swarmWorking > 0 || runningSubagents > 0)

    val label = when {
        hasSwarm && swarmWorking > 0 -> "Swarm · $swarmWorking 工作中"
        hasSwarm && swarmMembers > 0 -> "Swarm · $swarmMembers 成员"
        hasSwarm -> "Swarm"
        runningSubagents > 0 -> "$runningSubagents 子代理运行"
        else -> "$subagentCount 个子代理"
    }

    val agyColors = AgyTheme.colors
    val dotAlpha = if (isActiveNow) {
        val transition = rememberInfiniteTransition(label = "agent_dot_pulse")
        val animated by transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 900),
                repeatMode = RepeatMode.Reverse
            ),
            label = "agent_dot_alpha"
        )
        animated
    } else {
        1f
    }

    Surface(
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(
            width = 1.dp,
            color = if (isActiveNow) {
                agyColors.running.copy(alpha = 0.45f)
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
        ),
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .alpha(dotAlpha)
                    .clip(CircleShape)
                    .background(
                        if (isActiveNow) {
                            agyColors.running
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                        }
                    )
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontWeight = if (isActiveNow) FontWeight.SemiBold else FontWeight.Medium
                ),
                color = if (isActiveNow) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Icon(
                imageVector = Icons.Filled.ChevronRight,
                contentDescription = "查看子代理与 Swarm 面板",
                modifier = Modifier.size(13.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * Monochrome minimalist ModalBottomSheet (~85% height) displaying:
 * - Tab 1: Overview (Swarm title/goal, threads, member roster, and subagent tracker)
 * - Tab 2: Swarm Board (#seq-ordered live message feed with @mention highlight & jump-to-latest)
 * - In-sheet transcript page: tapping a member / subagent shows its conversation read-only right
 *   here (the main chat stays on the parent session; back returns to the roster).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentSwarmPanelSheet(
    activity: AgentActivity?,
    isLoading: Boolean,
    isSessionRunning: Boolean = false,
    activeSessionId: String? = null,
    childInspector: ChildInspectorState? = null,
    isChildInspectorRunning: Boolean = false,
    onInspectChild: (childSessionId: String, displayName: String, role: String) -> Unit = { _, _, _ -> },
    onCloseChildInspector: () -> Unit = {},
    onRefreshChildInspector: () -> Unit = {},
    onLinkClick: (String) -> Unit = {},
    onRefresh: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var selectedTab by rememberSaveable { mutableStateOf(AgentPanelTab.OVERVIEW) }

    val effectiveActivity = if (isSessionRunning) activity else activity?.reconciledForIdle()
    val swarm = effectiveActivity?.swarm
    val subagents = effectiveActivity?.subagents.orEmpty()
    val messages = swarm?.messages.orEmpty()

    val headerTitle = swarm?.title?.ifBlank { null } ?: "子代理与 Swarm"
    val headerSubtitle = buildList {
        if (swarm != null && (swarm.members.isNotEmpty() || swarm.active)) {
            if (isSessionRunning && swarm.workingCount > 0) {
                add("${swarm.workingCount} 工作中")
            }
            val displayMemberCount = if (swarm.activeMemberCount > 0) {
                swarm.activeMemberCount
            } else {
                swarm.members.size
            }
            if (displayMemberCount > 0) {
                add("$displayMemberCount 成员")
            }
            if (swarm.boardHead > 0) add("#${swarm.boardHead}")
        }
        if (subagents.isNotEmpty()) {
            add("${subagents.size} 个子代理")
        }
    }.joinToString(" · ")

    ModalBottomSheet(
        onDismissRequest = {
            onCloseChildInspector()
            onDismiss()
        },
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        // System back inside the sheet returns to the roster before dismissing the panel.
        BackHandler(enabled = childInspector != null) {
            onCloseChildInspector()
        }

        if (childInspector != null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.85f)
                    .navigationBarsPadding()
            ) {
                ChildTranscriptPage(
                    inspector = childInspector,
                    activity = effectiveActivity,
                    isRunning = isChildInspectorRunning,
                    onBack = onCloseChildInspector,
                    onRefresh = onRefreshChildInspector,
                    onLinkClick = onLinkClick
                )
            }
            return@ModalBottomSheet
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.85f)
                .navigationBarsPadding()
        ) {
            // Header row + refresh
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = headerTitle,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (headerSubtitle.isNotBlank()) {
                        Text(
                            text = headerSubtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                IconButton(
                    onClick = onRefresh,
                    enabled = !isLoading,
                    modifier = Modifier.size(36.dp)
                ) {
                    if (isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 1.8.dp
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "刷新状态",
                            modifier = Modifier.size(19.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // 2-pill segmented switcher
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.Start
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Row(
                        modifier = Modifier.padding(2.dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        PanelSegmentPill(
                            label = "成员与子代理",
                            selected = selectedTab == AgentPanelTab.OVERVIEW,
                            onClick = { selectedTab = AgentPanelTab.OVERVIEW }
                        )
                        PanelSegmentPill(
                            label = if (messages.isNotEmpty()) {
                                "Swarm 留言板 (${messages.size})"
                            } else {
                                "Swarm 留言板"
                            },
                            selected = selectedTab == AgentPanelTab.BOARD,
                            onClick = { selectedTab = AgentPanelTab.BOARD }
                        )
                    }
                }
            }

            HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)

            // Tab body
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                when (selectedTab) {
                    AgentPanelTab.OVERVIEW -> AgentOverviewTab(
                        swarm = swarm,
                        subagents = subagents,
                        activeSessionId = activeSessionId,
                        onOpenSubagentSession = onInspectChild
                    )
                    AgentPanelTab.BOARD -> SwarmBoardTab(
                        messages = messages
                    )
                }
            }
        }
    }
}

@Composable
private fun PanelSegmentPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (selected) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceContainer,
        border = if (selected) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null,
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            ),
            color = if (selected) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 6.dp)
        )
    }
}

private enum class SwarmMemberStatusFilter(val label: String) {
    ALL("全部"),
    RUNNING("运行中"),
    WAITING("等待"),
    TERMINATED("已终止")
}

private fun matchesSwarmMemberFilter(member: SwarmMember, filter: SwarmMemberStatusFilter): Boolean {
    if (filter == SwarmMemberStatusFilter.ALL) return true
    val normalized = member.state.trim().lowercase()
    return when (filter) {
        SwarmMemberStatusFilter.ALL -> true
        SwarmMemberStatusFilter.RUNNING -> normalized == "working" || normalized == "running" || normalized == "in_progress"
        SwarmMemberStatusFilter.WAITING -> normalized == "waiting" || normalized == "idle" || normalized == "completed" || normalized == "done" || normalized == "success"
        SwarmMemberStatusFilter.TERMINATED -> normalized == "killed" || normalized == "cancelled" || normalized == "canceled" || normalized == "stopped"
    }
}

@Composable
private fun AgentOverviewTab(
    swarm: SwarmState?,
    subagents: List<SubagentInfo>,
    activeSessionId: String?,
    onOpenSubagentSession: (childSessionId: String, displayName: String, role: String) -> Unit
) {
    var memberFilter by rememberSaveable { mutableStateOf(SwarmMemberStatusFilter.ALL) }
    val latestReplyByAgent = remember(swarm?.messages) {
        buildMap<String, String> {
            swarm?.messages.orEmpty().forEach { msg ->
                val cleanAgent = msg.agent.trim().lowercase()
                val cleanText = msg.text.trim()
                if (cleanAgent.isNotEmpty() && cleanText.isNotEmpty()) {
                    put(cleanAgent, cleanText)
                }
            }
        }
    }
    val hasSwarmDetails = swarm != null && (
        swarm.goalTitle.isNotBlank() ||
            swarm.goalLine.isNotBlank() ||
            swarm.threads.isNotEmpty() ||
            swarm.members.isNotEmpty()
        )

    if (!hasSwarmDetails && subagents.isEmpty()) {
        EmptyAgentPanelState(
            icon = Icons.Filled.Hub,
            title = "暂无活跃子代理或 Swarm 成员",
            subtitle = "当 Agent 委派子代理或组建 Swarm 协作团队时，这里会实时展示成员与任务进度。"
        )
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Swarm goal summary
        if (swarm != null && (swarm.goalTitle.isNotBlank() || swarm.goalLine.isNotBlank())) {
            item(key = "swarm_goal", contentType = "swarm_goal") {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "协作目标",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (swarm.goalTitle.isNotBlank()) {
                            Text(
                                text = swarm.goalTitle,
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        if (swarm.goalLine.isNotBlank()) {
                            Text(
                                text = swarm.goalLine,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        // Swarm work threads
        if (swarm != null && swarm.threads.isNotEmpty()) {
            item(key = "hdr_threads", contentType = "section_header") {
                Text(
                    text = "任务脉络（${swarm.threads.size}）",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            itemsIndexed(
                items = swarm.threads,
                key = { idx, t -> "thread_${idx}_${t.id.ifBlank { t.title }}" },
                contentType = { _, _ -> "swarm_thread" }
            ) { _, thread ->
                SwarmThreadCard(thread = thread)
            }
        }

        // Swarm member roster
        if (swarm != null && swarm.members.isNotEmpty()) {
            val runningCount = swarm.members.count { matchesSwarmMemberFilter(it, SwarmMemberStatusFilter.RUNNING) }
            val waitingCount = swarm.members.count { matchesSwarmMemberFilter(it, SwarmMemberStatusFilter.WAITING) }
            val terminatedCount = swarm.members.count { matchesSwarmMemberFilter(it, SwarmMemberStatusFilter.TERMINATED) }
            val filteredMembers = swarm.members.filter { matchesSwarmMemberFilter(it, memberFilter) }

            item(key = "hdr_members", contentType = "section_header") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Swarm 成员（${swarm.members.size}）",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val filters = listOf(
                            SwarmMemberStatusFilter.ALL to swarm.members.size,
                            SwarmMemberStatusFilter.RUNNING to runningCount,
                            SwarmMemberStatusFilter.WAITING to waitingCount,
                            SwarmMemberStatusFilter.TERMINATED to terminatedCount
                        )
                        filters.forEach { (filterOption, count) ->
                            val selected = memberFilter == filterOption
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = if (selected) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerLow
                                },
                                border = BorderStroke(
                                    width = 1.dp,
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.onSurface
                                    } else {
                                        MaterialTheme.colorScheme.outlineVariant
                                    }
                                ),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .clickable { memberFilter = filterOption }
                            ) {
                                Text(
                                    text = "${filterOption.label} $count",
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                    ),
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.surface
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                }
            }
            if (filteredMembers.isEmpty()) {
                item(key = "empty_filtered_members", contentType = "empty_hint") {
                    Text(
                        text = "当前状态下暂无 Swarm 成员。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                }
            } else {
                itemsIndexed(
                    items = filteredMembers,
                    key = { idx, m -> "member_${idx}_${m.name}_${m.conversationId.trim()}" },
                    contentType = { _, _ -> "swarm_member" }
                ) { _, member ->
                    val cleanConversationId = member.conversationId.trim()
                    val isCurrentSession = !activeSessionId.isNullOrBlank() &&
                        cleanConversationId == activeSessionId.trim()
                    val displayName = member.name.ifBlank { member.role.ifBlank { "Swarm 成员" } }
                    val role = member.role.ifBlank { member.name }
                    val latestReply = latestReplyByAgent[member.name.trim().lowercase()]
                    SwarmMemberCard(
                        member = member,
                        latestReplyText = latestReply,
                        isCurrentSession = isCurrentSession,
                        onOpenSession = if (cleanConversationId.isNotBlank() && !isCurrentSession) {
                            { onOpenSubagentSession(cleanConversationId, displayName, role) }
                        } else {
                            null
                        }
                    )
                }
            }
        }

        // Subagents tracker
        if (subagents.isNotEmpty()) {
            item(key = "hdr_subagents", contentType = "section_header") {
                Text(
                    text = "子代理（${subagents.size}）",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            items(
                items = subagents,
                key = { sub -> "sub_${sub.stableKey}" },
                contentType = { "subagent_card" }
            ) { subagent ->
                val isCurrentSession = !activeSessionId.isNullOrBlank() &&
                    subagent.id == activeSessionId
                val displayName = subagent.role.ifBlank { subagent.typeName.ifBlank { "子代理" } }
                val role = subagent.role.ifBlank { subagent.typeName }
                SubagentItemCard(
                    subagent = subagent,
                    isCurrentSession = isCurrentSession,
                    onOpenSession = if (subagent.id.isNotBlank() && !isCurrentSession) {
                        { onOpenSubagentSession(subagent.id, displayName, role) }
                    } else {
                        null
                    }
                )
            }
        }

        item(key = "overview_bottom_pad", contentType = "spacer") {
            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@Composable
private fun SwarmThreadCard(thread: SwarmThread) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = thread.title.ifBlank { thread.id },
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (thread.goal.isNotBlank()) {
                Text(
                    text = thread.goal,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (thread.tasks.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    thread.tasks.forEach { task ->
                        Text(
                            text = "• $task",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SwarmMemberCard(
    member: SwarmMember,
    latestReplyText: String?,
    isCurrentSession: Boolean,
    onOpenSession: (() -> Unit)?
) {
    val agyColors = AgyTheme.colors
    val normalized = member.state.trim().lowercase()
    val (dotColor, stateLabel) = when (normalized) {
        "working" -> agyColors.running to "工作中"
        "waiting" -> agyColors.online to "等待中"
        "completed", "done", "success" -> agyColors.online to "已完成"
        "stopped" -> agyColors.warning to "已停止"
        "killed", "cancelled", "canceled" -> agyColors.offline to "已终止"
        else -> agyColors.offline to member.state.ifBlank { "未知" }
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = onOpenSession != null) { onOpenSession?.invoke() }
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                )
                Text(
                    text = member.name.ifBlank { "member" },
                    style = AgyTheme.codeTypography.filePath.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (member.lastPostSeq > 0) {
                    Text(
                        text = "#${member.lastPostSeq}",
                        style = AgyTheme.codeTypography.badgeMono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = stateLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = dotColor
                )
            }

            val metaParts = buildList {
                if (member.role.isNotBlank() && member.role != member.name) add(member.role)
                if (member.model.isNotBlank()) add(member.model)
                if (member.lastPostTime.isNotBlank()) add(member.lastPostTime)
            }
            if (metaParts.isNotEmpty()) {
                Text(
                    text = metaParts.joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (member.task.isNotBlank()) {
                Text(
                    text = member.task,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
            ) {
                if (!latestReplyText.isNullOrBlank()) {
                    CopyLatestReplyPill(text = latestReplyText)
                }
                when {
                    onOpenSession != null -> OpenSessionActionPill(onClick = onOpenSession)
                    isCurrentSession -> Text(
                        text = "当前会话",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    else -> Text(
                        text = "历史记录未含会话 ID",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
                    )
                }
            }
        }
    }
}

@Composable
private fun SubagentItemCard(
    subagent: SubagentInfo,
    isCurrentSession: Boolean,
    onOpenSession: (() -> Unit)?
) {
    val agyColors = AgyTheme.colors
    var expanded by rememberSaveable(subagent.stableKey) { mutableStateOf(false) }
    val normalized = subagent.status.trim().lowercase()

    val (dotColor, statusLabel) = when (normalized) {
        "running", "working", "in_progress" -> agyColors.running to "运行中"
        "completed", "done", "success" -> agyColors.online to "已完成"
        "failed", "error" -> MaterialTheme.colorScheme.error to "失败"
        "killed", "cancelled" -> agyColors.offline to "已终止"
        else -> agyColors.offline to subagent.status.ifBlank { "未知" }
    }

    val hasExpandable = subagent.prompt.length > 90 || subagent.lastUpdate.isNotBlank()

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = hasExpandable || onOpenSession != null) {
                if (hasExpandable) {
                    expanded = !expanded
                } else {
                    onOpenSession?.invoke()
                }
            }
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                )
                Text(
                    text = subagent.role.ifBlank { subagent.typeName.ifBlank { "Subagent" } },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = dotColor
                )
                if (hasExpandable) {
                    Icon(
                        imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        contentDescription = if (expanded) "收起" else "展开",
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            val meta = buildList {
                if (subagent.typeName.isNotBlank() && subagent.typeName != subagent.role) add(subagent.typeName)
                if (subagent.model.isNotBlank()) add(subagent.model)
                if (subagent.updatedAt.isNotBlank()) add(subagent.updatedAt)
            }
            if (meta.isNotEmpty()) {
                Text(
                    text = meta.joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (subagent.prompt.isNotBlank()) {
                Text(
                    text = subagent.prompt,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (expanded && subagent.lastUpdate.isNotBlank()) {
                HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
                Text(
                    text = "最新进展",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = subagent.lastUpdate,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
            ) {
                if (subagent.lastUpdate.isNotBlank()) {
                    CopyLatestReplyPill(text = subagent.lastUpdate.trim())
                }
                when {
                    onOpenSession != null -> OpenSessionActionPill(onClick = onOpenSession)
                    isCurrentSession -> Text(
                        text = "当前会话",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    else -> Text(
                        text = "历史记录未含会话 ID",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
                    )
                }
            }
        }
    }
}

@Composable
private fun CopyLatestReplyPill(text: String) {
    val agyColors = AgyTheme.colors
    val clipboard = LocalClipboardManager.current
    val haptics = LocalHapticFeedback.current
    var copied by remember(text) { mutableStateOf(false) }

    if (copied) {
        LaunchedEffect(Unit) {
            delay(1600)
            copied = false
        }
    }

    Surface(
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .clickable {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                clipboard.setText(AnnotatedString(text))
                copied = true
            }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = if (copied) Icons.Filled.Check else Icons.Filled.ContentCopy,
                contentDescription = "复制最新回复",
                modifier = Modifier.size(13.dp),
                tint = if (copied) agyColors.online else MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = if (copied) "已复制" else "复制最新回复",
                style = MaterialTheme.typography.labelSmall,
                color = if (copied) agyColors.online else MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun OpenSessionActionPill(onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = "查看对话",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface
            )
            Icon(
                imageVector = Icons.Filled.ChevronRight,
                contentDescription = "在面板中查看子代理对话",
                modifier = Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SwarmBoardTab(
    messages: List<SwarmBoardMessage>
) {
    if (messages.isEmpty()) {
        EmptyAgentPanelState(
            icon = Icons.Filled.Forum,
            title = "暂无 Swarm 留言板记录",
            subtitle = "成员在公共留言板发布任务分配、问题同步或 [done] 结论后将按 #seq 顺序实时显示。"
        )
        return
    }

    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val isNearBottom by remember {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            if (total == 0) return@derivedStateOf true
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            lastVisible >= total - 2
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            itemsIndexed(
                items = messages,
                key = { idx, msg -> "board_${idx}_${msg.seq}_${msg.agent}_${msg.time}" },
                contentType = { _, _ -> "board_msg" }
            ) { _, msg ->
                SwarmBoardMessageCard(message = msg)
            }
            item(key = "board_bottom_pad", contentType = "spacer") {
                Spacer(modifier = Modifier.height(16.dp))
            }
        }

        if (!isNearBottom && messages.size > 3) {
            SmallFloatingActionButton(
                onClick = {
                    scope.launch {
                        listState.scrollToItem(messages.size)
                    }
                },
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
                shape = CircleShape,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 18.dp, bottom = 14.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.KeyboardArrowDown,
                    contentDescription = "跳至最新留言",
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

private val mentionRegex = Regex("""@[a-zA-Z0-9_-]+""")

@Composable
private fun SwarmBoardMessageCard(message: SwarmBoardMessage) {
    val agyColors = AgyTheme.colors
    var expanded by rememberSaveable(message.seq, message.agent) { mutableStateOf(false) }
    val isBrief = message.kind.equals("brief", ignoreCase = true)
    val isDone = message.text.contains("[done]", ignoreCase = true)
    val isLong = message.text.length > 260 || message.text.count { it == '\n' } >= 5

    val mentionColor = agyColors.link
    val formattedText = remember(message.text, mentionColor) {
        highlightMentions(message.text, mentionColor)
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = isLong) { expanded = !expanded }
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Header: #seq pill + agent name + kind/done tag + time
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (message.seq > 0) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh
                    ) {
                        Text(
                            text = "#${message.seq}",
                            style = AgyTheme.codeTypography.badgeMono,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }

                Text(
                    text = message.agent.ifBlank { "agent" },
                    style = AgyTheme.codeTypography.filePath.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 120.dp)
                )

                if (isBrief) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh
                    ) {
                        Text(
                            text = "brief",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                        )
                    }
                }

                if (isDone) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = agyColors.diffAddBackground
                    ) {
                        Text(
                            text = "done",
                            style = MaterialTheme.typography.labelSmall,
                            color = agyColors.diffAddText,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.weight(1f))

                if (message.time.isNotBlank()) {
                    Text(
                        text = message.time.substringAfter(' ').ifBlank { message.time },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Text(
                text = formattedText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = if (expanded) Int.MAX_VALUE else 6,
                overflow = TextOverflow.Ellipsis
            )

            if (isLong) {
                Text(
                    text = if (expanded) "收起" else "展开全文",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

private fun highlightMentions(text: String, mentionColor: Color): AnnotatedString = buildAnnotatedString {
    append(text)
    for (match in mentionRegex.findAll(text)) {
        addStyle(
            style = SpanStyle(
                color = mentionColor,
                fontWeight = FontWeight.SemiBold
            ),
            start = match.range.first,
            end = match.range.last + 1
        )
    }
}

@Composable
private fun EmptyAgentPanelState(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(30.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
        )
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
