package com.agymobile.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.agymobile.model.AttachmentSummary
import com.agymobile.model.AttachmentUploadState
import com.agymobile.model.ChatItem
import com.agymobile.model.PendingAttachment
import com.agymobile.model.PendingPermission
import com.agymobile.model.ProjectSummary
import com.agymobile.model.PromptMode
import com.agymobile.model.QueuedPromptItem
import com.agymobile.model.SessionConfigOptions
import com.agymobile.model.SessionSummary
import com.agymobile.model.SlashCommandItem
import com.agymobile.model.SlashCommandMatcher
import com.agymobile.state.AgyUiState
import com.agymobile.state.PROJECT_FILTER_NONE
import com.agymobile.state.WorkspaceTab
import com.agymobile.ui.components.AgentActivityChip
import com.agymobile.ui.components.ChatTimelineEntry
import com.agymobile.ui.components.ComposerPlusMenuPage
import com.agymobile.ui.components.ComposerPlusMenuPopup
import com.agymobile.ui.components.ContextUsageChip
import com.agymobile.ui.components.MarkdownRenderer
import com.agymobile.ui.components.OperationGroupCard
import com.agymobile.ui.components.PermissionApprovalBanner
import com.agymobile.ui.components.PlanCard
import com.agymobile.ui.components.SlashCommandPopover
import com.agymobile.ui.components.ThoughtCard
import com.agymobile.ui.components.ToolCallCard
import com.agymobile.ui.components.UnifiedDiffPreview
import com.agymobile.ui.components.buildChatTimelineEntries
import com.agymobile.ui.theme.AgyTheme
import java.io.File
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun ChatScreen(
    uiState: AgyUiState,
    onUpdateSessionConfig: (model: String?, thinkingLevel: String?, mode: String?) -> Unit,
    onRefreshSessionConfig: () -> Unit,
    onSelectTab: (WorkspaceTab) -> Unit,
    onOpenContextUsageSheet: () -> Unit,
    onOpenAgentActivitySheet: () -> Unit,
    onOpenQuotaSheet: () -> Unit = {},
    onAttachmentClick: (AttachmentSummary) -> Unit,
    onPendingAttachmentClick: (PendingAttachment) -> Unit,
    onConsumeRollbackText: () -> Unit,
    onStageAttachmentUri: (String) -> Unit,
    onRemoveStagedAttachment: (String) -> Unit,
    onSendPrompt: (text: String, mode: String) -> Unit,
    onInterruptAndSend: (text: String) -> Unit,
    onCancelQueuedPrompt: (queueId: String) -> Unit,
    onInterruptQueuedPrompt: (QueuedPromptItem) -> Unit,
    onCancelTurn: () -> Unit,
    onOpenPermissionSheet: (PendingPermission) -> Unit,
    onQuickRespondPermission: (reqId: String, optionId: String) -> Unit,
    onInspectDiffPath: (String) -> Unit,
    onSelectDraftProject: (String?) -> Unit = {},
    onOpenNewSessionDialog: () -> Unit,
    onOpenDrawer: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeSession = uiState.activeSession
    val sessionKey = "${uiState.activeServerId.orEmpty()}::${uiState.activeSessionId.orEmpty()}"
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()

    val isTurnActive = uiState.isActiveSessionRunning

    var plusMenuPage by remember(sessionKey) { mutableStateOf<ComposerPlusMenuPage?>(null) }

    // Memoized timeline grouping consecutive Thought / ToolCall / Plan operations per turn
    val timelineEntries = remember(uiState.chatItems, isTurnActive) {
        buildChatTimelineEntries(uiState.chatItems, isSessionActive = isTurnActive)
    }

    // Per-session user expand/collapse overrides for operation groups; auto-clears active group override on completion
    val groupExpandOverrides = remember(sessionKey) { mutableStateMapOf<String, Boolean>() }
    var lastActiveGroupId by remember(sessionKey) { mutableStateOf<String?>(null) }

    val currentActiveGroupId = remember(timelineEntries) {
        (timelineEntries.lastOrNull() as? ChatTimelineEntry.OperationGroup)
            ?.takeIf { it.isActive }
            ?.groupId
    }

    LaunchedEffect(currentActiveGroupId) {
        val prev = lastActiveGroupId
        if (prev != null && prev != currentActiveGroupId) {
            // Task / active group just completed -> clear any override so it auto-collapses cleanly
            groupExpandOverrides.remove(prev)
        }
        lastActiveGroupId = currentActiveGroupId
    }

    val isNearBottom by remember {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            if (total == 0) return@derivedStateOf true
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            lastVisible >= total - 2
        }
    }

    // Auto-scroll to bottom when opening / switching to a session (without fighting manual scroll-up)
    var didInitialScroll by remember(sessionKey) { mutableStateOf(false) }

    LaunchedEffect(listState.isScrollInProgress, sessionKey) {
        if (listState.isScrollInProgress) {
            didInitialScroll = true
        }
    }

    LaunchedEffect(sessionKey, timelineEntries.size, uiState.isLoadingHistory) {
        if (timelineEntries.isEmpty()) return@LaunchedEffect
        if (!didInitialScroll) {
            listState.scrollToItem(timelineEntries.size)
            if (!uiState.isLoadingHistory) {
                didInitialScroll = true
            }
        }
    }

    val lastUserMessageId = remember(uiState.chatItems) {
        uiState.chatItems.lastOrNull { it is ChatItem.UserMessage }?.id
    }

    // Always jump to bottom immediately when the user sends a new message
    LaunchedEffect(lastUserMessageId, sessionKey) {
        if (lastUserMessageId != null && timelineEntries.isNotEmpty()) {
            listState.scrollToItem(timelineEntries.size)
        }
    }

    val lastItemSignature = uiState.chatItems.lastOrNull()?.let { item ->
        when (item) {
            is ChatItem.AgentMessage -> "${item.id}:${item.text.length}"
            is ChatItem.ThoughtBlock -> "${item.id}:${item.text.length}"
            is ChatItem.ToolCallCard -> "${item.id}:${item.status}:${item.output.length}"
            else -> item.id
        }
    }

    // Smooth 60fps follow during streaming: non-animated scrollToItem ONLY when near bottom
    LaunchedEffect(timelineEntries.size, lastItemSignature) {
        if (timelineEntries.isNotEmpty() && isNearBottom) {
            listState.scrollToItem(timelineEntries.size)
        }
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            onStageAttachmentUri(uri.toString())
        }
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            onStageAttachmentUri(uri.toString())
        }
    }

    val topContentPadding = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 58.dp

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // Full-bleed immersive chat canvas: scrolled messages glide right up beneath the top floating balls
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (activeSession == null) {
                EmptySessionPlaceholder(
                    projects = uiState.projects,
                    selectedDraftProjectId = uiState.effectiveDraftProjectId,
                    onSelectDraftProject = onSelectDraftProject,
                    onCreateSession = onOpenNewSessionDialog,
                    onOpenDrawer = onOpenDrawer
                )
            } else if (uiState.chatItems.isEmpty() && !uiState.isLoadingHistory) {
                EmptyConversationPlaceholder(
                    session = activeSession,
                    projectName = uiState.activeProject?.name
                )
            } else {
                ChatTimelineList(
                    entries = timelineEntries,
                    listState = listState,
                    isTurnActive = isTurnActive,
                    topContentPadding = topContentPadding,
                    cachedAttachmentFiles = uiState.cachedAttachmentFiles,
                    groupExpandOverrides = groupExpandOverrides,
                    onToggleOperationGroup = { groupId, defaultExpanded ->
                        val current = groupExpandOverrides[groupId] ?: defaultExpanded
                        groupExpandOverrides[groupId] = !current
                    },
                    onAttachmentClick = onAttachmentClick,
                    onInspectDiffPath = onInspectDiffPath
                )

                if (!isNearBottom && timelineEntries.size > 2) {
                    SmallFloatingActionButton(
                        onClick = {
                            coroutineScope.launch {
                                listState.scrollToItem(timelineEntries.size)
                            }
                        },
                        containerColor = MaterialTheme.colorScheme.surface,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        shape = CircleShape,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 16.dp, bottom = 12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.KeyboardArrowDown,
                            contentDescription = "回到底部",
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            if (uiState.isLoadingHistory) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .height(2.dp),
                    color = MaterialTheme.colorScheme.onSurface,
                    trackColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                )
            }
        }

        // Floating permission approval banner for active session
        if (uiState.activeSessionPendingPermissions.isNotEmpty()) {
            PermissionApprovalBanner(
                permissions = uiState.activeSessionPendingPermissions,
                respondingIds = uiState.respondingPermissionIds,
                onOpenSheet = onOpenPermissionSheet,
                onQuickRespond = onQuickRespondPermission,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
            )
        }

        // Queued mid-run interjections strip
        if (uiState.queuedPrompts.isNotEmpty()) {
            QueuedPromptsStrip(
                queuedPrompts = uiState.queuedPrompts,
                onInterruptQueued = onInterruptQueuedPrompt,
                onCancelQueued = onCancelQueuedPrompt,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)
            )
        }

        // Super-slim thumb-reachable micro-strip above composer (shrinks to 0dp when nothing applies)
        if (activeSession != null) {
            ComposerQuickMicroStrip(
                session = activeSession,
                uiState = uiState,
                onOpenAgentActivity = onOpenAgentActivitySheet,
                onSelectTab = onSelectTab,
                onOpenContextUsage = onOpenContextUsageSheet
            )
        }

        // Signature ChatGPT-style floating pill composer (isolated TextField state + floating `+` popover + `/` slash autocomplete + mid-run interjection)
        ChatComposerBar(
            sessionKey = activeSession?.sessionId.orEmpty(),
            activeSession = activeSession,
            sessionConfig = uiState.activeSessionConfig,
            availableCommands = uiState.availableCommands,
            plusMenuPage = plusMenuPage,
            onPlusMenuPageChange = { plusMenuPage = it },
            onSelectModel = { onUpdateSessionConfig(it, null, null) },
            onSelectThinking = { onUpdateSessionConfig(null, it, null) },
            onSelectMode = { onUpdateSessionConfig(null, null, it) },
            onRefreshConfig = onRefreshSessionConfig,
            onOpenQuota = onOpenQuotaSheet,
            rollbackText = uiState.composerText,
            onConsumeRollbackText = onConsumeRollbackText,
            stagedAttachments = uiState.stagedAttachments,
            onPendingAttachmentClick = onPendingAttachmentClick,
            isSending = uiState.isSendingPrompt,
            isRunning = isTurnActive,
            hasSession = activeSession != null,
            hasServer = uiState.activeServer != null,
            draftProjectName = uiState.effectiveDraftProject?.name,
            onPickImage = {
                imagePickerLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
            },
            onPickFile = {
                filePickerLauncher.launch(arrayOf("*/*"))
            },
            onRemoveAttachment = onRemoveStagedAttachment,
            onSend = { text, mode ->
                onSendPrompt(text, mode)
                if (timelineEntries.isNotEmpty()) {
                    coroutineScope.launch { listState.scrollToItem(timelineEntries.size) }
                }
            },
            onInterruptAndSend = { text ->
                onInterruptAndSend(text)
                if (timelineEntries.isNotEmpty()) {
                    coroutineScope.launch { listState.scrollToItem(timelineEntries.size) }
                }
            },
            onCancel = onCancelTurn
        )
    }
}

