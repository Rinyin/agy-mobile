package com.agymobile.ui.screens

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MonitorHeart
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.DataUsage
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agymobile.R
import com.agymobile.data.local.PromptSnippetContext
import com.agymobile.data.local.PromptSnippetHelper
import com.agymobile.data.local.SessionExportFormatter
import com.agymobile.model.ConnectionState
import com.agymobile.model.DrawerProjectGroup
import com.agymobile.model.ProjectSummary
import com.agymobile.model.ServerProfile
import com.agymobile.model.SessionAttentionState
import com.agymobile.model.SessionSearchHit
import com.agymobile.model.SessionSummary
import com.agymobile.model.ThemeMode
import com.agymobile.model.WorktreePathHelper
import com.agymobile.model.groupRegularDrawerSessions
import com.agymobile.state.AgyMainViewModel
import com.agymobile.state.AgyUiState
import com.agymobile.state.PROJECT_FILTER_NONE
import com.agymobile.state.WorkspaceTab
import com.agymobile.ui.components.AgentSwarmPanelSheet
import com.agymobile.ui.components.AttachmentPreviewDialog
import com.agymobile.ui.components.CheckpointsSheet
import com.agymobile.ui.components.CommitDiffSheet
import com.agymobile.ui.components.ContextUsageSheet
import com.agymobile.ui.components.DiagnosticsSheet
import com.agymobile.ui.components.EcosystemSheet
import com.agymobile.ui.components.FileLinkPreviewSheet
import com.agymobile.ui.components.GitBranchSwitcherSheet
import com.agymobile.ui.components.PermissionApprovalSheet
import com.agymobile.ui.components.ProjectManagerSheet
import com.agymobile.ui.components.PromptSnippetsSheet
import com.agymobile.ui.components.ProxyStatusInlineCard
import com.agymobile.ui.components.ProxyStatusSheet
import com.agymobile.ui.components.QuotaSheet
import com.agymobile.ui.components.ServerPairingAndRotateSheet
import com.agymobile.ui.components.SessionBranchesSheet
import com.agymobile.ui.components.WarmPoolStatusCard
import com.agymobile.ui.components.WorktreeManagerSheet
import com.agymobile.ui.components.buildEcosystemDrawerSummary
import com.agymobile.ui.components.buildProxyDrawerSummary
import com.agymobile.ui.components.buildQuotaDrawerSummary
import com.agymobile.ui.theme.AgyMobileTheme
import com.agymobile.ui.theme.AgyTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Root Jetpack Compose entry point invoked by [com.agymobile.MainActivity].
 * Implements an ultra-clean full-bleed immersive monochrome workspace:
 * - Zero solid top chrome: edge-to-edge viewport with soft top fade gradient scrim
 * - Only two 42dp floating circular corner balls (left Drawer + pending badge, right New Session / Back to Chat)
 * - Optional center "← 返回主会话" floating pill when inspecting a subagent / Swarm worker session
 * - Airy ModalNavigationDrawer (multi-server switcher, workspace tab switcher, project filters, pinned sessions)
 * - Graded PermissionApprovalSheet, AgentSwarmPanelSheet, ContextUsageSheet, AttachmentPreviewDialog & Settings sheet
 */
