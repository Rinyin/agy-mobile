package com.agymobile.ui.screens

import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.foundation.gestures.scrollBy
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.agymobile.R
import com.agymobile.data.local.PromptSnippet
import com.agymobile.data.local.PromptSnippetContext
import com.agymobile.data.local.PromptSnippetHelper
import com.agymobile.data.repository.ClipboardInspectionHint
import com.agymobile.data.repository.PastedImageHelper
import com.agymobile.model.AttachmentSummary
import com.agymobile.model.AttachmentUploadState
import com.agymobile.model.ChatItem
import com.agymobile.model.ContextUsage
import com.agymobile.model.FileMentionMatcher
import com.agymobile.model.FormattedDiffContext
import com.agymobile.model.PendingAttachment
import com.agymobile.model.PendingPermission
import com.agymobile.model.ProjectSummary
import com.agymobile.model.PromptMode
import com.agymobile.model.QueuedPromptItem
import com.agymobile.model.SessionConfigOptions
import com.agymobile.model.SessionSummary
import com.agymobile.model.SlashCommandItem
import com.agymobile.model.SlashCommandMatcher
import com.agymobile.model.TurnMetrics
import com.agymobile.model.TwoTapStopDecision
import com.agymobile.model.TwoTapStopGuard
import com.agymobile.model.TwoTapStopState
import com.agymobile.model.VirtualMentionKind
import com.agymobile.state.AgyUiState
import com.agymobile.state.BtwCardState
import com.agymobile.state.FileMentionState
import com.agymobile.state.PROJECT_FILTER_NONE
import com.agymobile.state.WorkspaceTab
import com.agymobile.ui.components.AgentActivityChip
import com.agymobile.ui.components.COLD_DRAFT_SLASH_EMPTY_HINT
import com.agymobile.ui.components.ChatTimelineEntry
import com.agymobile.ui.components.ComposerPlusMenuPage
import com.agymobile.ui.components.ComposerPlusMenuPopup
import com.agymobile.ui.components.ComposerProjectSelectorPill
import com.agymobile.ui.components.ContextUsageChip
import com.agymobile.ui.components.ConversationFindBar
import com.agymobile.ui.components.FileMentionPopover
import com.agymobile.ui.components.resolveComposerModelSummary
import com.agymobile.ui.components.MarkdownRenderer
import com.agymobile.ui.components.OperationGroupCard
import com.agymobile.ui.components.PermissionApprovalBanner
import com.agymobile.ui.components.PlanCard
import com.agymobile.ui.components.ProjectSelectionAction
import com.agymobile.ui.components.ProjectSelectorBottomSheet
import com.agymobile.ui.components.ResolvedProjectTarget
import com.agymobile.ui.components.SlashCommandPopover
import com.agymobile.ui.components.ThoughtCard
import com.agymobile.ui.components.ToolCallCard
import com.agymobile.ui.components.TranscriptFindHelper
import com.agymobile.ui.components.UnifiedDiffPreview
import com.agymobile.ui.components.buildChatTimelineEntries
import com.agymobile.ui.components.resolveProjectSelectionAction
import com.agymobile.ui.components.resolveProjectSelectorTarget
import com.agymobile.ui.theme.AgyTheme
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ChatScreen(
    uiState: AgyUiState,
    chatItemsFlow: StateFlow<List<ChatItem>>? = null,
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
    onShowMessage: (String) -> Unit = {},
    onRemoveStagedAttachment: (String) -> Unit,
    onSendPrompt: (text: String, mode: String) -> Unit,
    onInterruptAndSend: (text: String) -> Unit,
    onCancelQueuedPrompt: (queueId: String) -> Unit,
    onSendQueuedPromptNow: (queueId: String) -> Unit = {},
    onEditQueuedPrompt: (item: QueuedPromptItem, resolvedComposerText: String) -> Unit = { _, _ -> },
    onInterruptQueuedPrompt: (QueuedPromptItem) -> Unit,
    onCancelTurn: () -> Unit,
    onRewindToInput: (targetSeq: Long) -> Unit = {},
    onRewindAndEdit: (targetSeq: Long, editedText: String) -> Unit = { _, _ -> },
    onForkFromSeq: (upToSeq: Long) -> Unit = {},
    onOpenBranchesSheet: () -> Unit = {},
    onOpenGitBranchSwitcher: () -> Unit = {},
    onOpenCheckpointsSheet: () -> Unit = {},
    onDismissBtwCard: () -> Unit = {},
    onPromoteBtwToMain: () -> Unit = {},
    onOpenPermissionSheet: (PendingPermission) -> Unit,
    onQuickRespondPermission: (reqId: String, optionId: String) -> Unit,
    onAllowAllInSession: () -> Unit = {},
    onInspectDiffPath: (String) -> Unit,
    onLinkClick: (String) -> Unit = {},
    onSelectDraftProject: (String?) -> Unit = {},
    onSwitchProjectForNewDraft: (String?) -> Unit = {},
    onFileMentionQueryChange: (projectId: String?, query: String?) -> Unit = { _, _ -> },
    onResolveVirtualMention: (suspend (projectId: String, kind: VirtualMentionKind) -> Result<FormattedDiffContext?>)? = null,
    onSaveDraftText: (sessionKey: String, text: String) -> Unit = { _, _ -> },
    onPersistTypingDraft: (sessionKey: String, text: String) -> Unit = { _, _ -> },
    findBarOpen: Boolean = false,
    onCloseFindBar: () -> Unit = {},
    onOpenWorktreesSheet: (projectId: String) -> Unit = {},
    onOpenSnippetsSheet: () -> Unit = {},
    pendingSnippetInsertText: String? = null,
    onConsumeSnippetInsertText: () -> Unit = {},
    onOpenNewSessionDialog: () -> Unit,
    onOpenDrawer: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeSession = uiState.activeSession
    val chatItems by if (chatItemsFlow != null) {
        chatItemsFlow.collectAsStateWithLifecycle()
    } else {
        rememberUpdatedState(uiState.chatItems)
    }
    val sessionKey = "${uiState.activeServerId.orEmpty()}::${uiState.activeSessionId ?: "__draft__"}"
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()

    val isTurnActive = uiState.isActiveSessionRunning

    var plusMenuPage by remember(sessionKey) { mutableStateOf<ComposerPlusMenuPage?>(null) }
    var showProjectPickerSheet by remember(sessionKey) { mutableStateOf(false) }
    var editingUserMessage by remember(sessionKey) { mutableStateOf<ChatItem.UserMessage?>(null) }
    val currentDraftTextRef = remember(sessionKey) { AtomicReference("") }
    var pendingEditQueuedConflict by remember(sessionKey) {
        mutableStateOf<Pair<QueuedPromptItem, String>?>(null)
    }

    // In-conversation transcript find state (MOB-C05)
    var findQuery by remember(sessionKey) { mutableStateOf("") }
    var debouncedFindQuery by remember(sessionKey) { mutableStateOf("") }
    var activeFindMatchPos by remember(sessionKey) { mutableIntStateOf(0) }

    LaunchedEffect(findBarOpen) {
        if (!findBarOpen) {
            findQuery = ""
            debouncedFindQuery = ""
            activeFindMatchPos = 0
        }
    }
    LaunchedEffect(findBarOpen, findQuery) {
        if (!findBarOpen) return@LaunchedEffect
        val trimmed = findQuery.trim()
        if (trimmed.isEmpty()) {
            debouncedFindQuery = ""
            activeFindMatchPos = 0
            return@LaunchedEffect
        }
        delay(140L)
        debouncedFindQuery = trimmed
    }

    val projectSelectorTarget = remember(activeSession, uiState.projects, uiState.effectiveDraftProjectId) {
        resolveProjectSelectorTarget(
            activeSession = activeSession,
            projects = uiState.projects,
            effectiveDraftProjectId = uiState.effectiveDraftProjectId
        )
    }

    // Memoized timeline grouping consecutive Thought / ToolCall / Plan operations per turn
    val timelineEntries = remember(chatItems, isTurnActive) {
        buildChatTimelineEntries(chatItems, isSessionActive = isTurnActive)
    }

    val findMatchIndices = remember(timelineEntries, debouncedFindQuery, findBarOpen) {
        if (!findBarOpen || debouncedFindQuery.isBlank()) {
            emptyList()
        } else {
            TranscriptFindHelper.findMatchingEntryIndices(timelineEntries, debouncedFindQuery)
        }
    }
    val matchedEntryIndexSet = remember(findMatchIndices) { findMatchIndices.toSet() }
    LaunchedEffect(findMatchIndices) {
        activeFindMatchPos = when {
            findMatchIndices.isEmpty() -> 0
            activeFindMatchPos !in findMatchIndices.indices -> 0
            else -> activeFindMatchPos
        }
    }
    val activeFindEntryIndex = remember(findMatchIndices, activeFindMatchPos, findBarOpen) {
        if (findBarOpen && findMatchIndices.isNotEmpty()) {
            findMatchIndices[activeFindMatchPos.coerceIn(0, findMatchIndices.lastIndex)]
        } else {
            null
        }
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

    val density = LocalDensity.current
    val bottomScrollThresholdPx = remember(density) { with(density) { 24.dp.roundToPx() } }
    // `ChatTimelineList` appends a 6.dp `bottom_spacer` with 16.dp `spacedBy` arrangement (22.dp total).
    val trailingSpacerPx = remember(density) { with(density) { 22.dp.roundToPx() } }

    val canScrollToBottom by remember(bottomScrollThresholdPx, trailingSpacerPx) {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()
            hasScrollableTailOverflow(
                canScrollForward = listState.canScrollForward,
                totalItemsCount = layoutInfo.totalItemsCount,
                lastVisibleIndex = lastVisible?.index,
                lastVisibleBottomPx = lastVisible?.let { it.offset + it.size },
                viewportEndOffsetPx = layoutInfo.viewportEndOffset,
                afterContentPaddingPx = layoutInfo.afterContentPadding,
                trailingSpacerPx = trailingSpacerPx,
                thresholdPx = bottomScrollThresholdPx
            )
        }
    }

    // Sticky-bottom auto-follow: stay pinned to the tail while the user is already at the bottom
    // (including new items, streaming chunks, and tall single-frame height jumps), unpin immediately
    // on genuine upward user scroll intent so reading earlier messages is never interrupted, and
    // re-pin when scrolling back within the bottom tolerance, tapping Jump-to-Bottom, or sending.
    var stickyScrollState by remember(sessionKey) { mutableStateOf(StickyBottomScrollState()) }
    var programmaticScrollDepth by remember(sessionKey) { mutableIntStateOf(0) }
    var followScrollJob by remember(sessionKey) { mutableStateOf<Job?>(null) }
    val latestEntriesCount by rememberUpdatedState(timelineEntries.size)
    var lastObservedAnchor by remember(sessionKey) { mutableStateOf<ScrollAnchorPosition?>(null) }

    DisposableEffect(sessionKey) {
        onDispose {
            followScrollJob?.cancel()
            followScrollJob = null
        }
    }

    val triggerProgrammaticScrollToBottom = remember(sessionKey, listState, coroutineScope) {
        { fallbackLastIndex: Int ->
            followScrollJob?.cancel()
            followScrollJob = coroutineScope.launch {
                programmaticScrollDepth += 1
                try {
                    stickyScrollState = stickyScrollState.onInitialScrollSettled()
                    listState.scrollToTailBottom(fallbackLastIndex)
                } finally {
                    lastObservedAnchor = ScrollAnchorPosition(
                        firstVisibleItemIndex = listState.firstVisibleItemIndex,
                        firstVisibleItemScrollOffset = listState.firstVisibleItemScrollOffset
                    )
                    programmaticScrollDepth = (programmaticScrollDepth - 1).coerceAtLeast(0)
                }
            }
        }
    }

    val timelineNestedScrollConnection = remember(sessionKey, listState) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput) {
                    // In a standard top-to-bottom LazyColumn, positive Y drag moves content down
                    // to reveal earlier messages above; negative Y scrolls forward toward the tail.
                    if (available.y > 0f && listState.canScrollBackward) {
                        followScrollJob?.cancel()
                        followScrollJob = null
                        stickyScrollState = stickyScrollState.onUserScrollAway()
                    } else if (available.y < 0f) {
                        stickyScrollState = stickyScrollState.onUserScrollTowardBottom()
                    }
                }
                return Offset.Zero
            }
        }
    }

    LaunchedEffect(sessionKey, listState) {
        snapshotFlow {
            ScrollPositionSample(
                anchor = ScrollAnchorPosition(
                    firstVisibleItemIndex = listState.firstVisibleItemIndex,
                    firstVisibleItemScrollOffset = listState.firstVisibleItemScrollOffset
                ),
                hasOverflow = canScrollToBottom,
                isScrollInProgress = listState.isScrollInProgress,
                canScrollBackward = listState.canScrollBackward,
                isProgrammatic = programmaticScrollDepth > 0
            )
        }
            .distinctUntilChanged()
            .collect { sample ->
                val prev = lastObservedAnchor
                lastObservedAnchor = sample.anchor
                if (sample.isProgrammatic) return@collect
                var next = stickyScrollState
                if (sample.isScrollInProgress && prev != null) {
                    val delta = sample.anchor.compareTo(prev)
                    if (delta < 0 && (sample.canScrollBackward || sample.hasOverflow)) {
                        followScrollJob?.cancel()
                        followScrollJob = null
                        next = next.onUserScrollAway()
                    } else if (delta > 0) {
                        next = next.onUserScrollTowardBottom()
                    }
                }
                next = next.onScrollPositionSample(
                    hasOverflow = sample.hasOverflow,
                    isScrollInProgress = sample.isScrollInProgress,
                    canScrollBackward = sample.canScrollBackward
                )
                if (next != stickyScrollState) {
                    stickyScrollState = next
                }
            }
    }

    LaunchedEffect(sessionKey, listState) {
        snapshotFlow {
            val layout = listState.layoutInfo
            val lastVisible = layout.visibleItemsInfo.lastOrNull()
            ScrollFollowSignal(
                isPinned = stickyScrollState.isPinnedToBottom,
                hasCompletedInitial = stickyScrollState.hasCompletedInitialScroll,
                entriesCount = latestEntriesCount,
                totalItemsCount = layout.totalItemsCount,
                lastVisibleIndex = lastVisible?.index ?: -1,
                lastVisibleBottomPx = lastVisible?.let { it.offset + it.size } ?: 0,
                viewportEndOffsetPx = layout.viewportEndOffset,
                afterContentPaddingPx = layout.afterContentPadding,
                canScrollForward = listState.canScrollForward,
                isUserScrollInProgress = listState.isScrollInProgress && programmaticScrollDepth == 0
            )
        }
            .distinctUntilChanged()
            .collect { signal ->
                when {
                    shouldFollowTailOnSignal(signal) -> {
                        triggerProgrammaticScrollToBottom(signal.entriesCount)
                    }
                    signal.entriesCount > 0 &&
                        signal.totalItemsCount > 0 &&
                        signal.isPinned &&
                        !signal.hasCompletedInitial &&
                        !signal.isUserScrollInProgress -> {
                        stickyScrollState = stickyScrollState.onInitialScrollSettled()
                    }
                }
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

    val statusBarTopPadding = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val topContentPadding = statusBarTopPadding + 58.dp + if (findBarOpen) 56.dp else 0.dp

    LaunchedEffect(findBarOpen, activeFindEntryIndex, timelineEntries.size) {
        val targetIndex = activeFindEntryIndex ?: return@LaunchedEffect
        if (!findBarOpen || targetIndex !in timelineEntries.indices) return@LaunchedEffect
        val targetEntry = timelineEntries[targetIndex]
        if (targetEntry is ChatTimelineEntry.OperationGroup) {
            groupExpandOverrides[targetEntry.groupId] = true
        }
        followScrollJob?.cancel()
        followScrollJob = null
        stickyScrollState = stickyScrollState.onUserScrollAway()
        programmaticScrollDepth += 1
        try {
            listState.animateScrollToItem(index = targetIndex, scrollOffset = 0)
        } finally {
            lastObservedAnchor = ScrollAnchorPosition(
                firstVisibleItemIndex = listState.firstVisibleItemIndex,
                firstVisibleItemScrollOffset = listState.firstVisibleItemScrollOffset
            )
            programmaticScrollDepth = (programmaticScrollDepth - 1).coerceAtLeast(0)
        }
    }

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
            val pendingDraftText = uiState.pendingDraftPromptText?.takeIf { it.isNotBlank() }
            if (pendingDraftText != null && (activeSession == null || chatItems.isEmpty())) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(
                            start = 18.dp,
                            end = 18.dp,
                            top = topContentPadding,
                            bottom = 14.dp
                        )
                ) {
                    UserMessageBubble(
                        item = ChatItem.UserMessage(
                            id = "pending_draft_user_message",
                            seq = 0L,
                            timestamp = "",
                            text = pendingDraftText
                        ),
                        isMutatingSessionBranch = false,
                        cachedAttachmentFiles = emptyMap(),
                        onAttachmentClick = {},
                        onEditClick = {},
                        onRewindClick = {},
                        onForkClick = {}
                    )
                }
            } else if (activeSession == null) {
                EmptySessionPlaceholder(
                    projects = uiState.projects,
                    selectedDraftProjectId = uiState.effectiveDraftProjectId,
                    onSelectDraftProject = onSelectDraftProject,
                    onCreateSession = onOpenNewSessionDialog
                )
            } else if (chatItems.isEmpty() && !uiState.isLoadingHistory) {
                EmptyConversationPlaceholder(
                    session = activeSession,
                    projectName = uiState.activeProject?.name
                )
            } else {
                ChatTimelineList(
                    entries = timelineEntries,
                    listState = listState,
                    modifier = Modifier.nestedScroll(timelineNestedScrollConnection),
                    isTurnActive = isTurnActive,
                    isMutatingSessionBranch = uiState.isMutatingSessionBranch,
                    topContentPadding = topContentPadding,
                    cachedAttachmentFiles = uiState.cachedAttachmentFiles,
                    groupExpandOverrides = groupExpandOverrides,
                    matchedEntryIndices = matchedEntryIndexSet,
                    focusedEntryIndex = activeFindEntryIndex,
                    onToggleOperationGroup = { groupId, defaultExpanded ->
                        val current = groupExpandOverrides[groupId] ?: defaultExpanded
                        groupExpandOverrides[groupId] = !current
                    },
                    onAttachmentClick = onAttachmentClick,
                    onInspectDiffPath = onInspectDiffPath,
                    onLinkClick = onLinkClick,
                    onRequestEditMessage = { editingUserMessage = it },
                    onRewindToInput = onRewindToInput,
                    onForkFromSeq = onForkFromSeq,
                    onShowMessage = onShowMessage
                )

                val pendingPermissions = uiState.activeSessionPendingPermissions
                if (shouldShowJumpToBottom(stickyScrollState, canScrollToBottom)) {
                    if (pendingPermissions.isNotEmpty()) {
                        val agyColors = AgyTheme.colors
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = agyColors.warningContainer,
                            border = BorderStroke(1.dp, agyColors.warning.copy(alpha = 0.55f)),
                            shadowElevation = 3.dp,
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(end = 16.dp, bottom = 12.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .clickable {
                                    val targetPermission = pendingPermissions.first()
                                    stickyScrollState = stickyScrollState.onJumpToBottom()
                                    if (timelineEntries.isNotEmpty()) {
                                        triggerProgrammaticScrollToBottom(timelineEntries.size)
                                    }
                                    onOpenPermissionSheet(targetPermission)
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Shield,
                                    contentDescription = "跳转到待审批请求",
                                    tint = agyColors.warning,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = "待审批 ${pendingPermissions.size}",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = agyColors.warning
                                )
                            }
                        }
                    } else {
                        SmallFloatingActionButton(
                            onClick = {
                                stickyScrollState = stickyScrollState.onJumpToBottom()
                                if (timelineEntries.isNotEmpty()) {
                                    triggerProgrammaticScrollToBottom(timelineEntries.size)
                                }
                            },
                            containerColor = MaterialTheme.colorScheme.surface,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                            shape = CircleShape,
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(end = 16.dp, bottom = 12.dp)
                        ) {
                            Box(
                                modifier = Modifier.size(40.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.KeyboardArrowDown,
                                    contentDescription = if (isTurnActive) {
                                        "回到底部（有新内容输出中）"
                                    } else {
                                        "回到底部"
                                    },
                                    modifier = Modifier.size(18.dp)
                                )
                                if (isTurnActive) {
                                    val dotTransition = rememberInfiniteTransition(label = "jump_fab_live_dot")
                                    val dotAlpha by dotTransition.animateFloat(
                                        initialValue = 0.35f,
                                        targetValue = 1f,
                                        animationSpec = infiniteRepeatable(
                                            animation = tween(durationMillis = 900),
                                            repeatMode = RepeatMode.Reverse
                                        ),
                                        label = "jump_fab_live_dot_alpha"
                                    )
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .padding(top = 7.dp, end = 7.dp)
                                            .size(6.dp)
                                            .clip(CircleShape)
                                            .background(AgyTheme.colors.running.copy(alpha = dotAlpha))
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (findBarOpen && activeSession != null) {
                ConversationFindBar(
                    query = findQuery,
                    matchCount = findMatchIndices.size,
                    activeMatchPosition = activeFindMatchPos,
                    onQueryChange = { next ->
                        findQuery = next
                        activeFindMatchPos = 0
                    },
                    onPrevious = {
                        val nextPos = TranscriptFindHelper.stepMatchIndex(
                            currentIndex = activeFindMatchPos,
                            totalMatches = findMatchIndices.size,
                            delta = -1
                        )
                        if (nextPos >= 0) activeFindMatchPos = nextPos
                    },
                    onNext = {
                        val nextPos = TranscriptFindHelper.stepMatchIndex(
                            currentIndex = activeFindMatchPos,
                            totalMatches = findMatchIndices.size,
                            delta = 1
                        )
                        if (nextPos >= 0) activeFindMatchPos = nextPos
                    },
                    onClose = {
                        findQuery = ""
                        debouncedFindQuery = ""
                        activeFindMatchPos = 0
                        onCloseFindBar()
                    },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(
                            top = statusBarTopPadding + 56.dp,
                            start = 14.dp,
                            end = 14.dp
                        )
                )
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
                onAllowAllInSession = onAllowAllInSession,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
            )
        }

        // Queued mid-run interjections strip
        if (uiState.queuedPrompts.isNotEmpty()) {
            QueuedPromptsStrip(
                queuedPrompts = uiState.queuedPrompts,
                onSendQueuedNow = { item ->
                    stickyScrollState = stickyScrollState.onUserSendPrompt()
                    if (timelineEntries.isNotEmpty()) {
                        triggerProgrammaticScrollToBottom(timelineEntries.size)
                    }
                    onSendQueuedPromptNow(item.queueId)
                },
                onEditQueued = { item ->
                    val existingDraft = currentDraftTextRef.get().trim()
                    if (existingDraft.isNotEmpty() && existingDraft != item.text.trim()) {
                        pendingEditQueuedConflict = item to existingDraft
                    } else {
                        onEditQueuedPrompt(item, item.text)
                    }
                },
                onCancelQueued = onCancelQueuedPrompt,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)
            )
        }

        // Ephemeral `/btw` side-question floating card (never interrupts active turn or pollutes main timeline)
        val btwCard = uiState.btwCard
        if (btwCard != null) {
            BtwFloatingCard(
                state = btwCard,
                onLinkClick = onLinkClick,
                onPromoteToMain = onPromoteBtwToMain,
                onDismiss = onDismissBtwCard,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)
            )
        }

        // Codex-style composer: live status chips share the row with the project pill above the card,
        // context ring + model chip live inside the card's toolbar, and rarely used session/workspace
        // utilities (变更 / 文件 / 分支 / 上下文详情) are folded into the `+` popover.
        val contextUsage = uiState.activeContextUsage
        val hasContextUsage = activeSession != null && (
            (contextUsage != null && (contextUsage.hasWindowData || contextUsage.effectiveUsedTokens > 0L)) ||
                uiState.activeSessionMetrics?.hasAnyData == true
            )
        val contextLabel = contextUsage?.let { usage ->
            when {
                usage.hasWindowData -> ContextUsage.formatPercent(usage.computedPercent)
                usage.effectiveUsedTokens > 0L -> ContextUsage.formatTokenCount(usage.effectiveUsedTokens)
                else -> null
            }
        }
        val sessionHasProject = activeSession?.projectId?.isNotBlank() == true
        val worktreeTargetProjectId = activeSession?.projectId?.takeIf { it.isNotBlank() }
            ?: uiState.effectiveDraftProject?.id?.takeIf { it.isNotBlank() }
        val effectiveWorktreeSlug = uiState.activeSessionWorktreeSlug ?: uiState.draftWorktreeSlug
        val snippetContext = remember(
            uiState.activeBranchName,
            uiState.activeProject?.name,
            uiState.activeProject?.path,
            uiState.effectiveDraftProject?.name,
            uiState.effectiveDraftProject?.path,
            activeSession?.cwd
        ) {
            PromptSnippetContext(
                branch = uiState.activeBranchName,
                project = uiState.activeProject?.name ?: uiState.effectiveDraftProject?.name,
                cwd = activeSession?.cwd?.ifBlank { null }
                    ?: uiState.activeProject?.path
                    ?: uiState.effectiveDraftProject?.path
            )
        }

        // Signature ChatGPT-style floating pill composer (isolated TextField state + floating `+` popover + `/` slash autocomplete + mid-run interjection)
        ChatComposerBar(
            sessionKey = sessionKey,
            activeSession = activeSession,
            sessionConfig = uiState.activeSessionConfig,
            draftMode = uiState.draftMode,
            draftAutoApproveAll = uiState.draftAutoApproveAll,
            availableCommands = uiState.availableCommands,
            promptSnippets = uiState.promptSnippets,
            snippetContext = snippetContext,
            mentionContextProjectId = uiState.mentionContextProjectId,
            fileMentionState = uiState.fileMentionState,
            onFileMentionQueryChange = onFileMentionQueryChange,
            onResolveVirtualMention = onResolveVirtualMention,
            onSaveDraftText = onSaveDraftText,
            onPersistTypingDraft = onPersistTypingDraft,
            onDraftTextChanged = { currentDraftTextRef.set(it) },
            pendingSnippetInsertText = pendingSnippetInsertText,
            onConsumeSnippetInsertText = onConsumeSnippetInsertText,
            plusMenuPage = plusMenuPage,
            onPlusMenuPageChange = { plusMenuPage = it },
            onSelectModel = { onUpdateSessionConfig(it, null, null) },
            onSelectThinking = { onUpdateSessionConfig(null, it, null) },
            onSelectMode = { onUpdateSessionConfig(null, null, it) },
            onRefreshConfig = onRefreshSessionConfig,
            onOpenQuota = onOpenQuotaSheet,
            onOpenSnippets = onOpenSnippetsSheet,
            rollbackText = uiState.composerText,
            onConsumeRollbackText = onConsumeRollbackText,
            stagedAttachments = uiState.stagedAttachments,
            onPendingAttachmentClick = onPendingAttachmentClick,
            isSending = uiState.isSendingPrompt,
            isRunning = isTurnActive,
            hasSession = activeSession != null,
            hasServer = uiState.activeServer != null,
            draftProjectName = uiState.effectiveDraftProject?.name,
            projectSelectorTarget = projectSelectorTarget,
            onOpenProjectPicker = { showProjectPickerSheet = true },
            statusContent = when {
                activeSession != null -> {
                    {
                        ComposerStatusChips(
                            session = activeSession,
                            uiState = uiState,
                            onOpenAgentActivity = onOpenAgentActivitySheet,
                            onOpenGitBranchSwitcher = onOpenGitBranchSwitcher,
                            onOpenWorktrees = activeSession.projectId.takeIf { it.isNotBlank() }?.let { pid ->
                                { onOpenWorktreesSheet(pid) }
                            }
                        )
                    }
                }
                uiState.draftWorktreeSlug != null && worktreeTargetProjectId != null -> {
                    {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .clickable { onOpenWorktreesSheet(worktreeTargetProjectId) }
                        ) {
                            Text(
                                text = "wt: ${uiState.draftWorktreeSlug}",
                                style = AgyTheme.codeTypography.badgeMono,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                            )
                        }
                    }
                }
                else -> null
            },
            contextUsage = contextUsage,
            showContextChip = hasContextUsage,
            contextLabel = contextLabel,
            onOpenContextUsage = onOpenContextUsageSheet,
            hasProject = sessionHasProject,
            hasWorktreeProject = worktreeTargetProjectId != null,
            worktreeSlug = effectiveWorktreeSlug,
            dirtyCount = uiState.activeProject?.dirtyCount ?: 0,
            hasBranches = uiState.hasBranchTree,
            branchCount = uiState.sessionBranches.size,
            checkpointsCount = uiState.checkpoints.size,
            onOpenDiff = { onSelectTab(WorkspaceTab.DIFF) },
            onOpenFiles = { onSelectTab(WorkspaceTab.FILES) },
            onOpenWorktrees = worktreeTargetProjectId?.let { pid -> { onOpenWorktreesSheet(pid) } },
            onOpenBranches = onOpenBranchesSheet,
            onOpenCheckpoints = if (sessionHasProject && !uiState.checkpointsUnsupported) {
                onOpenCheckpointsSheet
            } else {
                null
            },
            onPickImage = {
                imagePickerLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
            },
            onPickFile = {
                filePickerLauncher.launch(arrayOf("*/*"))
            },
            onStageAttachmentUri = onStageAttachmentUri,
            onPasteError = onShowMessage,
            onShowMessage = onShowMessage,
            onRemoveAttachment = onRemoveStagedAttachment,
            onSend = { text, mode ->
                val isBtwCommand = uiState.stagedAttachments.isEmpty() &&
                    SlashCommandMatcher.parseBtwQuestion(text.trim()) != null
                onSendPrompt(text, mode)
                if (!isBtwCommand) {
                    stickyScrollState = stickyScrollState.onUserSendPrompt()
                    if (timelineEntries.isNotEmpty()) {
                        triggerProgrammaticScrollToBottom(timelineEntries.size)
                    }
                }
            },
            onInterruptAndSend = { text ->
                onInterruptAndSend(text)
                stickyScrollState = stickyScrollState.onUserSendPrompt()
                if (timelineEntries.isNotEmpty()) {
                    triggerProgrammaticScrollToBottom(timelineEntries.size)
                }
            },
            onCancel = onCancelTurn
        )
    }

    if (showProjectPickerSheet && uiState.activeServer != null) {
        ProjectSelectorBottomSheet(
            projects = uiState.projects,
            currentTarget = projectSelectorTarget,
            onSelectProjectId = { pickedId ->
                showProjectPickerSheet = false
                when (val action = resolveProjectSelectionAction(projectSelectorTarget, pickedId)) {
                    ProjectSelectionAction.DismissOnly -> Unit
                    is ProjectSelectionAction.SelectDraftProject -> {
                        onSelectDraftProject(action.projectId)
                    }
                    is ProjectSelectionAction.SwitchActiveSessionToNewDraft -> {
                        onSwitchProjectForNewDraft(action.projectId)
                    }
                }
            },
            onOpenWorktrees = { pid ->
                showProjectPickerSheet = false
                onOpenWorktreesSheet(pid)
            },
            worktreeSlug = uiState.activeSessionWorktreeSlug ?: uiState.draftWorktreeSlug,
            onDismiss = { showProjectPickerSheet = false }
        )
    }

    val queuedConflict = pendingEditQueuedConflict
    if (queuedConflict != null) {
        val (queuedItem, existingDraft) = queuedConflict
        AlertDialog(
            onDismissRequest = { pendingEditQueuedConflict = null },
            title = {
                Text(
                    text = "输入框已有草稿",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                )
            },
            text = {
                Text(
                    text = "撤回排队指令到输入框时，是否保留当前未发送草稿？",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingEditQueuedConflict = null
                        val merged = "$existingDraft\n\n${queuedItem.text}"
                        onEditQueuedPrompt(queuedItem, merged)
                    }
                ) {
                    Text("保留并追加")
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = {
                            pendingEditQueuedConflict = null
                            onEditQueuedPrompt(queuedItem, queuedItem.text)
                        }
                    ) {
                        Text("覆盖草稿")
                    }
                    TextButton(onClick = { pendingEditQueuedConflict = null }) {
                        Text("取消")
                    }
                }
            }
        )
    }

    val editingMsg = editingUserMessage
    if (editingMsg != null) {
        EditRewindMessageDialog(
            initialText = editingMsg.text,
            onConfirm = { newText ->
                editingUserMessage = null
                stickyScrollState = stickyScrollState.onUserSendPrompt()
                if (timelineEntries.isNotEmpty()) {
                    triggerProgrammaticScrollToBottom(timelineEntries.size)
                }
                onRewindAndEdit(editingMsg.seq, newText)
            },
            onDismiss = { editingUserMessage = null }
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
    isMutatingSessionBranch: Boolean,
    topContentPadding: Dp,
    cachedAttachmentFiles: Map<String, String>,
    groupExpandOverrides: Map<String, Boolean>,
    matchedEntryIndices: Set<Int> = emptySet(),
    focusedEntryIndex: Int? = null,
    onToggleOperationGroup: (groupId: String, defaultExpanded: Boolean) -> Unit,
    onAttachmentClick: (AttachmentSummary) -> Unit,
    onInspectDiffPath: (String) -> Unit,
    onLinkClick: (String) -> Unit,
    onRequestEditMessage: (ChatItem.UserMessage) -> Unit,
    onRewindToInput: (Long) -> Unit,
    onForkFromSeq: (Long) -> Unit,
    onShowMessage: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val lastActiveBoundary = remember(entries) {
        entries.indexOfLast { entry ->
            entry is ChatTimelineEntry.Single &&
                (entry.item is ChatItem.AgentMessage || entry.item is ChatItem.UserMessage)
        }
    }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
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
            val isMatched = index in matchedEntryIndices
            val isFocusedMatch = focusedEntryIndex == index
            val highlightModifier = when {
                isFocusedMatch -> Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f))
                    .border(
                        width = 1.5.dp,
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.55f),
                        shape = RoundedCornerShape(14.dp)
                    )
                    .padding(6.dp)
                isMatched -> Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.05f))
                    .border(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.22f),
                        shape = RoundedCornerShape(14.dp)
                    )
                    .padding(6.dp)
                else -> Modifier.fillMaxWidth()
            }
            Box(modifier = highlightModifier) {
                when (entry) {
                    is ChatTimelineEntry.Single -> {
                        val forceSettled = !isTurnActive || index < lastActiveBoundary
                        ChatTimelineItem(
                            item = entry.item,
                            forceSettled = forceSettled,
                            isMutatingSessionBranch = isMutatingSessionBranch,
                            cachedAttachmentFiles = cachedAttachmentFiles,
                            onAttachmentClick = onAttachmentClick,
                            onInspectDiffPath = onInspectDiffPath,
                            onLinkClick = onLinkClick,
                            onRequestEditMessage = onRequestEditMessage,
                            onRewindToInput = onRewindToInput,
                            onForkFromSeq = onForkFromSeq,
                            onShowMessage = onShowMessage
                        )
                    }
                    is ChatTimelineEntry.OperationGroup -> {
                        val defaultExpanded = entry.isActive || entry.hasFailure
                        val expanded = groupExpandOverrides[entry.groupId] ?: defaultExpanded
                        OperationGroupCard(
                            group = entry,
                            expanded = expanded,
                            onToggleExpanded = {
                                onToggleOperationGroup(entry.groupId, defaultExpanded)
                            }
                        )
                    }
                }
            }
        }
        item(key = "bottom_spacer", contentType = "bottom_spacer") {
            Spacer(modifier = Modifier.height(6.dp))
        }
    }
}