/**
 * Isolated LazyColumn scope taking ONLY grouped [entries], [listState], and callbacks.
 * Because [ChatTimelineEntry] & [ChatItem] are `@Immutable`, Compose skips this entire list
 * when composer or sheet states change.
 */
@Composable
private fun ChatTimelineList(
    entries: List<ChatTimelineEntry>,
    listState: LazyListState,
    isTurnActive: Boolean,
    topContentPadding: Dp,
    cachedAttachmentFiles: Map<String, String>,
    groupExpandOverrides: Map<String, Boolean>,
    onToggleOperationGroup: (groupId: String, defaultExpanded: Boolean) -> Unit,
    onAttachmentClick: (AttachmentSummary) -> Unit,
    onInspectDiffPath: (String) -> Unit
) {
    val lastActiveBoundary = remember(entries) {
        entries.indexOfLast { entry ->
            entry is ChatTimelineEntry.Single &&
                (entry.item is ChatItem.AgentMessage || entry.item is ChatItem.UserMessage)
        }
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 18.dp,
            end = 18.dp,
            top = topContentPadding,
            bottom = 14.dp
        ),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        itemsIndexed(
            items = entries,
            key = { _, entry -> entry.stableKey },
            contentType = { _, entry -> entry.contentType }
        ) { index, entry ->
            when (entry) {
                is ChatTimelineEntry.Single -> {
                    val forceSettled = !isTurnActive || index < lastActiveBoundary
                    ChatTimelineItem(
                        item = entry.item,
                        forceSettled = forceSettled,
                        cachedAttachmentFiles = cachedAttachmentFiles,
                        onAttachmentClick = onAttachmentClick,
                        onInspectDiffPath = onInspectDiffPath
                    )
                }
                is ChatTimelineEntry.OperationGroup -> {
                    val expanded = groupExpandOverrides[entry.groupId] ?: entry.isActive
                    OperationGroupCard(
                        group = entry,
                        expanded = expanded,
                        onToggleExpanded = {
                            onToggleOperationGroup(entry.groupId, entry.isActive)
                        }
                    )
                }
            }
        }
        item(key = "bottom_spacer", contentType = "bottom_spacer") {
            Spacer(modifier = Modifier.height(6.dp))
        }
    }
}

