package com.agymobile.ui.screens

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DrawerValue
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
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agymobile.model.ConnectionState
import com.agymobile.model.ProjectSummary
import com.agymobile.model.ServerProfile
import com.agymobile.model.SessionConfigOptions
import com.agymobile.model.SessionStatus
import com.agymobile.model.SessionSummary
import com.agymobile.state.AgyMainViewModel
import com.agymobile.state.AgyUiState
import com.agymobile.state.PROJECT_FILTER_NONE
import com.agymobile.state.WorkspaceTab
import com.agymobile.ui.components.AgentSwarmPanelSheet
import com.agymobile.ui.components.ContextUsageSheet
import com.agymobile.ui.components.ContextUsageSummaryRow
import com.agymobile.ui.components.PermissionApprovalSheet
import com.agymobile.ui.theme.AgyMobileTheme
import com.agymobile.ui.theme.AgyTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Root Jetpack Compose entry point invoked by [com.agymobile.MainActivity].
 * Implements a calm, ChatGPT-mobile-inspired monochrome workspace with:
 * - Airy ModalNavigationDrawer (multi-server switcher, project filters, pinned sessions)
 * - Compact single-line top bar with tappable Model Pill -> dynamic Model/Thinking/Mode sheet
 * - Minimalist 3-tab underline switcher (`对话 / 变更 / 文件`)
 * - Auto-hiding Global Active Task Bar & AGY_AUTH_REQUIRED banner
 * - Graded PermissionApprovalSheet & Settings/Onboarding sheet
 */