@Composable
fun AgyMobileApp(viewModel: AgyMainViewModel) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    var useDynamicColor by rememberSaveable { mutableStateOf(false) }
    val systemDark = isSystemInDarkTheme()
    val resolvedDarkTheme = when (uiState.themeMode) {
        ThemeMode.SYSTEM -> systemDark
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

    AgyMobileTheme(darkTheme = resolvedDarkTheme, dynamicColor = useDynamicColor) {
        val context = LocalContext.current
        val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
        val scope = rememberCoroutineScope()
        val uriHandler = LocalUriHandler.current

        val onHandleMarkdownLink: (String, String?) -> Unit = remember(viewModel, uriHandler) {
            { rawLink, contextProjectId ->
                viewModel.handleMarkdownLink(
                    rawLink = rawLink,
                    overrideContextProjectId = contextProjectId
                ) { externalUrl ->
                    runCatching { uriHandler.openUri(externalUrl) }
                        .onFailure {
                            viewModel.showSnackbarMessage("无法打开外部链接")
                        }
                }
            }
        }

        var activeToastMessage by remember { mutableStateOf<String?>(null) }
        var toastVersion by remember { mutableLongStateOf(0L) }

        var showPairingScreen by rememberSaveable { mutableStateOf(false) }
        var showContextUsageSheet by rememberSaveable { mutableStateOf(false) }
        var showAgentActivitySheet by rememberSaveable { mutableStateOf(false) }
        var showBranchesSheet by rememberSaveable { mutableStateOf(false) }
        var showGitBranchesSheet by rememberSaveable { mutableStateOf(false) }
        var showCheckpointsSheet by rememberSaveable { mutableStateOf(false) }
        var showQuotaSheet by rememberSaveable { mutableStateOf(false) }
        var showEcosystemSheet by rememberSaveable { mutableStateOf(false) }
        var showProxySheet by rememberSaveable { mutableStateOf(false) }
        var showNewSessionDialog by rememberSaveable { mutableStateOf(false) }
        var showSettingsSheet by rememberSaveable { mutableStateOf(false) }
        var findBarOpen by rememberSaveable { mutableStateOf(false) }
        var showSnippetsSheet by rememberSaveable { mutableStateOf(false) }
        var pendingSnippetInsertText by remember { mutableStateOf<String?>(null) }
        var worktreesSheetProjectId by rememberSaveable { mutableStateOf<String?>(null) }
        var showDiagnosticsSheet by rememberSaveable { mutableStateOf(false) }
        var showProjectManagerSheet by rememberSaveable { mutableStateOf(false) }
        var showPairingManageSheet by rememberSaveable { mutableStateOf(false) }
        var serverPendingRemoval by remember { mutableStateOf<ServerProfile?>(null) }
        var sessionPendingDeletion by remember { mutableStateOf<SessionSummary?>(null) }
        var sessionPendingRename by remember { mutableStateOf<SessionSummary?>(null) }
        val tabSaveableStateHolder = rememberSaveableStateHolder()

        val openWorktreesSheet: (String) -> Unit = { projectId ->
            val clean = projectId.trim()
            if (clean.isNotEmpty()) {
                worktreesSheetProjectId = clean
                viewModel.loadWorktrees(clean)
            }
        }

        val openDiagnosticsSheet: () -> Unit = {
            showDiagnosticsSheet = true
            viewModel.loadDiagnostics(force = false)
        }

        val openProjectManagerSheet: () -> Unit = {
            showProjectManagerSheet = true
            viewModel.clearProjectMutationError()
        }

        val openPairingManageSheet: () -> Unit = {
            showPairingManageSheet = true
            viewModel.loadPairingInfo(force = false)
        }

        LaunchedEffect(uiState.activeSessionId, uiState.selectedTab) {
            findBarOpen = false
        }

        LaunchedEffect(uiState.pendingSessionExport) {
            val export = uiState.pendingSessionExport ?: return@LaunchedEffect
            withContext(Dispatchers.IO) {
                SessionExportFormatter.prepareShareIntent(context, export)
            }.mapCatching { chooser -> context.startActivity(chooser) }
                .onFailure { err ->
                    viewModel.showSnackbarMessage("无法打开分享面板：${err.message ?: "请稍后重试"}")
                }
            viewModel.consumePendingSessionExport()
        }

        val openQuotaSheet: () -> Unit = {
            showQuotaSheet = true
            viewModel.loadQuota(forceRefresh = false)
        }

        val openEcosystemSheet: () -> Unit = {
            showEcosystemSheet = true
            viewModel.loadEcosystemAll(force = false)
        }

        val openProxySheet: () -> Unit = {
            showProxySheet = true
            viewModel.loadProxyStatus(force = false)
        }

        val openSettingsSheet: () -> Unit = {
            showSettingsSheet = true
            viewModel.loadSystemPermissions()
        }

        LaunchedEffect(uiState.snackbarMessage) {
            val msg = uiState.snackbarMessage
            if (!msg.isNullOrBlank()) {
                activeToastMessage = msg
                toastVersion++
                viewModel.consumeSnackbar()
            }
        }

        LaunchedEffect(toastVersion) {
            val msg = activeToastMessage ?: return@LaunchedEffect
            val isErrorOrWarning = isToastWarningOrError(msg)
            delay(if (isErrorOrWarning) 3200L else 1800L)
            activeToastMessage = null
        }

        // System Back closes in-conversation find bar first, then returns from DIFF/FILES to CHAT, or from subagent to parent
        val noBlockingOverlay = !showPairingScreen &&
            !showQuotaSheet &&
            !showEcosystemSheet &&
            !showProxySheet &&
            !showDiagnosticsSheet &&
            !showProjectManagerSheet &&
            !showPairingManageSheet &&
            !showSnippetsSheet &&
            worktreesSheetProjectId == null &&
            !drawerState.isOpen &&
            uiState.attachmentPreview == null &&
            uiState.fileLinkPreview == null &&
            uiState.activePermissionSheet == null

        BackHandler(enabled = noBlockingOverlay && findBarOpen && uiState.selectedTab == WorkspaceTab.CHAT) {
            findBarOpen = false
        }

        val canBackToChat = noBlockingOverlay &&
            uiState.selectedTab != WorkspaceTab.CHAT &&
            uiState.openedFile == null &&
            !uiState.isLoadingFile
        BackHandler(enabled = canBackToChat) {
            viewModel.selectTab(WorkspaceTab.CHAT)
        }

        val canBackToParent = noBlockingOverlay &&
            !findBarOpen &&
            uiState.selectedTab == WorkspaceTab.CHAT &&
            uiState.parentSessionBreadcrumb != null
        BackHandler(enabled = canBackToParent) {
            viewModel.returnToParentSession()
        }

        if (showPairingScreen) {
            PairingScreen(
                uiState = uiState,
                canDismiss = uiState.servers.isNotEmpty(),
                onPairFromUri = viewModel::pairFromUri,
                onPairManual = viewModel::pairManual,
                onClearPairingStatus = viewModel::clearPairingStatus,
                onClose = { showPairingScreen = false }
            )
            return@AgyMobileTheme
        }

        ModalNavigationDrawer(
            drawerState = drawerState,
            gesturesEnabled = uiState.servers.isNotEmpty(),
            drawerContent = {
                AgyDrawerContent(
                    uiState = uiState,
                    onSelectServer = { id -> viewModel.selectServer(id) },
                    onAddServer = {
                        scope.launch { drawerState.close() }
                        showPairingScreen = true
                    },
                    onRequestRemoveServer = { serverPendingRemoval = it },
                    onJumpToPendingPermission = {
                        scope.launch { drawerState.close() }
                        viewModel.jumpToFirstPendingPermission()
                    },
                    onSelectTab = { tab ->
                        viewModel.selectTab(tab)
                        scope.launch { drawerState.close() }
                    },
                    onSelectProjectFilter = { viewModel.selectProjectFilter(it) },
                    onSelectSession = { sessionId ->
                        viewModel.selectSession(sessionId)
                        scope.launch { drawerState.close() }
                    },
                    onNewChat = {
                        scope.launch { drawerState.close() }
                        if (uiState.selectedTab != WorkspaceTab.CHAT) {
                            viewModel.selectTab(WorkspaceTab.CHAT)
                        }
                        if (uiState.activeSessionId != null) {
                            viewModel.startNewDraft()
                        }
                    },
                    onCreateSessionClick = {
                        scope.launch { drawerState.close() }
                        showNewSessionDialog = true
                    },
                    onSearchQueryChange = viewModel::updateDrawerSearchQuery,
                    onToggleAttentionFilter = viewModel::toggleDrawerAttentionFilter,
                    onToggleSortMode = viewModel::toggleDrawerSortMode,
                    onToggleProjectGroupCollapsed = viewModel::toggleDrawerProjectGroupCollapsed,
                    onToggleShowArchived = viewModel::toggleShowArchivedSessions,
                    onMarkSessionRead = { session ->
                        viewModel.markSessionAsReadNow(session.sessionId)
                    },
                    onMarkAllRead = viewModel::markAllSessionsAsRead,
                    onExportSession = { session, format ->
                        scope.launch { drawerState.close() }
                        viewModel.exportSessionTranscript(session.sessionId, format)
                    },
                    onRequestRenameSession = { sessionPendingRename = it },
                    onTogglePinSession = { session ->
                        viewModel.setSessionPinned(session.sessionId, !session.pinned)
                    },
                    onToggleArchiveSession = { session ->
                        viewModel.setSessionArchived(session.sessionId, !session.archived)
                    },
                    onRequestDeleteSession = { sessionPendingDeletion = it },
                    onOpenQuota = {
                        scope.launch { drawerState.close() }
                        openQuotaSheet()
                    },
                    onOpenEcosystem = {
                        scope.launch { drawerState.close() }
                        openEcosystemSheet()
                    },
                    onOpenProxy = {
                        scope.launch { drawerState.close() }
                        openProxySheet()
                    },
                    onOpenSettings = {
                        scope.launch { drawerState.close() }
                        openSettingsSheet()
                    }
                )
            }
        ) {
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                contentWindowInsets = WindowInsets(0, 0, 0, 0)
            ) { _ ->
                val bgColor = MaterialTheme.colorScheme.background
                val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(bgColor)
                ) {
                    // 1. Full-bleed edge-to-edge workspace content (100% viewport height)
                    if (uiState.servers.isEmpty()) {
                        NoServersOnboardingScreen(
                            onAddServer = { showPairingScreen = true },
                            onOpenSettings = openSettingsSheet,
                            modifier = Modifier
                                .fillMaxSize()
                                .statusBarsPadding()
                                .navigationBarsPadding()
                                .padding(top = 56.dp)
                        )
                    } else {
                        tabSaveableStateHolder.SaveableStateProvider(key = uiState.selectedTab) {
                            when (uiState.selectedTab) {
                                WorkspaceTab.CHAT -> ChatScreen(
                                    uiState = uiState,
                                    chatItemsFlow = viewModel.activeChatItems,
                                    onUpdateSessionConfig = { model, thinking, mode ->
                                        viewModel.updateSessionConfig(
                                            model = model,
                                            thinkingLevel = thinking,
                                            mode = mode
                                        )
                                    },
                                    onRefreshSessionConfig = viewModel::refreshServerData,
                                    onSelectTab = viewModel::selectTab,
                                    onOpenContextUsageSheet = { showContextUsageSheet = true },
                                    onOpenAgentActivitySheet = {
                                        showAgentActivitySheet = true
                                        viewModel.refreshSessionActivity()
                                    },
                                    onOpenQuotaSheet = openQuotaSheet,
                                    onAttachmentClick = viewModel::openAttachmentPreview,
                                    onPendingAttachmentClick = viewModel::openPendingAttachmentPreview,
                                    onConsumeRollbackText = { viewModel.updateComposerText("") },
                                    onStageAttachmentUri = viewModel::stageAttachmentUri,
                                    onShowMessage = viewModel::showSnackbarMessage,
                                    onRemoveStagedAttachment = viewModel::removeStagedAttachment,
                                    onSendPrompt = { text, mode ->
                                        viewModel.sendPrompt(text = text, mode = mode)
                                    },
                                    onInterruptAndSend = viewModel::interruptAndSend,
                                    onCancelQueuedPrompt = viewModel::cancelQueuedPrompt,
                                    onSendQueuedPromptNow = viewModel::sendQueuedPromptNow,
                                    onEditQueuedPrompt = viewModel::editQueuedPrompt,
                                    onInterruptQueuedPrompt = viewModel::interruptAndSendQueuedPrompt,
                                    onCancelTurn = { viewModel.cancelActiveTurn() },
                                    onRewindToInput = { seq -> viewModel.rewindSession(targetSeq = seq, editText = null) },
                                    onRewindAndEdit = { seq, newText -> viewModel.rewindSession(targetSeq = seq, editText = newText) },
                                    onForkFromSeq = { seq -> viewModel.forkSession(upToSeq = seq) },
                                    onOpenBranchesSheet = {
                                        showBranchesSheet = true
                                        viewModel.refreshSessionBranches()
                                    },
                                    onOpenGitBranchSwitcher = {
                                        showGitBranchesSheet = true
                                        viewModel.loadGitBranches()
                                    },
                                    onOpenCheckpointsSheet = {
                                        showCheckpointsSheet = true
                                        viewModel.loadCheckpoints()
                                    },
                                    onDismissBtwCard = viewModel::dismissBtwCard,
                                    onPromoteBtwToMain = viewModel::promoteBtwToMainChat,
                                    onOpenPermissionSheet = viewModel::openPermissionSheet,
                                    onQuickRespondPermission = viewModel::respondPermission,
                                    onAllowAllInSession = { viewModel.enableSessionAutoApproveAll() },
                                    onInspectDiffPath = { path ->
                                        viewModel.selectTab(WorkspaceTab.DIFF)
                                        viewModel.loadDiff(path = path, staged = false)
                                    },
                                    onLinkClick = { rawLink ->
                                        onHandleMarkdownLink(rawLink, null)
                                    },
                                    onSelectDraftProject = viewModel::selectDraftProject,
                                    onSwitchProjectForNewDraft = { projectId ->
                                        viewModel.startNewDraft()
                                        viewModel.selectDraftProject(projectId)
                                    },
                                    onFileMentionQueryChange = viewModel::updateFileMentionQuery,
                                    onResolveVirtualMention = viewModel::resolveVirtualDiffMention,
                                    onSaveDraftText = viewModel::saveComposerDraft,
                                    onPersistTypingDraft = viewModel::persistTypingDraft,
                                    findBarOpen = findBarOpen,
                                    onCloseFindBar = { findBarOpen = false },
                                    onOpenWorktreesSheet = openWorktreesSheet,
                                    onOpenSnippetsSheet = { showSnippetsSheet = true },
                                    pendingSnippetInsertText = pendingSnippetInsertText,
                                    onConsumeSnippetInsertText = { pendingSnippetInsertText = null },
                                    onOpenNewSessionDialog = { showNewSessionDialog = true },
                                    onOpenDrawer = { scope.launch { drawerState.open() } },
                                    modifier = Modifier.fillMaxSize()
                                )
                                WorkspaceTab.DIFF -> DiffScreen(
                                    uiState = uiState,
                                    onToggleStaged = viewModel::toggleDiffStaged,
                                    onSelectDiffFile = viewModel::selectDiffFile,
                                    onRefresh = { viewModel.loadDiff(staged = uiState.diffStaged) },
                                    modifier = Modifier.fillMaxSize()
                                )
                                WorkspaceTab.FILES -> FilesGitScreen(
                                    uiState = uiState,
                                    onLoadTree = viewModel::loadTree,
                                    onOpenFile = viewModel::openFile,
                                    onCloseFile = viewModel::closeOpenedFile,
                                    onRefreshGit = viewModel::loadGitOverview,
                                    onInspectDiffEntry = { path, staged ->
                                        viewModel.selectTab(WorkspaceTab.DIFF)
                                        viewModel.loadDiff(path = path, staged = staged)
                                    },
                                    onInspectCommit = { commit ->
                                        viewModel.inspectGitCommit(commit.hash, commit.shortHash)
                                    },
                                    onOpenBranchSwitcher = {
                                        showGitBranchesSheet = true
                                        viewModel.loadGitBranches()
                                    },
                                    onOpenCheckpoints = {
                                        showCheckpointsSheet = true
                                        viewModel.loadCheckpoints()
                                    },
                                    onOpenWorktrees = {
                                        val pid = uiState.activeProject?.id
                                            ?: uiState.effectiveDraftProject?.id
                                        if (!pid.isNullOrBlank()) {
                                            openWorktreesSheet(pid)
                                        }
                                    },
                                    onStageGitFiles = viewModel::stageGitFiles,
                                    onUnstageGitFiles = viewModel::unstageGitFiles,
                                    onDiscardGitFiles = viewModel::discardGitFiles,
                                    onCommitGitChanges = viewModel::commitGitChanges,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        }
                    }

                    // 2. Opaque status-bar shield (prevents text colliding with clock/icons) + 28dp smooth fade below status bar
                    Column(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(statusBarTop)
                                .background(bgColor)
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(28.dp)
                                .background(
                                    Brush.verticalGradient(
                                        colors = listOf(
                                            bgColor,
                                            bgColor.copy(alpha = 0.55f),
                                            Color.Transparent
                                        )
                                    )
                                )
                        )
                    }

                    // 3. Minimalist top overlay: floating corner balls (+ optional return-to-parent pill & chat overflow menu)
                    FloatingTopOverlay(
                        uiState = uiState,
                        findBarOpen = findBarOpen,
                        onOpenDrawer = { scope.launch { drawerState.open() } },
                        onReturnToParent = viewModel::returnToParentSession,
                        onToggleFindBar = { findBarOpen = !findBarOpen },
                        onExportActiveSession = { format ->
                            uiState.activeSessionId?.let { sid ->
                                viewModel.exportSessionTranscript(sid, format)
                            }
                        },
                        onMarkActiveSessionRead = {
                            uiState.activeSessionId?.let { sid ->
                                viewModel.markSessionAsReadNow(sid)
                            }
                        },
                        onRightBallClick = {
                            when {
                                uiState.servers.isEmpty() -> showPairingScreen = true
                                uiState.selectedTab != WorkspaceTab.CHAT -> viewModel.selectTab(WorkspaceTab.CHAT)
                                uiState.activeSessionId != null -> viewModel.startNewDraft()
                                else -> showNewSessionDialog = true
                            }
                        },
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(top = 8.dp, start = 14.dp, end = 14.dp)
                    )

                    // 4. Floating AGY_AUTH_REQUIRED error card ONLY when server auth actually failed
                    val showAuthBanner = uiState.servers.isNotEmpty() && (
                        !uiState.authBannerMessage.isNullOrBlank() ||
                            uiState.activeServer?.authStatus.equals("unauthenticated", ignoreCase = true)
                        )
                    if (showAuthBanner) {
                        AuthRequiredBanner(
                            message = uiState.authBannerMessage,
                            onRecheck = viewModel::refreshServerData,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .fillMaxWidth()
                                .statusBarsPadding()
                                .padding(top = 58.dp, start = 14.dp, end = 14.dp)
                        )
                    } else if (uiState.servers.isNotEmpty() &&
                        uiState.activeServer?.isOnline == true &&
                        uiState.activeServer?.agyReady == false
                    ) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            shadowElevation = 2.dp,
                            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .statusBarsPadding()
                                .padding(top = 58.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(13.dp),
                                    strokeWidth = 1.8.dp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = "正在连接 agy 运行时…",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    // 5. Sleek frosted floating pill toast anchored at TopCenter (NEVER covers composer or IME keyboard)
                    FloatingPillToastOverlay(
                        message = activeToastMessage,
                        onDismiss = { activeToastMessage = null },
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .statusBarsPadding()
                            .padding(top = 60.dp, start = 24.dp, end = 24.dp)
                            .zIndex(10f)
                    )
                }
            }
        }

        // Context Window Occupancy + TPS & Cache Analytics BottomSheet
        if (showContextUsageSheet && uiState.activeSession != null) {
            ContextUsageSheet(
                usage = uiState.activeContextUsage,
                sessionMetrics = uiState.activeSessionMetrics,
                isSessionRunning = uiState.isActiveSessionRunning,
                isSendingPrompt = uiState.isSendingPrompt,
                onCompactContext = {
                    showContextUsageSheet = false
                    viewModel.compactActiveSession()
                },
                onNewSession = {
                    showContextUsageSheet = false
                    showNewSessionDialog = true
                },
                onDismiss = { showContextUsageSheet = false }
            )
        }

        // Subagent Tracker & Swarm Panel BottomSheet
        if (showAgentActivitySheet && uiState.activeSession != null) {
            AgentSwarmPanelSheet(
                activity = uiState.effectiveActiveAgentActivity,
                isLoading = uiState.isLoadingActivity,
                isSessionRunning = uiState.isActiveSessionRunning,
                activeSessionId = uiState.activeSessionId,
                childInspector = uiState.childInspector,
                isChildInspectorRunning = uiState.isChildInspectorRunning,
                onInspectChild = { childId, displayName, role ->
                    // View the child's transcript inside the panel; the main chat stays on the parent.
                    viewModel.inspectChildSession(
                        childSessionId = childId,
                        displayName = displayName,
                        role = role
                    )
                },
                onCloseChildInspector = viewModel::closeChildInspector,
                onRefreshChildInspector = viewModel::refreshChildInspector,
                onLinkClick = { rawLink -> onHandleMarkdownLink(rawLink, null) },
                onRefresh = viewModel::refreshSessionActivity,
                onDismiss = { showAgentActivitySheet = false }
            )
        }
        val sheetShowingInspector = showAgentActivitySheet && uiState.activeSession != null
        if (!sheetShowingInspector && uiState.childInspector != null) {
            // Panel closed by any path: stop the in-panel child transcript loader.
            LaunchedEffect(Unit) { viewModel.closeChildInspector() }
        }

        // Session Branch Tree Switcher BottomSheet
        if (showBranchesSheet && uiState.activeSessionId != null) {
            SessionBranchesSheet(
                activeSessionId = uiState.activeSessionId.orEmpty(),
                rootSessionId = uiState.rootBranchSessionId,
                branches = uiState.sessionBranches,
                isLoading = uiState.isLoadingBranches,
                isMutating = uiState.isMutatingSessionBranch,
                onSelectBranch = viewModel::selectSession,
                onCreateBranchFromCurrent = { viewModel.forkSession() },
                onRefresh = viewModel::refreshSessionBranches,
                onDismiss = { showBranchesSheet = false }
            )
        }

        // Commit Diff (`git show`) BottomSheet
        uiState.commitDiffSheet?.let { commitSheet ->
            CommitDiffSheet(
                state = commitSheet,
                onRetry = { viewModel.inspectGitCommit(commitSheet.hash, commitSheet.shortHash) },
                onDismiss = viewModel::dismissCommitDiff
            )
        }

        // Git Branch Switcher BottomSheet
        if (showGitBranchesSheet && uiState.activeProject != null) {
            GitBranchSwitcherSheet(
                branchesResponse = uiState.gitBranches,
                fallbackBranchName = uiState.activeBranchName,
                worktreeSlug = uiState.activeSessionWorktreeSlug,
                isLoading = uiState.isLoadingGitBranches,
                isCheckingOut = uiState.isCheckingOutBranch,
                error = uiState.gitBranchesError,
                unsupported = uiState.gitBranchesUnsupported,
                onRefresh = viewModel::loadGitBranches,
                onCheckout = { branch, create ->
                    viewModel.checkoutGitBranch(branch = branch, create = create)
                },
                onDismiss = { showGitBranchesSheet = false }
            )
        }

        // Turn Checkpoints BottomSheet
        if (showCheckpointsSheet && uiState.activeSessionId != null && uiState.activeProject != null) {
            CheckpointsSheet(
                checkpoints = uiState.checkpoints,
                isLoading = uiState.isLoadingCheckpoints,
                error = uiState.checkpointsError,
                unsupported = uiState.checkpointsUnsupported,
                isTurnActive = uiState.isActiveSessionRunning,
                selectedTurnId = uiState.selectedCheckpointTurnId,
                checkpointDiff = uiState.checkpointDiff,
                isLoadingDiff = uiState.isLoadingCheckpointDiff,
                diffError = uiState.checkpointDiffError,
                isRestoring = uiState.isRestoringCheckpoint,
                onRefresh = viewModel::loadCheckpoints,
                onInspectDiff = viewModel::inspectCheckpointDiff,
                onRestoreCheckpoint = viewModel::restoreCheckpoint,
                onDismiss = {
                    viewModel.clearCheckpointDiff()
                    showCheckpointsSheet = false
                }
            )
        }

        // Account Quota & AI Credits BottomSheet
        if (showQuotaSheet) {
            QuotaSheet(
                snapshot = uiState.quotaSnapshot,
                isLoading = uiState.isLoadingQuota,
                error = uiState.quotaError,
                onRefresh = { viewModel.loadQuota(forceRefresh = true) },
                onDismiss = { showQuotaSheet = false }
            )
        }

        // MCP & Extensions BottomSheet (wraps official `agy mcp` / `agy plugin` / `agy agents` CLI)
        if (showEcosystemSheet) {
            EcosystemSheet(
                mcpResponse = uiState.mcpResponse,
                isLoadingMcp = uiState.isLoadingMcp,
                mcpError = uiState.mcpError,
                mcpUnsupported = uiState.mcpUnsupported,
                mutatingMcpNames = uiState.mutatingMcpNames,
                isAddingMcp = uiState.isAddingMcp,
                pluginsResponse = uiState.pluginsResponse,
                isLoadingPlugins = uiState.isLoadingPlugins,
                pluginsError = uiState.pluginsError,
                pluginsUnsupported = uiState.pluginsUnsupported,
                mutatingPluginNames = uiState.mutatingPluginNames,
                isInstallingPlugin = uiState.isInstallingPlugin,
                agentsResponse = uiState.agentsResponse,
                isLoadingAgents = uiState.isLoadingAgents,
                agentsError = uiState.agentsError,
                agentsUnsupported = uiState.agentsUnsupported,
                onRefreshMcp = { viewModel.loadMcpServers(force = true) },
                onAddMcp = { req, onDone -> viewModel.addMcpServer(req, onSuccess = onDone) },
                onToggleMcp = viewModel::setMcpServerEnabled,
                onRemoveMcp = viewModel::removeMcpServer,
                onRefreshPlugins = { viewModel.loadPlugins(force = true) },
                onInstallPlugin = { target, onDone -> viewModel.installPlugin(target, onSuccess = onDone) },
                onTogglePlugin = viewModel::setPluginEnabled,
                onUninstallPlugin = viewModel::uninstallPlugin,
                onRefreshAgents = { viewModel.loadAgents(force = true) },
                onDismiss = { showEcosystemSheet = false }
            )
        }

        // Remote Server Proxy Status & Controls BottomSheet
        if (showProxySheet) {
            ProxyStatusSheet(
                platform = uiState.activeServerPlatform,
                status = uiState.proxyStatus,
                isLoading = uiState.isLoadingProxy,
                isUpdating = uiState.isUpdatingProxy,
                error = uiState.proxyError,
                unsupported = uiState.proxyUnsupported,
                onRefresh = { viewModel.loadProxyStatus(force = true) },
                onUpdateProxy = { mode, manualUrl, manualNoProxy ->
                    viewModel.updateProxy(
                        mode = mode,
                        manualUrl = manualUrl,
                        manualNoProxy = manualNoProxy
                    )
                },
                onReloadProxy = viewModel::reloadProxy,
                onDismiss = { showProxySheet = false }
            )
        }

        // In-app Attachment Preview Dialog (full-screen zoomable image / syntax-highlighted text / external open)
        val activeAttachmentPreview = uiState.attachmentPreview
        if (activeAttachmentPreview != null) {
            AttachmentPreviewDialog(
                state = activeAttachmentPreview,
                onCreateShareableUri = viewModel::createShareableUriForFile,
                onDismiss = viewModel::dismissAttachmentPreview
            )
        }

        // In-chat Markdown File Link Preview Sheet (preserves ChatScreen scroll position on dismiss)
        val activeFileLinkPreview = uiState.fileLinkPreview
        if (activeFileLinkPreview != null) {
            FileLinkPreviewSheet(
                state = activeFileLinkPreview,
                onLinkClick = { rawLink, ctxProjectId ->
                    onHandleMarkdownLink(rawLink, ctxProjectId)
                },
                onRetry = viewModel::retryFileLinkPreview,
                onDismiss = viewModel::dismissFileLinkPreview
            )
        }

        // Graded Permission Approval BottomSheet (including deep-linked req_id from high-risk notifications)
        val activePermission = uiState.activePermissionSheet
        if (activePermission != null) {
            val permServerName = uiState.servers.firstOrNull { it.id == activePermission.serverId }?.name
            PermissionApprovalSheet(
                permission = activePermission,
                isResponding = activePermission.reqId in uiState.respondingPermissionIds,
                serverName = permServerName,
                onRespond = viewModel::respondPermission,
                onAllowAllInSession = {
                    viewModel.enableSessionAutoApproveAll(activePermission.sessionId)
                },
                onDismiss = viewModel::dismissPermissionSheet
            )
        }

        // New Session Dialog (supports No Project session + whitelisted projects + --sandbox)
        if (showNewSessionDialog) {
            NewSessionDialog(
                projects = uiState.projects,
                defaultProjectId = uiState.effectiveDraftProjectId.takeUnless { it == PROJECT_FILTER_NONE },
                onSelectionChanged = { projectId, sandbox ->
                    viewModel.scheduleDraftPrewarm(projectId = projectId, sandbox = sandbox)
                },
                onConfirm = { projectId, sandbox, title ->
                    showNewSessionDialog = false
                    viewModel.createSession(projectId = projectId, sandbox = sandbox, title = title)
                },
                onDismiss = { showNewSessionDialog = false }
            )
        }

        // Settings & Onboarding Sheet (theme mode, POST_NOTIFICATIONS, battery optimization, VISIBILITY_PRIVATE, global allow-all, server management)
        if (showSettingsSheet) {
            SettingsOnboardingSheet(
                uiState = uiState,
                useDynamicColor = useDynamicColor,
                onSelectThemeMode = viewModel::setThemeMode,
                onToggleDynamicColor = { useDynamicColor = it },
                onToggleHideLowRiskOnLockscreen = viewModel::setHideLowRiskActionsOnLockscreen,
                onToggleGlobalAutoApproveAll = viewModel::setGlobalAutoApproveAll,
                onOpenProxySheet = {
                    showSettingsSheet = false
                    openProxySheet()
                },
                onReloadProxy = { viewModel.reloadProxy(force = false) },
                onOpenProjectManager = {
                    showSettingsSheet = false
                    openProjectManagerSheet()
                },
                onOpenPairingManage = {
                    showSettingsSheet = false
                    openPairingManageSheet()
                },
                onOpenDiagnostics = {
                    showSettingsSheet = false
                    openDiagnosticsSheet()
                },
                onReconnect = viewModel::reconnectActiveServer,
                onDismiss = { showSettingsSheet = false }
            )
        }

        // Prompt Snippets Library BottomSheet (MOB-C04)
        if (showSnippetsSheet) {
            PromptSnippetsSheet(
                snippets = uiState.promptSnippets,
                onInsertSnippet = { snippet ->
                    val ctx = PromptSnippetContext(
                        branch = uiState.activeBranchName,
                        project = uiState.activeProject?.name ?: uiState.effectiveDraftProject?.name,
                        cwd = uiState.activeSession?.cwd?.ifBlank { null }
                            ?: uiState.activeProject?.path
                            ?: uiState.effectiveDraftProject?.path
                    )
                    pendingSnippetInsertText = PromptSnippetHelper.expandSnippet(snippet.body, ctx)
                    showSnippetsSheet = false
                },
                onSaveSnippet = viewModel::savePromptSnippet,
                onDeleteSnippet = viewModel::deletePromptSnippet,
                onResetDefaults = viewModel::resetPromptSnippets,
                onDismiss = { showSnippetsSheet = false }
            )
        }

        // Git Worktree Manager BottomSheet (MOB-C09)
        val wtProjectId = worktreesSheetProjectId
        if (wtProjectId != null && uiState.activeServer != null) {
            val wtProject = uiState.projects.firstOrNull { it.id == wtProjectId }
            val currentActiveWtPath = uiState.gitWorktreeOverridePath
                ?: uiState.activeSessionWorktreePath
                ?: uiState.draftWorktreePath
            WorktreeManagerSheet(
                projectName = wtProject?.name ?: wtProjectId,
                worktrees = if (uiState.worktreesProjectId == wtProjectId) uiState.worktrees else emptyList(),
                activeWorktreePath = currentActiveWtPath,
                isLoading = uiState.isLoadingWorktrees,
                isMutating = uiState.isMutatingWorktree,
                error = uiState.worktreesError,
                unsupported = uiState.worktreesUnsupported,
                showApplyToFilesGit = true,
                onRefresh = { viewModel.loadWorktrees(wtProjectId) },
                onCreateWorktree = { branch, baseRef, createBranch ->
                    viewModel.createWorktree(
                        projectId = wtProjectId,
                        branch = branch,
                        baseRef = baseRef,
                        createBranch = createBranch
                    )
                },
                onDeleteWorktree = { wt, force, deleteBranch ->
                    viewModel.deleteWorktree(
                        projectId = wtProjectId,
                        path = wt.path,
                        force = force,
                        deleteBranch = deleteBranch
                    )
                },
                onStartSessionInWorktree = { wt ->
                    worktreesSheetProjectId = null
                    viewModel.startNewSessionInWorktree(wtProjectId, wt)
                    if (uiState.selectedTab != WorkspaceTab.CHAT) {
                        viewModel.selectTab(WorkspaceTab.CHAT)
                    }
                },
                onApplyToFilesGit = { wt ->
                    worktreesSheetProjectId = null
                    viewModel.applyWorktreeToFilesAndGit(wt)
                },
                onDismiss = { worktreesSheetProjectId = null }
            )
        }

        // Redacted Operational Diagnostics BottomSheet
        if (showDiagnosticsSheet && uiState.activeServer != null) {
            DiagnosticsSheet(
                serverName = uiState.activeServer?.name.orEmpty(),
                snapshot = uiState.diagnosticsSnapshot,
                isLoading = uiState.isLoadingDiagnostics,
                error = uiState.diagnosticsError,
                unsupported = uiState.diagnosticsUnsupported,
                onRefresh = { viewModel.loadDiagnostics(force = true) },
                onDismiss = { showDiagnosticsSheet = false }
            )
        }

        // Whitelisted Project Manager BottomSheet (MOB-C11)
        if (showProjectManagerSheet && uiState.activeServer != null) {
            ProjectManagerSheet(
                projects = uiState.projects,
                isMutating = uiState.isMutatingProject,
                error = uiState.projectMutationError,
                onClearError = viewModel::clearProjectMutationError,
                onAddProject = viewModel::addProject,
                onRemoveProject = viewModel::removeProject,
                onDismiss = {
                    viewModel.clearProjectMutationError()
                    showProjectManagerSheet = false
                }
            )
        }

        // Pairing Info & Access Token Rotation BottomSheet (MOB-C11)
        if (showPairingManageSheet && uiState.activeServer != null) {
            ServerPairingAndRotateSheet(
                serverName = uiState.activeServer?.name.orEmpty(),
                pairingInfo = uiState.pairingInfo,
                rotatedResult = uiState.rotatedPairingResult,
                isLoading = uiState.isLoadingPairingInfo,
                isRotating = uiState.isRotatingPairingToken,
                error = uiState.pairingInfoError,
                unsupported = uiState.pairingInfoUnsupported,
                onRefresh = { viewModel.loadPairingInfo(force = true) },
                onRotateToken = viewModel::rotatePairingToken,
                onDismiss = {
                    viewModel.clearRotatedPairingResult()
                    showPairingManageSheet = false
                }
            )
        }

        // Confirm Remove Server
        val removingServer = serverPendingRemoval
        if (removingServer != null) {
            AlertDialog(
                onDismissRequest = { serverPendingRemoval = null },
                title = { Text("移除服务器") },
                text = {
                    Text("确认移除「${removingServer.name}」吗？本地保存的访问 Token 与会话缓存将被清除。")
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            serverPendingRemoval = null
                            viewModel.removeServer(removingServer.id)
                        }
                    ) {
                        Text("移除", color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { serverPendingRemoval = null }) {
                        Text("取消")
                    }
                }
            )
        }

        // Confirm Close Session
        val deletingSession = sessionPendingDeletion
        if (deletingSession != null) {
            AlertDialog(
                onDismissRequest = { sessionPendingDeletion = null },
                title = { Text("关闭会话") },
                text = {
                    Text("确认关闭会话「${deletingSession.displayTitle}」并释放服务器对应进程吗？")
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            sessionPendingDeletion = null
                            viewModel.deleteSession(deletingSession.sessionId)
                        }
                    ) {
                        Text("关闭", color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { sessionPendingDeletion = null }) {
                        Text("取消")
                    }
                }
            )
        }

        // Rename Session Dialog
        val renamingSession = sessionPendingRename
        if (renamingSession != null) {
            var titleDraft by remember(renamingSession.sessionId) {
                mutableStateOf(renamingSession.title)
            }
            val cleanDraft = titleDraft.trim()
            AlertDialog(
                onDismissRequest = { sessionPendingRename = null },
                containerColor = MaterialTheme.colorScheme.surface,
                title = { Text("重命名会话") },
                text = {
                    OutlinedTextField(
                        value = titleDraft,
                        onValueChange = { if (it.length <= 200) titleDraft = it },
                        label = { Text("会话标题") },
                        placeholder = { Text(renamingSession.displayTitle) },
                        singleLine = true,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                },
                confirmButton = {
                    Button(
                        onClick = {
                            sessionPendingRename = null
                            viewModel.renameSession(renamingSession.sessionId, cleanDraft)
                        },
                        enabled = cleanDraft.isNotEmpty(),
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Text("保存")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { sessionPendingRename = null }) {
                        Text("取消")
                    }
                }
            )
        }
    }
}