/**
 * Super-slim thumb-reachable 1-line micro-strip placed right above the floating pill composer.
 * Only renders items that genuinely apply; shrinks to 0dp on a fresh projectless single-agent session.
 */
@Composable
private fun ComposerQuickMicroStrip(
    session: SessionSummary,
    uiState: AgyUiState,
    onOpenAgentActivity: () -> Unit,
    onSelectTab: (WorkspaceTab) -> Unit,
    onOpenContextUsage: () -> Unit
) {
    val effectiveActivity = uiState.effectiveActiveAgentActivity
    val hasSwarmOrSubagents = effectiveActivity?.hasAnyActivity == true ||
        session.hasSwarm ||
        session.subagentCount > 0
    val hasProject = session.projectId.isNotBlank()
    val dirtyCount = uiState.activeProject?.dirtyCount ?: 0
    val isSandbox = session.isSandbox
    val usage = uiState.activeContextUsage
    val hasContextUsage = usage != null && (usage.hasWindowData || usage.effectiveUsedTokens > 0L)

    if (!hasSwarmOrSubagents && !hasProject && !isSandbox && !hasContextUsage) return

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 26.dp)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (hasSwarmOrSubagents) {
                AgentActivityChip(
                    activity = effectiveActivity,
                    session = session,
                    onClick = onOpenAgentActivity
                )
            }
            if (hasProject) {
                MicroNavPill(
                    label = if (dirtyCount > 0) "变更 $dirtyCount" else "变更",
                    onClick = { onSelectTab(WorkspaceTab.DIFF) }
                )
                MicroNavPill(
                    label = "文件",
                    onClick = { onSelectTab(WorkspaceTab.FILES) }
                )
            }
            if (isSandbox) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = AgyTheme.colors.sandboxContainer
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Shield,
                            contentDescription = "沙箱模式",
                            modifier = Modifier.size(10.dp),
                            tint = AgyTheme.colors.sandbox
                        )
                        Text(
                            text = "Sandbox",
                            style = MaterialTheme.typography.labelSmall,
                            color = AgyTheme.colors.sandbox
                        )
                    }
                }
            }
        }

        if (hasContextUsage) {
            ContextUsageChip(
                usage = usage,
                onClick = onOpenContextUsage,
                compact = true
            )
        }
    }
}

