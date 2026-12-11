package com.agymobile.ui.components

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agymobile.model.AgentActivity
import com.agymobile.model.ChatItem
import com.agymobile.state.ChildInspectorState
import com.agymobile.ui.theme.AgyTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Read-only in-panel transcript of a child Subagent / Swarm worker session.
 * Reuses the main chat's rendering building blocks (Markdown, tool/thought/plan cards, operation
 * groups) without composer, rewind, fork or edit actions.
 */
@Composable
internal fun ChildTranscriptPage(
    inspector: ChildInspectorState,
    activity: AgentActivity?,
    isRunning: Boolean,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onLinkClick: (String) -> Unit
) {
    val agyColors = AgyTheme.colors
    val clipboard = LocalClipboardManager.current
    val haptics = LocalHapticFeedback.current
    var copiedLatest by remember(inspector.sessionId) { mutableStateOf(false) }

    if (copiedLatest) {
        LaunchedEffect(Unit) {
            delay(1600)
            copiedLatest = false
        }
    }

    val latestAssistantReply = remember(inspector.items) {
        inspector.items
            .asReversed()
            .firstOrNull { it is ChatItem.AgentMessage && it.text.isNotBlank() }
            ?.let { (it as ChatItem.AgentMessage).text.trim() }
            .orEmpty()
    }
    val member = remember(activity, inspector.sessionId) {
        activity?.swarm?.members?.firstOrNull { it.conversationId.trim() == inspector.sessionId }
    }
    val subagent = remember(activity, inspector.sessionId) {
        activity?.subagents?.firstOrNull { it.id.trim() == inspector.sessionId }
    }

    val headerTitle = when {
        member != null -> "@${member.name.ifBlank { inspector.title }}"
        else -> inspector.title
    }
    val rawState = member?.state ?: subagent?.status ?: ""
    val (dotColor, statusLabel) = childStatusVisual(
        isRunning = isRunning,
        rawState = rawState,
        runningColor = agyColors.running,
        doneColor = agyColors.online,
        warnColor = agyColors.warning,
        idleColor = agyColors.offline,
        errorColor = MaterialTheme.colorScheme.error
    )
    val metaParts = buildList {
        val role = inspector.role.ifBlank { member?.role ?: subagent?.typeName.orEmpty() }
        if (role.isNotBlank() && role != headerTitle.removePrefix("@")) add(role)
        add(statusLabel)
        val model = member?.model ?: subagent?.model.orEmpty()
        if (model.isNotBlank()) add(model)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Header: back · @name / role · status · refresh
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, end = 12.dp, top = 2.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(40.dp)) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "返回成员列表",
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    StatusDot(color = dotColor, pulsing = isRunning)
                    Text(
                        text = headerTitle,
                        style = if (member != null) {
                            AgyTheme.codeTypography.filePath.copy(fontWeight = FontWeight.SemiBold)
                        } else {
                            MaterialTheme.typography.titleMedium
                        },
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = metaParts.joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (latestAssistantReply.isNotEmpty()) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            clipboard.setText(AnnotatedString(latestAssistantReply))
                            copiedLatest = true
                        }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = if (copiedLatest) Icons.Filled.Check else Icons.Filled.ContentCopy,
                            contentDescription = "复制最新回复",
                            modifier = Modifier.size(13.dp),
                            tint = if (copiedLatest) agyColors.online else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = if (copiedLatest) "已复制" else "复制回复",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (copiedLatest) agyColors.online else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            IconButton(
                onClick = onRefresh,
                enabled = !inspector.isLoading,
                modifier = Modifier.size(36.dp)
            ) {
                if (inspector.isLoading) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 1.8.dp)
                } else {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = "刷新会话记录",
                        modifier = Modifier.size(19.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            val items = inspector.items
            when {
                items.isEmpty() && inspector.error != null -> TranscriptErrorState(
                    message = inspector.error,
                    onRetry = onRefresh,
                    modifier = Modifier.align(Alignment.Center)
                )
                items.isEmpty() && inspector.isLoading -> Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                    Text(
                        text = "正在加载会话记录…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                items.isEmpty() -> Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "暂无会话记录",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = if (isRunning) "该成员正在工作，新的输出会实时出现在这里。" else "该成员还没有产生可显示的对话内容。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                else -> TranscriptTimeline(
                    sessionKey = "${inspector.serverId}::${inspector.sessionId}",
                    items = items,
                    isRunning = isRunning,
                    error = inspector.error,
                    onRetry = onRefresh,
                    onLinkClick = onLinkClick
                )
            }
        }
    }
}