/**
 * Ultra-clean floating corner overlay replacing the legacy solid top bar:
 * - Top-Left: 42dp elevated circle with ChatGPT-style 2-line menu icon (+ crisp red pending-approval badge if any)
 * - Center: ONLY shown when inside a subagent / Swarm child session ("← 返回主会话" floating pill)
 * - Top-Right: 42dp elevated circle (New Session compose icon in CHAT; Back-to-Chat icon in DIFF / FILES)
 */
@Composable
private fun FloatingTopOverlay(
    uiState: AgyUiState,
    findBarOpen: Boolean,
    onOpenDrawer: () -> Unit,
    onReturnToParent: () -> Unit,
    onToggleFindBar: () -> Unit,
    onExportActiveSession: (format: String) -> Unit,
    onMarkActiveSessionRead: () -> Unit,
    onRightBallClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val agyColors = AgyTheme.colors
    var chatMenuExpanded by remember { mutableStateOf(false) }
    val pendingCount = uiState.globalPendingPermissionCount
    val showDisconnectedDot = uiState.activeServer != null &&
        uiState.connectionState != ConnectionState.CONNECTED
    val disconnectedColor = when (uiState.connectionState) {
        ConnectionState.CONNECTING, ConnectionState.RECONNECTING -> agyColors.warning
        ConnectionState.AUTH_ERROR, ConnectionState.UNREACHABLE -> MaterialTheme.colorScheme.error
        else -> agyColors.offline
    }

    Box(modifier = modifier) {
        // Top-Left Floating Ball (Drawer + optional red pending-approval badge)
        Box(modifier = Modifier.align(Alignment.CenterStart)) {
            Surface(
                shape = CircleShape,
                color = agyColors.popoverBackground,
                shadowElevation = 6.dp,
                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onOpenDrawer)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    TwoLineMenuIcon(
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            if (pendingCount > 0) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(if (pendingCount > 9) 18.dp else 16.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.error)
                ) {
                    Text(
                        text = if (pendingCount > 9) "9+" else pendingCount.toString(),
                        style = AgyTheme.codeTypography.badgeMono,
                        color = MaterialTheme.colorScheme.onError,
                        maxLines = 1
                    )
                }
            } else if (showDisconnectedDot) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(bottom = 2.dp, end = 2.dp)
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(disconnectedColor)
                )
            }
        }

        // Center Floating Pill: ONLY rendered while viewing a child subagent / Swarm worker session
        if (uiState.parentSessionBreadcrumb != null) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = agyColors.popoverBackground,
                shadowElevation = 6.dp,
                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .align(Alignment.Center)
                    .height(38.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .clickable(onClick = onReturnToParent)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "返回主会话",
                        modifier = Modifier.size(15.dp),
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "返回主会话",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // Top-Right Floating Controls: optional calm overflow menu in active CHAT + primary New Session / Back ball
        val isSecondaryTab = uiState.servers.isNotEmpty() && uiState.selectedTab != WorkspaceTab.CHAT
        val activeChatSession = if (uiState.servers.isNotEmpty() && uiState.selectedTab == WorkspaceTab.CHAT) {
            uiState.activeSession
        } else {
            null
        }

        Row(
            modifier = Modifier.align(Alignment.CenterEnd),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (activeChatSession != null) {
                val activeSession = activeChatSession
                Box {
                    Surface(
                        shape = CircleShape,
                        color = agyColors.popoverBackground,
                        shadowElevation = 6.dp,
                        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .clickable { chatMenuExpanded = true }
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Filled.MoreVert,
                                contentDescription = "更多对话操作",
                                modifier = Modifier.size(19.dp),
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }

                    DropdownMenu(
                        expanded = chatMenuExpanded,
                        onDismissRequest = { chatMenuExpanded = false },
                        shape = RoundedCornerShape(14.dp),
                        containerColor = agyColors.popoverBackground,
                        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        DropdownMenuItem(
                            text = { Text(if (findBarOpen) "关闭查找" else "查找对话") },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Filled.Search,
                                    contentDescription = null,
                                    modifier = Modifier.size(17.dp)
                                )
                            },
                            onClick = {
                                chatMenuExpanded = false
                                onToggleFindBar()
                            }
                        )
                        if (activeSession.needsReadCursorSync) {
                            DropdownMenuItem(
                                text = { Text("标记为已读") },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Filled.DoneAll,
                                        contentDescription = null,
                                        modifier = Modifier.size(17.dp)
                                    )
                                },
                                onClick = {
                                    chatMenuExpanded = false
                                    onMarkActiveSessionRead()
                                }
                            )
                        }
                        HorizontalDivider(
                            thickness = 0.5.dp,
                            color = MaterialTheme.colorScheme.outlineVariant,
                            modifier = Modifier.padding(vertical = 2.dp)
                        )
                        DropdownMenuItem(
                            text = { Text("导出 Markdown") },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Outlined.Description,
                                    contentDescription = null,
                                    modifier = Modifier.size(17.dp)
                                )
                            },
                            enabled = !uiState.isExportingSession,
                            onClick = {
                                chatMenuExpanded = false
                                onExportActiveSession("markdown")
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("导出 JSON") },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Filled.Code,
                                    contentDescription = null,
                                    modifier = Modifier.size(17.dp)
                                )
                            },
                            enabled = !uiState.isExportingSession,
                            onClick = {
                                chatMenuExpanded = false
                                onExportActiveSession("json")
                            }
                        )
                    }
                }
            }

            Surface(
                shape = CircleShape,
                color = agyColors.popoverBackground,
                shadowElevation = 6.dp,
                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onRightBallClick)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (isSecondaryTab) {
                            Icons.Outlined.ChatBubbleOutline
                        } else {
                            Icons.Filled.DriveFileRenameOutline
                        },
                        contentDescription = if (isSecondaryTab) "返回对话" else "新建会话",
                        modifier = Modifier.size(19.dp),
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}