@Composable
private fun MicroNavPill(
    label: String,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.5.dp)
        )
    }
}

@Composable
private fun ChatTimelineItem(
    item: ChatItem,
    forceSettled: Boolean,
    cachedAttachmentFiles: Map<String, String>,
    onAttachmentClick: (AttachmentSummary) -> Unit,
    onInspectDiffPath: (String) -> Unit
) {
    when (item) {
        is ChatItem.UserMessage -> UserMessageBubble(
            item = item,
            cachedAttachmentFiles = cachedAttachmentFiles,
            onAttachmentClick = onAttachmentClick
        )
        is ChatItem.AgentMessage -> AgentMessageView(item = item)
        is ChatItem.ThoughtBlock -> ThoughtCard(item = item, forceSettled = forceSettled)
        is ChatItem.PlanCard -> PlanCard(item = item)
        is ChatItem.ToolCallCard -> ToolCallCard(item = item, forceSettled = forceSettled)
        is ChatItem.DiffSnippet -> ChatDiffSnippetCard(
            item = item,
            onInspectDiffPath = onInspectDiffPath
        )
        is ChatItem.ErrorNotice -> ErrorNoticeCard(item = item)
        is ChatItem.SystemNotice -> SystemNoticeRow(item = item)
    }
}

/**
 * ChatGPT-style right-aligned soft neutral pill bubble (20dp corners, max ~82% screen width).
 * Avoids BoxWithConstraints/SubcomposeLayout inside LazyColumn for silky 60fps scrolling.
 */