@Composable
fun AgyMobileApp(viewModel: AgyMainViewModel) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    var useDynamicColor by rememberSaveable { mutableStateOf(false) }

    AgyMobileTheme(dynamicColor = useDynamicColor) {
        val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
        val snackbarHostState = remember { SnackbarHostState() }
        val scope = rememberCoroutineScope()

        var showPairingScreen by rememberSaveable { mutableStateOf(false) }
        var showModelConfigSheet by rememberSaveable { mutableStateOf(false) }
        var showContextUsageSheet by rememberSaveable { mutableStateOf(false) }
        var showAgentActivitySheet by rememberSaveable { mutableStateOf(false) }
        var showNewSessionDialog by rememberSaveable { mutableStateOf(false) }
        var showSettingsSheet by rememberSaveable { mutableStateOf(false) }
        var serverPendingRemoval by remember { mutableStateOf<ServerProfile?>(null) }
        var sessionPendingDeletion by remember { mutableStateOf<SessionSummary?>(null) }

        LaunchedEffect(uiState.snackbarMessage) {
            val msg = uiState.snackbarMessage
            if (!msg.isNullOrBlank()) {
                snackbarHostState.showSnackbar(msg)
                viewModel.consumeSnackbar()
            }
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
                    onSelectProjectFilter = { viewModel.selectProjectFilter(it) },
                    onSelectSession = { sessionId ->
                        viewModel.selectSession(sessionId)
                        scope.launch { drawerState.close() }
                    },
                    onCreateSessionClick = {
                        scope.launch { drawerState.close() }
                        showNewSessionDialog = true
                    },
                    onRequestDeleteSession = { sessionPendingDeletion = it },
                    onOpenSettings = {
                        scope.launch { drawerState.close() }
                        showSettingsSheet = true
                    }
                )
            }
        ) {
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
            ) { innerPadding ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(
                            top = innerPadding.calculateTopPadding()
                        )
                ) {
                    // ChatGPT-style minimalist single-line top bar
                    MinimalTopBar(
                        uiState = uiState,
                        onOpenDrawer = { scope.launch { drawerState.open() } },
                        onOpenModelSheet = {
                            if (uiState.activeServer != null) {
                                showModelConfigSheet = true
                            }
                        },
                        onNewSession = {
                            if (uiState.activeServer != null) {
                                showNewSessionDialog = true
                            } else {
                                showPairingScreen = true
                            }
                        }
                    )

                    if (uiState.servers.isEmpty()) {
                        NoServersOnboardingScreen(
                            onAddServer = { showPairingScreen = true },
                            onOpenSettings = { showSettingsSheet = true },
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                        )
                    } else {
                        // Slim understated 3-tab underline switcher: 对话 / 变更 / 文件
                        MinimalWorkspaceTabs(
                            selectedTab = uiState.selectedTab,
                            dirtyCount = uiState.activeProject?.dirtyCount ?: 0,
                            onSelectTab = viewModel::selectTab
                        )
                        HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)

                        // AGY_AUTH_REQUIRED warning banner
                        val showAuthBanner = !uiState.authBannerMessage.isNullOrBlank() ||
                            uiState.activeServer?.authStatus.equals("unauthenticated", ignoreCase = true)
                        if (showAuthBanner) {
                            AuthRequiredBanner(
                                message = uiState.authBannerMessage,
                                onRecheck = viewModel::refreshServerData
                            )
                        }

                        // Auto-hiding Global Active Task Bar (ONLY visible when running > 0 or pending > 0)
                        if (uiState.hasGlobalActiveTasks) {
                            GlobalActiveTaskPill(
                                runningCount = uiState.globalRunningCount,
                                pendingCount = uiState.globalPendingPermissionCount,
                                onClick = {
                                    if (uiState.globalPendingPermissionCount > 0) {
                                        viewModel.jumpToFirstPendingPermission()
                                    } else {
                                        scope.launch { drawerState.open() }
                                    }
                                }
                            )
                        }

                        // Active workspace tab content
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                        ) {
                            when (uiState.selectedTab) {
                                WorkspaceTab.CHAT -> ChatScreen(
                                    uiState = uiState,
                                    onOpenModelConfigSheet = { showModelConfigSheet = true },
                                    onOpenContextUsageSheet = { showContextUsageSheet = true },
                                    onOpenAgentActivitySheet = {
                                        showAgentActivitySheet = true
                                        viewModel.refreshSessionActivity()
                                    },
                                    onConsumeRollbackText = { viewModel.updateComposerText("") },
                                    onStageAttachmentUri = viewModel::stageAttachmentUri,
                                    onRemoveStagedAttachment = viewModel::removeStagedAttachment,
                                    onSendPrompt = { text, mode ->
                                        viewModel.sendPrompt(text = text, mode = mode)
                                    },
                                    onInterruptAndSend = viewModel::interruptAndSend,
                                    onCancelQueuedPrompt = viewModel::cancelQueuedPrompt,
                                    onInterruptQueuedPrompt = viewModel::interruptAndSendQueuedPrompt,
                                    onCancelTurn = viewModel::cancelActiveTurn,
                                    onOpenPermissionSheet = viewModel::openPermissionSheet,
                                    onQuickRespondPermission = viewModel::respondPermission,
                                    onInspectDiffPath = { path ->
                                        viewModel.selectTab(WorkspaceTab.DIFF)
                                        viewModel.loadDiff(path = path, staged = false)
                                    },
                                    onOpenNewSessionDialog = { showNewSessionDialog = true },
                                    onOpenDrawer = { scope.launch { drawerState.open() } }
                                )
                                WorkspaceTab.DIFF -> DiffScreen(
                                    uiState = uiState,
                                    onToggleStaged = viewModel::toggleDiffStaged,
                                    onSelectDiffFile = viewModel::selectDiffFile,
                                    onRefresh = { viewModel.loadDiff(staged = uiState.diffStaged) }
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
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }

        // Dynamic Model / Thinking / Execution Mode BottomSheet (ChatGPT top pill -> Sheet)
        if (showModelConfigSheet) {
            ModelAndSessionConfigSheet(
                uiState = uiState,
                onSelectModel = { viewModel.updateSessionConfig(model = it) },
                onSelectThinking = { viewModel.updateSessionConfig(thinkingLevel = it) },
                onSelectMode = { viewModel.updateSessionConfig(mode = it) },
                onOpenContextUsage = {
                    showModelConfigSheet = false
                    showContextUsageSheet = true
                },
                onReconnect = viewModel::reconnectActiveServer,
                onRefresh = viewModel::refreshServerData,
                onDismiss = { showModelConfigSheet = false }
            )
        }

        // Context Window Occupancy BottomSheet
        if (showContextUsageSheet && uiState.activeSession != null) {
            ContextUsageSheet(
                usage = uiState.activeContextUsage,
                isSessionRunning = uiState.activeSession?.parsedStatus == SessionStatus.RUNNING,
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
                activity = uiState.activeAgentActivity,
                isLoading = uiState.isLoadingActivity,
                onRefresh = viewModel::refreshSessionActivity,
                onDismiss = { showAgentActivitySheet = false }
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
                onDismiss = viewModel::dismissPermissionSheet
            )
        }

        // New Session Dialog (supports projectless CLI default session + whitelisted projects + --sandbox)
        if (showNewSessionDialog) {
            NewSessionDialog(
                projects = uiState.projects,
                defaultProjectId = uiState.selectedProjectId?.takeUnless { it == PROJECT_FILTER_NONE },
                onConfirm = { projectId, sandbox, title ->
                    showNewSessionDialog = false
                    viewModel.createSession(projectId = projectId, sandbox = sandbox, title = title)
                },
                onDismiss = { showNewSessionDialog = false }
            )
        }

        // Settings & Onboarding Sheet (POST_NOTIFICATIONS, battery optimization, VISIBILITY_PRIVATE)
        if (showSettingsSheet) {
            SettingsOnboardingSheet(
                uiState = uiState,
                useDynamicColor = useDynamicColor,
                onToggleDynamicColor = { useDynamicColor = it },
                onToggleHideLowRiskOnLockscreen = viewModel::setHideLowRiskActionsOnLockscreen,
                onReconnect = viewModel::reconnectActiveServer,
                onDismiss = { showSettingsSheet = false }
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
    }
}

/**
 * ChatGPT-style minimalist single-line top bar:
 * Left: drawer icon (with subtle pending badge dot)
 * Center: tappable Model Pill (`<Model> ▾`) opening dynamic Model / Thinking / Mode sheet
 * Right: crisp compose / new-session icon
 */
@Composable
private fun MinimalTopBar(
    uiState: AgyUiState,
    onOpenDrawer: () -> Unit,
    onOpenModelSheet: () -> Unit,
    onNewSession: () -> Unit
) {
    val agyColors = AgyTheme.colors
    val activeSession = uiState.activeSession
    val cfg = uiState.activeSessionConfig
    val modelVal = cfg.modelOption?.currentValue?.ifBlank { null }
        ?: activeSession?.model?.ifBlank { null }
    val modelLabel = cfg.modelOption?.options?.firstOrNull { it.value == modelVal }?.label
        ?: modelVal
        ?: uiState.activeServer?.name?.ifBlank { null }
        ?: "Antigravity"

    val statusDotColor = when (uiState.connectionState) {
        ConnectionState.CONNECTED -> agyColors.online
        ConnectionState.CONNECTING, ConnectionState.RECONNECTING -> agyColors.warning
        ConnectionState.AUTH_ERROR, ConnectionState.UNREACHABLE -> MaterialTheme.colorScheme.error
        ConnectionState.DISCONNECTED -> agyColors.offline
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Left: Drawer menu button
        Box {
            IconButton(onClick = onOpenDrawer) {
                Icon(
                    imageVector = Icons.Filled.Menu,
                    contentDescription = "打开侧边栏",
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
            if (uiState.globalPendingPermissionCount > 0) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 10.dp, end = 10.dp)
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.error)
                )
            }
        }

        // Center: Tappable Model Pill (<Model> ▾)
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.Center
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .clickable(enabled = uiState.activeServer != null, onClick = onOpenModelSheet)
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (uiState.activeServer != null) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(statusDotColor)
                    )
                }
                Text(
                    text = modelLabel,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 200.dp)
                )
                if (uiState.activeServer != null) {
                    Icon(
                        imageVector = Icons.Filled.KeyboardArrowDown,
                        contentDescription = "选择模型与运行参数",
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Right: Crisp new-session compose icon
        IconButton(onClick = onNewSession) {
            Icon(
                imageVector = Icons.Filled.DriveFileRenameOutline,
                contentDescription = "新建会话",
                modifier = Modifier.size(22.dp),
                tint = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

/**
 * Slim understated 3-tab monochrome underline switcher (`对话 / 变更 / 文件`).
 */
@Composable
private fun MinimalWorkspaceTabs(
    selectedTab: WorkspaceTab,
    dirtyCount: Int,
    onSelectTab: (WorkspaceTab) -> Unit
) {
    val tabs = listOf(
        Triple(WorkspaceTab.CHAT, "对话", 0),
        Triple(WorkspaceTab.DIFF, "变更", dirtyCount),
        Triple(WorkspaceTab.FILES, "文件", 0)
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        tabs.forEach { (tab, label, badge) ->
            val selected = tab == selectedTab
            Column(
                modifier = Modifier
                    .clickable { onSelectTab(tab) }
                    .padding(top = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(bottom = 8.dp)
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                        ),
                        color = if (selected) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                    if (badge > 0) {
                        Text(
                            text = badge.toString(),
                            style = AgyTheme.codeTypography.badgeMono,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .width(28.dp)
                        .height(2.dp)
                        .clip(RoundedCornerShape(1.dp))
                        .background(
                            if (selected) MaterialTheme.colorScheme.onSurface else Color.Transparent
                        )
                )
            }
        }
    }
}

@Composable
private fun AuthRequiredBanner(
    message: String?,
    onRecheck: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }

    if (copied) {
        LaunchedEffect(Unit) {
            delay(1600)
            copied = false
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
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
                        ?: "服务器 Antigravity 登录凭证已失效（AGY_AUTH_REQUIRED），请 SSH 登录 Ubuntu 服务器执行 agy acp --login。",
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
    HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
}

/**
 * Slim floating Global Active Task Pill (shown ONLY when running > 0 or pending > 0).
 */
@Composable
private fun GlobalActiveTaskPill(
    runningCount: Int,
    pendingCount: Int,
    onClick: () -> Unit
) {
    val agyColors = AgyTheme.colors
    val hasPending = pendingCount > 0
    val label = buildList {
        if (runningCount > 0) add("$runningCount 个会话运行中")
        if (pendingCount > 0) add("$pendingCount 项待审批")
    }.joinToString(" · ")

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = if (hasPending) {
                MaterialTheme.colorScheme.errorContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            },
            border = BorderStroke(
                width = 1.dp,
                color = if (hasPending) {
                    MaterialTheme.colorScheme.error.copy(alpha = 0.4f)
                } else {
                    MaterialTheme.colorScheme.outlineVariant
                }
            ),
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .clickable(onClick = onClick)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(
                            if (hasPending) MaterialTheme.colorScheme.error else agyColors.running
                        )
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (hasPending) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }
                )
                if (hasPending) {
                    Text(
                        text = "去处理",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Icon(
                    imageVector = Icons.Filled.ChevronRight,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                    tint = if (hasPending) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
        }
    }
}

/**
 * Airy ChatGPT-style monochrome navigation drawer:
 * - Multi-server switcher + online status dot + "扫码添加服务器" + remove server
 * - Quiet project filter chips with Git branch & dirty count
 * - Session list with active / waiting_permission pinned at top + red pending badge + close session
 * - Sticky bottom Settings & Notifications footer
 */
@Composable
private fun AgyDrawerContent(
    uiState: AgyUiState,
    onSelectServer: (String) -> Unit,
    onAddServer: () -> Unit,
    onRequestRemoveServer: (ServerProfile) -> Unit,
    onSelectProjectFilter: (String?) -> Unit,
    onSelectSession: (String) -> Unit,
    onCreateSessionClick: () -> Unit,
    onRequestDeleteSession: (SessionSummary) -> Unit,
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
            // Top multi-server switcher + QR add server
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val activeServer = uiState.activeServer
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { serverMenuExpanded = !serverMenuExpanded }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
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

                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .size(42.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(onClick = onAddServer)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Filled.QrCodeScanner,
                                contentDescription = "扫码添加服务器",
                                modifier = Modifier.size(19.dp),
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }

                if (serverMenuExpanded) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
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

            HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)

            // Project filter chips: 全部 / 无项目 (CLI) / whitelisted projects
            if (uiState.activeServer != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "项目筛选",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )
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
                            name = "无项目 (CLI)",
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
                HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
            }

            // Sessions header + New Session button (always available once connected to a server)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "会话列表（${uiState.filteredSessions.size}）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (uiState.activeServer != null) {
                    TextButton(onClick = onCreateSessionClick) {
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(3.dp))
                        Text("新建会话", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }

            // Session list (active / waiting_permission already pinned at top via uiState.filteredSessions)
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                if (uiState.filteredSessions.isEmpty()) {
                    item(key = "empty_sessions", contentType = "empty_sessions") {
                        Text(
                            text = "暂无会话，点击右上角新建。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 16.dp)
                        )
                    }
                } else {
                    items(
                        items = uiState.filteredSessions,
                        key = { it.sessionId },
                        contentType = { "drawer_session_row" }
                    ) { session ->
                        val pendingForSession = uiState.allPendingPermissions.count {
                            it.serverId == uiState.activeServerId && it.sessionId == session.sessionId
                        }
                        DrawerSessionRow(
                            session = session,
                            selected = session.sessionId == uiState.activeSessionId,
                            pendingCount = pendingForSession,
                            onClick = { onSelectSession(session.sessionId) },
                            onDelete = { onRequestDeleteSession(session) }
                        )
                    }
                }
            }

            // Sticky footer: Settings & Notifications
            HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenSettings)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Settings,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "设置、通知与后台保活",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = Icons.Filled.ChevronRight,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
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

@Composable
private fun DrawerSessionRow(
    session: SessionSummary,
    selected: Boolean,
    pendingCount: Int,
    onClick: () -> Unit,
    onDelete: () -> Unit
) {
    val agyColors = AgyTheme.colors
    val status = session.parsedStatus
    val hasPending = pendingCount > 0 || status == SessionStatus.WAITING_PERMISSION

    val dotColor = when {
        hasPending -> MaterialTheme.colorScheme.error
        status == SessionStatus.RUNNING -> agyColors.running
        status == SessionStatus.ERROR -> MaterialTheme.colorScheme.error
        else -> Color.Transparent
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (selected) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 4.dp, top = 9.dp, bottom = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (dotColor != Color.Transparent) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                )
            }

            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Text(
                        text = session.displayTitle,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = if (selected || status.isActiveTask) {
                                FontWeight.Medium
                            } else {
                                FontWeight.Normal
                            }
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (session.isProjectless) {
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer
                        ) {
                            Text(
                                text = "CLI",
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
                }
                val meta = buildList {
                    when {
                        hasPending -> add("待审批")
                        status == SessionStatus.RUNNING -> add("运行中")
                        status == SessionStatus.ERROR -> add("异常")
                    }
                    if (session.hasSwarm) {
                        if (session.swarmWorkingCount > 0) {
                            add("Swarm ${session.swarmWorkingCount}工作中")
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
                        color = if (hasPending) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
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

            IconButton(
                onClick = onDelete,
                modifier = Modifier.size(28.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "关闭会话",
                    modifier = Modifier.size(15.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * ChatGPT-style sleek BottomSheet opened by tapping the top-bar Model Pill (`<Model> ▾`).
 * Dynamically populated from `uiState.activeSessionConfig` (NEVER hardcoded!).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelAndSessionConfigSheet(
    uiState: AgyUiState,
    onSelectModel: (String) -> Unit,
    onSelectThinking: (String) -> Unit,
    onSelectMode: (String) -> Unit,
    onOpenContextUsage: () -> Unit,
    onReconnect: () -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val cfg: SessionConfigOptions = uiState.activeSessionConfig
    val session = uiState.activeSession
    val agyColors = AgyTheme.colors

    val modelOpt = cfg.modelOption
    val thinkingOpt = cfg.thinkingOption
    val modes = cfg.resolvedModes
    val currentModel = modelOpt?.currentValue?.ifBlank { null } ?: session?.model?.ifBlank { null }
    val currentThinking = thinkingOpt?.currentValue?.ifBlank { null } ?: session?.thinkingLevel?.ifBlank { null }
    val currentMode = cfg.resolvedCurrentModeId ?: session?.mode?.ifBlank { null }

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
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            // Header + Sandbox status
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = "模型与运行参数",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    uiState.activeServer?.let { srv ->
                        Text(
                            text = "${srv.name} · ${connectionStateLabel(uiState.connectionState)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (session?.isSandbox == true) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = agyColors.sandboxContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Shield,
                                contentDescription = null,
                                modifier = Modifier.size(13.dp),
                                tint = agyColors.sandbox
                            )
                            Text(
                                text = "Sandbox 池",
                                style = MaterialTheme.typography.labelSmall,
                                color = agyColors.sandbox
                            )
                        }
                    }
                }
            }

            // Dynamic Model selector
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = modelOpt?.name?.ifBlank { "模型" } ?: "模型",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val choices = modelOpt?.options.orEmpty()
                if (choices.isEmpty()) {
                    Text(
                        text = currentModel ?: "等待激活会话后同步服务端可用模型列表",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            choices.forEachIndexed { idx, choice ->
                                val selected = choice.value == currentModel
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            if (!selected) onSelectModel(choice.value)
                                        }
                                        .padding(horizontal = 14.dp, vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = choice.label,
                                            style = MaterialTheme.typography.bodyMedium.copy(
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                            ),
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        if (choice.description.isNotBlank()) {
                                            Text(
                                                text = choice.description,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                    if (selected) {
                                        Icon(
                                            imageVector = Icons.Filled.Check,
                                            contentDescription = "已选中",
                                            modifier = Modifier.size(18.dp),
                                            tint = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                                if (idx < choices.lastIndex) {
                                    HorizontalDivider(
                                        thickness = 1.dp,
                                        color = MaterialTheme.colorScheme.outlineVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Dynamic Thinking Level selector
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = thinkingOpt?.name?.ifBlank { "思考强度" } ?: "思考强度",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val thinkingChoices = thinkingOpt?.options.orEmpty()
                if (thinkingChoices.isEmpty()) {
                    Text(
                        text = currentThinking ?: "当前模型暂无可调思考深度选项",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        thinkingChoices.forEach { choice ->
                            val selected = choice.value == currentThinking
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = if (selected) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerLow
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
                                    .clip(RoundedCornerShape(999.dp))
                                    .clickable {
                                        if (!selected) onSelectThinking(choice.value)
                                    }
                            ) {
                                Text(
                                    text = choice.label,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.surface
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Dynamic Execution Mode selector
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "执行模式",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (modes.isEmpty()) {
                    Text(
                        text = currentMode ?: "等待同步服务端可用执行模式",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            modes.forEachIndexed { idx, modeOpt ->
                                val selected = modeOpt.id == currentMode
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            if (!selected) onSelectMode(modeOpt.id)
                                        }
                                        .padding(horizontal = 14.dp, vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = modeOpt.name,
                                            style = MaterialTheme.typography.bodyMedium.copy(
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                            ),
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        if (modeOpt.description.isNotBlank()) {
                                            Text(
                                                text = modeOpt.description,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                    if (selected) {
                                        Icon(
                                            imageVector = Icons.Filled.Check,
                                            contentDescription = "已选中",
                                            modifier = Modifier.size(18.dp),
                                            tint = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                                if (idx < modes.lastIndex) {
                                    HorizontalDivider(
                                        thickness = 1.dp,
                                        color = MaterialTheme.colorScheme.outlineVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (session != null) {
                ContextUsageSummaryRow(
                    usage = uiState.activeContextUsage,
                    onClick = onOpenContextUsage
                )
            }

            HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)

            // Quick connection actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        onRefresh()
                        onDismiss()
                    },
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("刷新状态")
                }
                OutlinedButton(
                    onClick = {
                        onReconnect()
                        onDismiss()
                    },
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Dns,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("立即重连")
                }
            }
        }
    }
}

@Composable
private fun NewSessionDialog(
    projects: List<ProjectSummary>,
    defaultProjectId: String?,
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
                                    text = "无项目（CLI 默认会话）",
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontWeight = if (projectlessSelected) FontWeight.SemiBold else FontWeight.Normal
                                    ),
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "通用对话 / 使用服务器默认 CLI 工作区",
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
    onToggleDynamicColor: (Boolean) -> Unit,
    onToggleHideLowRiskOnLockscreen: (Boolean) -> Unit,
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
                text = "设置与后台保活",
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

            // 4. Optional Material You dynamic color (Android 12+)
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

            // Active server diagnostics
            uiState.activeServer?.let { srv ->
                HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "当前服务器：${srv.name}",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = buildList {
                            add(srv.baseUrl)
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
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.size(64.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Filled.QrCodeScanner,
                    contentDescription = null,
                    modifier = Modifier.size(28.dp),
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
        }
        Spacer(modifier = Modifier.height(18.dp))
        Text(
            text = "连接你的 Ubuntu 服务器",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "在私网（Tailscale / WireGuard）中运行 agy-bridge pair，扫描终端二维码即可无缝远程控制官方 agy acp Agent。",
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

private fun connectionStateLabel(state: ConnectionState): String = when (state) {
    ConnectionState.CONNECTED -> "已连接"
    ConnectionState.CONNECTING -> "连接中…"
    ConnectionState.RECONNECTING -> "重连中…"
    ConnectionState.AUTH_ERROR -> "认证异常"
    ConnectionState.UNREACHABLE -> "无法连接"
    ConnectionState.DISCONNECTED -> "已断开"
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