@Composable
private fun TwoLineMenuIcon(
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val stroke = 1.9.dp.toPx()
        val topY = size.height * 0.34f
        val bottomY = size.height * 0.66f
        val startX = size.width * 0.14f
        drawLine(
            color = color,
            start = Offset(startX, topY),
            end = Offset(size.width * 0.86f, topY),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        drawLine(
            color = color,
            start = Offset(startX, bottomY),
            end = Offset(size.width * 0.62f, bottomY),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
    }
}

@Composable
private fun AuthRequiredBanner(
    message: String?,
    onRecheck: () -> Unit,
    modifier: Modifier = Modifier
) {
    val clipboard = LocalClipboardManager.current
    val haptics = LocalHapticFeedback.current
    var copied by remember { mutableStateOf(false) }

    if (copied) {
        LaunchedEffect(Unit) {
            delay(1600)
            copied = false
        }
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        shadowElevation = 4.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.25f)),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.WarningAmber,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(17.dp)
                )
                Text(
                    text = message?.ifBlank { null }
                        ?: "服务器上官方 agy 的登录凭证已失效（AGY_AUTH_REQUIRED），请 SSH 登录服务器执行 agy acp --login。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.weight(1f)
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.3f)),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            clipboard.setText(AnnotatedString("agy acp --login"))
                            copied = true
                        }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Text(
                            text = "agy acp --login",
                            style = AgyTheme.codeTypography.badgeMono,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Icon(
                            imageVector = if (copied) Icons.Filled.Check else Icons.Filled.ContentCopy,
                            contentDescription = "复制命令",
                            modifier = Modifier.size(13.dp),
                            tint = if (copied) AgyTheme.colors.online else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                TextButton(onClick = onRecheck) {
                    Text(
                        text = "重新检查",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            }
        }
    }
}