@Composable
private fun UserMessageBubble(
    item: ChatItem.UserMessage,
    cachedAttachmentFiles: Map<String, String>,
    onAttachmentClick: (AttachmentSummary) -> Unit
) {
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val bubbleMaxWidth = remember(screenWidthDp) { (screenWidthDp * 0.82f).dp }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End
    ) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = AgyTheme.colors.userBubble,
            modifier = Modifier.widthIn(max = bubbleMaxWidth)
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 15.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (item.attachments.isNotEmpty()) {
                    UserAttachmentsStrip(
                        attachments = item.attachments,
                        cachedAttachmentFiles = cachedAttachmentFiles,
                        onAttachmentClick = onAttachmentClick
                    )
                }
                if (item.text.isNotBlank()) {
                    SelectionContainer {
                        Text(
                            text = item.text,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun UserAttachmentsStrip(
    attachments: List<AttachmentSummary>,
    cachedAttachmentFiles: Map<String, String>,
    onAttachmentClick: (AttachmentSummary) -> Unit
) {
    val context = LocalContext.current
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        attachments.forEach { att ->
            val cachedPath = cachedAttachmentFiles[att.attachmentId]
            val imageData: Any? = when {
                !cachedPath.isNullOrBlank() -> File(cachedPath)
                !att.localUri.isNullOrBlank() -> att.localUri
                else -> null
            }

            if (att.isImage && imageData != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .size(84.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onAttachmentClick(att) }
                ) {
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                            .data(imageData)
                            .crossfade(true)
                            .build(),
                        contentDescription = att.filename.ifBlank { "查看图片附件" },
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            } else {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onAttachmentClick(att) }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = if (att.isImage) {
                                Icons.Filled.Image
                            } else {
                                Icons.Filled.InsertDriveFile
                            },
                            contentDescription = "查看附件",
                            modifier = Modifier.size(15.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Column {
                            Text(
                                text = att.filename.ifBlank { "附件" },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.widthIn(max = 140.dp)
                            )
                            if (att.size > 0L) {
                                Text(
                                    text = formatFileSize(att.size),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Full-width editorial Markdown directly on the clean canvas (NO card/bubble),
 * with a quiet copy button when streaming completes.
 */
@Composable
private fun AgentMessageView(item: ChatItem.AgentMessage) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(item.id) { mutableStateOf(false) }

    if (copied) {
        LaunchedEffect(Unit) {
            delay(1600)
            copied = false
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        MarkdownRenderer(
            markdown = item.text,
            isStreaming = item.isStreaming
        )

        if (!item.isStreaming && item.text.isNotBlank()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                IconButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(item.text))
                        copied = true
                    },
                    modifier = Modifier.size(26.dp)
                ) {
                    Icon(
                        imageVector = if (copied) Icons.Filled.Check else Icons.Filled.ContentCopy,
                        contentDescription = "复制回复",
                        modifier = Modifier.size(14.dp),
                        tint = if (copied) {
                            AgyTheme.colors.online
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
                        }
                    )
                }
                if (copied) {
                    Text(
                        text = "已复制",
                        style = MaterialTheme.typography.labelSmall,
                        color = AgyTheme.colors.online
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatDiffSnippetCard(
    item: ChatItem.DiffSnippet,
    onInspectDiffPath: (String) -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = item.path.ifBlank { "变更 Diff" },
                    style = AgyTheme.codeTypography.filePath,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { onInspectDiffPath(item.path) }) {
                    Text(
                        text = "查看 Diff",
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }
            UnifiedDiffPreview(
                unifiedDiff = item.unifiedDiff,
                maxHeight = 200.dp,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
            )
        }
    }
}

@Composable
private fun ErrorNoticeCard(item: ChatItem.ErrorNotice) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.ErrorOutline,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.error
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (item.errorCode.isNotBlank()) {
                    Text(
                        text = item.errorCode,
                        style = AgyTheme.codeTypography.badgeMono,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
                Text(
                    text = item.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }
    }
}

@Composable
private fun SystemNoticeRow(item: ChatItem.SystemNotice) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = item.message,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/**
 * Compact neutral strip displaying queued mid-run interjections with
 * immediate "立即打断发送" and "取消" actions.
 */
@Composable
private fun QueuedPromptsStrip(
    queuedPrompts: List<QueuedPromptItem>,
    onInterruptQueued: (QueuedPromptItem) -> Unit,
    onCancelQueued: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        queuedPrompts.forEach { item ->
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Schedule,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = AgyTheme.colors.warning
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "排队插话中 · 第 ${item.position.coerceAtLeast(1)} 位",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = item.text.ifBlank { "（附件消息）" },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    TextButton(
                        onClick = { onInterruptQueued(item) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = "立即打断",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    IconButton(
                        onClick = { onCancelQueued(item.queueId) },
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "取消排队",
                            modifier = Modifier.size(15.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

/**
 * Signature ChatGPT-style floating pill composer with:
 * - Local isolated TextField state so typing NEVER recomposes the chat LazyColumn
 * - Never blocked during active runs: supports mid-run interjection (排队插话 / 打断并发送)
 *   alongside the circular Stop (■) button.
 */
@Composable
private fun ChatComposerBar(
    sessionKey: String,
    activeSession: SessionSummary?,
    sessionConfig: SessionConfigOptions,
    availableCommands: List<SlashCommandItem>,
    plusMenuPage: ComposerPlusMenuPage?,
    onPlusMenuPageChange: (ComposerPlusMenuPage?) -> Unit,
    onSelectModel: (String) -> Unit,
    onSelectThinking: (String) -> Unit,
    onSelectMode: (String) -> Unit,
    onRefreshConfig: () -> Unit,
    onOpenQuota: () -> Unit,
    rollbackText: String,
    onConsumeRollbackText: () -> Unit,
    stagedAttachments: List<PendingAttachment>,
    onPendingAttachmentClick: (PendingAttachment) -> Unit,
    isSending: Boolean,
    isRunning: Boolean,
    hasSession: Boolean,
    hasServer: Boolean,
    draftProjectName: String?,
    onPickImage: () -> Unit,
    onPickFile: () -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onSend: (text: String, mode: String) -> Unit,
    onInterruptAndSend: (text: String) -> Unit,
    onCancel: () -> Unit
) {
    val agyColors = AgyTheme.colors
    var draftValue by rememberSaveable(sessionKey, stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(""))
    }
    var slashPopoverDismissedForText by remember(sessionKey) { mutableStateOf<String?>(null) }
    var preferInterrupt by rememberSaveable(sessionKey) { mutableStateOf(false) }

    val draftText = draftValue.text
    val matchedSlashCommands = remember(availableCommands, draftText, hasSession, slashPopoverDismissedForText) {
        if (!hasSession || slashPopoverDismissedForText == draftText) {
            emptyList()
        } else {
            SlashCommandMatcher.filter(availableCommands, draftText)
        }
    }

    val isPlusMenuOpen = plusMenuPage != null
    val plusRotation by animateFloatAsState(
        targetValue = if (isPlusMenuOpen) 45f else 0f,
        animationSpec = tween(durationMillis = 150),
        label = "plus_icon_rotation"
    )

    // Restore text cleanly if a send failed and ViewModel rolled back `composerText`
    LaunchedEffect(rollbackText) {
        if (rollbackText.isNotBlank()) {
            if (draftValue.text.isBlank()) {
                draftValue = TextFieldValue(rollbackText, TextRange(rollbackText.length))
            }
            onConsumeRollbackText()
        }
    }

    // Reset interrupt toggle when turn finishes
    LaunchedEffect(isRunning) {
        if (!isRunning) {
            preferInterrupt = false
        }
    }

    val canCompose = hasSession || hasServer
    val hasInput = draftText.isNotBlank() || stagedAttachments.isNotEmpty()
    val canSend = canCompose && !isSending && hasInput

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding()
            .imePadding()
            .padding(start = 14.dp, end = 14.dp, top = 6.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (matchedSlashCommands.isNotEmpty()) {
            SlashCommandPopover(
                commands = matchedSlashCommands,
                onSelect = { cmd ->
                    val inserted = cmd.insertText
                    draftValue = TextFieldValue(
                        text = inserted,
                        selection = TextRange(inserted.length)
                    )
                    slashPopoverDismissedForText = null
                },
                onDismiss = { slashPopoverDismissedForText = draftText }
            )
        }

        if (stagedAttachments.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                stagedAttachments.forEach { att ->
                    StagedAttachmentChip(
                        attachment = att,
                        onPreview = { onPendingAttachmentClick(att) },
                        onRemove = { onRemoveAttachment(att.localId) }
                    )
                }
            }
        }

        // Sleek mid-run interjection mode toggle when typing while Agent is running
        if (isRunning && hasInput) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                InterjectionModeChip(
                    label = "排队插话",
                    icon = Icons.Filled.Schedule,
                    selected = !preferInterrupt,
                    onClick = { preferInterrupt = false }
                )
                InterjectionModeChip(
                    label = "打断并发送",
                    icon = Icons.Filled.Bolt,
                    selected = preferInterrupt,
                    onClick = { preferInterrupt = true }
                )
            }
        }

        Surface(
            shape = RoundedCornerShape(26.dp),
            color = agyColors.composerBackground,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 6.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                // Leading `+` button anchored to floating tactile rounded card popover
                Box {
                    Surface(
                        shape = CircleShape,
                        color = if (isPlusMenuOpen) {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        } else {
                            MaterialTheme.colorScheme.surface.copy(alpha = 0f)
                        },
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .clickable(enabled = !isSending) {
                                onPlusMenuPageChange(
                                    if (isPlusMenuOpen) null else ComposerPlusMenuPage.ROOT
                                )
                            }
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Filled.Add,
                                contentDescription = if (isPlusMenuOpen) "关闭扩展菜单" else "展开附件与模型选项",
                                modifier = Modifier
                                    .size(22.dp)
                                    .graphicsLayer { rotationZ = plusRotation },
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }

                    if (plusMenuPage != null) {
                        ComposerPlusMenuPopup(
                            initialPage = plusMenuPage,
                            hasSession = hasSession,
                            canAttach = canCompose,
                            activeSession = activeSession,
                            sessionConfig = sessionConfig,
                            onPickImage = onPickImage,
                            onPickFile = onPickFile,
                            onSelectModel = onSelectModel,
                            onSelectThinking = onSelectThinking,
                            onSelectMode = onSelectMode,
                            onRefreshOptions = onRefreshConfig,
                            onOpenQuota = onOpenQuota,
                            onDismiss = { onPlusMenuPageChange(null) }
                        )
                    }
                }

                // Borderless input (NEVER disabled while running, and immediately usable in zero-session draft mode!)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 4.dp, vertical = 9.dp)
                ) {
                    if (draftText.isEmpty()) {
                        Text(
                            text = when {
                                !canCompose -> "请先连接服务器"
                                !hasSession && !draftProjectName.isNullOrBlank() -> "在 $draftProjectName 中输入消息直接开始…"
                                !hasSession -> "无项目 (No Project) · 输入消息直接开始…"
                                isRunning -> "运行中，输入以插话或补充指令…"
                                else -> "向 Agent 发送指令…"
                            },
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    BasicTextField(
                        value = draftValue,
                        onValueChange = { next ->
                            if (next.text != draftValue.text) {
                                slashPopoverDismissedForText = null
                            }
                            draftValue = next
                        },
                        enabled = canCompose,
                        maxLines = 5,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(
                            color = MaterialTheme.colorScheme.onSurface
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.onSurface),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                // Trailing action buttons:
                // - Running & empty: circular Stop (■)
                // - Running & non-empty: compact Stop (■) + high-contrast Send/Interject (↑)
                // - Idle: high-contrast Send (↑)
                if (isRunning) {
                    Surface(
                        shape = CircleShape,
                        color = if (hasInput) {
                            MaterialTheme.colorScheme.surface
                        } else {
                            agyColors.sendButtonBackground
                        },
                        border = if (hasInput) {
                            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                        } else {
                            null
                        },
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onCancel)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Filled.Stop,
                                contentDescription = "停止生成",
                                tint = if (hasInput) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    agyColors.sendButtonContent
                                },
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }

                if (!isRunning || hasInput) {
                    Surface(
                        shape = CircleShape,
                        color = if (canSend) {
                            agyColors.sendButtonBackground
                        } else {
                            MaterialTheme.colorScheme.outlineVariant
                        },
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .clickable(enabled = canSend) {
                                val textToSend = draftValue.text
                                draftValue = TextFieldValue("")
                                slashPopoverDismissedForText = null
                                if (isRunning && preferInterrupt) {
                                    onInterruptAndSend(textToSend)
                                } else {
                                    onSend(textToSend, PromptMode.AUTO)
                                }
                            }
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            if (isSending) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = agyColors.sendButtonContent
                                )
                            } else {
                                Icon(
                                    imageVector = if (isRunning && preferInterrupt) {
                                        Icons.Filled.Bolt
                                    } else {
                                        Icons.Filled.ArrowUpward
                                    },
                                    contentDescription = if (isRunning) "插话发送" else "发送",
                                    tint = if (canSend) {
                                        agyColors.sendButtonContent
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                                    },
                                    modifier = Modifier.size(19.dp)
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
private fun InterjectionModeChip(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    onClick: () -> Unit
) {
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
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(13.dp),
                tint = if (selected) {
                    MaterialTheme.colorScheme.surface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = if (selected) {
                    MaterialTheme.colorScheme.surface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
        }
    }
}

@Composable
private fun StagedAttachmentChip(
    attachment: PendingAttachment,
    onPreview: () -> Unit,
    onRemove: () -> Unit
) {
    val context = LocalContext.current
    val isFailed = attachment.uploadState == AttachmentUploadState.FAILED
    val borderColor = if (isFailed) {
        MaterialTheme.colorScheme.error.copy(alpha = 0.5f)
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onPreview)
    ) {
        Row(
            modifier = Modifier.padding(start = 6.dp, end = 4.dp, top = 5.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (attachment.isImage) {
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(attachment.uriString)
                        .crossfade(true)
                        .build(),
                    contentDescription = attachment.filename,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(28.dp)
                        .clip(RoundedCornerShape(6.dp))
                )
            } else {
                Icon(
                    imageVector = Icons.Filled.InsertDriveFile,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Column(modifier = Modifier.widthIn(max = 120.dp)) {
                Text(
                    text = attachment.filename,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = when (attachment.uploadState) {
                        AttachmentUploadState.UPLOADING -> "上传中…"
                        AttachmentUploadState.UPLOADED -> "已上传"
                        AttachmentUploadState.FAILED -> "上传失败"
                        AttachmentUploadState.STAGED -> formatFileSize(attachment.sizeBytes)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = when (attachment.uploadState) {
                        AttachmentUploadState.UPLOADED -> AgyTheme.colors.online
                        AttachmentUploadState.FAILED -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }

            if (attachment.uploadState == AttachmentUploadState.UPLOADING) {
                CircularProgressIndicator(
                    modifier = Modifier
                        .padding(horizontal = 4.dp)
                        .size(14.dp),
                    strokeWidth = 1.8.dp
                )
            } else {
                IconButton(
                    onClick = onRemove,
                    modifier = Modifier.size(22.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "移除附件",
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptySessionPlaceholder(
    projects: List<ProjectSummary>,
    selectedDraftProjectId: String,
    onSelectDraftProject: (String?) -> Unit,
    onCreateSession: () -> Unit,
    onOpenDrawer: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = "有什么我可以帮你？",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "直接下方输入即可开始对话，或先切换目标工作区 / 无项目 (No Project)。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(16.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically
        ) {
            DraftWorkspaceChip(
                label = "无项目 / No Project",
                selected = selectedDraftProjectId == PROJECT_FILTER_NONE,
                onClick = { onSelectDraftProject(PROJECT_FILTER_NONE) }
            )
            projects.forEach { proj ->
                DraftWorkspaceChip(
                    label = proj.name,
                    selected = selectedDraftProjectId == proj.id,
                    onClick = { onSelectDraftProject(proj.id) }
                )
            }
        }
        Spacer(modifier = Modifier.height(18.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(
                onClick = onCreateSession,
                shape = RoundedCornerShape(999.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("高级选项")
            }
            OutlinedButton(
                onClick = onOpenDrawer,
                shape = RoundedCornerShape(999.dp)
            ) {
                Text("会话列表")
            }
        }
    }
}

@Composable
private fun DraftWorkspaceChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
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
            .clickable(onClick = onClick)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            ),
            color = if (selected) {
                MaterialTheme.colorScheme.surface
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun EmptyConversationPlaceholder(
    session: SessionSummary,
    projectName: String?
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = "有什么我可以帮你？",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(8.dp))
        val subtitle = buildList {
            if (session.isProjectless) {
                add("无项目 / No Project")
            } else if (!projectName.isNullOrBlank()) {
                add(projectName)
            }
            if (session.cwd.isNotBlank()) add(session.cwd)
        }.joinToString(" · ")
        if (subtitle.isNotBlank()) {
            Text(
                text = subtitle,
                style = AgyTheme.codeTypography.filePath,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

internal fun formatFileSize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    return when {
        bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(Locale.US, "%.1f KB", bytes / kb)
        else -> "$bytes B"
    }
}