@Composable
private fun TranscriptTimeline(
    sessionKey: String,
    items: List<ChatItem>,
    isRunning: Boolean,
    error: String?,
    onRetry: () -> Unit,
    onLinkClick: (String) -> Unit
) {
    val entries = remember(items, isRunning) {
        buildChatTimelineEntries(items, isSessionActive = isRunning)
    }
    val groupExpandOverrides = remember(sessionKey) { mutableStateMapOf<String, Boolean>() }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val headerCount = if (error != null) 1 else 0

    val isNearBottom by remember {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            if (total == 0) return@derivedStateOf true
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            lastVisible >= total - 2
        }
    }

    // Jump to the latest output when first opened, then follow only while near the bottom.
    var didInitialScroll by remember(sessionKey) { mutableStateOf(false) }
    val lastSignature = items.lastOrNull()?.let { item ->
        when (item) {
            is ChatItem.AgentMessage -> "${item.id}:${item.text.length}"
            is ChatItem.ThoughtBlock -> "${item.id}:${item.text.length}"
            is ChatItem.ToolCallCard -> "${item.id}:${item.status}:${item.output.length}"
            else -> item.id
        }
    }
    LaunchedEffect(sessionKey, entries.size, lastSignature) {
        if (entries.isEmpty()) return@LaunchedEffect
        if (!didInitialScroll) {
            listState.scrollToItem(entries.size + headerCount)
            didInitialScroll = true
        } else if (isNearBottom) {
            listState.scrollToItem(entries.size + headerCount)
        }
    }

    val lastActiveBoundary = remember(entries) {
        entries.indexOfLast { entry ->
            entry is ChatTimelineEntry.Single &&
                (entry.item is ChatItem.AgentMessage || entry.item is ChatItem.UserMessage)
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (error != null) {
                item(key = "transcript_error", contentType = "transcript_error") {
                    TranscriptErrorBanner(message = error, onRetry = onRetry)
                }
            }
            itemsIndexed(
                items = entries,
                key = { _, entry -> entry.stableKey },
                contentType = { _, entry -> entry.contentType }
            ) { index, entry ->
                when (entry) {
                    is ChatTimelineEntry.Single -> ReadOnlyTimelineItem(
                        item = entry.item,
                        forceSettled = !isRunning || index < lastActiveBoundary,
                        onLinkClick = onLinkClick
                    )
                    is ChatTimelineEntry.OperationGroup -> {
                        val expanded = groupExpandOverrides[entry.groupId] ?: entry.isActive
                        OperationGroupCard(
                            group = entry,
                            expanded = expanded,
                            onToggleExpanded = { groupExpandOverrides[entry.groupId] = !expanded }
                        )
                    }
                }
            }
            item(key = "transcript_bottom_pad", contentType = "spacer") {
                Spacer(modifier = Modifier.height(8.dp))
            }
        }

        if (!isNearBottom && entries.size > 2) {
            SmallFloatingActionButton(
                onClick = { scope.launch { listState.scrollToItem(entries.size + headerCount) } },
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
                shape = CircleShape,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 16.dp, bottom = 12.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.KeyboardArrowDown,
                    contentDescription = "跳至最新",
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
private fun ReadOnlyTimelineItem(
    item: ChatItem,
    forceSettled: Boolean,
    onLinkClick: (String) -> Unit
) {
    when (item) {
        is ChatItem.UserMessage -> ReadOnlyUserBubble(item)
        is ChatItem.AgentMessage -> MarkdownRenderer(
            markdown = item.text,
            isStreaming = item.isStreaming && !forceSettled,
            onLinkClick = onLinkClick,
            modifier = Modifier.fillMaxWidth()
        )
        is ChatItem.ThoughtBlock -> ThoughtCard(item = item, forceSettled = forceSettled)
        is ChatItem.PlanCard -> PlanCard(item = item)
        is ChatItem.ToolCallCard -> ToolCallCard(item = item, forceSettled = forceSettled)
        is ChatItem.DiffSnippet -> Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = item.path.ifBlank { "变更 Diff" },
                    style = AgyTheme.codeTypography.filePath,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp)
                )
                UnifiedDiffPreview(
                    unifiedDiff = item.unifiedDiff,
                    maxHeight = 200.dp,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                )
            }
        }
        is ChatItem.ErrorNotice -> Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.errorContainer)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.ErrorOutline,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.error
            )
            Text(
                text = listOf(item.errorCode, item.message).filter { it.isNotBlank() }.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
        }
        is ChatItem.SystemNotice -> Text(
            text = item.message,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp)
        )
    }
}

@Composable
private fun ReadOnlyUserBubble(item: ChatItem.UserMessage) {
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val bubbleMaxWidth = remember(screenWidthDp) { (screenWidthDp * 0.82f).dp }
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.End
    ) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = AgyTheme.colors.userBubble,
            modifier = Modifier.widthIn(max = bubbleMaxWidth)
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (item.text.isNotBlank()) {
                    SelectionContainer {
                        Text(
                            text = item.text,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
                if (item.attachments.isNotEmpty()) {
                    Text(
                        text = "${item.attachments.size} 个附件",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun TranscriptErrorState(
    message: String,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = Icons.Filled.ErrorOutline,
            contentDescription = null,
            modifier = Modifier.size(26.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
        )
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        TextButton(onClick = onRetry) {
            Text(text = "重试", style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun TranscriptErrorBanner(message: String, onRetry: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onRetry) {
                Text(text = "重试", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun StatusDot(color: Color, pulsing: Boolean) {
    val alpha = if (pulsing) {
        val transition = rememberInfiniteTransition(label = "child_dot_pulse")
        val animated by transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 900),
                repeatMode = RepeatMode.Reverse
            ),
            label = "child_dot_alpha"
        )
        animated
    } else {
        1f
    }
    Box(
        modifier = Modifier
            .size(8.dp)
            .alpha(alpha)
            .clip(CircleShape)
            .background(color)
    )
}

private fun childStatusVisual(
    isRunning: Boolean,
    rawState: String,
    runningColor: Color,
    doneColor: Color,
    warnColor: Color,
    idleColor: Color,
    errorColor: Color
): Pair<Color, String> {
    if (isRunning) return runningColor to "工作中"
    return when (rawState.trim().lowercase()) {
        "completed", "done", "success" -> doneColor to "已完成"
        "waiting" -> doneColor to "等待中"
        "failed", "error" -> errorColor to "失败"
        "stopped" -> warnColor to "已停止"
        "killed", "cancelled" -> idleColor to "已终止"
        "" -> idleColor to "空闲"
        else -> idleColor to rawState
    }
}