/**
 * Airy Codex-style monochrome navigation drawer:
 * - Top: multi-server switcher (online dot, server list, remove server, QR pairing inside the menu)
 * - Primary: one prominent "新对话" row (+ quiet advanced-creation icon for sandbox / custom title)
 * - Urgent: pending-approval quick jump banner (ONLY when pending > 0)
 * - Optional 3-tab workspace switcher (`对话 / 变更 / 文件`) when active session has a project
 * - Quiet project filter chips with Git branch & dirty count
 * - Session list with active / waiting_permission pinned at top + red pending badge + close session
 * - Bottom: ONE compact account/settings footer row that opens a secondary menu containing
 *   MCP & extensions, quota & usage, server proxy, QR pairing and Settings (rarely used utilities).
 */
@Composable
private fun AgyDrawerContent(
    uiState: AgyUiState,
    onSelectServer: (String) -> Unit,
    onAddServer: () -> Unit,
    onRequestRemoveServer: (ServerProfile) -> Unit,
    onJumpToPendingPermission: () -> Unit,
    onSelectTab: (WorkspaceTab) -> Unit,
    onSelectProjectFilter: (String?) -> Unit,
    onSelectSession: (String) -> Unit,
    onNewChat: () -> Unit,
    onCreateSessionClick: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onToggleAttentionFilter: () -> Unit,
    onToggleSortMode: () -> Unit,
    onToggleProjectGroupCollapsed: (String) -> Unit,
    onToggleShowArchived: () -> Unit,
    onMarkSessionRead: (SessionSummary) -> Unit,
    onMarkAllRead: () -> Unit,
    onExportSession: (SessionSummary, String) -> Unit,
    onRequestRenameSession: (SessionSummary) -> Unit,
    onTogglePinSession: (SessionSummary) -> Unit,
    onToggleArchiveSession: (SessionSummary) -> Unit,
    onRequestDeleteSession: (SessionSummary) -> Unit,
    onOpenQuota: () -> Unit,
    onOpenEcosystem: () -> Unit,
    onOpenProxy: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val agyColors = AgyTheme.colors
    var serverMenuExpanded by remember { mutableStateOf(false) }

    ModalDrawerSheet(
        drawerContainerColor = agyColors.drawerBackground,
        modifier = Modifier.widthIn(max = 312.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            // 1. Multi-server switcher (QR pairing lives inside the expanded menu + footer menu)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val activeServer = uiState.activeServer
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable {
                            if (uiState.servers.isEmpty()) {
                                onAddServer()
                            } else {
                                serverMenuExpanded = !serverMenuExpanded
                            }
                        }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(
                                    if (activeServer?.isOnline == true || uiState.connectionState == ConnectionState.CONNECTED) {
                                        agyColors.online
                                    } else {
                                        agyColors.offline
                                    }
                                )
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = activeServer?.name ?: "未连接服务器",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (activeServer != null) {
                                Text(
                                    text = activeServer.baseUrl,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        Icon(
                            imageVector = if (serverMenuExpanded) {
                                Icons.Filled.ExpandLess
                            } else {
                                Icons.Filled.ExpandMore
                            },
                            contentDescription = "切换服务器",
                            modifier = Modifier.size(17.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (serverMenuExpanded) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            uiState.servers.forEachIndexed { idx, srv ->
                                val selected = srv.id == uiState.activeServerId
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(
                                            if (selected) {
                                                MaterialTheme.colorScheme.surfaceContainer
                                            } else {
                                                Color.Transparent
                                            }
                                        )
                                        .clickable {
                                            serverMenuExpanded = false
                                            onSelectServer(srv.id)
                                        }
                                        .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(7.dp)
                                            .clip(CircleShape)
                                            .background(if (srv.isOnline) agyColors.online else agyColors.offline)
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = srv.name,
                                            style = MaterialTheme.typography.bodyMedium.copy(
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                            ),
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = srv.baseUrl,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (srv.pendingPermissionCount > 0) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(999.dp))
                                                .background(MaterialTheme.colorScheme.error)
                                                .padding(horizontal = 6.dp, vertical = 1.dp)
                                        ) {
                                            Text(
                                                text = srv.pendingPermissionCount.toString(),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onError
                                            )
                                        }
                                    }
                                    IconButton(
                                        onClick = { onRequestRemoveServer(srv) },
                                        modifier = Modifier.size(30.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.DeleteOutline,
                                            contentDescription = "移除服务器",
                                            modifier = Modifier.size(16.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                if (idx < uiState.servers.lastIndex) {
                                    HorizontalDivider(
                                        thickness = 1.dp,
                                        color = MaterialTheme.colorScheme.outlineVariant
                                    )
                                }
                            }

                            HorizontalDivider(
                                thickness = 1.dp,
                                color = MaterialTheme.colorScheme.outlineVariant
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        serverMenuExpanded = false
                                        onAddServer()
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.QrCodeScanner,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "扫码添加服务器",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }
            }

            // 2. Primary action: New chat (Codex sidebar top) + quiet advanced-creation entry
            if (uiState.activeServer != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 8.dp, end = 10.dp, top = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(onClick = onNewChat)
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.DriveFileRenameOutline,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "新对话",
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    IconButton(
                        onClick = onCreateSessionClick,
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Tune,
                            contentDescription = "高级新建会话（沙箱 / 标题）",
                            modifier = Modifier.size(17.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // 3. Pending approval quick-jump row (ONLY when another/current session awaits approval)
            if (uiState.globalPendingPermissionCount > 0) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onJumpToPendingPermission)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.error)
                        )
                        Text(
                            text = "${uiState.globalPendingPermissionCount} 项高危/权限待审批",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = "去处理",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.error
                        )
                        Icon(
                            imageVector = Icons.Filled.ChevronRight,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                            tint = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }

            // 4. Workspace view switcher (`对话 / 变更 / 文件`) cleanly inside Drawer when a project is active
            val hasActiveProject = uiState.activeProject != null ||
                uiState.activeSession?.projectId?.isNotBlank() == true
            if (uiState.activeServer != null && hasActiveProject) {
                val dirtyCount = uiState.activeProject?.dirtyCount ?: 0
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    DrawerWorkspaceTabPill(
                        label = "对话",
                        selected = uiState.selectedTab == WorkspaceTab.CHAT,
                        onClick = { onSelectTab(WorkspaceTab.CHAT) },
                        modifier = Modifier.weight(1f)
                    )
                    DrawerWorkspaceTabPill(
                        label = if (dirtyCount > 0) "变更 $dirtyCount" else "变更",
                        selected = uiState.selectedTab == WorkspaceTab.DIFF,
                        onClick = { onSelectTab(WorkspaceTab.DIFF) },
                        modifier = Modifier.weight(1f)
                    )
                    DrawerWorkspaceTabPill(
                        label = "文件",
                        selected = uiState.selectedTab == WorkspaceTab.FILES,
                        onClick = { onSelectTab(WorkspaceTab.FILES) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // 5. Project filter chips: 全部 / 无项目 (CLI) / whitelisted projects
            if (uiState.activeServer != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp, bottom = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    DrawerSectionLabel(text = "项目")
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ProjectFilterChip(
                            name = "全部",
                            branch = null,
                            dirtyCount = 0,
                            selected = uiState.selectedProjectId == null,
                            onClick = { onSelectProjectFilter(null) }
                        )
                        ProjectFilterChip(
                            name = "无项目",
                            branch = null,
                            dirtyCount = 0,
                            selected = uiState.selectedProjectId == PROJECT_FILTER_NONE,
                            onClick = { onSelectProjectFilter(PROJECT_FILTER_NONE) }
                        )
                        uiState.projects.forEach { project ->
                            ProjectFilterChip(
                                name = project.name,
                                branch = project.gitBranch.ifBlank { null },
                                dirtyCount = project.dirtyCount,
                                selected = uiState.selectedProjectId == project.id,
                                onClick = { onSelectProjectFilter(project.id) }
                            )
                        }
                    }
                }
            }

            // 6. Inline drawer search bar + compact filter/sort row (`待处理` / `按活跃·按最近` / `全部已读`)
            if (uiState.activeServer != null) {
                DrawerSessionSearchBar(
                    query = uiState.drawerSearchQuery,
                    onQueryChange = onSearchQueryChange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 4.dp)
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val attentionLabel = if (uiState.attentionCountInScope > 0) {
                        "待处理 ${uiState.attentionCountInScope}"
                    } else {
                        "待处理"
                    }
                    DrawerFilterToggleChip(
                        label = attentionLabel,
                        selected = uiState.drawerAttentionOnly,
                        highlightDotColor = if (uiState.attentionCountInScope > 0 && !uiState.drawerAttentionOnly) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            null
                        },
                        onClick = onToggleAttentionFilter
                    )
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable(onClick = onToggleSortMode)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.SwapVert,
                                contentDescription = "切换排序方式",
                                modifier = Modifier.size(12.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = uiState.drawerSortMode.displayLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                    }
                    if (uiState.unreadCountInScope > 0) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .clickable(onClick = onMarkAllRead)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.DoneAll,
                                    contentDescription = "全部标记为已读",
                                    modifier = Modifier.size(12.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = "全部已读",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 18.dp, end = 14.dp, top = 8.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "会话 · ${uiState.filteredSessions.size}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (uiState.activeServer != null && (uiState.archivedCountInScope > 0 || uiState.showArchivedSessions)) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (uiState.showArchivedSessions) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.surface
                        },
                        border = BorderStroke(
                            0.5.dp,
                            if (uiState.showArchivedSessions) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.outlineVariant
                            }
                        ),
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable(onClick = onToggleShowArchived)
                    ) {
                        Text(
                            text = if (uiState.showArchivedSessions) {
                                "隐藏已归档"
                            } else {
                                "显示已归档 (${uiState.archivedCountInScope})"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (uiState.showArchivedSessions) {
                                MaterialTheme.colorScheme.surface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
            }

            val pinnedSessions = remember(uiState.filteredSessions) {
                uiState.filteredSessions.filter { !it.archived && it.pinned }
            }
            val regularSessions = remember(uiState.filteredSessions) {
                uiState.filteredSessions.filter { !it.archived && !it.pinned }
            }
            val archivedSessions = remember(uiState.filteredSessions) {
                uiState.filteredSessions.filter { it.archived }
            }
            val messageMatches = uiState.drawerMessageMatches
            val showRemoteSearchBlock = uiState.drawerSearchQuery.trim().length >= 2 &&
                !uiState.sessionSearchUnsupported &&
                (uiState.isSearchingRemoteSessions || !uiState.drawerSearchRemoteError.isNullOrBlank() || messageMatches.isNotEmpty())
            val projectsById = remember(uiState.projects) {
                uiState.projects.associateBy { it.id }
            }
            val pendingCountBySessionId = remember(uiState.allPendingPermissions, uiState.activeServerId) {
                val activeSrv = uiState.activeServerId
                if (activeSrv == null) {
                    emptyMap()
                } else {
                    uiState.allPendingPermissions
                        .asSequence()
                        .filter { it.serverId == activeSrv }
                        .groupingBy { it.sessionId }
                        .eachCount()
                }
            }
            val autoExpandProjectGroups = uiState.drawerSearchQuery.isNotBlank() || uiState.drawerAttentionOnly
            val regularProjectGroups = remember(
                regularSessions,
                projectsById,
                uiState.drawerCollapsedProjects,
                autoExpandProjectGroups,
                pendingCountBySessionId
            ) {
                groupRegularDrawerSessions(
                    regularSessions = regularSessions,
                    projectsById = projectsById,
                    collapsedProjectKeys = uiState.drawerCollapsedProjects,
                    autoExpand = autoExpandProjectGroups,
                    pendingCountBySessionId = pendingCountBySessionId,
                    projectlessKey = PROJECT_FILTER_NONE
                )
            }

            // 7. Session list (pinned + collapsible project groups + optional archived & remote matches)
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                if (uiState.filteredSessions.isEmpty() && !showRemoteSearchBlock) {
                    item(key = "empty_sessions", contentType = "empty_sessions") {
                        Column(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = when {
                                    uiState.activeServer == null -> "尚未连接服务器。"
                                    uiState.drawerSearchQuery.isNotBlank() ->
                                        "未找到匹配「${uiState.drawerSearchQuery.trim()}」的会话。"
                                    uiState.drawerAttentionOnly ->
                                        "当前没有待审批、异常或未读完成的会话。"
                                    uiState.archivedCountInScope > 0 && !uiState.showArchivedSessions ->
                                        "当前分类会话已归档，可点击上方「显示已归档」查看。"
                                    else -> "暂无会话，点击上方「新对话」开始。"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (uiState.drawerSearchQuery.isNotBlank() || uiState.drawerAttentionOnly) {
                                TextButton(
                                    onClick = {
                                        if (uiState.drawerSearchQuery.isNotBlank()) onSearchQueryChange("")
                                        if (uiState.drawerAttentionOnly) onToggleAttentionFilter()
                                    },
                                    modifier = Modifier.padding(0.dp)
                                ) {
                                    Text("清除筛选", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                } else {
                    if (pinnedSessions.isNotEmpty()) {
                        item(key = "group_pinned", contentType = "group_header") {
                            DrawerGroupSubheader(text = "置顶 · ${pinnedSessions.size}")
                        }
                        itemsIndexed(
                            items = pinnedSessions,
                            key = { idx, s -> "pin_${idx}_${s.sessionId}" },
                            contentType = { _, _ -> "drawer_session_row" }
                        ) { _, session ->
                            val pendingForSession = pendingCountBySessionId[session.sessionId] ?: 0
                            DrawerSessionRow(
                                session = session,
                                project = projectsById[session.projectId],
                                selected = session.sessionId == uiState.activeSessionId,
                                pendingCount = pendingForSession,
                                onClick = { onSelectSession(session.sessionId) },
                                onMarkRead = { onMarkSessionRead(session) },
                                onExportMarkdown = { onExportSession(session, "markdown") },
                                onExportJson = { onExportSession(session, "json") },
                                onRename = { onRequestRenameSession(session) },
                                onTogglePin = { onTogglePinSession(session) },
                                onToggleArchive = { onToggleArchiveSession(session) },
                                onDelete = { onRequestDeleteSession(session) }
                            )
                        }
                    }

                    regularProjectGroups.forEach { group ->
                        item(
                            key = "proj_grp_${group.groupKey}",
                            contentType = "drawer_project_group_header"
                        ) {
                            DrawerProjectGroupHeader(
                                group = group,
                                onClick = { onToggleProjectGroupCollapsed(group.groupKey) }
                            )
                        }
                        if (!group.isCollapsed) {
                            itemsIndexed(
                                items = group.sessions,
                                key = { idx, s -> "reg_${group.groupKey}_${idx}_${s.sessionId}" },
                                contentType = { _, _ -> "drawer_session_row" }
                            ) { _, session ->
                                val pendingForSession = pendingCountBySessionId[session.sessionId] ?: 0
                                DrawerSessionRow(
                                    session = session,
                                    project = projectsById[session.projectId],
                                    selected = session.sessionId == uiState.activeSessionId,
                                    pendingCount = pendingForSession,
                                    onClick = { onSelectSession(session.sessionId) },
                                    onMarkRead = { onMarkSessionRead(session) },
                                    onExportMarkdown = { onExportSession(session, "markdown") },
                                    onExportJson = { onExportSession(session, "json") },
                                    onRename = { onRequestRenameSession(session) },
                                    onTogglePin = { onTogglePinSession(session) },
                                    onToggleArchive = { onToggleArchiveSession(session) },
                                    onDelete = { onRequestDeleteSession(session) }
                                )
                            }
                        }
                    }

                    if (archivedSessions.isNotEmpty()) {
                        item(key = "group_archived", contentType = "group_header") {
                            DrawerGroupSubheader(text = "已归档 · ${archivedSessions.size}")
                        }
                        itemsIndexed(
                            items = archivedSessions,
                            key = { idx, s -> "arch_${idx}_${s.sessionId}" },
                            contentType = { _, _ -> "drawer_session_row" }
                        ) { _, session ->
                            val pendingForSession = pendingCountBySessionId[session.sessionId] ?: 0
                            DrawerSessionRow(
                                session = session,
                                project = projectsById[session.projectId],
                                selected = session.sessionId == uiState.activeSessionId,
                                pendingCount = pendingForSession,
                                onClick = { onSelectSession(session.sessionId) },
                                onMarkRead = { onMarkSessionRead(session) },
                                onExportMarkdown = { onExportSession(session, "markdown") },
                                onExportJson = { onExportSession(session, "json") },
                                onRename = { onRequestRenameSession(session) },
                                onTogglePin = { onTogglePinSession(session) },
                                onToggleArchive = { onToggleArchiveSession(session) },
                                onDelete = { onRequestDeleteSession(session) }
                            )
                        }
                    }

                    if (showRemoteSearchBlock) {
                        item(key = "group_message_matches", contentType = "group_header") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = if (messageMatches.isNotEmpty()) {
                                        "消息匹配 · ${messageMatches.size}"
                                    } else {
                                        "消息匹配"
                                    },
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
                                )
                                if (uiState.isSearchingRemoteSessions) {
                                    CircularProgressIndicator(
                                        strokeWidth = 1.6.dp,
                                        modifier = Modifier.size(11.dp)
                                    )
                                }
                            }
                        }

                        if (!uiState.drawerSearchRemoteError.isNullOrBlank()) {
                            item(key = "msg_match_error", contentType = "message_match_error") {
                                Text(
                                    text = uiState.drawerSearchRemoteError,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                )
                            }
                        }

                        itemsIndexed(
                            items = messageMatches,
                            key = { idx, hit -> "msg_${idx}_${hit.sessionId}_${hit.seq}" },
                            contentType = { _, _ -> "drawer_message_match" }
                        ) { _, hit ->
                            DrawerMessageMatchRow(
                                hit = hit,
                                project = projectsById[hit.projectId],
                                selected = hit.sessionId == uiState.activeSessionId,
                                onClick = { onSelectSession(hit.sessionId) }
                            )
                        }
                    }
                }
            }

            // 8. Single compact account / settings footer (opens secondary utilities menu)
            HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
            DrawerAccountFooter(
                uiState = uiState,
                onAddServer = onAddServer,
                onOpenQuota = onOpenQuota,
                onOpenEcosystem = onOpenEcosystem,
                onOpenProxy = onOpenProxy,
                onOpenSettings = onOpenSettings
            )
        }
    }
}

@Composable
private fun DrawerSectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 18.dp)
    )
}

@Composable
private fun DrawerGroupSubheader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
        modifier = Modifier.padding(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 2.dp)
    )
}

@Composable
private fun DrawerFilterToggleChip(
    label: String,
    selected: Boolean,
    highlightDotColor: Color? = null,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            0.5.dp,
            if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (highlightDotColor != null) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(highlightDotColor)
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                ),
                color = if (selected) {
                    MaterialTheme.colorScheme.surface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1
            )
        }
    }
}