/**
 * Live status chips rendered on the same row as the project pill, right above the composer card.
 * Only genuinely live/safety-relevant state stays here (agent swarm activity, sandbox, allow-all);
 * navigation utilities (变更 / 文件 / 分支 / 上下文详情) live in the composer's `+` popover instead.
 */
@Composable
private fun ComposerStatusChips(
    session: SessionSummary,
    uiState: AgyUiState,
    onOpenAgentActivity: () -> Unit,
    onOpenGitBranchSwitcher: () -> Unit,
    onOpenWorktrees: (() -> Unit)? = null
) {
    val effectiveActivity = uiState.effectiveActiveAgentActivity
    val hasSwarmOrSubagents = effectiveActivity?.hasAnyActivity == true ||
        session.hasSwarm ||
        session.subagentCount > 0
    val isSandbox = session.isSandbox
    val isAutoApproveAll = session.autoApproveAll
    val worktreeSlug = uiState.activeSessionWorktreeSlug
    val branchName = if (session.projectId.isNotBlank()) uiState.activeBranchName else null

    if (!hasSwarmOrSubagents && !isSandbox && !isAutoApproveAll && worktreeSlug == null && branchName == null) return

    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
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
        if (worktreeSlug != null) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = if (onOpenWorktrees != null) {
                    Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(onClick = onOpenWorktrees)
                } else {
                    Modifier
                }
            ) {
                Text(
                    text = "wt: $worktreeSlug",
                    style = AgyTheme.codeTypography.badgeMono,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                )
            }
        }
        if (branchName != null) {
            val switcherSupported = !uiState.gitBranchesUnsupported
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = if (switcherSupported) {
                    Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(onClick = onOpenGitBranchSwitcher)
                } else {
                    Modifier
                }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.AccountTree,
                        contentDescription = "Git 分支",
                        modifier = Modifier.size(11.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = branchName,
                        style = AgyTheme.codeTypography.badgeMono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                    if (switcherSupported) {
                        Icon(
                            imageVector = Icons.Filled.ExpandMore,
                            contentDescription = "切换分支",
                            modifier = Modifier.size(12.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
        if (isSandbox) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = AgyTheme.colors.sandboxContainer
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Shield,
                        contentDescription = "沙箱模式",
                        modifier = Modifier.size(11.dp),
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
        if (isAutoApproveAll) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = AgyTheme.colors.warningContainer,
                border = BorderStroke(1.dp, AgyTheme.colors.warning.copy(alpha = 0.35f))
            ) {
                Text(
                    text = "全部允许",
                    style = MaterialTheme.typography.labelSmall,
                    color = AgyTheme.colors.onWarningContainer,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                )
            }
        }
    }
}

/**
 * Codex-style inline model chip inside the composer toolbar: shows `模型 · 思考深度` and opens the
 * `+` popover directly on the model page (thinking / mode stay one tap away via its back arrow).
 */
@Composable
private fun ComposerModelChip(
    modelLabel: String?,
    thinkingLabel: String?,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(start = 8.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = modelLabel ?: "模型",
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        if (!thinkingLabel.isNullOrBlank()) {
            Text(
                text = " · $thinkingLabel",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        }
        Icon(
            imageVector = Icons.Filled.KeyboardArrowDown,
            contentDescription = "切换模型与思考深度",
            modifier = Modifier.size(15.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ChatTimelineItem(
    item: ChatItem,
    forceSettled: Boolean,
    isMutatingSessionBranch: Boolean,
    cachedAttachmentFiles: Map<String, String>,
    onAttachmentClick: (AttachmentSummary) -> Unit,
    onInspectDiffPath: (String) -> Unit,
    onLinkClick: (String) -> Unit,
    onRequestEditMessage: (ChatItem.UserMessage) -> Unit,
    onRewindToInput: (Long) -> Unit,
    onForkFromSeq: (Long) -> Unit,
    onShowMessage: (String) -> Unit = {}
) {
    when (item) {
        is ChatItem.UserMessage -> UserMessageBubble(
            item = item,
            isMutatingSessionBranch = isMutatingSessionBranch,
            cachedAttachmentFiles = cachedAttachmentFiles,
            onAttachmentClick = onAttachmentClick,
            onEditClick = { onRequestEditMessage(item) },
            onRewindClick = { onRewindToInput(item.seq) },
            onForkClick = { onForkFromSeq(item.seq) }
        )
        is ChatItem.AgentMessage -> AgentMessageView(
            item = item,
            isMutatingSessionBranch = isMutatingSessionBranch,
            onLinkClick = onLinkClick,
            onForkFromHere = { onForkFromSeq(item.seq) },
            onShowMessage = onShowMessage
        )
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
 * ChatGPT-style right-aligned soft neutral pill bubble (20dp corners, max ~82% screen width)
 * with subtle Edit / Rewind / Branch micro-actions for persisted messages.
 * Avoids BoxWithConstraints/SubcomposeLayout inside LazyColumn for silky 60fps scrolling.
 */
@Composable
private fun UserMessageBubble(
    item: ChatItem.UserMessage,
    isMutatingSessionBranch: Boolean,
    cachedAttachmentFiles: Map<String, String>,
    onAttachmentClick: (AttachmentSummary) -> Unit,
    onEditClick: () -> Unit,
    onRewindClick: () -> Unit,
    onForkClick: () -> Unit
) {
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val bubbleMaxWidth = remember(screenWidthDp) { (screenWidthDp * 0.82f).dp }
    val isPersistedSeq = item.seq > 0L && item.seq < Long.MAX_VALUE - 1_000L

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(3.dp)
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

        if (isPersistedSeq) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier.padding(end = 4.dp)
            ) {
                MessageMicroActionButton(
                    icon = Icons.Filled.Edit,
                    label = "修改",
                    enabled = !isMutatingSessionBranch,
                    onClick = onEditClick
                )
                MessageMicroActionButton(
                    icon = Icons.AutoMirrored.Filled.Undo,
                    label = "回退",
                    enabled = !isMutatingSessionBranch,
                    onClick = onRewindClick
                )
                MessageMicroActionButton(
                    icon = Icons.Filled.AccountTree,
                    label = "分支",
                    enabled = !isMutatingSessionBranch,
                    onClick = onForkClick
                )
            }
        }
    }
}

@Composable
private fun MessageMicroActionButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 3.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            modifier = Modifier.size(12.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 0.68f else 0.35f)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 0.68f else 0.35f)
        )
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
                                Icons.AutoMirrored.Filled.InsertDriveFile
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
private fun AgentMessageView(
    item: ChatItem.AgentMessage,
    isMutatingSessionBranch: Boolean,
    onLinkClick: (String) -> Unit,
    onForkFromHere: () -> Unit,
    onShowMessage: (String) -> Unit = {}
) {
    val clipboard = LocalClipboardManager.current
    val haptics = LocalHapticFeedback.current
    var copied by remember(item.id) { mutableStateOf(false) }
    var showMetricsDetail by remember(item.id) { mutableStateOf(false) }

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
            isStreaming = item.isStreaming,
            onLinkClick = onLinkClick
        )

        if (item.isStreaming && item.text.isNotBlank()) {
            val liveTps = TurnMetrics.computeLiveTps(item.text, item.activeStreamMs)
            if (liveTps > 0.0) {
                Text(
                    text = "~${TurnMetrics.formatTps(liveTps)}",
                    style = AgyTheme.codeTypography.badgeMono,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
                )
            }
        }

        if (!item.isStreaming && item.text.isNotBlank()) {
            val metrics = item.turnMetrics?.takeIf { it.hasDisplayableMetrics }
            val compactMetrics = remember(metrics) { metrics?.formatCompactSummary().orEmpty() }
            val detailMetrics = remember(metrics) { metrics?.formatDetailBreakdown().orEmpty() }

            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    IconButton(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            clipboard.setText(AnnotatedString(item.text))
                            copied = true
                            onShowMessage("已复制回复内容")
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
                    if (item.seq > 0L) {
                        IconButton(
                            onClick = onForkFromHere,
                            enabled = !isMutatingSessionBranch,
                            modifier = Modifier.size(26.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.AccountTree,
                                contentDescription = "从此处分支",
                                modifier = Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                                    alpha = if (isMutatingSessionBranch) 0.35f else 0.72f
                                )
                            )
                        }
                    }
                    if (copied) {
                        Text(
                            text = "已复制",
                            style = MaterialTheme.typography.labelSmall,
                            color = AgyTheme.colors.online
                        )
                    } else if (compactMetrics.isNotBlank()) {
                        Text(
                            text = compactMetrics,
                            style = AgyTheme.codeTypography.badgeMono,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(enabled = detailMetrics.isNotBlank()) {
                                    showMetricsDetail = !showMetricsDetail
                                }
                                .padding(horizontal = 4.dp, vertical = 2.dp)
                        )
                    }
                }
                if (showMetricsDetail && detailMetrics.isNotBlank()) {
                    Text(
                        text = detailMetrics,
                        style = AgyTheme.codeTypography.badgeMono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.68f),
                        modifier = Modifier.padding(start = 4.dp)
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
 * 1-tap "立即发送" (`POST /queue/{id}/send`) and "取消" actions.
 */
@Composable
private fun QueuedPromptsStrip(
    queuedPrompts: List<QueuedPromptItem>,
    onSendQueuedNow: (QueuedPromptItem) -> Unit,
    onEditQueued: (QueuedPromptItem) -> Unit = {},
    onCancelQueued: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val maxCollapsedRows = 3
    var expanded by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(queuedPrompts.size) {
        if (queuedPrompts.size <= maxCollapsedRows && expanded) {
            expanded = false
        }
    }
    val visiblePrompts = if (expanded || queuedPrompts.size <= maxCollapsedRows) {
        queuedPrompts
    } else {
        queuedPrompts.take(maxCollapsedRows)
    }
    val hiddenCount = (queuedPrompts.size - maxCollapsedRows).coerceAtLeast(0)

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        visiblePrompts.forEach { item ->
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
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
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
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable { onSendQueuedNow(item) }
                    ) {
                        Text(
                            text = "立即发送",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                    if (item.text.isNotBlank()) {
                        IconButton(
                            onClick = { onEditQueued(item) },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Edit,
                                contentDescription = "编辑排队指令",
                                modifier = Modifier.size(15.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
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
        if (hiddenCount > 0) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .clickable { expanded = !expanded }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = if (expanded) "收起" else "展开其余 $hiddenCount 条",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

/**
 * Dismissible floating card for `/btw` side-questions placed directly above the composer.
 * Never interrupts an active main turn and never pollutes main chat history.
 */
@Composable
private fun BtwFloatingCard(
    state: BtwCardState,
    onLinkClick: (String) -> Unit,
    onPromoteToMain: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val clipboard = LocalClipboardManager.current
    val haptics = LocalHapticFeedback.current
    var copied by remember(state.question, state.answer) { mutableStateOf(false) }

    if (copied) {
        LaunchedEffect(Unit) {
            delay(1600)
            copied = false
        }
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 2.dp,
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh
                    ) {
                        Text(
                            text = "/btw 侧边提问",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                    if (!state.isLoading && state.durationMs > 0L) {
                        Text(
                            text = TurnMetrics.formatDurationMs(state.durationMs),
                            style = AgyTheme.codeTypography.badgeMono,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(26.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "关闭侧边提问",
                        modifier = Modifier.size(15.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Text(
                text = state.question,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            when {
                state.isLoading -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(vertical = 4.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "正在独立上下文中思考，不会打断当前主任务…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                !state.error.isNullOrBlank() -> {
                    Text(
                        text = state.error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                else -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        MarkdownRenderer(
                            markdown = state.answer,
                            isStreaming = false,
                            onLinkClick = onLinkClick
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                clipboard.setText(AnnotatedString(state.answer))
                                copied = true
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = if (copied) "已复制" else "复制",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (copied) AgyTheme.colors.online else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(
                            onClick = onPromoteToMain,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = "转为主对话",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EditRewindMessageDialog(
    initialText: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var editedText by remember(initialText) { mutableStateOf(initialText) }
    val trimmed = editedText.trim()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "修改并重发",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "将从此条消息回退历史记录，并在干净上下文中重新发送修改后的内容。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = editedText,
                    onValueChange = { editedText = it },
                    minLines = 2,
                    maxLines = 6,
                    placeholder = { Text("输入修改后的消息…") },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(trimmed) },
                enabled = trimmed.isNotEmpty()
            ) {
                Text("修改并重发")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}

/**
 * Signature ChatGPT-style floating pill composer with:
 * - Local isolated TextField state so typing NEVER recomposes the chat LazyColumn
 * - Never blocked during active runs: supports mid-run interjection (排队插话 / 打断并发送)
 *   alongside the circular Stop (■) button.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatComposerBar(
    sessionKey: String,
    activeSession: SessionSummary?,
    sessionConfig: SessionConfigOptions,
    draftMode: String? = null,
    draftAutoApproveAll: Boolean = false,
    availableCommands: List<SlashCommandItem>,
    promptSnippets: List<PromptSnippet> = emptyList(),
    snippetContext: PromptSnippetContext = PromptSnippetContext(),
    mentionContextProjectId: String?,
    fileMentionState: FileMentionState,
    onFileMentionQueryChange: (projectId: String?, query: String?) -> Unit,
    onResolveVirtualMention: (suspend (projectId: String, kind: VirtualMentionKind) -> Result<FormattedDiffContext?>)? = null,
    onSaveDraftText: (sessionKey: String, text: String) -> Unit,
    onPersistTypingDraft: (sessionKey: String, text: String) -> Unit = { _, _ -> },
    onDraftTextChanged: (String) -> Unit = {},
    pendingSnippetInsertText: String? = null,
    onConsumeSnippetInsertText: () -> Unit = {},
    plusMenuPage: ComposerPlusMenuPage?,
    onPlusMenuPageChange: (ComposerPlusMenuPage?) -> Unit,
    onSelectModel: (String) -> Unit,
    onSelectThinking: (String) -> Unit,
    onSelectMode: (String) -> Unit,
    onRefreshConfig: () -> Unit,
    onOpenQuota: () -> Unit,
    onOpenSnippets: (() -> Unit)? = null,
    rollbackText: String,
    onConsumeRollbackText: () -> Unit,
    stagedAttachments: List<PendingAttachment>,
    onPendingAttachmentClick: (PendingAttachment) -> Unit,
    isSending: Boolean,
    isRunning: Boolean,
    hasSession: Boolean,
    hasServer: Boolean,
    draftProjectName: String?,
    projectSelectorTarget: ResolvedProjectTarget,
    onOpenProjectPicker: () -> Unit,
    statusContent: (@Composable () -> Unit)? = null,
    contextUsage: ContextUsage? = null,
    showContextChip: Boolean = false,
    contextLabel: String? = null,
    onOpenContextUsage: () -> Unit = {},
    hasProject: Boolean = false,
    hasWorktreeProject: Boolean = hasProject,
    worktreeSlug: String? = null,
    dirtyCount: Int = 0,
    hasBranches: Boolean = false,
    branchCount: Int = 0,
    checkpointsCount: Int = 0,
    onOpenDiff: () -> Unit = {},
    onOpenFiles: () -> Unit = {},
    onOpenWorktrees: (() -> Unit)? = null,
    onOpenBranches: () -> Unit = {},
    onOpenCheckpoints: (() -> Unit)? = null,
    onPickImage: () -> Unit,
    onPickFile: () -> Unit,
    onStageAttachmentUri: (String) -> Unit,
    onPasteError: (String) -> Unit,
    onShowMessage: (String) -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onSend: (text: String, mode: String) -> Unit,
    onInterruptAndSend: (text: String) -> Unit,
    onCancel: () -> Unit
) {
    val agyColors = AgyTheme.colors
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()
    val currentSessionKey by rememberUpdatedState(sessionKey)
    var isResolvingVirtualMention by remember(sessionKey) { mutableStateOf(false) }
    var hasObservedNonEmptyDraft by remember(sessionKey) { mutableStateOf(false) }

    val draftState = rememberSaveable(sessionKey, saver = TextFieldState.Saver) {
        TextFieldState()
    }
    var slashPopoverDismissedForText by remember(sessionKey) { mutableStateOf<String?>(null) }
    var mentionPopoverDismissedForToken by remember(sessionKey) { mutableStateOf<String?>(null) }
    var preferInterrupt by rememberSaveable(sessionKey) { mutableStateOf(false) }
    var twoTapStopState by remember(sessionKey) { mutableStateOf(TwoTapStopState()) }
    val isStopArmed = isRunning && twoTapStopState.armedAtMs != null

    LaunchedEffect(isRunning, twoTapStopState.armedAtMs) {
        val armedAt = twoTapStopState.armedAtMs ?: return@LaunchedEffect
        if (!isRunning) {
            twoTapStopState = TwoTapStopState()
            return@LaunchedEffect
        }
        val remainingMs = (armedAt + TwoTapStopGuard.WINDOW_MS) - System.currentTimeMillis()
        if (remainingMs > 0L) {
            delay(remainingMs)
        }
        if (twoTapStopState.armedAtMs == armedAt) {
            twoTapStopState = TwoTapStopState()
        }
    }

    DisposableEffect(sessionKey) {
        onDispose {
            val snapshot = draftState.text.toString()
            if (hasObservedNonEmptyDraft || snapshot.isNotEmpty()) {
                onSaveDraftText(sessionKey, snapshot)
            }
        }
    }

    var clipboardImageSignature by remember { mutableStateOf<String?>(null) }
    var dismissedClipSignature by rememberSaveable { mutableStateOf<String?>(null) }
    var stagedClipSignature by rememberSaveable { mutableStateOf<String?>(null) }
    var isPastingClipboardImage by remember { mutableStateOf(false) }

    val refreshClipboardHint = remember(context) {
        {
            clipboardImageSignature = PastedImageHelper.detectClipboardImageSignature(context)
        }
    }

    LaunchedEffect(Unit) {
        refreshClipboardHint()
    }

    DisposableEffect(lifecycleOwner, refreshClipboardHint) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshClipboardHint()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    DisposableEffect(context, refreshClipboardHint) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val listener = ClipboardManager.OnPrimaryClipChangedListener {
            refreshClipboardHint()
        }
        runCatching { cm?.addPrimaryClipChangedListener(listener) }
        onDispose {
            runCatching { cm?.removePrimaryClipChangedListener(listener) }
        }
    }

    val draftText = draftState.text.toString()
    val cursorIndex = draftState.selection.end.coerceIn(0, draftText.length)
    LaunchedEffect(draftText) {
        onDraftTextChanged(draftText)
        if (slashPopoverDismissedForText != null && slashPopoverDismissedForText != draftText) {
            slashPopoverDismissedForText = null
        }
    }
    LaunchedEffect(pendingSnippetInsertText) {
        val snippetBody = pendingSnippetInsertText ?: return@LaunchedEffect
        val existing = draftState.text.toString()
        val nextText = if (existing.isBlank()) {
            snippetBody
        } else {
            val separator = if (existing.endsWith("\n")) "\n" else "\n\n"
            existing + separator + snippetBody
        }
        draftState.setTextAndPlaceCursorAtEnd(nextText)
        hasObservedNonEmptyDraft = true
        onPersistTypingDraft(currentSessionKey, nextText)
        slashPopoverDismissedForText = null
        onConsumeSnippetInsertText()
    }
    LaunchedEffect(sessionKey, draftText) {
        if (draftText.isNotEmpty()) {
            hasObservedNonEmptyDraft = true
        } else if (!hasObservedNonEmptyDraft) {
            return@LaunchedEffect
        }
        delay(300L)
        onPersistTypingDraft(sessionKey, draftText)
    }

    val canCompose = hasSession || hasServer

    val slashPopoverState = remember(
        availableCommands,
        promptSnippets,
        draftText,
        canCompose,
        hasSession,
        slashPopoverDismissedForText
    ) {
        resolveComposerSlashPopoverState(
            availableCommands = availableCommands,
            draftText = draftText,
            canCompose = canCompose,
            hasSession = hasSession,
            dismissedForText = slashPopoverDismissedForText,
            snippets = promptSnippets
        )
    }

    val mentionTrigger = remember(
        draftText,
        cursorIndex,
        mentionContextProjectId,
        slashPopoverState.isVisible
    ) {
        if (mentionContextProjectId.isNullOrBlank() || slashPopoverState.isVisible) {
            null
        } else {
            FileMentionMatcher.detectMentionTrigger(draftText, cursorIndex)
        }
    }

    LaunchedEffect(mentionTrigger?.rawToken) {
        if (mentionPopoverDismissedForToken != null &&
            mentionPopoverDismissedForToken != mentionTrigger?.rawToken
        ) {
            mentionPopoverDismissedForToken = null
        }
    }

    LaunchedEffect(
        mentionContextProjectId,
        mentionTrigger?.rawToken,
        mentionPopoverDismissedForToken,
        canCompose
    ) {
        if (!canCompose ||
            mentionContextProjectId.isNullOrBlank() ||
            mentionTrigger == null ||
            mentionPopoverDismissedForToken == mentionTrigger.rawToken
        ) {
            onFileMentionQueryChange(null, null)
        } else {
            onFileMentionQueryChange(mentionContextProjectId, mentionTrigger.query)
        }
    }

    val isPlusMenuOpen = plusMenuPage != null
    val plusRotation by animateFloatAsState(
        targetValue = if (isPlusMenuOpen) 45f else 0f,
        animationSpec = tween(durationMillis = 150),
        label = "plus_icon_rotation"
    )

    // Restore text cleanly on send-failure rollback, cancel-to-draft, or rewind-to-input
    LaunchedEffect(rollbackText) {
        if (rollbackText.isNotBlank()) {
            draftState.setTextAndPlaceCursorAtEnd(rollbackText)
            onConsumeRollbackText()
        }
    }

    // Reset interrupt toggle when turn finishes
    LaunchedEffect(isRunning) {
        if (!isRunning) {
            preferInterrupt = false
        }
    }

    val hasInput = draftText.isNotBlank() || stagedAttachments.isNotEmpty()
    val canSend = canCompose && !isSending && hasInput

    val receiveContentListener = remember(context, canCompose, onStageAttachmentUri, onPasteError) {
        ReceiveContentListener { transferableContent ->
            if (!canCompose) return@ReceiveContentListener transferableContent
            val clipData = transferableContent.clipEntry.clipData
            val clipMimes = PastedImageHelper.extractClipMimeTypes(clipData.description)
            val hasDirectImage = transferableContent.hasMediaType(MediaType.Image)
            if (!hasDirectImage &&
                PastedImageHelper.shouldInspectClipboardForImage(clipMimes) == ClipboardInspectionHint.NOT_IMAGE
            ) {
                return@ReceiveContentListener transferableContent
            }

            transferableContent.consume { item ->
                val uri = item.uri ?: return@consume false
                val resolvedMime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
                val displayName = PastedImageHelper.queryDisplayName(context, uri)
                if (!PastedImageHelper.isImageClipCandidate(clipMimes, resolvedMime, displayName)) {
                    return@consume false
                }
                // Acquire stream synchronously while IME/system temporary URI read grant is active,
                // then immediately copy bytes into app cache on Dispatchers.IO.
                val openedStream = runCatching {
                    context.contentResolver.openInputStream(uri)
                }.getOrNull() ?: return@consume false

                val hintedMime = resolvedMime ?: clipMimes.firstOrNull { PastedImageHelper.isImageMimeType(it) }
                clipboardImageSignature?.let { stagedClipSignature = it }
                coroutineScope.launch(Dispatchers.IO) {
                    val cached = PastedImageHelper.cachePastedImageFromStream(
                        context = context,
                        inputStream = openedStream,
                        hintedMime = hintedMime,
                        hintedDisplayName = displayName
                    )
                    withContext(Dispatchers.Main) {
                        cached.onSuccess { durableUri ->
                            onStageAttachmentUri(durableUri.toString())
                        }.onFailure { err ->
                            onPasteError(err.message ?: "粘贴图片失败")
                        }
                    }
                }
                true
            }
        }
    }

    val showClipboardImagePill = canCompose &&
        clipboardImageSignature != null &&
        clipboardImageSignature != dismissedClipSignature &&
        clipboardImageSignature != stagedClipSignature

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding()
            .imePadding()
            .padding(start = 14.dp, end = 14.dp, top = 6.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (slashPopoverState.isVisible) {
            SlashCommandPopover(
                commands = slashPopoverState.commands,
                onSelect = { cmd ->
                    draftState.setTextAndPlaceCursorAtEnd(cmd.insertText)
                    slashPopoverDismissedForText = null
                },
                onDismiss = { slashPopoverDismissedForText = draftText },
                snippets = slashPopoverState.snippets,
                onSelectSnippet = { snippet ->
                    val expanded = PromptSnippetHelper.expandSnippet(snippet.body, snippetContext)
                    draftState.setTextAndPlaceCursorAtEnd(expanded)
                    hasObservedNonEmptyDraft = true
                    onPersistTypingDraft(currentSessionKey, expanded)
                    slashPopoverDismissedForText = null
                },
                emptyHint = if (slashPopoverState.showColdDraftEmptyHint) {
                    COLD_DRAFT_SLASH_EMPTY_HINT
                } else {
                    null
                },
                onRefresh = if (slashPopoverState.showColdDraftEmptyHint) {
                    onRefreshConfig
                } else {
                    null
                }
            )
        }

        val activeMentionTrigger = mentionTrigger
        if (activeMentionTrigger != null &&
            fileMentionState.isOpen &&
            mentionPopoverDismissedForToken != activeMentionTrigger.rawToken
        ) {
            FileMentionPopover(
                state = fileMentionState,
                onSelect = { file ->
                    if (fileMentionState.isStale) return@FileMentionPopover
                    val currentText = draftState.text.toString()
                    val currentCursor = draftState.selection.end.coerceIn(0, currentText.length)
                    val liveTrigger = FileMentionMatcher.detectMentionTrigger(currentText, currentCursor)
                        ?: activeMentionTrigger
                    val (updatedText, nextCursor) = FileMentionMatcher.applyMentionSelection(
                        text = currentText,
                        trigger = liveTrigger,
                        file = file
                    )
                    draftState.edit {
                        replace(0, length, updatedText)
                        selection = TextRange(nextCursor.coerceIn(0, length))
                    }
                    mentionPopoverDismissedForToken = null
                    onFileMentionQueryChange(null, null)
                },
                onSelectVirtual = if (onResolveVirtualMention != null && !mentionContextProjectId.isNullOrBlank()) {
                    { kind ->
                        if (!isResolvingVirtualMention) {
                            val targetProjectId = mentionContextProjectId
                            val originSessionKey = sessionKey
                            val fallbackTrigger = activeMentionTrigger
                            mentionPopoverDismissedForToken = null
                            onFileMentionQueryChange(null, null)
                            isResolvingVirtualMention = true
                            coroutineScope.launch {
                                try {
                                    val result = onResolveVirtualMention(targetProjectId, kind)
                                    if (currentSessionKey != originSessionKey) return@launch
                                    result.onSuccess { formatted ->
                                        if (formatted == null) {
                                            onShowMessage(if (kind.staged) "当前没有已暂存改动" else "当前没有未暂存改动")
                                        } else {
                                            val currentText = draftState.text.toString()
                                            val currentCursor = draftState.selection.end.coerceIn(0, currentText.length)
                                            val liveTrigger = FileMentionMatcher.detectMentionTrigger(currentText, currentCursor)
                                                ?: fallbackTrigger.takeIf {
                                                    it.startIndex >= 0 &&
                                                        it.endIndex <= currentText.length &&
                                                        currentText.substring(it.startIndex, it.endIndex) == it.rawToken
                                                }
                                            val (updatedText, nextCursor) = if (liveTrigger != null) {
                                                FileMentionMatcher.replaceMentionWithText(
                                                    text = currentText,
                                                    trigger = liveTrigger,
                                                    replacement = formatted.block
                                                )
                                            } else {
                                                val prefix = if (currentText.isEmpty() || currentText.endsWith("\n")) {
                                                    currentText
                                                } else {
                                                    "$currentText\n"
                                                }
                                                val next = prefix + formatted.block
                                                next to next.length
                                            }
                                            draftState.edit {
                                                replace(0, length, updatedText)
                                                selection = TextRange(nextCursor.coerceIn(0, length))
                                            }
                                            hasObservedNonEmptyDraft = true
                                            onPersistTypingDraft(originSessionKey, updatedText)
                                            if (formatted.truncated) {
                                                onShowMessage("已插入 ${kind.label}（已截断至 300 行 / 12,000 字符内）")
                                            }
                                        }
                                    }.onFailure { err ->
                                        onShowMessage("获取 ${kind.label} 失败：${err.message ?: "请稍后重试"}")
                                    }
                                } finally {
                                    isResolvingVirtualMention = false
                                }
                            }
                        }
                    }
                } else {
                    null
                },
                onDismiss = {
                    mentionPopoverDismissedForToken = activeMentionTrigger.rawToken
                    onFileMentionQueryChange(null, null)
                }
            )
        }

        if (showClipboardImagePill) {
            val currentSig = clipboardImageSignature
            ClipboardImageQuickPastePill(
                isLoading = isPastingClipboardImage,
                onPaste = {
                    if (isPastingClipboardImage) return@ClipboardImageQuickPastePill
                    isPastingClipboardImage = true
                    coroutineScope.launch(Dispatchers.IO) {
                        val extracted = PastedImageHelper.extractAndCacheClipboardImages(context)
                        withContext(Dispatchers.Main) {
                            isPastingClipboardImage = false
                            extracted.onSuccess { uris ->
                                if (uris.isNotEmpty()) {
                                    uris.forEach { onStageAttachmentUri(it.toString()) }
                                    stagedClipSignature = currentSig
                                } else {
                                    dismissedClipSignature = currentSig
                                    onPasteError("未能在剪贴板中读取到图片")
                                }
                            }.onFailure { err ->
                                dismissedClipSignature = currentSig
                                onPasteError(err.message ?: "读取剪贴板图片失败")
                            }
                        }
                    }
                },
                onDismiss = { dismissedClipSignature = currentSig }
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
                    label = "即时插话",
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

        // Codex-style context row above the card: project pill (left) + live status chips (right)
        if (hasServer) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    ComposerProjectSelectorPill(
                        target = projectSelectorTarget,
                        onClick = {
                            if (isPlusMenuOpen) {
                                onPlusMenuPageChange(null)
                            }
                            onOpenProjectPicker()
                        }
                    )
                }
                if (statusContent != null) {
                    Box(modifier = Modifier.widthIn(max = 220.dp)) {
                        statusContent()
                    }
                }
            }
        }

        val modelSummary = remember(sessionConfig, activeSession) {
            resolveComposerModelSummary(sessionConfig, activeSession)
        }

        Box(modifier = Modifier.fillMaxWidth()) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = agyColors.composerBackground,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 6.dp)
            ) {
                // Borderless input (NEVER disabled while running, supports IME/clipboard image paste,
                // and immediately usable in zero-session draft mode!)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 10.dp, end = 10.dp, top = 9.dp, bottom = 6.dp)
                ) {
                    if (draftText.isEmpty()) {
                        Text(
                            text = when {
                                !canCompose -> "请先连接服务器"
                                !hasSession && !draftProjectName.isNullOrBlank() -> "在 $draftProjectName 中输入消息或 / 命令…"
                                !hasSession -> "无项目 · 输入消息或 / 命令直接开始…"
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
                        state = draftState,
                        enabled = canCompose,
                        lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 6),
                        textStyle = MaterialTheme.typography.bodyLarge.copy(
                            color = MaterialTheme.colorScheme.onSurface
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.onSurface),
                        modifier = Modifier
                            .fillMaxWidth()
                            .contentReceiver(receiveContentListener)
                            .onFocusChanged { focusState ->
                                if (focusState.isFocused) {
                                    refreshClipboardHint()
                                }
                            }
                    )
                }

                // Toolbar: [+]  [model · thinking]  ……  [context ring]  [stop] [send]
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    // Leading `+` button; popover is anchored to the outer composer container Box so it
                    // opens cleanly above the input field without covering the placeholder/text row.
                    Surface(
                        shape = CircleShape,
                        color = if (isPlusMenuOpen) {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        } else {
                            MaterialTheme.colorScheme.surface.copy(alpha = 0f)
                        },
                        modifier = Modifier
                            .size(36.dp)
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
                                contentDescription = if (isPlusMenuOpen) "关闭扩展菜单" else "附件、模型与更多选项",
                                modifier = Modifier
                                    .size(22.dp)
                                    .graphicsLayer { rotationZ = plusRotation },
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }

                    if (canCompose) {
                        ComposerModelChip(
                            modelLabel = modelSummary.modelLabel,
                            thinkingLabel = modelSummary.thinkingLabel,
                            enabled = !isSending,
                            onClick = { onPlusMenuPageChange(ComposerPlusMenuPage.MODEL) },
                            modifier = Modifier.widthIn(max = 176.dp)
                        )
                    }

                    Spacer(modifier = Modifier.weight(1f))

                    if (showContextChip) {
                        ContextUsageChip(
                            usage = contextUsage,
                            onClick = onOpenContextUsage,
                            compact = true
                        )
                    }

                    // Trailing action buttons:
                    // - Running & empty: circular Stop (■) with 3s two-tap accidental-cancel guard
                    // - Running & non-empty: compact Stop (■) + high-contrast Send/Interject (↑)
                    // - Idle: high-contrast Send (↑)
                    if (isRunning) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = when {
                                isStopArmed -> MaterialTheme.colorScheme.errorContainer
                                hasInput -> MaterialTheme.colorScheme.surface
                                else -> agyColors.sendButtonBackground
                            },
                            border = when {
                                isStopArmed -> BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.7f))
                                hasInput -> BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                                else -> null
                            },
                            modifier = Modifier
                                .height(36.dp)
                                .then(if (isStopArmed) Modifier else Modifier.width(36.dp))
                                .clip(RoundedCornerShape(999.dp))
                                .clickable {
                                    when (val decision = TwoTapStopGuard.onTap(twoTapStopState, System.currentTimeMillis())) {
                                        is TwoTapStopDecision.Armed -> {
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            twoTapStopState = decision.nextState
                                            onShowMessage("再点一次停止当前任务")
                                        }
                                        is TwoTapStopDecision.Confirmed -> {
                                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                            twoTapStopState = decision.nextState
                                            onCancel()
                                        }
                                    }
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = if (isStopArmed) 10.dp else 0.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Stop,
                                    contentDescription = if (isStopArmed) "再点一次停止" else "停止生成",
                                    tint = when {
                                        isStopArmed -> MaterialTheme.colorScheme.error
                                        hasInput -> MaterialTheme.colorScheme.onSurface
                                        else -> agyColors.sendButtonContent
                                    },
                                    modifier = Modifier.size(18.dp)
                                )
                                if (isStopArmed) {
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = "再点一次停止",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        maxLines = 1
                                    )
                                }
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
                                .size(36.dp)
                                .clip(CircleShape)
                                .clickable(enabled = canSend) {
                                    val textToSend = draftState.text.toString()
                                    draftState.clearText()
                                    slashPopoverDismissedForText = null
                                    mentionPopoverDismissedForToken = null
                                    onFileMentionQueryChange(null, null)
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

            if (plusMenuPage != null) {
                ComposerPlusMenuPopup(
                    initialPage = plusMenuPage,
                    hasSession = hasSession,
                    canAttach = canCompose,
                    canInsertSlashCommand = canCompose,
                    activeSession = activeSession,
                    sessionConfig = sessionConfig,
                    draftMode = draftMode,
                    draftAutoApproveAll = draftAutoApproveAll,
                    onPickImage = onPickImage,
                    onPickFile = onPickFile,
                    onSelectModel = onSelectModel,
                    onSelectThinking = onSelectThinking,
                    onSelectMode = onSelectMode,
                    onRefreshOptions = onRefreshConfig,
                    onOpenQuota = onOpenQuota,
                    onInsertSlashCommand = {
                        val nextText = buildSlashTriggerDraftText(draftState.text.toString())
                        draftState.setTextAndPlaceCursorAtEnd(nextText)
                        slashPopoverDismissedForText = null
                    },
                    onOpenSnippets = onOpenSnippets,
                    snippetCount = promptSnippets.size,
                    hasProject = hasProject,
                    hasWorktreeProject = hasWorktreeProject,
                    worktreeSlug = worktreeSlug,
                    dirtyCount = dirtyCount,
                    hasBranches = hasBranches,
                    branchCount = branchCount,
                    checkpointsCount = checkpointsCount,
                    contextLabel = contextLabel,
                    onOpenDiff = onOpenDiff,
                    onOpenFiles = onOpenFiles,
                    onOpenWorktrees = onOpenWorktrees,
                    onOpenBranches = onOpenBranches,
                    onOpenCheckpoints = onOpenCheckpoints,
                    onOpenContextUsage = if (hasSession) onOpenContextUsage else null,
                    onDismiss = { onPlusMenuPageChange(null) }
                )
            }
        }
    }
}

@Composable
private fun ClipboardImageQuickPastePill(
    isLoading: Boolean,
    onPaste: () -> Unit,
    onDismiss: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Start
    ) {
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(enabled = !isLoading, onClick = onPaste)
                        .padding(end = 6.dp, top = 2.dp, bottom = 2.dp)
                ) {
                    if (isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 1.8.dp,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Image,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Text(
                        text = if (isLoading) "正在读取图片…" else "粘贴剪贴板图片",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(22.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "忽略剪贴板图片",
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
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
                    imageVector = Icons.AutoMirrored.Filled.InsertDriveFile,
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
    onCreateSession: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            painter = painterResource(id = R.drawable.ic_notification),
            contentDescription = null,
            modifier = Modifier.size(34.dp),
            tint = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(14.dp))
        Text(
            text = "有什么我可以帮你？",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "直接在下方输入即可开始，或先选择工作区。",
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
                label = "无项目",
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
        Spacer(modifier = Modifier.height(14.dp))
        // Session list is already one tap away via the top-left drawer ball; keep only the
        // advanced creation entry (sandbox / custom title) as a quiet secondary action.
        TextButton(onClick = onCreateSession) {
            Icon(
                imageVector = Icons.Filled.Tune,
                contentDescription = null,
                modifier = Modifier.size(15.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = "高级新建（沙箱 / 标题）",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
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
                add("无项目")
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

internal data class ComposerSlashPopoverState(
    val commands: List<SlashCommandItem> = emptyList(),
    val snippets: List<PromptSnippet> = emptyList(),
    val showColdDraftEmptyHint: Boolean = false
) {
    val isVisible: Boolean
        get() = commands.isNotEmpty() || snippets.isNotEmpty() || showColdDraftEmptyHint
}

internal fun resolveComposerSlashPopoverState(
    availableCommands: List<SlashCommandItem>,
    draftText: String,
    canCompose: Boolean,
    hasSession: Boolean,
    dismissedForText: String?,
    snippets: List<PromptSnippet> = emptyList()
): ComposerSlashPopoverState {
    if (!canCompose || dismissedForText == draftText) {
        return ComposerSlashPopoverState()
    }
    val prefix = SlashCommandMatcher.extractPrefix(draftText)
        ?: return ComposerSlashPopoverState()
    val candidates = if (hasSession) {
        SlashCommandMatcher.withBuiltins(availableCommands)
    } else {
        availableCommands.filterNot { it.bareName.equals("btw", ignoreCase = true) }
    }
    val matched = SlashCommandMatcher.filter(candidates, draftText)
    val matchedSnippets = if (snippets.isEmpty()) {
        emptyList()
    } else {
        PromptSnippetHelper.matchSlashQuery(
            snippets = snippets,
            draftText = draftText,
            excludedBareNames = candidates.map { it.bareName }.toSet()
        )
    }
    val showEmptyHint = !hasSession && prefix.isEmpty() && matched.isEmpty()
    return ComposerSlashPopoverState(
        commands = matched,
        snippets = matchedSnippets,
        showColdDraftEmptyHint = showEmptyHint
    )
}

internal fun buildSlashTriggerDraftText(currentText: String): String {
    if (currentText.isBlank()) return "/"
    if (SlashCommandMatcher.extractPrefix(currentText) != null) return currentText
    val trimmed = currentText.trim()
    return "/${trimmed.removePrefix("/")}"
}

internal enum class UserScrollDirection {
    NONE,
    TOWARD_TOP,
    TOWARD_BOTTOM
}

internal data class ScrollAnchorPosition(
    val firstVisibleItemIndex: Int,
    val firstVisibleItemScrollOffset: Int
) : Comparable<ScrollAnchorPosition> {
    override fun compareTo(other: ScrollAnchorPosition): Int {
        val indexDiff = firstVisibleItemIndex.compareTo(other.firstVisibleItemIndex)
        return if (indexDiff != 0) {
            indexDiff
        } else {
            firstVisibleItemScrollOffset.compareTo(other.firstVisibleItemScrollOffset)
        }
    }
}

private data class ScrollPositionSample(
    val anchor: ScrollAnchorPosition,
    val hasOverflow: Boolean,
    val isScrollInProgress: Boolean,
    val canScrollBackward: Boolean,
    val isProgrammatic: Boolean
)

internal data class StickyBottomScrollState(
    val isPinnedToBottom: Boolean = true,
    val hasCompletedInitialScroll: Boolean = false,
    val lastUserScrollDirection: UserScrollDirection = UserScrollDirection.NONE
) {
    fun onInitialScrollSettled(): StickyBottomScrollState =
        if (hasCompletedInitialScroll) this else copy(hasCompletedInitialScroll = true)

    fun onUserScrollAway(): StickyBottomScrollState = copy(
        isPinnedToBottom = false,
        hasCompletedInitialScroll = true,
        lastUserScrollDirection = UserScrollDirection.TOWARD_TOP
    )

    fun onUserScrollTowardBottom(): StickyBottomScrollState =
        if (lastUserScrollDirection == UserScrollDirection.TOWARD_BOTTOM) {
            this
        } else {
            copy(lastUserScrollDirection = UserScrollDirection.TOWARD_BOTTOM)
        }

    fun onScrollPositionSample(
        hasOverflow: Boolean,
        isScrollInProgress: Boolean,
        canScrollBackward: Boolean
    ): StickyBottomScrollState {
        // Never unpin from tail overflow growth alone so tall single-frame streaming bursts stay
        // pinned unless the user genuinely scrolled upward toward earlier messages.
        if (isPinnedToBottom) return this
        if (hasOverflow) {
            return if (!isScrollInProgress && lastUserScrollDirection != UserScrollDirection.NONE) {
                copy(lastUserScrollDirection = UserScrollDirection.NONE)
            } else {
                this
            }
        }
        val shouldRepin = !canScrollBackward ||
            lastUserScrollDirection == UserScrollDirection.TOWARD_BOTTOM ||
            !isScrollInProgress
        return if (shouldRepin) {
            copy(
                isPinnedToBottom = true,
                lastUserScrollDirection = UserScrollDirection.NONE
            )
        } else {
            this
        }
    }

    fun onJumpToBottom(): StickyBottomScrollState = copy(
        isPinnedToBottom = true,
        hasCompletedInitialScroll = true,
        lastUserScrollDirection = UserScrollDirection.NONE
    )

    fun onUserSendPrompt(): StickyBottomScrollState = onJumpToBottom()
}

internal data class ScrollFollowSignal(
    val isPinned: Boolean,
    val hasCompletedInitial: Boolean,
    val entriesCount: Int,
    val totalItemsCount: Int,
    val lastVisibleIndex: Int,
    val lastVisibleBottomPx: Int,
    val viewportEndOffsetPx: Int,
    val afterContentPaddingPx: Int,
    val canScrollForward: Boolean,
    val isUserScrollInProgress: Boolean
)

internal fun shouldFollowTailOnSignal(signal: ScrollFollowSignal): Boolean {
    if (signal.entriesCount <= 0 || signal.totalItemsCount <= 0) return false
    if (!signal.isPinned || signal.isUserScrollInProgress) return false
    if (!signal.hasCompletedInitial) {
        return signal.canScrollForward || signal.lastVisibleIndex < signal.totalItemsCount - 1
    }
    if (!signal.canScrollForward) return false
    if (signal.lastVisibleIndex < signal.totalItemsCount - 1) return true
    val contentEndPx = signal.viewportEndOffsetPx - signal.afterContentPaddingPx
    return signal.lastVisibleBottomPx - contentEndPx > 1
}

internal fun shouldShowJumpToBottom(
    state: StickyBottomScrollState,
    hasOverflow: Boolean
): Boolean = !state.isPinnedToBottom && hasOverflow

private suspend fun LazyListState.scrollToTailBottom(fallbackLastIndex: Int) {
    val total = layoutInfo.totalItemsCount
    val targetIndex = if (total > 0) total - 1 else fallbackLastIndex
    if (targetIndex < 0) return
    scrollToItem(index = targetIndex, scrollOffset = 0)
    val after = layoutInfo
    val lastVisible = after.visibleItemsInfo.lastOrNull() ?: return
    if (after.totalItemsCount > 0 && canScrollForward) {
        val contentEndPx = after.viewportEndOffset - after.afterContentPadding
        val remainingPx = (lastVisible.offset + lastVisible.size) - contentEndPx
        if (remainingPx > 0) {
            scrollBy(remainingPx.toFloat())
        }
    }
}

internal fun hasScrollableTailOverflow(
    canScrollForward: Boolean,
    totalItemsCount: Int,
    lastVisibleIndex: Int?,
    lastVisibleBottomPx: Int?,
    viewportEndOffsetPx: Int,
    afterContentPaddingPx: Int,
    trailingSpacerPx: Int,
    thresholdPx: Int
): Boolean {
    if (!canScrollForward || totalItemsCount <= 0 || lastVisibleIndex == null || lastVisibleBottomPx == null) {
        return false
    }
    if (lastVisibleIndex < totalItemsCount - 2) {
        return true
    }
    val contentEndPx = viewportEndOffsetPx - afterContentPaddingPx
    val tailBottomPx = if (lastVisibleIndex == totalItemsCount - 2) {
        lastVisibleBottomPx + trailingSpacerPx
    } else {
        lastVisibleBottomPx
    }
    return tailBottomPx - contentEndPx > thresholdPx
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