@Composable
private fun DrawerProjectGroupHeader(
    group: DrawerProjectGroup,
    onClick: () -> Unit
) {
    val agyColors = AgyTheme.colors
    val dotColor: Color? = if (group.isCollapsed) {
        when (group.highestAttention) {
            SessionAttentionState.PERMISSION_PENDING, SessionAttentionState.ERROR ->
                MaterialTheme.colorScheme.error
            SessionAttentionState.RUNNING -> agyColors.running
            SessionAttentionState.UNREAD_DONE -> MaterialTheme.colorScheme.primary
            SessionAttentionState.IDLE -> null
        }
    } else {
        null
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(start = 6.dp, end = 8.dp, top = 6.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Icon(
            imageVector = if (group.isCollapsed) Icons.Filled.ChevronRight else Icons.Filled.ExpandMore,
            contentDescription = if (group.isCollapsed) "展开项目分组" else "折叠项目分组",
            modifier = Modifier.size(15.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = group.title,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = MaterialTheme.colorScheme.surfaceContainer
        ) {
            Text(
                text = group.sessions.size.toString(),
                style = AgyTheme.codeTypography.badgeMono,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
            )
        }
        Spacer(modifier = Modifier.weight(1f))
        if (dotColor != null) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
        }
    }
}

@Composable
private fun DrawerMessageMatchRow(
    hit: SessionSearchHit,
    project: ProjectSummary?,
    selected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (selected) MaterialTheme.colorScheme.surfaceContainer else Color.Transparent,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.ChatBubbleOutline,
                    contentDescription = null,
                    modifier = Modifier.size(13.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = hit.displayTitle,
                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (project != null) {
                    Text(
                        text = project.name,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (hit.seq > 0L) {
                    Text(
                        text = "#${hit.seq}",
                        style = AgyTheme.codeTypography.badgeMono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (hit.snippet.isNotBlank()) {
                Text(
                    text = hit.snippet,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun DrawerSessionSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.Search,
                contentDescription = null,
                modifier = Modifier.size(15.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Box(modifier = Modifier.weight(1f)) {
                if (query.isEmpty()) {
                    Text(
                        text = "搜索会话标题、项目或分支…",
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
                    modifier = Modifier.fillMaxWidth()
                )
            }
            if (query.isNotEmpty()) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "清除搜索",
                    modifier = Modifier
                        .size(15.dp)
                        .clip(CircleShape)
                        .clickable { onQueryChange("") },
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * Codex-style single bottom entry: Tern mark + app name + live quota summary + gear.
 * Tapping opens a secondary menu with the rarely used utilities that previously occupied
 * four separate sticky footer rows (MCP 与扩展 / 额度与用量 / 服务端代理 / 设置) plus QR pairing.
 */
@Composable
private fun DrawerAccountFooter(
    uiState: AgyUiState,
    onAddServer: () -> Unit,
    onOpenQuota: () -> Unit,
    onOpenEcosystem: () -> Unit,
    onOpenProxy: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val agyColors = AgyTheme.colors
    var menuExpanded by remember { mutableStateOf(false) }
    val hasServer = uiState.activeServer != null
    val quotaSummary = if (hasServer) buildQuotaDrawerSummary(uiState.quotaSnapshot) else null
    val ecosystemSummary = if (hasServer) {
        buildEcosystemDrawerSummary(
            mcpResponse = uiState.mcpResponse,
            pluginsResponse = uiState.pluginsResponse,
            agentsResponse = uiState.agentsResponse
        )
    } else {
        null
    }
    val showProxy = hasServer && uiState.showProxyEntryInDrawer
    val proxySummary = if (showProxy) buildProxyDrawerSummary(uiState.proxyStatus) else null
    val isProxyReloadPending = showProxy && uiState.proxyStatus?.reloadPending == true

    Box(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { menuExpanded = true }
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.onSurface),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_notification),
                    contentDescription = null,
                    modifier = Modifier.size(19.dp),
                    tint = MaterialTheme.colorScheme.surface
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(id = R.string.app_name),
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1
                )
                Text(
                    text = quotaSummary ?: "设置、扩展与额度",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Box {
                Icon(
                    imageVector = Icons.Filled.Settings,
                    contentDescription = "设置与更多",
                    modifier = Modifier.size(19.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (isProxyReloadPending) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(agyColors.warning)
                    )
                }
            }
        }

        DropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
            shape = RoundedCornerShape(16.dp),
            containerColor = agyColors.popoverBackground,
            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.widthIn(min = 252.dp)
        ) {
            if (hasServer) {
                DrawerFooterMenuItem(
                    icon = Icons.Outlined.Extension,
                    label = "MCP 与扩展",
                    subtitle = ecosystemSummary ?: "MCP · 插件 · 代理",
                    onClick = {
                        menuExpanded = false
                        onOpenEcosystem()
                    }
                )
                DrawerFooterMenuItem(
                    icon = Icons.Outlined.DataUsage,
                    label = "额度与用量",
                    subtitle = quotaSummary ?: "模型额度与 AI Credits",
                    onClick = {
                        menuExpanded = false
                        onOpenQuota()
                    }
                )
                if (showProxy) {
                    DrawerFooterMenuItem(
                        icon = Icons.Outlined.Language,
                        label = "服务端代理",
                        subtitle = proxySummary,
                        badge = if (isProxyReloadPending) "待重载" else null,
                        iconTint = if (isProxyReloadPending) agyColors.warning else null,
                        onClick = {
                            menuExpanded = false
                            onOpenProxy()
                        }
                    )
                }
                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant,
                    modifier = Modifier.padding(vertical = 4.dp)
                )
            }
            DrawerFooterMenuItem(
                icon = Icons.Filled.QrCodeScanner,
                label = "扫码添加服务器",
                subtitle = "配对新的 Bridge",
                onClick = {
                    menuExpanded = false
                    onAddServer()
                }
            )
            DrawerFooterMenuItem(
                icon = Icons.Filled.Settings,
                label = "设置",
                subtitle = "通知、后台保活与外观",
                onClick = {
                    menuExpanded = false
                    onOpenSettings()
                }
            )
        }
    }
}

@Composable
private fun DrawerFooterMenuItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    subtitle: String?,
    onClick: () -> Unit,
    badge: String? = null,
    iconTint: Color? = null
) {
    val agyColors = AgyTheme.colors
    DropdownMenuItem(
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1
                    )
                    if (!badge.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = agyColors.warningContainer
                        ) {
                            Text(
                                text = badge,
                                style = MaterialTheme.typography.labelSmall,
                                color = agyColors.onWarningContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                            )
                        }
                    }
                }
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        },
        leadingIcon = {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = iconTint ?: MaterialTheme.colorScheme.onSurfaceVariant
            )
        },
        onClick = onClick
    )
}

@Composable
private fun ProjectFilterChip(
    name: String,
    branch: String?,
    dirtyCount: Int,
    selected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            1.dp,
            if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Text(
                text = name,
                style = MaterialTheme.typography.labelMedium,
                color = if (selected) {
                    MaterialTheme.colorScheme.surface
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!branch.isNullOrBlank()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.AccountTree,
                        contentDescription = null,
                        modifier = Modifier.size(11.dp),
                        tint = if (selected) {
                            MaterialTheme.colorScheme.surface.copy(alpha = 0.8f)
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                    Text(
                        text = branch,
                        style = AgyTheme.codeTypography.badgeMono,
                        color = if (selected) {
                            MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1
                    )
                }
            }
            if (dirtyCount > 0) {
                Text(
                    text = "•$dirtyCount",
                    style = AgyTheme.codeTypography.badgeMono,
                    color = if (selected) {
                        MaterialTheme.colorScheme.surface
                    } else {
                        AgyTheme.colors.warning
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DrawerSessionRow(
    session: SessionSummary,
    project: ProjectSummary?,
    selected: Boolean,
    pendingCount: Int,
    onClick: () -> Unit,
    onMarkRead: () -> Unit,
    onExportMarkdown: () -> Unit,
    onExportJson: () -> Unit,
    onRename: () -> Unit,
    onTogglePin: () -> Unit,
    onToggleArchive: () -> Unit,
    onDelete: () -> Unit
) {
    val agyColors = AgyTheme.colors
    var menuExpanded by remember { mutableStateOf(false) }
    val effectivePending = maxOf(session.pendingPermissionCount, pendingCount)
    val attentionState = session.effectiveAttentionState(effectivePending)
    val hasPending = attentionState == SessionAttentionState.PERMISSION_PENDING
    val isFailed = attentionState == SessionAttentionState.ERROR
    val isRunning = attentionState == SessionAttentionState.RUNNING
    val isUnreadDone = attentionState == SessionAttentionState.UNREAD_DONE

    val containerColor = when {
        selected -> MaterialTheme.colorScheme.surfaceContainerHigh
        hasPending -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f)
        isFailed -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.18f)
        else -> Color.Transparent
    }
    val borderStroke = when {
        hasPending -> BorderStroke(0.75.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f))
        isFailed -> BorderStroke(0.5.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.28f))
        isRunning -> BorderStroke(0.5.dp, agyColors.running.copy(alpha = 0.32f))
        else -> null
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = containerColor,
        border = borderStroke,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .combinedClickable(
                onClick = onClick,
                onLongClick = { menuExpanded = true }
            )
            .alpha(if (session.archived && !selected) 0.78f else 1f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 2.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            when (attentionState) {
                SessionAttentionState.PERMISSION_PENDING -> Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.error)
                )
                SessionAttentionState.ERROR -> Icon(
                    imageVector = Icons.Filled.ErrorOutline,
                    contentDescription = "执行异常",
                    modifier = Modifier.size(13.dp),
                    tint = MaterialTheme.colorScheme.error
                )
                SessionAttentionState.RUNNING -> Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(agyColors.running)
                )
                SessionAttentionState.UNREAD_DONE -> Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary)
                )
                SessionAttentionState.IDLE -> Unit
            }

            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (session.pinned) {
                        Icon(
                            imageVector = Icons.Filled.PushPin,
                            contentDescription = "已置顶",
                            modifier = Modifier.size(11.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = session.displayTitle,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = when {
                                isUnreadDone -> FontWeight.SemiBold
                                selected || hasPending || isFailed || isRunning -> FontWeight.Medium
                                else -> FontWeight.Normal
                            }
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (session.archived) {
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer
                        ) {
                            Text(
                                text = "已归档",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                            )
                        }
                    }
                    if (session.isProjectless) {
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer
                        ) {
                            Text(
                                text = "无项目",
                                style = AgyTheme.codeTypography.badgeMono,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                            )
                        }
                    }
                    if (session.isSandbox) {
                        Icon(
                            imageVector = Icons.Filled.Shield,
                            contentDescription = "沙箱会话",
                            modifier = Modifier.size(12.dp),
                            tint = agyColors.sandbox
                        )
                    }
                    val worktreeSlug = remember(session.worktreePath, session.cwd, project?.path) {
                        WorktreePathHelper.deriveWorktreeSlug(session, project?.path)
                    }
                    if (worktreeSlug != null) {
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer
                        ) {
                            Text(
                                text = "wt:$worktreeSlug",
                                style = AgyTheme.codeTypography.badgeMono,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                            )
                        }
                    }
                }
                val isSessionActive = session.isActive
                val projectTag = buildString {
                    if (project != null) {
                        append(project.name)
                        if (project.gitBranch.isNotBlank()) {
                            append(" (")
                            append(project.gitBranch)
                            append(")")
                        }
                    } else if (session.branchLabel.isNotBlank()) {
                        append(session.branchLabel)
                    }
                }
                val meta = buildList {
                    when {
                        hasPending -> add("待审批")
                        isFailed -> add("异常")
                        isRunning -> add("运行中")
                        isUnreadDone -> add("未读")
                    }
                    if (projectTag.isNotBlank()) add(projectTag)
                    if (session.hasSwarm) {
                        if (isSessionActive && session.effectiveSwarmWorkingCount > 0) {
                            add("Swarm ${session.effectiveSwarmWorkingCount}工作中")
                        } else if (session.swarmMemberCount > 0) {
                            add("Swarm · ${session.swarmMemberCount}成员")
                        } else {
                            add("Swarm")
                        }
                    } else if (session.subagentCount > 0) {
                        add("${session.subagentCount}子代理")
                    }
                    if (session.model.isNotBlank()) add(session.model)
                }.joinToString(" · ")
                if (meta.isNotBlank()) {
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.labelSmall,
                        color = when {
                            hasPending || isFailed -> MaterialTheme.colorScheme.error
                            isRunning -> agyColors.running
                            isUnreadDone -> MaterialTheme.colorScheme.primary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (pendingCount > 0) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(MaterialTheme.colorScheme.error)
                        .padding(horizontal = 6.dp, vertical = 1.dp)
                ) {
                    Text(
                        text = pendingCount.toString(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onError
                    )
                }
            }

            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.MoreVert,
                        contentDescription = "会话操作",
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                    shape = RoundedCornerShape(14.dp),
                    containerColor = agyColors.popoverBackground,
                    border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    if (session.needsReadCursorSync) {
                        DropdownMenuItem(
                            text = { Text("标记为已读") },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Filled.DoneAll,
                                    contentDescription = null,
                                    modifier = Modifier.size(17.dp)
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onMarkRead()
                            }
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("重命名") },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Filled.DriveFileRenameOutline,
                                contentDescription = null,
                                modifier = Modifier.size(17.dp)
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            onRename()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text(if (session.pinned) "取消置顶" else "置顶会话") },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Filled.PushPin,
                                contentDescription = null,
                                modifier = Modifier.size(17.dp)
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            onTogglePin()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text(if (session.archived) "取消归档" else "归档会话") },
                        leadingIcon = {
                            Icon(
                                imageVector = if (session.archived) Icons.Filled.Unarchive else Icons.Filled.Archive,
                                contentDescription = null,
                                modifier = Modifier.size(17.dp)
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            onToggleArchive()
                        }
                    )
                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant,
                        modifier = Modifier.padding(vertical = 2.dp)
                    )
                    DropdownMenuItem(
                        text = { Text("导出 Markdown") },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Outlined.Description,
                                contentDescription = null,
                                modifier = Modifier.size(17.dp)
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            onExportMarkdown()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("导出 JSON") },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Filled.Code,
                                contentDescription = null,
                                modifier = Modifier.size(17.dp)
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            onExportJson()
                        }
                    )
                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant,
                        modifier = Modifier.padding(vertical = 2.dp)
                    )
                    DropdownMenuItem(
                        text = { Text("关闭会话", color = MaterialTheme.colorScheme.error) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Filled.DeleteOutline,
                                contentDescription = null,
                                modifier = Modifier.size(17.dp),
                                tint = MaterialTheme.colorScheme.error
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            onDelete()
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun DrawerWorkspaceTabPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(9.dp),
        color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = modifier
            .clip(RoundedCornerShape(9.dp))
            .clickable(onClick = onClick)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(vertical = 7.dp, horizontal = 6.dp)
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
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun NewSessionDialog(
    projects: List<ProjectSummary>,
    defaultProjectId: String?,
    onSelectionChanged: (projectId: String?, sandbox: Boolean) -> Unit = { _, _ -> },
    onConfirm: (projectId: String?, sandbox: Boolean, title: String) -> Unit,
    onDismiss: () -> Unit
) {
    // Null represents a projectless (CLI default workspace) session.
    var selectedProjectId by remember(projects, defaultProjectId) {
        mutableStateOf(
            defaultProjectId?.takeIf { id -> projects.any { it.id == id } }
        )
    }
    var title by remember { mutableStateOf("") }
    var sandbox by remember { mutableStateOf(false) }

    LaunchedEffect(selectedProjectId, sandbox) {
        onSelectionChanged(selectedProjectId, sandbox)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text("新建会话") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "工作区 / 项目",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    // First option: Projectless CLI default session (always available even with 0 projects)
                    val projectlessSelected = selectedProjectId == null
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (projectlessSelected) {
                            MaterialTheme.colorScheme.surfaceContainer
                        } else {
                            Color.Transparent
                        },
                        border = BorderStroke(
                            1.dp,
                            if (projectlessSelected) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.outlineVariant
                            }
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { selectedProjectId = null }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "无项目",
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontWeight = if (projectlessSelected) FontWeight.SemiBold else FontWeight.Normal
                                    ),
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "通用对话 · 不绑定代码仓库",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (projectlessSelected) {
                                Icon(
                                    imageVector = Icons.Filled.Check,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }

                    projects.forEach { proj ->
                        val selected = proj.id == selectedProjectId
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (selected) {
                                MaterialTheme.colorScheme.surfaceContainer
                            } else {
                                Color.Transparent
                            },
                            border = BorderStroke(
                                1.dp,
                                if (selected) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.outlineVariant
                                }
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { selectedProjectId = proj.id }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = proj.name,
                                        style = MaterialTheme.typography.bodyMedium.copy(
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                        ),
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    if (proj.path.isNotBlank()) {
                                        Text(
                                            text = proj.path,
                                            style = AgyTheme.codeTypography.badgeMono,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                if (selected) {
                                    Icon(
                                        imageVector = Icons.Filled.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("会话标题（可选）") },
                    placeholder = { Text("留空将自动命名") },
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "启用 --sandbox 沙箱",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "在独立的 agy acp --sandbox 进程池中运行此会话",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = sandbox,
                        onCheckedChange = { sandbox = it }
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onConfirm(selectedProjectId, sandbox, title.trim())
                },
                shape = RoundedCornerShape(999.dp)
            ) {
                Text("创建")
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
 * Settings & onboarding BottomSheet:
 * - POST_NOTIFICATIONS runtime permission (Android 13+)
 * - Battery optimization exemption shortcut
 * - Lockscreen privacy toggle (VISIBILITY_PRIVATE for low-risk notification quick actions)
 * - Optional Material 3 dynamic color (Android 12+)
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsOnboardingSheet(
    uiState: AgyUiState,
    useDynamicColor: Boolean,
    onSelectThemeMode: (ThemeMode) -> Unit,
    onToggleDynamicColor: (Boolean) -> Unit,
    onToggleHideLowRiskOnLockscreen: (Boolean) -> Unit,
    onToggleGlobalAutoApproveAll: (Boolean) -> Unit,
    onOpenProxySheet: () -> Unit,
    onReloadProxy: () -> Unit,
    onOpenProjectManager: () -> Unit,
    onOpenPairingManage: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onReconnect: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val agyColors = AgyTheme.colors

    var notificationsGranted by remember {
        mutableStateOf(isNotificationsPermissionGranted(context))
    }
    var ignoringBatteryOpt by remember {
        mutableStateOf(isIgnoringBatteryOptimizations(context))
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notificationsGranted = isNotificationsPermissionGranted(context)
                ignoringBatteryOpt = isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        notificationsGranted = granted
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = "设置",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface
            )

            // 1. POST_NOTIFICATIONS permission
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Notifications,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = if (notificationsGranted) agyColors.online else agyColors.warning
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "系统通知权限",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (notificationsGranted) {
                                "已开启，可实时接收分级审批与任务完成提醒"
                            } else {
                                "未开启，后台运行与权限审批弹窗将无法及时送达"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            if (!notificationsGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                openNotificationSettings(context)
                            }
                        },
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Text(if (notificationsGranted) "管理" else "开启")
                    }
                }
            }

            // 2. Battery optimization shortcut
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.BatteryChargingFull,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = if (ignoringBatteryOpt) agyColors.online else agyColors.warning
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "电池优化白名单",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (ignoringBatteryOpt) {
                                "已忽略电池优化，锁屏与切网重连更稳定"
                            } else {
                                "建议设为“不受限制”，防止系统在锁屏后查杀前台监控服务"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    OutlinedButton(
                        onClick = { openBatteryOptimizationSettings(context) },
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Text("去设置")
                    }
                }
            }

            // 3. Lockscreen privacy toggle (VISIBILITY_PRIVATE for low-risk notifications)
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Lock,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "锁屏隐藏低危审批按钮",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "启用 VISIBILITY_PRIVATE，防止锁屏状态下误触通知栏快捷放行",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = uiState.hideLowRiskActionsOnLockscreen,
                        onCheckedChange = onToggleHideLowRiskOnLockscreen
                    )
                }
            }

            // 3b. Global Auto-Approve All Permissions toggle (PUT /api/v1/system/permissions)
            if (uiState.activeServer != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(
                        1.dp,
                        if (uiState.globalAutoApproveAll) {
                            agyColors.warning.copy(alpha = 0.45f)
                        } else {
                            MaterialTheme.colorScheme.outlineVariant
                        }
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.VerifiedUser,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = if (uiState.globalAutoApproveAll) {
                                agyColors.warning
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "全局全部允许所有审批",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = when {
                                    uiState.systemPermissionsUnsupported ->
                                        "当前服务端 Bridge 版本暂不支持全局策略，请升级 agy-bridge"
                                    uiState.globalAutoApproveAll ->
                                        "已开启：服务端自动放行所有会话的文件写入与终端命令"
                                    else ->
                                        "开启后自动放行当前服务器所有会话的命令与编辑审批，无需逐条确认"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = uiState.globalAutoApproveAll,
                            enabled = !uiState.isUpdatingSystemPermissions && !uiState.systemPermissionsUnsupported,
                            onCheckedChange = onToggleGlobalAutoApproveAll
                        )
                    }
                }
            }

            // 4. Theme mode segmented selector (`跟随系统` / `浅色` / `深色`)
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "外观主题",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ThemeMode.entries.forEach { mode ->
                            val selected = uiState.themeMode == mode
                            Surface(
                                shape = RoundedCornerShape(9.dp),
                                color = if (selected) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.surface
                                },
                                border = BorderStroke(
                                    1.dp,
                                    if (selected) {
                                        MaterialTheme.colorScheme.onSurface
                                    } else {
                                        MaterialTheme.colorScheme.outlineVariant
                                    }
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(9.dp))
                                    .clickable { onSelectThemeMode(mode) }
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(vertical = 8.dp)
                                ) {
                                    Text(
                                        text = mode.displayLabel,
                                        style = MaterialTheme.typography.labelMedium.copy(
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                        ),
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.surface
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 4b. Optional Material You dynamic color (Android 12+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Android 动态配色（Material You）",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "关闭时保持极简黑白中性主题；开启后跟随系统壁纸取色",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = useDynamicColor,
                            onCheckedChange = onToggleDynamicColor
                        )
                    }
                }
            }

            // Active server remote proxy status card & diagnostics
            uiState.activeServer?.let { srv ->
                HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
                ProxyStatusInlineCard(
                    platform = uiState.activeServerPlatform,
                    status = uiState.proxyStatus,
                    isUpdating = uiState.isUpdatingProxy,
                    onOpenSheet = onOpenProxySheet,
                    onReload = onReloadProxy
                )
                uiState.warmPoolStatus?.let { warmPool ->
                    WarmPoolStatusCard(warmPool = warmPool)
                }
                SettingsActionRow(
                    icon = Icons.Outlined.Folder,
                    title = "项目管理",
                    subtitle = "${uiState.projects.size} 个白名单项目（添加或移除工作区）",
                    onClick = onOpenProjectManager
                )
                SettingsActionRow(
                    icon = Icons.Filled.Key,
                    title = "配对与令牌轮换",
                    subtitle = "查看配对地址或轮换访问令牌（自动更新本机）",
                    onClick = onOpenPairingManage
                )
                SettingsActionRow(
                    icon = Icons.Filled.MonitorHeart,
                    title = "系统诊断",
                    subtitle = "查看已脱敏的运行状态、SQLite 与 Warm Pool 指标",
                    onClick = onOpenDiagnostics
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "当前服务器：${srv.name}",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = buildList {
                            add(srv.baseUrl)
                            if (uiState.activeServerPlatform.isNotBlank()) add(uiState.activeServerPlatform)
                            if (srv.bridgeVersion.isNotBlank()) add("Bridge ${srv.bridgeVersion}")
                            if (srv.agyVersion.isNotBlank()) add("agy ${srv.agyVersion}")
                        }.joinToString(" · "),
                        style = AgyTheme.codeTypography.badgeMono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedButton(
                        onClick = {
                            onReconnect()
                            onDismiss()
                        },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("重新连接 WebSocket")
                    }
                }
            }

            // About: honest product identity (independent client driving the official agy runtime)
            HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.onSurface),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_notification),
                        contentDescription = null,
                        modifier = Modifier.size(17.dp),
                        tint = MaterialTheme.colorScheme.surface
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(id = R.string.app_name),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "自托管的私网远程客户端，通过服务器上未修改的官方 agy acp 运行 Agent。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsActionRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(19.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Icon(
                imageVector = Icons.Filled.ChevronRight,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun NoServersOnboardingScreen(
    onAddServer: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(64.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_notification),
                    contentDescription = null,
                    modifier = Modifier.size(36.dp),
                    tint = MaterialTheme.colorScheme.surface
                )
            }
        }
        Spacer(modifier = Modifier.height(18.dp))
        Text(
            text = "欢迎使用 ${stringResource(id = R.string.app_name)}",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "在私网（Tailscale / WireGuard / 局域网）中的服务器上运行 agy-bridge pair，扫描终端二维码即可远程控制服务器上的官方 agy acp Agent。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(24.dp))
        Button(
            onClick = onAddServer,
            shape = RoundedCornerShape(999.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.QrCodeScanner,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text("扫码添加服务器")
        }
        Spacer(modifier = Modifier.height(10.dp))
        TextButton(onClick = onOpenSettings) {
            Text(
                text = "配置通知与后台保活权限",
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun isToastWarningOrError(message: String): Boolean {
    val lower = message.lowercase()
    return message.contains("失败") ||
        message.contains("错误") ||
        message.contains("无法") ||
        message.contains("禁止") ||
        message.contains("超过") ||
        message.contains("缺失") ||
        message.contains("不支持") ||
        message.contains("未能") ||
        message.contains("不能为空") ||
        lower.contains("error") ||
        lower.contains("fail")
}

@Composable
private fun FloatingPillToastOverlay(
    message: String?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isDark = AgyTheme.isDark
    val agyColors = AgyTheme.colors
    var lastMessage by remember { mutableStateOf("") }
    if (!message.isNullOrBlank()) {
        lastMessage = message
    }
    val displayMsg = message ?: lastMessage
    val isAlert = remember(displayMsg) { isToastWarningOrError(displayMsg) }

    val containerColor = if (isDark) Color(0xF226262A) else Color(0xF7FFFFFF)
    val borderColor = if (isDark) Color(0xFF3A3A40) else Color(0xFFE5E5E5)
    val textColor = if (isDark) Color(0xFFF2F2F5) else Color(0xFF171717)

    AnimatedVisibility(
        visible = !message.isNullOrBlank(),
        enter = fadeIn(animationSpec = tween(160)) + slideInVertically(animationSpec = tween(180)) { -it / 2 },
        exit = fadeOut(animationSpec = tween(160)) + slideOutVertically(animationSpec = tween(160)) { -it / 2 },
        modifier = modifier
    ) {
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = containerColor,
            border = BorderStroke(1.dp, borderColor),
            shadowElevation = 6.dp,
            modifier = Modifier
                .wrapContentWidth()
                .clip(RoundedCornerShape(999.dp))
                .clickable(onClick = onDismiss)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                if (isAlert) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.error)
                    )
                } else {
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = agyColors.online
                    )
                }
                Text(
                    text = displayMsg,
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                    color = textColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

private fun isNotificationsPermissionGranted(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    } else {
        true
    }
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

private fun openNotificationSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }
}

private fun openBatteryOptimizationSettings(context: Context) {
    val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    val opened = runCatching { context.startActivity(intent) }.isSuccess
    if (!opened) {
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(fallback) }
    }
}
