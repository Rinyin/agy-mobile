package com.agymobile.state

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.agymobile.data.local.ComposerDraftStore
import com.agymobile.data.local.PromptSnippetHelper
import com.agymobile.data.local.PromptSnippetStore
import com.agymobile.data.local.SessionExportFormatter
import com.agymobile.data.repository.AgyRepositoryContract
import com.agymobile.data.repository.ChatEventAccumulator
import com.agymobile.data.repository.RecentSessionConfigHelper
import com.agymobile.model.AddMcpServerRequest
import com.agymobile.model.ApiErrorCode
import com.agymobile.model.AttachmentPreviewState
import com.agymobile.model.AttachmentSummary
import com.agymobile.model.AttachmentUploadState
import com.agymobile.model.BridgeApiException
import com.agymobile.model.BridgeOptionalResult
import com.agymobile.model.ChatItem
import com.agymobile.model.ConnectionState
import com.agymobile.model.CreateWorktreeRequest
import com.agymobile.model.DrawerSortMode
import com.agymobile.model.FileMentionMatcher
import com.agymobile.model.FormattedDiffContext
import com.agymobile.model.GitCheckoutRequest
import com.agymobile.model.GitCommitRequest
import com.agymobile.model.GitDiscardRequest
import com.agymobile.model.GitPathsRequest
import com.agymobile.model.GitStatusResponse
import com.agymobile.model.WorktreeInfo
import com.agymobile.model.WorktreePathHelper
import com.agymobile.model.isUnsupportedEndpoint
import com.agymobile.model.PendingAttachment
import com.agymobile.model.PendingPermission
import com.agymobile.model.PromptMode
import com.agymobile.model.QueuedPromptItem
import com.agymobile.model.SessionConfigOptions
import com.agymobile.model.SessionStatus
import com.agymobile.model.SessionSummary
import com.agymobile.model.SlashCommandMatcher
import com.agymobile.model.ThemeMode
import com.agymobile.model.UpdateProxyRequest
import com.agymobile.model.VirtualMentionKind
import com.agymobile.ui.components.FileLinkResolution
import com.agymobile.ui.components.FileLinkResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Primary ViewModel driving the entire Compose UI.
 * Exposes a single immutable [uiState] stream and stable action methods for `android-ui`.
 */
class AgyMainViewModel(
    private val repository: AgyRepositoryContract,
    private val draftStore: ComposerDraftStore? = null,
    private val draftIoDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val snippetStore: PromptSnippetStore? = null
) : ViewModel() {

    private val _uiState = MutableStateFlow(AgyUiState())
    val uiState: StateFlow<AgyUiState> = _uiState.asStateFlow()

    // Dedicated hot timeline stream collected directly inside ChatScreen so 40ms token frames
    // do not recompose unrelated chrome in AgyMobileApp (drawer, top controls, bottom sheets).
    private val _activeChatItems = MutableStateFlow<List<ChatItem>>(emptyList())
    val activeChatItems: StateFlow<List<ChatItem>> = _activeChatItems.asStateFlow()

    private var projectsJob: Job? = null
    private var sessionsJob: Job? = null
    private var chatJob: Job? = null
    private var configJob: Job? = null
    private var commandsJob: Job? = null
    private var activityJob: Job? = null
    private var queueJob: Job? = null
    private var previewJob: Job? = null
    private var fileLinkPreviewJob: Job? = null
    private var sessionSyncJob: Job? = null
    private var subagentOpenJob: Job? = null
    private var childInspectorJob: Job? = null
    private var childInspectorItemsJob: Job? = null
    private var quotaJob: Job? = null
    private var proxyJob: Job? = null
    private var mcpJob: Job? = null
    private var pluginsJob: Job? = null
    private var agentsJob: Job? = null
    private var branchesJob: Job? = null
    private var commitDiffJob: Job? = null
    private var gitBranchesJob: Job? = null
    private var gitCheckoutJob: Job? = null
    private var gitWriteJob: Job? = null
    private var checkpointsJob: Job? = null
    private var checkpointDiffJob: Job? = null
    private var restoreCheckpointJob: Job? = null
    private var btwJob: Job? = null
    private var draftPrewarmJob: Job? = null
    private var mentionSearchJob: Job? = null
    private var drawerSearchJob: Job? = null
    private var openPermissionJob: Job? = null
    private var draftPersistJob: Job? = null
    private var markReadJob: Job? = null
    private var worktreesJob: Job? = null
    private var diagnosticsJob: Job? = null
    private var pairingInfoJob: Job? = null
    private var exportSessionJob: Job? = null
    private var snippetsMutated = false
    private val lastSentReadSeqBySession = mutableMapOf<String, Long>()
    private val readEpochRevisionByServer = mutableMapOf<String, Long>()
    private val readCursorUnsupportedServers = mutableSetOf<String>()
    private var mentionRequestAttempt = 0L
    private var drawerSearchAttempt = 0L
    private val inFlightThumbnailIds = mutableSetOf<String>()
    private val failedThumbnailIds = mutableSetOf<String>()
    private var inExplicitDraftMode = false
    private var inFlightCreateCount = 0
    private var pendingDraftPromptToken = 0L

    private data class SessionDraft(
        val composerText: String = "",
        val stagedAttachments: List<PendingAttachment> = emptyList()
    )

    private val draftsBySessionKey = mutableMapOf<String, SessionDraft>()
    private val clearedDraftKeys = mutableSetOf<String>()
    private val removedDraftServerPrefixes = mutableSetOf<String>()

    init {
        hydratePersistedDrafts()
        hydratePromptSnippets()
        observeGlobalState()
        viewModelScope.launch {
            repository.startMonitoringAllServers()
        }
    }

    private fun hydratePromptSnippets() {
        val store = snippetStore ?: return
        viewModelScope.launch {
            val loaded = withContext(draftIoDispatcher) { store.loadAll() }
            if (!snippetsMutated) {
                _uiState.update { it.copy(promptSnippets = loaded) }
            }
        }
    }

    private fun hydratePersistedDrafts() {
        val store = draftStore ?: return
        viewModelScope.launch {
            val loaded = withContext(draftIoDispatcher) { store.loadAll() }
            if (loaded.isEmpty()) return@launch
            for ((key, text) in loaded) {
                if (text.isEmpty() || key in clearedDraftKeys) continue
                if (removedDraftServerPrefixes.any { key.startsWith(it) }) continue
                val existing = draftsBySessionKey[key]
                if (existing == null) {
                    draftsBySessionKey[key] = SessionDraft(composerText = text)
                } else if (existing.composerText.isEmpty()) {
                    draftsBySessionKey[key] = existing.copy(composerText = text)
                }
            }
            val activeKey = currentDraftKey()
            if (activeKey != null && _uiState.value.composerText.isEmpty()) {
                val restored = draftsBySessionKey[activeKey]?.composerText.orEmpty()
                if (restored.isNotEmpty()) {
                    _uiState.update { it.copy(composerText = restored) }
                }
            }
        }
    }

    override fun onCleared() {
        draftPersistJob?.cancel()
        draftPersistJob = null
        draftStore?.flush()
        super.onCleared()
    }

    private fun observeGlobalState() {
        viewModelScope.launch {
            repository.servers.collectLatest { servers ->
                val currentActive = _uiState.value.activeServerId
                val nextActive = when {
                    currentActive != null && servers.any { it.id == currentActive } -> currentActive
                    else -> RecentSessionConfigHelper.resolveInitialServerId(
                        servers = servers,
                        preferredServerId = repository.lastConnectedServerId.value
                    )
                }
                val nextConnState = nextActive?.let { repository.connectionStates.value[it] }
                    ?: ConnectionState.DISCONNECTED
                _uiState.update { state ->
                    state.copy(
                        servers = servers,
                        activeServerId = nextActive,
                        connectionState = nextConnState,
                        authBannerMessage = nextActive?.let { repository.authBanners.value[it] },
                        activeServerPlatform = nextActive?.let { repository.serverPlatforms.value[it] }.orEmpty(),
                        warmPoolStatus = nextActive?.let { repository.warmPoolStatuses.value[it] },
                        proxyStatus = nextActive?.let { repository.proxyStatuses.value[it] },
                        recentSessionConfig = nextActive?.let { repository.recentSessionConfigs.value[it] }
                    )
                }
                if (nextActive != null && nextActive != currentActive) {
                    switchDraftScope(
                        fromKey = sessionDraftKey(currentActive, _uiState.value.activeSessionId),
                        toKey = sessionDraftKey(nextActive, null)
                    )
                    bindActiveServer(nextActive)
                    if (nextConnState == ConnectionState.CONNECTED) {
                        repository.markServerConnected(nextActive)
                    }
                } else if (nextActive == null) {
                    clearServerBindings()
                }
            }
        }

        viewModelScope.launch {
            repository.connectionStates.collectLatest { map ->
                val srvId = _uiState.value.activeServerId
                val prevState = _uiState.value.connectionState
                val nextState = srvId?.let { id -> map[id] } ?: ConnectionState.DISCONNECTED
                _uiState.update {
                    it.copy(connectionState = nextState)
                }
                if (srvId != null && nextState == ConnectionState.CONNECTED && prevState != ConnectionState.CONNECTED) {
                    repository.markServerConnected(srvId)
                }
            }
        }

        viewModelScope.launch {
            repository.recentSessionConfigs.collectLatest { map ->
                val srvId = _uiState.value.activeServerId
                _uiState.update {
                    it.copy(recentSessionConfig = srvId?.let { id -> map[id] })
                }
            }
        }

        viewModelScope.launch {
            repository.authBanners.collectLatest { map ->
                val srvId = _uiState.value.activeServerId
                _uiState.update {
                    it.copy(authBannerMessage = srvId?.let { id -> map[id] })
                }
            }
        }

        viewModelScope.launch {
            repository.allPendingPermissions.collectLatest { perms ->
                _uiState.update { state ->
                    val sheet = state.activePermissionSheet?.let { current ->
                        perms.firstOrNull { it.reqId == current.reqId }
                    }
                    state.copy(
                        allPendingPermissions = perms,
                        globalPendingPermissionCount = perms.size,
                        activePermissionSheet = sheet
                    )
                }
            }
        }

        viewModelScope.launch {
            repository.globalRunningCount.collectLatest { count ->
                _uiState.update { it.copy(globalRunningCount = count) }
            }
        }

        viewModelScope.launch {
            repository.hideLowRiskOnLockscreen.collectLatest { hide ->
                _uiState.update { it.copy(hideLowRiskActionsOnLockscreen = hide) }
            }
        }

        viewModelScope.launch {
            repository.themeMode.collectLatest { mode ->
                _uiState.update { it.copy(themeMode = mode) }
            }
        }

        viewModelScope.launch {
            repository.drawerSortMode.collectLatest { mode ->
                _uiState.update { it.copy(drawerSortMode = mode) }
            }
        }

        viewModelScope.launch {
            repository.drawerCollapsedProjects.collectLatest { collapsed ->
                _uiState.update { it.copy(drawerCollapsedProjects = collapsed) }
            }
        }

        viewModelScope.launch {
            repository.proxyStatuses.collectLatest { map ->
                val srvId = _uiState.value.activeServerId ?: return@collectLatest
                val incoming = map[srvId]
                _uiState.update { state ->
                    state.copy(
                        proxyStatus = incoming,
                        proxyUnsupported = if (incoming != null) false else state.proxyUnsupported
                    )
                }
            }
        }

        viewModelScope.launch {
            repository.serverPlatforms.collectLatest { map ->
                val srvId = _uiState.value.activeServerId ?: return@collectLatest
                _uiState.update { it.copy(activeServerPlatform = map[srvId].orEmpty()) }
            }
        }

        viewModelScope.launch {
            repository.warmPoolStatuses.collectLatest { map ->
                val srvId = _uiState.value.activeServerId ?: return@collectLatest
                _uiState.update { it.copy(warmPoolStatus = map[srvId]) }
            }
        }

        viewModelScope.launch {
            repository.turnCheckpointSignals.collect { key ->
                val current = _uiState.value
                val activeKey = if (current.activeServerId != null && current.activeSessionId != null) {
                    "${current.activeServerId}::${current.activeSessionId}"
                } else {
                    null
                }
                if (key == activeKey && current.activeProject != null && !current.checkpointsUnsupported) {
                    loadCheckpoints()
                }
            }
        }

        viewModelScope.launch {
            repository.childSessionRegistry.collectLatest { registry ->
                _uiState.update { state ->
                    state.copy(
                        childSessionRegistry = state.activeServerId?.let { registry[it] }.orEmpty()
                    )
                }
            }
        }

        viewModelScope.launch {
            repository.epochResetSignals.collect { serverId ->
                handleServerEpochReset(serverId)
            }
        }

        viewModelScope.launch {
            repository.syncTruncatedSignals.collect { signal ->
                val current = _uiState.value
                if (current.activeServerId == signal.serverId) {
                    val sid = current.activeSessionId
                    if (!sid.isNullOrBlank()) {
                        repository.syncSessionEvents(signal.serverId, sid)
                        repository.refreshSessionActivity(signal.serverId, sid)
                        loadSessionBranchesInternal(signal.serverId, sid)
                    }
                }
            }
        }
    }

    private fun bindActiveServer(serverId: String) {
        cancelDraftPrewarm()
        clearFileMention()
        repository.markDraftConfigManuallySelected(serverId, false)
        projectsJob?.cancel()
        sessionsJob?.cancel()
        chatJob?.cancel()
        configJob?.cancel()
        commandsJob?.cancel()
        activityJob?.cancel()
        queueJob?.cancel()
        quotaJob?.cancel()
        quotaJob = null
        proxyJob?.cancel()
        proxyJob = null
        mcpJob?.cancel()
        mcpJob = null
        pluginsJob?.cancel()
        pluginsJob = null
        agentsJob?.cancel()
        agentsJob = null
        drawerSearchJob?.cancel()
        drawerSearchJob = null
        drawerSearchAttempt++
        markReadJob?.cancel()
        markReadJob = null
        worktreesJob?.cancel()
        worktreesJob = null
        diagnosticsJob?.cancel()
        diagnosticsJob = null
        pairingInfoJob?.cancel()
        pairingInfoJob = null
        cancelWave3Jobs()
        cancelChildInspectorJobs()
        _uiState.update {
            it.copy(
                drawerSearchQuery = "",
                drawerSearchRemoteHits = emptyList(),
                isSearchingRemoteSessions = false,
                sessionSearchUnsupported = false,
                drawerSearchRemoteError = null,
                activeSessionConfig = repository.observeServerDraftConfig(serverId).value,
                recentSessionConfig = repository.recentSessionConfigs.value[serverId],
                draftMode = null,
                draftAutoApproveAll = false,
                draftModelManuallySelected = false,
                childInspector = null,
                childSessionRegistry = repository.childSessionRegistry.value[serverId].orEmpty(),
                availableCommands = repository.observeServerDraftCommands(serverId).value,
                quotaSnapshot = null,
                isLoadingQuota = false,
                quotaError = null,
                activeServerPlatform = repository.serverPlatforms.value[serverId].orEmpty(),
                warmPoolStatus = repository.warmPoolStatuses.value[serverId],
                proxyStatus = repository.proxyStatuses.value[serverId],
                gitStatus = null,
                gitLog = emptyList(),
                commitDiffSheet = null,
                gitBranches = null,
                isLoadingGitBranches = false,
                isCheckingOutBranch = false,
                gitBranchesError = null,
                gitBranchesUnsupported = false,
                gitWriteUnsupported = false,
                isMutatingGitWrite = false,
                gitWriteError = null,
                checkpoints = emptyList(),
                isLoadingCheckpoints = false,
                checkpointsError = null,
                checkpointsUnsupported = false,
                selectedCheckpointTurnId = null,
                checkpointDiff = null,
                isLoadingCheckpointDiff = false,
                checkpointDiffError = null,
                isRestoringCheckpoint = false,
                isLoadingProxy = false,
                isUpdatingProxy = false,
                proxyError = null,
                proxyUnsupported = false,
                mcpResponse = null,
                isLoadingMcp = false,
                mcpError = null,
                mcpUnsupported = false,
                mutatingMcpNames = emptySet(),
                isAddingMcp = false,
                pluginsResponse = null,
                isLoadingPlugins = false,
                pluginsError = null,
                pluginsUnsupported = false,
                mutatingPluginNames = emptySet(),
                isInstallingPlugin = false,
                agentsResponse = null,
                isLoadingAgents = false,
                agentsError = null,
                agentsUnsupported = false,
                globalAutoApproveAll = false,
                isLoadingSystemPermissions = false,
                isUpdatingSystemPermissions = false,
                systemPermissionsUnsupported = false,
                draftWorktreePath = null,
                gitWorktreeOverridePath = null,
                worktreesProjectId = null,
                worktrees = emptyList(),
                isLoadingWorktrees = false,
                isMutatingWorktree = false,
                worktreesError = null,
                worktreesUnsupported = false,
                diagnosticsSnapshot = null,
                isLoadingDiagnostics = false,
                diagnosticsError = null,
                diagnosticsUnsupported = false,
                pairingInfo = null,
                isLoadingPairingInfo = false,
                pairingInfoError = null,
                pairingInfoUnsupported = false,
                isRotatingPairingToken = false,
                rotatedPairingResult = null,
                isMutatingProject = false,
                projectMutationError = null
            )
        }
        bindDraftCommands(serverId)

        projectsJob = viewModelScope.launch {
            repository.observeProjects(serverId).collectLatest { projects ->
                val prevEffective = _uiState.value.effectiveDraftProjectId
                _uiState.update { state ->
                    val keepSelected = state.selectedProjectId?.takeIf { pid ->
                        pid == PROJECT_FILTER_NONE || projects.any { it.id == pid }
                    }
                    state.copy(
                        projects = projects,
                        selectedProjectId = keepSelected
                    )
                }
                val after = _uiState.value
                if (after.activeSessionId == null &&
                    !after.isSendingPrompt &&
                    inFlightCreateCount == 0 &&
                    after.effectiveDraftProjectId != prevEffective
                ) {
                    scheduleDraftPrewarm(after.effectiveDraftProjectId, sandbox = false)
                }
            }
        }

        sessionsJob = viewModelScope.launch {
            var hasEmitted = false
            repository.observeSessions(serverId).collectLatest { sessions ->
                val isFirstEmission = !hasEmitted
                hasEmitted = true
                val prevEffective = _uiState.value.effectiveDraftProjectId
                val currentSession = _uiState.value.activeSessionId
                val nextSession = when {
                    inExplicitDraftMode && currentSession == null -> null
                    currentSession != null && sessions.any { it.sessionId == currentSession } -> currentSession
                    sessions.isNotEmpty() -> {
                        // Prefer a top-level conversation over Subagent / Swarm worker sessions.
                        val childIds = ChildSessionDetector.detectChildSessionIds(
                            sessions = sessions,
                            registry = _uiState.value.childSessionRegistry
                        )
                        (sessions.firstOrNull { it.sessionId !in childIds } ?: sessions.first()).sessionId
                    }
                    else -> null
                }
                val nextSessionObj = sessions.firstOrNull { it.sessionId == nextSession }
                val nextActiveStatus = nextSessionObj?.parsedStatus ?: SessionStatus.IDLE
                _uiState.update { state ->
                    val updatedLastProject = if (nextSessionObj != null && state.parentSessionBreadcrumb == null) {
                        state.lastProjectByServer + (serverId to nextSessionObj.projectId.ifBlank { PROJECT_FILTER_NONE })
                    } else {
                        state.lastProjectByServer
                    }
                    if (nextSession == currentSession && !nextActiveStatus.isActive) {
                        val settled = ChatEventAccumulator.reconcileItemsForIdle(_activeChatItems.value)
                        if (settled !== _activeChatItems.value) {
                            _activeChatItems.value = settled
                        }
                    }
                    state.copy(
                        sessions = sessions,
                        activeSessionId = nextSession,
                        lastProjectByServer = updatedLastProject,
                        activeAgentActivity = if (nextSession == currentSession) {
                            state.activeAgentActivity?.reconciledForSessionStatus(nextActiveStatus)
                        } else {
                            state.activeAgentActivity
                        }
                    )
                }
                if (nextSession != null && nextSession != currentSession) {
                    switchDraftScope(
                        fromKey = sessionDraftKey(serverId, currentSession),
                        toKey = sessionDraftKey(serverId, nextSession)
                    )
                    bindActiveSession(serverId, nextSession)
                    scheduleMarkSessionReadIfNeeded(serverId, nextSessionObj)
                } else if (nextSession != null) {
                    scheduleMarkSessionReadIfNeeded(serverId, nextSessionObj)
                } else {
                    if (currentSession != null) {
                        repository.markDraftConfigManuallySelected(serverId, false)
                        switchDraftScope(
                            fromKey = sessionDraftKey(serverId, currentSession),
                            toKey = sessionDraftKey(serverId, null)
                        )
                    }
                    chatJob?.cancel()
                    commandsJob?.cancel()
                    activityJob?.cancel()
                    queueJob?.cancel()
                    _activeChatItems.value = emptyList()
                    _uiState.update {
                        it.copy(
                            availableCommands = repository.observeServerDraftCommands(serverId).value,
                            activeAgentActivity = null,
                            queuedPrompts = emptyList(),
                            draftMode = if (currentSession != null) null else it.draftMode,
                            draftAutoApproveAll = if (currentSession != null) false else it.draftAutoApproveAll,
                            draftModelManuallySelected = if (currentSession != null) false else it.draftModelManuallySelected
                        )
                    }
                    bindDraftConfig(serverId)
                    bindDraftCommands(serverId)
                    val after = _uiState.value
                    if (!after.isSendingPrompt &&
                        inFlightCreateCount == 0 &&
                        (isFirstEmission || currentSession != null || after.effectiveDraftProjectId != prevEffective)
                    ) {
                        scheduleDraftPrewarm(after.effectiveDraftProjectId, sandbox = false)
                    }
                }
            }
        }

        viewModelScope.launch {
            repository.connectServer(serverId)
            repository.refreshServer(serverId)
        }
    }

    private fun bindDraftConfig(serverId: String) {
        configJob?.cancel()
        val draftFlow = repository.observeServerDraftConfig(serverId)
        _uiState.update {
            it.copy(
                activeSessionConfig = draftFlow.value,
                recentSessionConfig = repository.recentSessionConfigs.value[serverId]
            )
        }
        configJob = viewModelScope.launch {
            draftFlow.collectLatest { cfg ->
                _uiState.update { it.copy(activeSessionConfig = cfg) }
            }
        }
    }

    private fun bindDraftCommands(serverId: String) {
        commandsJob?.cancel()
        val draftFlow = repository.observeServerDraftCommands(serverId)
        _uiState.update { it.copy(availableCommands = draftFlow.value) }
        commandsJob = viewModelScope.launch {
            draftFlow.collectLatest { cmds ->
                _uiState.update { it.copy(availableCommands = cmds) }
            }
        }
    }

    private fun clearServerBindings() {
        val prevKey = currentDraftKey()
        _uiState.value.activeServerId?.let { repository.markDraftConfigManuallySelected(it, false) }
        cancelDraftPrewarm()
        clearPendingDraftPrompt()
        clearFileMention()
        closeChildInspector()
        switchDraftScope(fromKey = prevKey, toKey = null)
        projectsJob?.cancel()
        sessionsJob?.cancel()
        chatJob?.cancel()
        configJob?.cancel()
        commandsJob?.cancel()
        activityJob?.cancel()
        queueJob?.cancel()
        previewJob?.cancel()
        previewJob = null
        fileLinkPreviewJob?.cancel()
        fileLinkPreviewJob = null
        sessionSyncJob?.cancel()
        sessionSyncJob = null
        subagentOpenJob?.cancel()
        subagentOpenJob = null
        quotaJob?.cancel()
        quotaJob = null
        proxyJob?.cancel()
        proxyJob = null
        mcpJob?.cancel()
        mcpJob = null
        pluginsJob?.cancel()
        pluginsJob = null
        agentsJob?.cancel()
        agentsJob = null
        drawerSearchJob?.cancel()
        drawerSearchJob = null
        drawerSearchAttempt++
        markReadJob?.cancel()
        markReadJob = null
        worktreesJob?.cancel()
        worktreesJob = null
        diagnosticsJob?.cancel()
        diagnosticsJob = null
        pairingInfoJob?.cancel()
        pairingInfoJob = null
        branchesJob?.cancel()
        branchesJob = null
        cancelWave3Jobs()
        btwJob?.cancel()
        btwJob = null
        inFlightThumbnailIds.clear()
        failedThumbnailIds.clear()
        _activeChatItems.value = emptyList()
        _uiState.update {
            it.copy(
                projects = emptyList(),
                selectedProjectId = null,
                sessions = emptyList(),
                drawerSearchQuery = "",
                drawerSearchRemoteHits = emptyList(),
                isSearchingRemoteSessions = false,
                sessionSearchUnsupported = false,
                drawerSearchRemoteError = null,
                showArchivedSessions = false,
                activeSessionId = null,
                activeSessionConfig = SessionConfigOptions(),
                recentSessionConfig = null,
                draftMode = null,
                draftAutoApproveAll = false,
                draftModelManuallySelected = false,
                availableCommands = emptyList(),
                parentSessionBreadcrumb = null,
                sessionBranches = emptyList(),
                rootBranchSessionId = "",
                isLoadingBranches = false,
                isMutatingSessionBranch = false,
                btwCard = null,
                queuedPrompts = emptyList(),
                attachmentPreview = null,
                fileLinkPreview = null,
                activeAgentActivity = null,
                diffFiles = emptyList(),
                rawUnifiedDiff = "",
                treeEntries = emptyList(),
                openedFile = null,
                gitStatus = null,
                gitLog = emptyList(),
                commitDiffSheet = null,
                gitBranches = null,
                isLoadingGitBranches = false,
                isCheckingOutBranch = false,
                gitBranchesError = null,
                gitBranchesUnsupported = false,
                gitWriteUnsupported = false,
                isMutatingGitWrite = false,
                gitWriteError = null,
                checkpoints = emptyList(),
                isLoadingCheckpoints = false,
                checkpointsError = null,
                checkpointsUnsupported = false,
                selectedCheckpointTurnId = null,
                checkpointDiff = null,
                isLoadingCheckpointDiff = false,
                checkpointDiffError = null,
                isRestoringCheckpoint = false,
                quotaSnapshot = null,
                isLoadingQuota = false,
                quotaError = null,
                activeServerPlatform = "",
                warmPoolStatus = null,
                proxyStatus = null,
                isLoadingProxy = false,
                isUpdatingProxy = false,
                proxyError = null,
                proxyUnsupported = false,
                mcpResponse = null,
                isLoadingMcp = false,
                mcpError = null,
                mcpUnsupported = false,
                mutatingMcpNames = emptySet(),
                isAddingMcp = false,
                pluginsResponse = null,
                isLoadingPlugins = false,
                pluginsError = null,
                pluginsUnsupported = false,
                mutatingPluginNames = emptySet(),
                isInstallingPlugin = false,
                agentsResponse = null,
                isLoadingAgents = false,
                agentsError = null,
                agentsUnsupported = false,
                globalAutoApproveAll = false,
                isLoadingSystemPermissions = false,
                isUpdatingSystemPermissions = false,
                systemPermissionsUnsupported = false,
                draftWorktreePath = null,
                gitWorktreeOverridePath = null,
                worktreesProjectId = null,
                worktrees = emptyList(),
                isLoadingWorktrees = false,
                isMutatingWorktree = false,
                worktreesError = null,
                worktreesUnsupported = false,
                diagnosticsSnapshot = null,
                isLoadingDiagnostics = false,
                diagnosticsError = null,
                diagnosticsUnsupported = false,
                pairingInfo = null,
                isLoadingPairingInfo = false,
                pairingInfoError = null,
                pairingInfoUnsupported = false,
                isRotatingPairingToken = false,
                rotatedPairingResult = null,
                isMutatingProject = false,
                projectMutationError = null
            )
        }
    }

    private fun bindActiveSession(
        serverId: String,
        sessionId: String,
        skipActivate: Boolean = false
    ) {
        cancelDraftPrewarm()
        clearFileMention()
        closeChildInspector()
        repository.markDraftConfigManuallySelected(serverId, false)
        chatJob?.cancel()
        configJob?.cancel()
        commandsJob?.cancel()
        activityJob?.cancel()
        queueJob?.cancel()
        previewJob?.cancel()
        previewJob = null
        fileLinkPreviewJob?.cancel()
        fileLinkPreviewJob = null
        sessionSyncJob?.cancel()
        branchesJob?.cancel()
        branchesJob = null
        cancelWave3Jobs()
        btwJob?.cancel()
        btwJob = null
        if (!skipActivate) {
            subagentOpenJob?.cancel()
            subagentOpenJob = null
        }
        val sessionCommandsFlow = repository.observeSessionCommands(serverId, sessionId)
        val draftCommandsFlow = repository.observeServerDraftCommands(serverId)
        val initialCommands = sessionCommandsFlow.value.ifEmpty { draftCommandsFlow.value }
        _uiState.update {
            it.copy(
                attachmentPreview = null,
                fileLinkPreview = null,
                draftMode = null,
                draftAutoApproveAll = false,
                draftModelManuallySelected = false,
                gitWorktreeOverridePath = null,
                availableCommands = initialCommands,
                sessionBranches = emptyList(),
                rootBranchSessionId = "",
                btwCard = null,
                gitStatus = null,
                gitLog = emptyList(),
                commitDiffSheet = null,
                gitBranches = null,
                isLoadingGitBranches = false,
                isCheckingOutBranch = false,
                gitBranchesError = null,
                checkpoints = emptyList(),
                isLoadingCheckpoints = false,
                checkpointsError = null,
                selectedCheckpointTurnId = null,
                checkpointDiff = null,
                isLoadingCheckpointDiff = false,
                checkpointDiffError = null,
                isRestoringCheckpoint = false,
                isMutatingGitWrite = false,
                gitWriteError = null
            )
        }

        val existingSessionSummary = _uiState.value.sessions.firstOrNull { it.sessionId == sessionId }
        scheduleMarkSessionReadIfNeeded(serverId, existingSessionSummary)

        chatJob = viewModelScope.launch {
            repository.observeChatItems(serverId, sessionId).collectLatest { items ->
                val status = _uiState.value.sessions.firstOrNull { it.sessionId == sessionId }?.parsedStatus
                    ?: SessionStatus.IDLE
                val resolved = if (status.isActive) {
                    items
                } else {
                    ChatEventAccumulator.reconcileItemsForIdle(items)
                }
                _activeChatItems.value = resolved
                prefetchRemoteImageThumbnails(serverId, sessionId, resolved)
            }
        }

        configJob = viewModelScope.launch {
            repository.observeSessionConfig(serverId, sessionId).collectLatest { cfg ->
                _uiState.update { it.copy(activeSessionConfig = cfg) }
            }
        }

        var hasAuthoritativeSessionCommands = sessionCommandsFlow.value.isNotEmpty()
        commandsJob = viewModelScope.launch {
            combine(sessionCommandsFlow, draftCommandsFlow) { sessionCmds, draftCmds ->
                when {
                    sessionCmds.isNotEmpty() -> {
                        hasAuthoritativeSessionCommands = true
                        sessionCmds
                    }
                    hasAuthoritativeSessionCommands -> sessionCmds
                    else -> draftCmds
                }
            }.collectLatest { cmds ->
                _uiState.update { it.copy(availableCommands = cmds) }
            }
        }

        activityJob = viewModelScope.launch {
            repository.observeAgentActivity(serverId, sessionId).collectLatest { activity ->
                _uiState.update { state ->
                    val status = state.sessions.firstOrNull { it.sessionId == sessionId }?.parsedStatus
                        ?: SessionStatus.IDLE
                    state.copy(activeAgentActivity = activity?.reconciledForSessionStatus(status))
                }
            }
        }

        queueJob = viewModelScope.launch {
            repository.observeQueuedPrompts(serverId, sessionId).collectLatest { queue ->
                _uiState.update { it.copy(queuedPrompts = queue) }
            }
        }

        sessionSyncJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoadingHistory = true) }
            if (!skipActivate) {
                repository.activateSession(serverId, sessionId)
            }
            if (!isActive) return@launch
            // Fetch live slash commands (silently ignored on older bridges returning 404)
            repository.getSessionCommands(serverId, sessionId)
            if (!isActive) return@launch
            repository.syncSessionEvents(serverId, sessionId)
            if (!isActive) return@launch
            repository.refreshSessionActivity(serverId, sessionId)
            if (!isActive) return@launch
            loadSessionBranchesInternal(serverId, sessionId)
            if (!isActive) return@launch
            val stateSnapshot = _uiState.value
            val sess = stateSnapshot.sessions.firstOrNull { it.sessionId == sessionId }
            val pid = sess?.projectId?.ifBlank { null }
            if (pid != null) {
                val projPath = stateSnapshot.projects.firstOrNull { it.id == pid }?.path
                val wtPath = WorktreePathHelper.deriveSessionWorktreePath(sess, projPath)
                if (!stateSnapshot.checkpointsUnsupported) {
                    loadCheckpointsInternal(serverId, sessionId)
                }
                if (!stateSnapshot.gitBranchesUnsupported) {
                    loadGitBranchesInternal(serverId, pid, wtPath)
                }
            }
            if (!isActive) return@launch
            _uiState.update { it.copy(isLoadingHistory = false) }
        }
    }

    // -------------------------------------------------------------------------
    // Server & Pairing
    // -------------------------------------------------------------------------

    fun selectServer(serverId: String) {
        val currentServerId = _uiState.value.activeServerId
        if (currentServerId == serverId) return
        val fromKey = sessionDraftKey(currentServerId, _uiState.value.activeSessionId)
        val toKey = sessionDraftKey(serverId, null)
        currentServerId?.let { repository.markDraftConfigManuallySelected(it, false) }
        repository.markDraftConfigManuallySelected(serverId, false)
        inExplicitDraftMode = false
        cancelDraftPrewarm()
        clearPendingDraftPrompt()
        clearFileMention()
        closeChildInspector()
        switchDraftScope(fromKey = fromKey, toKey = toKey)
        previewJob?.cancel()
        previewJob = null
        fileLinkPreviewJob?.cancel()
        fileLinkPreviewJob = null
        sessionSyncJob?.cancel()
        sessionSyncJob = null
        subagentOpenJob?.cancel()
        subagentOpenJob = null
        quotaJob?.cancel()
        quotaJob = null
        proxyJob?.cancel()
        proxyJob = null
        mcpJob?.cancel()
        mcpJob = null
        pluginsJob?.cancel()
        pluginsJob = null
        agentsJob?.cancel()
        agentsJob = null
        drawerSearchJob?.cancel()
        drawerSearchJob = null
        drawerSearchAttempt++
        markReadJob?.cancel()
        markReadJob = null
        worktreesJob?.cancel()
        worktreesJob = null
        diagnosticsJob?.cancel()
        diagnosticsJob = null
        pairingInfoJob?.cancel()
        pairingInfoJob = null
        branchesJob?.cancel()
        branchesJob = null
        cancelWave3Jobs()
        btwJob?.cancel()
        btwJob = null
        failedThumbnailIds.clear()
        _activeChatItems.value = emptyList()
        _uiState.update {
            it.copy(
                activeServerId = serverId,
                connectionState = repository.connectionStates.value[serverId] ?: ConnectionState.DISCONNECTED,
                selectedProjectId = null,
                drawerSearchQuery = "",
                drawerSearchRemoteHits = emptyList(),
                isSearchingRemoteSessions = false,
                sessionSearchUnsupported = false,
                drawerSearchRemoteError = null,
                activeSessionId = null,
                activeSessionConfig = repository.observeServerDraftConfig(serverId).value,
                recentSessionConfig = repository.recentSessionConfigs.value[serverId],
                draftMode = null,
                draftAutoApproveAll = false,
                draftModelManuallySelected = false,
                availableCommands = repository.observeServerDraftCommands(serverId).value,
                parentSessionBreadcrumb = null,
                sessionBranches = emptyList(),
                rootBranchSessionId = "",
                isLoadingBranches = false,
                isMutatingSessionBranch = false,
                btwCard = null,
                attachmentPreview = null,
                fileLinkPreview = null,
                diffFiles = emptyList(),
                rawUnifiedDiff = "",
                openedFile = null,
                treeEntries = emptyList(),
                currentTreePath = "",
                gitStatus = null,
                gitLog = emptyList(),
                commitDiffSheet = null,
                gitBranches = null,
                isLoadingGitBranches = false,
                isCheckingOutBranch = false,
                gitBranchesError = null,
                gitBranchesUnsupported = false,
                gitWriteUnsupported = false,
                isMutatingGitWrite = false,
                gitWriteError = null,
                checkpoints = emptyList(),
                isLoadingCheckpoints = false,
                checkpointsError = null,
                checkpointsUnsupported = false,
                selectedCheckpointTurnId = null,
                checkpointDiff = null,
                isLoadingCheckpointDiff = false,
                checkpointDiffError = null,
                isRestoringCheckpoint = false,
                quotaSnapshot = null,
                isLoadingQuota = false,
                quotaError = null,
                activeServerPlatform = repository.serverPlatforms.value[serverId].orEmpty(),
                warmPoolStatus = repository.warmPoolStatuses.value[serverId],
                proxyStatus = repository.proxyStatuses.value[serverId],
                isLoadingProxy = false,
                isUpdatingProxy = false,
                proxyError = null,
                proxyUnsupported = false,
                mcpResponse = null,
                isLoadingMcp = false,
                mcpError = null,
                mcpUnsupported = false,
                mutatingMcpNames = emptySet(),
                isAddingMcp = false,
                pluginsResponse = null,
                isLoadingPlugins = false,
                pluginsError = null,
                pluginsUnsupported = false,
                mutatingPluginNames = emptySet(),
                isInstallingPlugin = false,
                agentsResponse = null,
                isLoadingAgents = false,
                agentsError = null,
                agentsUnsupported = false,
                globalAutoApproveAll = false,
                isLoadingSystemPermissions = false,
                isUpdatingSystemPermissions = false,
                systemPermissionsUnsupported = false,
                draftWorktreePath = null,
                gitWorktreeOverridePath = null,
                worktreesProjectId = null,
                worktrees = emptyList(),
                isLoadingWorktrees = false,
                isMutatingWorktree = false,
                worktreesError = null,
                worktreesUnsupported = false,
                diagnosticsSnapshot = null,
                isLoadingDiagnostics = false,
                diagnosticsError = null,
                diagnosticsUnsupported = false,
                pairingInfo = null,
                isLoadingPairingInfo = false,
                pairingInfoError = null,
                pairingInfoUnsupported = false,
                isRotatingPairingToken = false,
                rotatedPairingResult = null,
                isMutatingProject = false,
                projectMutationError = null
            )
        }
        bindActiveServer(serverId)
        viewModelScope.launch {
            repository.markServerConnected(serverId)
        }
    }

    fun pairFromUri(rawUri: String) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(isPairingInProgress = true, pairingError = null, pairingSuccessServerName = null)
            }
            repository.pairServerFromUri(rawUri)
                .onSuccess { profile ->
                    repository.markServerConnected(profile.id)
                    _uiState.update {
                        it.copy(
                            isPairingInProgress = false,
                            pairingSuccessServerName = profile.name,
                            activeServerId = profile.id,
                            activeSessionConfig = repository.observeServerDraftConfig(profile.id).value,
                            recentSessionConfig = repository.recentSessionConfigs.value[profile.id],
                            availableCommands = repository.observeServerDraftCommands(profile.id).value,
                            snackbarMessage = "已配对服务器：${profile.name}"
                        )
                    }
                    bindActiveServer(profile.id)
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(
                            isPairingInProgress = false,
                            pairingError = err.message ?: "配对失败"
                        )
                    }
                }
        }
    }

    fun pairManual(name: String, baseUrl: String, token: String) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(isPairingInProgress = true, pairingError = null, pairingSuccessServerName = null)
            }
            repository.pairServerManual(name = name, baseUrl = baseUrl, token = token)
                .onSuccess { profile ->
                    repository.markServerConnected(profile.id)
                    _uiState.update {
                        it.copy(
                            isPairingInProgress = false,
                            pairingSuccessServerName = profile.name,
                            activeServerId = profile.id,
                            activeSessionConfig = repository.observeServerDraftConfig(profile.id).value,
                            recentSessionConfig = repository.recentSessionConfigs.value[profile.id],
                            availableCommands = repository.observeServerDraftCommands(profile.id).value,
                            snackbarMessage = "已添加服务器：${profile.name}"
                        )
                    }
                    bindActiveServer(profile.id)
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(
                            isPairingInProgress = false,
                            pairingError = err.message ?: "连接服务器失败"
                        )
                    }
                }
        }
    }

    fun clearPairingStatus() {
        _uiState.update {
            it.copy(pairingError = null, pairingSuccessServerName = null)
        }
    }

    fun removeServer(serverId: String) {
        val fromKey = currentDraftKey()
        if (_uiState.value.activeServerId == serverId) {
            switchDraftScope(fromKey = fromKey, toKey = null, clearFrom = true)
        }
        val prefix = "$serverId::"
        removedDraftServerPrefixes.add(prefix)
        draftsBySessionKey.keys.removeAll { it.startsWith(prefix) }
        draftStore?.removeByPrefix(prefix)
        flushDraftStoreNow()
        viewModelScope.launch {
            repository.removeServer(serverId)
            _uiState.update { it.copy(snackbarMessage = "已移除服务器") }
        }
    }

    fun reconnectActiveServer() {
        val serverId = _uiState.value.activeServerId ?: return
        failedThumbnailIds.clear()
        _uiState.update {
            it.copy(
                gitBranchesUnsupported = false,
                gitWriteUnsupported = false,
                gitWriteError = null,
                checkpointsUnsupported = false,
                sessionSearchUnsupported = false
            )
        }
        viewModelScope.launch {
            repository.reconnectServerNow(serverId)
            repository.refreshServer(serverId)
        }
    }

    fun refreshServerData() {
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        failedThumbnailIds.clear()
        if (state.activeSessionId == null && !state.isSendingPrompt && inFlightCreateCount == 0) {
            scheduleDraftPrewarm(state.effectiveDraftProjectId, sandbox = false)
        }
        viewModelScope.launch {
            repository.refreshServer(serverId)
        }
    }

    // -------------------------------------------------------------------------
    // Projects & Sessions
    // -------------------------------------------------------------------------

    fun selectProjectFilter(projectId: String?) {
        val prevEffective = _uiState.value.effectiveDraftProjectId
        _uiState.update {
            it.copy(
                selectedProjectId = projectId,
                draftProjectId = if (it.activeSessionId == null && projectId != null) {
                    projectId
                } else {
                    it.draftProjectId
                },
                currentTreePath = "",
                openedFile = null
            )
        }
        val updated = _uiState.value
        if (updated.activeSessionId == null &&
            !updated.isSendingPrompt &&
            updated.effectiveDraftProjectId != prevEffective
        ) {
            scheduleDraftPrewarm(updated.effectiveDraftProjectId, sandbox = false)
        }
        when (updated.selectedTab) {
            WorkspaceTab.DIFF -> loadDiff(staged = _uiState.value.diffStaged)
            WorkspaceTab.FILES -> {
                loadTree("")
                loadGitOverview()
            }
            WorkspaceTab.CHAT -> Unit
        }
    }

    fun selectDraftProject(projectId: String?) {
        val normalized = projectId?.trim()?.ifBlank { PROJECT_FILTER_NONE } ?: PROJECT_FILTER_NONE
        clearFileMention()
        _uiState.update { state ->
            val projectChanged = state.draftProjectId != normalized
            state.copy(
                draftProjectId = normalized,
                draftWorktreePath = if (projectChanged) null else state.draftWorktreePath
            )
        }
        val updated = _uiState.value
        if (updated.activeSessionId == null && !updated.isSendingPrompt) {
            scheduleDraftPrewarm(updated.effectiveDraftProjectId, sandbox = false)
        }
    }

    fun setDraftWorktreePath(projectId: String?, worktreePath: String?) {
        val normalizedProject = projectId?.trim()?.ifBlank { null }
        val normalizedWt = worktreePath?.trim()?.ifBlank { null }
        _uiState.update { state ->
            state.copy(
                draftProjectId = normalizedProject ?: state.draftProjectId,
                draftWorktreePath = normalizedWt
            )
        }
    }

    /**
     * Schedules a debounced, silent warm-pool prewarm hint for `(projectId, sandbox)` on the
     * active server so `agy-bridge` can prepare an ACP session before the user confirms/sends.
     */
    fun scheduleDraftPrewarm(projectId: String?, sandbox: Boolean = false) {
        cancelDraftPrewarm()
        val serverId = _uiState.value.activeServerId ?: return
        val normalizedProjectId = projectId?.trim()?.takeUnless {
            it.isEmpty() || it == PROJECT_FILTER_NONE
        }
        draftPrewarmJob = viewModelScope.launch {
            delay(DRAFT_PREWARM_DEBOUNCE_MS)
            if (_uiState.value.activeServerId != serverId) return@launch
            repository.prewarmSession(
                serverId = serverId,
                projectId = normalizedProjectId,
                sandbox = sandbox
            )
        }
    }

    private fun cancelDraftPrewarm() {
        draftPrewarmJob?.cancel()
        draftPrewarmJob = null
    }

    private fun clearPendingDraftPrompt(expectedToken: Long? = null) {
        if (expectedToken != null && pendingDraftPromptToken != expectedToken) return
        if (expectedToken == null) {
            pendingDraftPromptToken++
        }
        if (_uiState.value.pendingDraftPromptText != null) {
            _uiState.update { it.copy(pendingDraftPromptText = null) }
        }
    }

    fun startNewDraft() {
        val serverId = _uiState.value.activeServerId
        val fromKey = currentDraftKey()
        val toKey = sessionDraftKey(serverId, null)
        inExplicitDraftMode = true
        serverId?.let { repository.markDraftConfigManuallySelected(it, false) }
        cancelDraftPrewarm()
        clearPendingDraftPrompt()
        clearFileMention()
        closeChildInspector()
        switchDraftScope(fromKey = fromKey, toKey = toKey)
        chatJob?.cancel()
        configJob?.cancel()
        commandsJob?.cancel()
        activityJob?.cancel()
        queueJob?.cancel()
        previewJob?.cancel()
        previewJob = null
        fileLinkPreviewJob?.cancel()
        fileLinkPreviewJob = null
        sessionSyncJob?.cancel()
        sessionSyncJob = null
        subagentOpenJob?.cancel()
        subagentOpenJob = null
        branchesJob?.cancel()
        branchesJob = null
        cancelWave3Jobs()
        btwJob?.cancel()
        btwJob = null
        _activeChatItems.value = emptyList()
        _uiState.update {
            it.copy(
                activeSessionId = null,
                parentSessionBreadcrumb = null,
                sessionBranches = emptyList(),
                rootBranchSessionId = "",
                btwCard = null,
                selectedTab = WorkspaceTab.CHAT,
                draftProjectId = null,
                draftWorktreePath = null,
                gitWorktreeOverridePath = null,
                draftMode = null,
                draftAutoApproveAll = false,
                draftModelManuallySelected = false,
                availableCommands = serverId?.let { repository.observeServerDraftCommands(it).value }.orEmpty(),
                activeAgentActivity = null,
                queuedPrompts = emptyList(),
                fileLinkPreview = null,
                openedFile = null,
                gitStatus = null,
                gitLog = emptyList(),
                commitDiffSheet = null,
                gitBranches = null,
                gitBranchesError = null,
                checkpoints = emptyList(),
                checkpointsError = null,
                selectedCheckpointTurnId = null,
                checkpointDiff = null,
                checkpointDiffError = null
            )
        }
        val activeServerId = _uiState.value.activeServerId
        if (activeServerId != null) {
            bindDraftConfig(activeServerId)
            bindDraftCommands(activeServerId)
            scheduleDraftPrewarm(_uiState.value.effectiveDraftProjectId, sandbox = false)
        }
    }

    fun selectSession(sessionId: String) {
        val serverId = _uiState.value.activeServerId ?: return
        inExplicitDraftMode = false
        cancelDraftPrewarm()
        clearPendingDraftPrompt()
        if (_uiState.value.activeSessionId == sessionId) return
        val fromKey = currentDraftKey()
        val toKey = sessionDraftKey(serverId, sessionId)
        switchDraftScope(fromKey = fromKey, toKey = toKey)
        val selectedSession = _uiState.value.sessions.firstOrNull { it.sessionId == sessionId }
        _uiState.update {
            it.copy(
                activeSessionId = sessionId,
                parentSessionBreadcrumb = null,
                selectedTab = WorkspaceTab.CHAT,
                openedFile = null,
                lastProjectByServer = if (selectedSession != null) {
                    it.lastProjectByServer + (serverId to selectedSession.projectId.ifBlank { PROJECT_FILTER_NONE })
                } else {
                    it.lastProjectByServer
                }
            )
        }
        bindActiveSession(serverId, sessionId)
    }

    /**
     * Opens a child Subagent or Swarm worker session page from the parent session's activity panel,
     * preserving a breadcrumb to jump straight back to the parent session.
     */
    fun openSubagentSession(childSessionId: String, displayName: String, role: String = "") {
        val cleanChildId = childSessionId.trim()
        if (cleanChildId.isBlank()) return
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val currentSessionId = state.activeSessionId ?: return
        if (cleanChildId == currentSessionId) return

        val nextBreadcrumb = state.parentSessionBreadcrumb ?: ParentSessionBreadcrumb(
            serverId = serverId,
            sessionId = currentSessionId,
            title = state.activeSession?.displayTitle ?: "主会话"
        )

        subagentOpenJob?.cancel()
        sessionSyncJob?.cancel()
        subagentOpenJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoadingHistory = true) }
            val result = repository.openSubagentSession(
                serverId = serverId,
                parentSessionId = currentSessionId,
                childSessionId = cleanChildId,
                displayName = displayName,
                role = role
            )
            if (!isActive) return@launch
            result.onSuccess {
                clearPendingDraftPrompt()
                switchDraftScope(
                    fromKey = currentDraftKey(),
                    toKey = sessionDraftKey(serverId, cleanChildId)
                )
                _uiState.update { current ->
                    current.copy(
                        activeSessionId = cleanChildId,
                        parentSessionBreadcrumb = nextBreadcrumb,
                        selectedTab = WorkspaceTab.CHAT,
                        openedFile = null
                    )
                }
                bindActiveSession(serverId, cleanChildId, skipActivate = true)
            }.onFailure { err ->
                _uiState.update { current ->
                    current.copy(
                        isLoadingHistory = false,
                        snackbarMessage = "无法打开子代理会话：${err.message ?: "请稍后重试"}"
                    )
                }
            }
        }
    }

    /**
     * Returns from a child Subagent/Swarm worker session back to the parent session breadcrumb.
     */
    fun returnToParentSession() {
        val breadcrumb = _uiState.value.parentSessionBreadcrumb ?: return
        val fromKey = currentDraftKey()
        val toKey = sessionDraftKey(breadcrumb.serverId, breadcrumb.sessionId)
        cancelDraftPrewarm()
        clearPendingDraftPrompt()
        subagentOpenJob?.cancel()
        subagentOpenJob = null
        val serverChanged = _uiState.value.activeServerId != breadcrumb.serverId
        switchDraftScope(fromKey = fromKey, toKey = toKey)
        _uiState.update {
            it.copy(
                activeServerId = breadcrumb.serverId,
                activeSessionId = breadcrumb.sessionId,
                parentSessionBreadcrumb = null,
                selectedTab = WorkspaceTab.CHAT,
                openedFile = null
            )
        }
        if (serverChanged) {
            bindActiveServer(breadcrumb.serverId)
            viewModelScope.launch {
                repository.markServerConnected(breadcrumb.serverId)
            }
        }
        bindActiveSession(breadcrumb.serverId, breadcrumb.sessionId)
    }

    // -------------------------------------------------------------------------
    // In-panel child (Subagent / Swarm worker) transcript inspector
    // -------------------------------------------------------------------------

    /**
     * Opens a read-only transcript of a child Subagent / Swarm worker INSIDE the Swarm panel.
     * Activates the child on the bridge exactly like the legacy drill-in (same endpoint with the
     * parent session id / title / role), then syncs its history into a separate [ChildInspectorState].
     * Never touches `activeSessionId`, the composer, or the parent breadcrumb.
     */
    fun inspectChildSession(childSessionId: String, displayName: String, role: String = "") {
        val cleanChildId = childSessionId.trim()
        if (cleanChildId.isBlank()) return
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val parentSessionId = state.activeSessionId ?: return
        if (cleanChildId == parentSessionId) return
        val existing = state.childInspector
        if (existing != null && existing.serverId == serverId && existing.sessionId == cleanChildId) return

        cancelChildInspectorJobs()
        repository.registerChildSession(serverId, cleanChildId, parentSessionId)
        _uiState.update {
            it.copy(
                childInspector = ChildInspectorState(
                    serverId = serverId,
                    sessionId = cleanChildId,
                    parentSessionId = parentSessionId,
                    title = displayName.ifBlank { role.ifBlank { "子代理 ${cleanChildId.take(8)}" } },
                    role = role,
                    isLoading = true
                )
            )
        }
        startChildInspectorItems(serverId, cleanChildId)
        launchChildInspectorLoad(serverId, cleanChildId, activate = true)
    }

    /** Manual refresh / retry from the in-panel transcript page. */
    fun refreshChildInspector() {
        val inspector = _uiState.value.childInspector ?: return
        if (childInspectorItemsJob?.isActive != true) {
            startChildInspectorItems(inspector.serverId, inspector.sessionId)
        }
        launchChildInspectorLoad(inspector.serverId, inspector.sessionId, activate = !inspector.isActivated)
        refreshSessionActivity()
    }

    /** Leaves the in-panel transcript page and returns to the Swarm roster. */
    fun closeChildInspector() {
        cancelChildInspectorJobs()
        if (_uiState.value.childInspector != null) {
            _uiState.update { it.copy(childInspector = null) }
        }
    }

    private fun cancelChildInspectorJobs() {
        childInspectorJob?.cancel()
        childInspectorJob = null
        childInspectorItemsJob?.cancel()
        childInspectorItemsJob = null
    }

    private inline fun updateChildInspector(
        serverId: String,
        childSessionId: String,
        crossinline transform: (ChildInspectorState) -> ChildInspectorState
    ) {
        _uiState.update { state ->
            val inspector = state.childInspector
            if (inspector == null || inspector.serverId != serverId || inspector.sessionId != childSessionId) {
                state
            } else {
                state.copy(childInspector = transform(inspector))
            }
        }
    }

    private fun startChildInspectorItems(serverId: String, childSessionId: String) {
        childInspectorItemsJob?.cancel()
        childInspectorItemsJob = viewModelScope.launch {
            combine(
                repository.observeChatItems(serverId, childSessionId),
                uiState.map { it.isChildInspectorRunning }.distinctUntilChanged()
            ) { items, running ->
                if (running) items else ChatEventAccumulator.reconcileItemsForIdle(items)
            }.collectLatest { resolved ->
                updateChildInspector(serverId, childSessionId) { it.copy(items = resolved) }
            }
        }
    }

    private fun launchChildInspectorLoad(serverId: String, childSessionId: String, activate: Boolean) {
        childInspectorJob?.cancel()
        childInspectorJob = viewModelScope.launch {
            loadChildInspector(serverId, childSessionId, activate)
            // WebSocket events for the child stream into its timeline live; this light re-sync is a
            // safety net while the child is still working.
            while (isActive) {
                delay(CHILD_INSPECTOR_POLL_MS)
                val current = _uiState.value
                val inspector = current.childInspector ?: break
                if (inspector.serverId != serverId || inspector.sessionId != childSessionId) break
                if (!inspector.isActivated || inspector.isLoading) continue
                if (current.isChildInspectorRunning) {
                    repository.syncSessionEvents(serverId, childSessionId)
                }
            }
        }
    }

    private suspend fun loadChildInspector(serverId: String, childSessionId: String, activate: Boolean) {
        val inspector = _uiState.value.childInspector ?: return
        if (inspector.serverId != serverId || inspector.sessionId != childSessionId) return
        updateChildInspector(serverId, childSessionId) { it.copy(isLoading = true, error = null) }

        if (activate || !inspector.isActivated) {
            val opened = repository.openSubagentSession(
                serverId = serverId,
                parentSessionId = inspector.parentSessionId,
                childSessionId = childSessionId,
                displayName = inspector.title,
                role = inspector.role
            )
            val openError = opened.exceptionOrNull()
            if (openError != null) {
                updateChildInspector(serverId, childSessionId) {
                    it.copy(
                        isLoading = false,
                        error = "无法加载子代理会话：${openError.message ?: "请稍后重试"}"
                    )
                }
                return
            }
            updateChildInspector(serverId, childSessionId) { it.copy(isActivated = true) }
        }

        val syncError = repository.syncSessionEvents(serverId, childSessionId).exceptionOrNull()
        updateChildInspector(serverId, childSessionId) {
            it.copy(
                isLoading = false,
                error = syncError?.let { err -> "同步会话记录失败：${err.message ?: "请稍后重试"}" }
            )
        }
    }

    /**
     * Routes a notification click (e.g., task completed/failed) directly to the target server & session.
     */
    fun openSession(serverId: String?, sessionId: String) {
        if (sessionId.isBlank()) return
        cancelDraftPrewarm()
        clearPendingDraftPrompt()
        subagentOpenJob?.cancel()
        subagentOpenJob = null
        val targetServerId = serverId?.ifBlank { null } ?: _uiState.value.activeServerId ?: return
        val fromKey = currentDraftKey()
        val toKey = sessionDraftKey(targetServerId, sessionId)
        val serverChanged = _uiState.value.activeServerId != targetServerId
        switchDraftScope(fromKey = fromKey, toKey = toKey)
        _uiState.update {
            it.copy(
                activeServerId = targetServerId,
                selectedProjectId = if (serverChanged) null else it.selectedProjectId,
                activeSessionId = sessionId,
                parentSessionBreadcrumb = null,
                selectedTab = WorkspaceTab.CHAT,
                openedFile = null
            )
        }
        if (serverChanged) {
            bindActiveServer(targetServerId)
        }
        bindActiveSession(targetServerId, sessionId)
        viewModelScope.launch {
            repository.markServerConnected(targetServerId)
        }
    }

    fun createSession(
        projectId: String? = null,
        sandbox: Boolean = false,
        title: String = "",
        worktreePath: String? = null
    ) {
        val serverId = _uiState.value.activeServerId ?: return
        cancelDraftPrewarm()
        val wasDraft = _uiState.value.activeSessionId == null
        val pendingDraftMode = if (wasDraft) _uiState.value.draftMode?.trim()?.ifBlank { null } else null
        val pendingDraftAutoApproveAll = if (wasDraft) _uiState.value.draftAutoApproveAll else false
        val effectiveWorktree = worktreePath?.trim()?.ifBlank { null }
            ?: if (wasDraft) _uiState.value.draftWorktreePath?.trim()?.ifBlank { null } else null
        val prevExplicitDraftMode = inExplicitDraftMode
        if (wasDraft) {
            inExplicitDraftMode = true
        }
        val normalizedProjectId = projectId?.trim()?.takeUnless {
            it.isEmpty() || it == PROJECT_FILTER_NONE
        }
        inFlightCreateCount++
        viewModelScope.launch {
            try {
                repository.createSession(
                    serverId = serverId,
                    projectId = normalizedProjectId,
                    sandbox = sandbox,
                    title = title.ifBlank { null },
                    worktreePath = effectiveWorktree
                ).onSuccess { session ->
                    if (_uiState.value.activeServerId != serverId) {
                        _uiState.update {
                            it.copy(
                                lastProjectByServer = it.lastProjectByServer + (
                                    serverId to session.projectId.ifBlank { PROJECT_FILTER_NONE }
                                    ),
                                snackbarMessage = "已在后台服务器创建会话：${session.displayTitle}"
                            )
                        }
                        if (wasDraft) {
                            applyDraftModeToCreatedSession(
                                serverId = serverId,
                                sessionId = session.sessionId,
                                draftMode = pendingDraftMode,
                                draftAutoApproveAll = pendingDraftAutoApproveAll
                            )
                        }
                        return@onSuccess
                    }
                    inExplicitDraftMode = false
                    clearPendingDraftPrompt()
                    switchDraftScope(
                        fromKey = currentDraftKey(),
                        toKey = sessionDraftKey(serverId, session.sessionId)
                    )
                    val label = when {
                        sandbox && session.isProjectless -> "已创建无项目沙箱会话"
                        sandbox -> "已创建沙箱会话"
                        session.isProjectless -> "已创建无项目会话"
                        else -> "已创建新会话"
                    }
                    _uiState.update {
                        it.copy(
                            activeSessionId = session.sessionId,
                            parentSessionBreadcrumb = null,
                            selectedTab = WorkspaceTab.CHAT,
                            draftProjectId = null,
                            draftWorktreePath = null,
                            gitWorktreeOverridePath = null,
                            draftMode = null,
                            draftAutoApproveAll = false,
                            draftModelManuallySelected = false,
                            lastProjectByServer = it.lastProjectByServer + (
                                serverId to session.projectId.ifBlank { PROJECT_FILTER_NONE }
                                ),
                            diffFiles = emptyList(),
                            rawUnifiedDiff = "",
                            treeEntries = emptyList(),
                            openedFile = null,
                            gitStatus = null,
                            gitLog = emptyList(),
                            snackbarMessage = label
                        )
                    }
                    bindActiveSession(serverId, session.sessionId, skipActivate = true)
                    if (wasDraft) {
                        applyDraftModeToCreatedSession(
                            serverId = serverId,
                            sessionId = session.sessionId,
                            draftMode = pendingDraftMode,
                            draftAutoApproveAll = pendingDraftAutoApproveAll
                        )
                    }
                }.onFailure { err ->
                    if (wasDraft && _uiState.value.activeServerId == serverId && _uiState.value.activeSessionId == null) {
                        inExplicitDraftMode = prevExplicitDraftMode
                    }
                    _uiState.update {
                        it.copy(snackbarMessage = "新建会话失败：${err.message}")
                    }
                }
            } finally {
                inFlightCreateCount = (inFlightCreateCount - 1).coerceAtLeast(0)
            }
        }
    }

    fun deleteSession(sessionId: String) {
        val serverId = _uiState.value.activeServerId ?: return
        val deletedKey = sessionDraftKey(serverId, sessionId)
        viewModelScope.launch {
            repository.deleteSession(serverId, sessionId)
                .onSuccess {
                    if (deletedKey != null) {
                        removeDraftForKey(deletedKey)
                    }
                    _uiState.update { state ->
                        if (state.activeServerId == serverId && state.activeSessionId == sessionId) {
                            state.copy(
                                composerText = "",
                                stagedAttachments = emptyList(),
                                snackbarMessage = "会话已关闭"
                            )
                        } else {
                            state.copy(snackbarMessage = "会话已关闭")
                        }
                    }
                }
                .onFailure { err ->
                    _uiState.update { it.copy(snackbarMessage = "关闭会话失败：${err.message}") }
                }
        }
    }

    // -------------------------------------------------------------------------
    // Drawer Search, Archive Filter & Persisted Session Metadata
    // -------------------------------------------------------------------------

    fun updateDrawerSearchQuery(query: String) {
        drawerSearchJob?.cancel()
        val attempt = ++drawerSearchAttempt
        val trimmed = query.trim()
        val state = _uiState.value
        val serverId = state.activeServerId
        _uiState.update {
            it.copy(
                drawerSearchQuery = query,
                drawerSearchRemoteError = null,
                drawerSearchRemoteHits = if (trimmed.length < 2) emptyList() else it.drawerSearchRemoteHits,
                isSearchingRemoteSessions = false
            )
        }
        if (serverId == null || trimmed.length < 2 || state.sessionSearchUnsupported) {
            return
        }
        drawerSearchJob = viewModelScope.launch {
            delay(SESSION_SEARCH_DEBOUNCE_MS)
            val beforeFetch = _uiState.value
            if (!isActive ||
                drawerSearchAttempt != attempt ||
                beforeFetch.activeServerId != serverId ||
                beforeFetch.drawerSearchQuery.trim() != trimmed
            ) {
                return@launch
            }
            _uiState.update { it.copy(isSearchingRemoteSessions = true, drawerSearchRemoteError = null) }
            repository.searchSessions(
                serverId = serverId,
                query = trimmed,
                limit = 20,
                includeArchived = beforeFetch.showArchivedSessions
            ).onSuccess { opt ->
                val afterFetch = _uiState.value
                if (!isActive ||
                    drawerSearchAttempt != attempt ||
                    afterFetch.activeServerId != serverId ||
                    afterFetch.drawerSearchQuery.trim() != trimmed
                ) {
                    return@onSuccess
                }
                when (opt) {
                    is BridgeOptionalResult.Success -> _uiState.update {
                        it.copy(
                            drawerSearchRemoteHits = opt.data.results,
                            isSearchingRemoteSessions = false,
                            drawerSearchRemoteError = null,
                            sessionSearchUnsupported = false
                        )
                    }
                    is BridgeOptionalResult.Unsupported -> _uiState.update {
                        it.copy(
                            drawerSearchRemoteHits = emptyList(),
                            isSearchingRemoteSessions = false,
                            drawerSearchRemoteError = null,
                            sessionSearchUnsupported = true
                        )
                    }
                }
            }.onFailure { err ->
                val afterFetch = _uiState.value
                if (!isActive ||
                    drawerSearchAttempt != attempt ||
                    afterFetch.activeServerId != serverId ||
                    afterFetch.drawerSearchQuery.trim() != trimmed
                ) {
                    return@onFailure
                }
                _uiState.update {
                    it.copy(
                        isSearchingRemoteSessions = false,
                        drawerSearchRemoteError = err.message ?: "搜索会话消息失败"
                    )
                }
            }
        }
    }

    fun setShowArchivedSessions(show: Boolean) {
        _uiState.update { it.copy(showArchivedSessions = show) }
        val q = _uiState.value.drawerSearchQuery
        if (q.trim().length >= 2 && !_uiState.value.sessionSearchUnsupported) {
            updateDrawerSearchQuery(q)
        }
    }

    fun toggleShowArchivedSessions() {
        setShowArchivedSessions(!_uiState.value.showArchivedSessions)
    }

    fun renameSession(sessionId: String, newTitle: String) {
        val serverId = _uiState.value.activeServerId ?: return
        val cleanTitle = newTitle.trim()
        if (cleanTitle.isEmpty()) {
            _uiState.update { it.copy(snackbarMessage = "会话标题不能为空") }
            return
        }
        viewModelScope.launch {
            repository.patchSessionMeta(
                serverId = serverId,
                sessionId = sessionId,
                title = cleanTitle
            ).onSuccess {
                _uiState.update { it.copy(snackbarMessage = "已重命名会话") }
            }.onFailure { err ->
                val isUnsupported = err is BridgeApiException && (err.httpStatus == 404 || err.httpStatus == 405)
                _uiState.update {
                    it.copy(
                        snackbarMessage = if (isUnsupported) {
                            "当前 Bridge 版本暂不支持会话重命名，请升级 agy-bridge"
                        } else {
                            "重命名会话失败：${err.message}"
                        }
                    )
                }
            }
        }
    }

    fun setSessionPinned(sessionId: String, pinned: Boolean) {
        val serverId = _uiState.value.activeServerId ?: return
        viewModelScope.launch {
            repository.patchSessionMeta(
                serverId = serverId,
                sessionId = sessionId,
                pinned = pinned
            ).onSuccess {
                _uiState.update {
                    it.copy(snackbarMessage = if (pinned) "已置顶会话" else "已取消置顶")
                }
            }.onFailure { err ->
                val isUnsupported = err is BridgeApiException && (err.httpStatus == 404 || err.httpStatus == 405)
                _uiState.update {
                    it.copy(
                        snackbarMessage = if (isUnsupported) {
                            "当前 Bridge 版本暂不支持会话置顶，请升级 agy-bridge"
                        } else {
                            "更新置顶状态失败：${err.message}"
                        }
                    )
                }
            }
        }
    }

    fun setSessionArchived(sessionId: String, archived: Boolean) {
        val serverId = _uiState.value.activeServerId ?: return
        viewModelScope.launch {
            repository.patchSessionMeta(
                serverId = serverId,
                sessionId = sessionId,
                archived = archived
            ).onSuccess {
                _uiState.update {
                    it.copy(snackbarMessage = if (archived) "已归档会话" else "已取消归档")
                }
            }.onFailure { err ->
                val isUnsupported = err is BridgeApiException && (err.httpStatus == 404 || err.httpStatus == 405)
                _uiState.update {
                    it.copy(
                        snackbarMessage = if (isUnsupported) {
                            "当前 Bridge 版本暂不支持会话归档，请升级 agy-bridge"
                        } else {
                            "更新归档状态失败：${err.message}"
                        }
                    )
                }
            }
        }
    }

    fun updateSessionConfig(
        model: String? = null,
        thinkingLevel: String? = null,
        mode: String? = null,
        autoApproveAll: Boolean? = null
    ) {
        val serverId = _uiState.value.activeServerId ?: return
        val sessionId = _uiState.value.activeSessionId
        val requestedModel = model?.trim()?.ifBlank { null }
        val requestedThinking = thinkingLevel?.trim()?.ifBlank { null }
        val requestedMode = mode?.trim()?.ifBlank { null }
        val resolvedAutoApprove = autoApproveAll ?: when (requestedMode?.lowercase()) {
            in BYPASS_MODE_IDS -> true
            null -> null
            else -> false
        }
        if (sessionId == null) {
            if (requestedModel != null || requestedThinking != null) {
                repository.markDraftConfigManuallySelected(serverId, true)
                repository.saveRecentSessionConfig(
                    serverId = serverId,
                    model = requestedModel,
                    thinkingLevel = requestedThinking
                )
            }
            _uiState.update { state ->
                var next = state
                if (requestedModel != null || requestedThinking != null) {
                    next = next.copy(draftModelManuallySelected = true)
                }
                if (requestedMode != null || resolvedAutoApprove != null) {
                    val nextAutoApprove = resolvedAutoApprove ?: next.draftAutoApproveAll
                    val nextDraftMode = when {
                        requestedMode != null -> requestedMode
                        resolvedAutoApprove == false && next.draftMode?.lowercase() in BYPASS_MODE_IDS -> null
                        else -> next.draftMode
                    }
                    next = next.copy(
                        draftMode = nextDraftMode,
                        draftAutoApproveAll = nextAutoApprove
                    )
                }
                next
            }
            return
        }
        viewModelScope.launch {
            repository.updateSessionConfig(
                serverId = serverId,
                sessionId = sessionId,
                model = model,
                thinkingLevel = thinkingLevel,
                mode = mode,
                autoApproveAll = resolvedAutoApprove
            ).onSuccess { updatedCfg ->
                if (requestedModel != null || requestedThinking != null) {
                    val persistedModel = requestedModel?.let {
                        updatedCfg.modelOption?.currentValue?.trim()?.ifBlank { null } ?: it
                    }
                    val persistedThinking = requestedThinking?.let {
                        RecentSessionConfigHelper.resolveThinkingOption(updatedCfg)
                            ?.currentValue?.trim()?.ifBlank { null } ?: it
                    }
                    repository.saveRecentSessionConfig(
                        serverId = serverId,
                        model = persistedModel,
                        thinkingLevel = persistedThinking
                    )
                }
                if (resolvedAutoApprove == true) {
                    _uiState.update { state ->
                        state.copy(
                            activePermissionSheet = state.activePermissionSheet?.takeUnless {
                                it.sessionId == sessionId
                            },
                            snackbarMessage = "已开启本会话全部允许"
                        )
                    }
                } else if (resolvedAutoApprove == false && mode != null) {
                    _uiState.update { it.copy(snackbarMessage = "已切换执行模式") }
                }
            }.onFailure { err ->
                _uiState.update { it.copy(snackbarMessage = "切换参数失败：${err.message}") }
            }
        }
    }

    /**
     * Enables `auto_approve_all = true` ("bypass") for [sessionId] (or the active session),
     * immediately flushing any queued pending permission prompts for that session.
     */
    fun enableSessionAutoApproveAll(sessionId: String? = null) {
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val targetSessionId = sessionId?.takeIf { it.isNotBlank() } ?: state.activeSessionId ?: return
        viewModelScope.launch {
            repository.updateSessionConfig(
                serverId = serverId,
                sessionId = targetSessionId,
                model = null,
                thinkingLevel = null,
                mode = "bypass",
                autoApproveAll = true
            ).onSuccess {
                _uiState.update { current ->
                    current.copy(
                        activePermissionSheet = current.activePermissionSheet?.takeUnless {
                            it.sessionId == targetSessionId
                        },
                        snackbarMessage = "已开启本会话全部允许"
                    )
                }
            }.onFailure { err ->
                _uiState.update { it.copy(snackbarMessage = "开启全部允许失败：${err.message}") }
            }
        }
    }

    fun loadSystemPermissions() {
        val serverId = _uiState.value.activeServerId ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingSystemPermissions = true) }
            repository.getSystemPermissions(serverId)
                .onSuccess { status ->
                    _uiState.update {
                        it.copy(
                            globalAutoApproveAll = status.autoApproveAll,
                            isLoadingSystemPermissions = false,
                            systemPermissionsUnsupported = false
                        )
                    }
                }
                .onFailure { err ->
                    val isNotFound = err is BridgeApiException && err.httpStatus == 404
                    _uiState.update {
                        it.copy(
                            isLoadingSystemPermissions = false,
                            systemPermissionsUnsupported = isNotFound
                        )
                    }
                }
        }
    }

    fun setGlobalAutoApproveAll(enabled: Boolean) {
        val serverId = _uiState.value.activeServerId ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isUpdatingSystemPermissions = true) }
            repository.updateSystemPermissions(serverId, enabled)
                .onSuccess { status ->
                    _uiState.update { state ->
                        state.copy(
                            globalAutoApproveAll = status.autoApproveAll,
                            isUpdatingSystemPermissions = false,
                            systemPermissionsUnsupported = false,
                            activePermissionSheet = if (status.autoApproveAll) null else state.activePermissionSheet,
                            snackbarMessage = if (status.autoApproveAll) {
                                "已开启全局全部允许所有审批"
                            } else {
                                "已关闭全局全部允许"
                            }
                        )
                    }
                }
                .onFailure { err ->
                    val isNotFound = err is BridgeApiException && err.httpStatus == 404
                    _uiState.update {
                        it.copy(
                            isUpdatingSystemPermissions = false,
                            systemPermissionsUnsupported = isNotFound,
                            snackbarMessage = if (isNotFound) {
                                "当前 Bridge 版本暂不支持全局全部允许，请升级 agy-bridge"
                            } else {
                                "更新全局审批策略失败：${err.message}"
                            }
                        )
                    }
                }
        }
    }

    // -------------------------------------------------------------------------
    // Workspace Tabs, Chat Composer & Attachments
    // -------------------------------------------------------------------------

    fun selectTab(tab: WorkspaceTab) {
        _uiState.update { it.copy(selectedTab = tab) }
        when (tab) {
            WorkspaceTab.DIFF -> loadDiff(staged = _uiState.value.diffStaged)
            WorkspaceTab.FILES -> {
                loadTree(_uiState.value.currentTreePath)
                loadGitOverview()
            }
            WorkspaceTab.CHAT -> Unit
        }
    }

    fun updateComposerText(text: String) {
        _uiState.update { it.copy(composerText = text) }
    }

    fun saveComposerDraft(sessionKey: String, text: String) {
        val cleanKey = sessionKey.trim()
        if (cleanKey.isEmpty() || cleanKey.startsWith("::")) return
        if (cleanKey == currentDraftKey()) {
            val currentAttachments = _uiState.value.stagedAttachments
            persistDraftForKey(cleanKey, SessionDraft(composerText = text, stagedAttachments = currentAttachments))
            _uiState.update { it.copy(composerText = text) }
        } else {
            val existing = draftsBySessionKey[cleanKey] ?: SessionDraft()
            persistDraftForKey(cleanKey, existing.copy(composerText = text))
        }
        flushDraftStoreNow()
    }

    /**
     * Records live composer typing into memory and schedules a debounced write to [draftStore]
     * without writing back to `uiState.composerText` (preventing cursor jumps and recomposition).
     */
    fun persistTypingDraft(sessionKey: String, text: String) {
        val cleanKey = sessionKey.trim()
        if (cleanKey.isEmpty() || cleanKey.startsWith("::")) return
        val attachments = if (cleanKey == currentDraftKey()) {
            _uiState.value.stagedAttachments
        } else {
            draftsBySessionKey[cleanKey]?.stagedAttachments.orEmpty()
        }
        persistDraftForKey(cleanKey, SessionDraft(composerText = text, stagedAttachments = attachments))
    }

    /**
     * Resolves a pinned virtual `@diff` / `@staged` mention using `GET .../git/diff`,
     * forwarding the active session's `worktree_path`, stripping `.gemini` sections, and capping output.
     */
    suspend fun resolveVirtualDiffMention(
        projectId: String,
        kind: VirtualMentionKind
    ): Result<FormattedDiffContext?> {
        val state = _uiState.value
        val serverId = state.activeServerId
            ?: return Result.failure(IllegalStateException("未选择服务器"))
        val cleanProjectId = projectId.trim().takeUnless {
            it.isEmpty() || it == PROJECT_FILTER_NONE
        } ?: return Result.failure(IllegalStateException("当前会话未绑定项目"))
        val worktreePath = state.activeSessionWorktreePath
        return repository.fetchGitDiff(
            serverId = serverId,
            projectId = cleanProjectId,
            path = null,
            staged = kind.staged,
            worktreePath = worktreePath
        ).map { resp ->
            FileMentionMatcher.formatDiffContextBlock(
                kind = kind,
                rawDiff = resp.unifiedDiff,
                bridgeTruncated = resp.truncated
            )
        }
    }

    /**
     * Drives `@` file mention autocomplete with a 150ms debounce, holding prior rows while
     * loading to avoid popover height flicker, and tracking `settledQuery` for stale guards.
     */
    fun updateFileMentionQuery(projectId: String?, query: String?) {
        val serverId = _uiState.value.activeServerId
        val cleanProjectId = projectId?.trim()?.takeUnless {
            it.isEmpty() || it == PROJECT_FILTER_NONE
        }
        if (serverId.isNullOrBlank() || cleanProjectId == null || query == null) {
            clearFileMention()
            return
        }
        val cleanQuery = query.trim()
        val prev = _uiState.value.fileMentionState
        if (prev.isOpen &&
            prev.projectId == cleanProjectId &&
            prev.activeQuery == cleanQuery &&
            prev.status != MentionSearchStatus.ERROR
        ) {
            return
        }

        val attempt = ++mentionRequestAttempt
        mentionSearchJob?.cancel()
        val keepPrior = prev.isOpen && prev.projectId == cleanProjectId
        _uiState.update {
            it.copy(
                fileMentionState = FileMentionState(
                    isOpen = true,
                    projectId = cleanProjectId,
                    activeQuery = cleanQuery,
                    settledQuery = if (keepPrior) prev.settledQuery else null,
                    status = MentionSearchStatus.DEBOUNCING,
                    items = if (keepPrior) prev.items else emptyList(),
                    isFallbackRootTree = if (keepPrior) prev.isFallbackRootTree else false,
                    isTruncated = if (keepPrior) prev.isTruncated else false,
                    error = null
                )
            )
        }

        mentionSearchJob = viewModelScope.launch {
            delay(FILE_MENTION_DEBOUNCE_MS)
            if (!isActive || attempt != mentionRequestAttempt || _uiState.value.activeServerId != serverId) {
                return@launch
            }
            _uiState.update { state ->
                val cur = state.fileMentionState
                if (!cur.isOpen || cur.projectId != cleanProjectId || cur.activeQuery != cleanQuery) {
                    state
                } else {
                    state.copy(fileMentionState = cur.copy(status = MentionSearchStatus.LOADING))
                }
            }
            val result = repository.searchProjectFiles(
                serverId = serverId,
                projectId = cleanProjectId,
                query = cleanQuery,
                limit = 200
            )
            if (!isActive || attempt != mentionRequestAttempt || _uiState.value.activeServerId != serverId) {
                return@launch
            }
            result.onSuccess { res ->
                val ranked = FileMentionMatcher.rankFiles(
                    files = res.files,
                    rawQuery = cleanQuery,
                    limit = 80
                )
                _uiState.update { state ->
                    val cur = state.fileMentionState
                    if (!cur.isOpen || cur.projectId != cleanProjectId || cur.activeQuery != cleanQuery) {
                        state
                    } else {
                        state.copy(
                            fileMentionState = FileMentionState(
                                isOpen = true,
                                projectId = cleanProjectId,
                                activeQuery = cleanQuery,
                                settledQuery = cleanQuery,
                                status = MentionSearchStatus.SETTLED,
                                items = ranked,
                                isFallbackRootTree = res.isFallbackRootTree,
                                isTruncated = res.truncated,
                                error = null
                            )
                        )
                    }
                }
            }.onFailure { err ->
                _uiState.update { state ->
                    val cur = state.fileMentionState
                    if (!cur.isOpen || cur.projectId != cleanProjectId || cur.activeQuery != cleanQuery) {
                        state
                    } else {
                        state.copy(
                            fileMentionState = cur.copy(
                                settledQuery = cleanQuery,
                                status = MentionSearchStatus.ERROR,
                                items = emptyList(),
                                error = err.message ?: "检索工作区文件失败"
                            )
                        )
                    }
                }
            }
        }
    }

    fun clearFileMention() {
        mentionRequestAttempt++
        mentionSearchJob?.cancel()
        mentionSearchJob = null
        if (_uiState.value.fileMentionState != FileMentionState()) {
            _uiState.update { it.copy(fileMentionState = FileMentionState()) }
        }
    }

    fun addStagedAttachment(
        uriString: String,
        filename: String,
        mimeType: String,
        sizeBytes: Long
    ) {
        val item = PendingAttachment(
            localId = UUID.randomUUID().toString(),
            uriString = uriString,
            filename = filename,
            mimeType = mimeType,
            sizeBytes = sizeBytes
        )
        _uiState.update { it.copy(stagedAttachments = it.stagedAttachments + item) }
    }

    fun stageAttachmentUri(uriString: String) {
        val originKey = currentDraftKey()
        viewModelScope.launch {
            repository.resolveAttachmentMetadata(uriString)
                .onSuccess { resolved ->
                    if (originKey == null || currentDraftKey() == originKey) {
                        _uiState.update { it.copy(stagedAttachments = it.stagedAttachments + resolved) }
                    } else {
                        val existing = draftsBySessionKey[originKey] ?: SessionDraft()
                        persistDraftForKey(
                            originKey,
                            existing.copy(stagedAttachments = existing.stagedAttachments + resolved)
                        )
                    }
                }
                .onFailure { err ->
                    _uiState.update { it.copy(snackbarMessage = "读取附件失败：${err.message}") }
                }
        }
    }

    fun removeStagedAttachment(localId: String) {
        _uiState.update { state ->
            state.copy(stagedAttachments = state.stagedAttachments.filterNot { it.localId == localId })
        }
    }

    /**
     * Opens an in-app preview (image zoom, syntax-highlighted text, or open-with binary card)
     * for a sent chat attachment, downloading via Bearer-authenticated Bridge endpoint if needed.
     */
    fun openAttachmentPreview(attachment: AttachmentSummary) {
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val sessionId = state.activeSessionId ?: return
        val displayName = attachment.filename.ifBlank { attachment.attachmentId.ifBlank { "附件" } }

        previewJob?.cancel()
        _uiState.update {
            it.copy(
                attachmentPreview = AttachmentPreviewState.Loading(
                    filename = displayName,
                    kind = attachment.kind,
                    mimeType = attachment.mimeType,
                    sizeBytes = attachment.size
                )
            )
        }
        previewJob = viewModelScope.launch {
            val loaded = repository.loadAttachmentPreview(serverId, sessionId, attachment)
            _uiState.update { current ->
                val updatedCache = if (loaded is AttachmentPreviewState.ImageReady &&
                    attachment.attachmentId.isNotBlank() &&
                    loaded.filePath.isNotBlank()
                ) {
                    current.cachedAttachmentFiles + (attachment.attachmentId to loaded.filePath)
                } else {
                    current.cachedAttachmentFiles
                }
                current.copy(
                    attachmentPreview = loaded,
                    cachedAttachmentFiles = updatedCache
                )
            }
        }
    }

    /**
     * Opens an in-app preview for a staged (pending) attachment before sending.
     */
    fun openPendingAttachmentPreview(pending: PendingAttachment) {
        val displayName = pending.filename.ifBlank { "待发送附件" }
        previewJob?.cancel()
        _uiState.update {
            it.copy(
                attachmentPreview = AttachmentPreviewState.Loading(
                    filename = displayName,
                    kind = pending.kind,
                    mimeType = pending.mimeType,
                    sizeBytes = pending.sizeBytes
                )
            )
        }
        previewJob = viewModelScope.launch {
            val loaded = repository.loadPendingAttachmentPreview(pending)
            _uiState.update { it.copy(attachmentPreview = loaded) }
        }
    }

    fun dismissAttachmentPreview() {
        previewJob?.cancel()
        previewJob = null
        _uiState.update { it.copy(attachmentPreview = null) }
    }

    /**
     * Resolves a tapped Markdown link safely on the client before routing:
     * - Safe external URLs (`http://`, `https://`, `mailto:`, `tel:`) invoke [onOpenExternalUrl].
     * - Authorized workspace file links (`file://` inside a whitelisted server project, or
     *   workspace-relative file paths) open [FileLinkPreviewSheet] via Bridge's authorized
     *   `GET /api/v1/projects/{projectId}/file?path=...` endpoint.
     * - Blocked paths (`.gemini`, `..`, NUL) and out-of-workspace file links are rejected
     *   fail-closed with a friendly toast and NEVER forwarded to Bridge or Android `LocalUriHandler`.
     */
    fun handleMarkdownLink(
        rawLink: String,
        overrideContextProjectId: String? = null,
        onOpenExternalUrl: (String) -> Unit
    ) {
        val state = _uiState.value
        val contextProjectId = overrideContextProjectId?.trim()?.ifBlank { null }
            ?: FileLinkResolver.resolveContextProjectId(
                activeSession = state.activeSession,
                effectiveDraftProjectId = state.effectiveDraftProjectId
            )

        when (val resolved = FileLinkResolver.resolve(rawLink, state.projects, contextProjectId)) {
            is FileLinkResolution.ExternalUrl -> onOpenExternalUrl(resolved.url)
            is FileLinkResolution.ProjectFile -> openFileLinkPreview(resolved)
            is FileLinkResolution.Blocked -> showSnackbarMessage(resolved.reason)
            is FileLinkResolution.OutsideWorkspace -> showSnackbarMessage(resolved.message)
            is FileLinkResolution.Unsupported -> showSnackbarMessage(resolved.message)
        }
    }

    /**
     * Fetches a whitelisted project file into the in-chat [FileLinkPreviewState] overlay without
     * switching tabs or disturbing ChatScreen's scroll state.
     */
    fun openFileLinkPreview(target: FileLinkResolution.ProjectFile) {
        if (!FileLinkResolver.isSafeRelativePath(target.relativePath)) {
            showSnackbarMessage("禁止访问受保护或不安全的文件路径")
            return
        }
        val serverId = _uiState.value.activeServerId
        if (serverId.isNullOrBlank()) {
            showSnackbarMessage("当前未连接服务器，无法远程查看文件")
            return
        }

        val initialState = FileLinkPreviewState(
            projectId = target.projectId,
            projectName = target.projectName,
            relativePath = target.relativePath,
            startLine = target.startLine,
            endLine = target.endLine,
            rawLink = target.rawLink,
            isLoading = true,
            file = null,
            error = null
        )

        fileLinkPreviewJob?.cancel()
        _uiState.update { it.copy(fileLinkPreview = initialState) }

        fileLinkPreviewJob = viewModelScope.launch {
            val result = repository.fetchProjectFile(serverId, target.projectId, target.relativePath)
            if (!isActive || _uiState.value.activeServerId != serverId) return@launch
            result.onSuccess { fileResp ->
                _uiState.update { current ->
                    val activePreview = current.fileLinkPreview
                    if (activePreview == null ||
                        activePreview.projectId != target.projectId ||
                        activePreview.relativePath != target.relativePath
                    ) {
                        current
                    } else {
                        current.copy(
                            fileLinkPreview = activePreview.copy(
                                isLoading = false,
                                file = fileResp,
                                error = null
                            )
                        )
                    }
                }
            }.onFailure { err ->
                val friendlyError = when {
                    err is BridgeApiException && err.errorCode == ApiErrorCode.PATH_OUT_OF_BOUNDS ->
                        "该路径超出工作区白名单范围，服务端已拒绝访问"
                    err is BridgeApiException &&
                        (err.errorCode == ApiErrorCode.NOT_FOUND || err.httpStatus == 404) ->
                        "远程工作区中未找到该文件（可能已移动或删除）"
                    err is BridgeApiException &&
                        (err.errorCode == ApiErrorCode.UNAUTHORIZED || err.httpStatus == 401) ->
                        "服务器认证已失效，请重新配对或检查访问令牌"
                    else -> err.message?.ifBlank { null } ?: "读取远程文件失败"
                }
                _uiState.update { current ->
                    val activePreview = current.fileLinkPreview
                    if (activePreview == null ||
                        activePreview.projectId != target.projectId ||
                        activePreview.relativePath != target.relativePath
                    ) {
                        current
                    } else {
                        current.copy(
                            fileLinkPreview = activePreview.copy(
                                isLoading = false,
                                file = null,
                                error = friendlyError
                            )
                        )
                    }
                }
            }
        }
    }

    fun retryFileLinkPreview() {
        val current = _uiState.value.fileLinkPreview ?: return
        openFileLinkPreview(
            FileLinkResolution.ProjectFile(
                projectId = current.projectId,
                projectName = current.projectName,
                relativePath = current.relativePath,
                startLine = current.startLine,
                endLine = current.endLine,
                rawLink = current.rawLink
            )
        )
    }

    fun dismissFileLinkPreview() {
        fileLinkPreviewJob?.cancel()
        fileLinkPreviewJob = null
        _uiState.update { it.copy(fileLinkPreview = null) }
    }

    fun createShareableUriForFile(filePath: String): Uri? =
        repository.createShareableUriForFile(filePath)

    fun ensureAttachmentThumbnailCached(attachment: AttachmentSummary) {
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val sessionId = state.activeSessionId ?: return
        if (!attachment.isImage || attachment.attachmentId.isBlank()) return
        if (!attachment.localPreviewUri.isNullOrBlank()) return
        if (state.cachedAttachmentFiles.containsKey(attachment.attachmentId)) return
        if (attachment.attachmentId in failedThumbnailIds) return
        if (!inFlightThumbnailIds.add(attachment.attachmentId)) return

        viewModelScope.launch {
            try {
                val cachedPath = repository.ensureCachedAttachmentFile(serverId, sessionId, attachment)
                if (!cachedPath.isNullOrBlank()) {
                    _uiState.update { current ->
                        current.copy(
                            cachedAttachmentFiles = current.cachedAttachmentFiles + (attachment.attachmentId to cachedPath)
                        )
                    }
                } else {
                    failedThumbnailIds.add(attachment.attachmentId)
                }
            } finally {
                inFlightThumbnailIds.remove(attachment.attachmentId)
            }
        }
    }

    private fun prefetchRemoteImageThumbnails(
        serverId: String,
        sessionId: String,
        items: List<ChatItem>
    ) {
        val existing = _uiState.value.cachedAttachmentFiles
        for (item in items) {
            if (item !is ChatItem.UserMessage) continue
            for (att in item.attachments) {
                if (!att.isImage || att.attachmentId.isBlank()) continue
                if (!att.localPreviewUri.isNullOrBlank()) continue
                if (existing.containsKey(att.attachmentId)) continue
                if (att.attachmentId in failedThumbnailIds) continue
                if (!inFlightThumbnailIds.add(att.attachmentId)) continue

                viewModelScope.launch {
                    try {
                        val path = repository.ensureCachedAttachmentFile(serverId, sessionId, att)
                        if (!path.isNullOrBlank()) {
                            _uiState.update { current ->
                                current.copy(
                                    cachedAttachmentFiles = current.cachedAttachmentFiles + (att.attachmentId to path)
                                )
                            }
                        } else {
                            failedThumbnailIds.add(att.attachmentId)
                        }
                    } finally {
                        inFlightThumbnailIds.remove(att.attachmentId)
                    }
                }
            }
        }
    }

    fun sendPrompt() {
        sendPrompt(_uiState.value.composerText, mode = PromptMode.AUTO)
    }

    /**
     * Submits a prompt (supporting both idle turns and mid-run interjection modes:
     * `"auto"`, `"steer"`, `"queue"`, `"interrupt"`). Accepts explicit text so the composer
     * can keep local TextField state without recomposing the entire screen on every keystroke.
     */
    fun sendPrompt(text: String, mode: String = PromptMode.AUTO) {
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val cleanText = text.trim()
        val attachments = state.stagedAttachments

        // Intercept `/btw <question>` BEFORE checking `attachments.isEmpty()` so attaching media
        // cannot silently bypass side-question handling and send `/btw` into the main chat turn.
        val btwQuestion = SlashCommandMatcher.parseBtwQuestion(cleanText)
        if (btwQuestion != null) {
            val originKey = sessionDraftKey(serverId, state.activeSessionId)
            when {
                attachments.isNotEmpty() -> restoreRejectedSlashInput(
                    targetKey = originKey,
                    text = text,
                    snackbarMessage = "侧边提问 /btw 暂不支持附件"
                )
                btwQuestion.isBlank() -> restoreRejectedSlashInput(
                    targetKey = originKey,
                    text = text,
                    snackbarMessage = "请输入侧边提问内容，例如：/btw 这段代码做什么？"
                )
                state.activeSessionId.isNullOrBlank() -> restoreRejectedSlashInput(
                    targetKey = originKey,
                    text = text,
                    snackbarMessage = "请先在已有会话中使用 /btw 侧边提问"
                )
                else -> askSessionBtw(btwQuestion)
            }
            return
        }

        if (cleanText.isBlank() && attachments.isEmpty()) return

        val isDraftSend = state.activeSessionId == null
        // Guard lazy-draft submission against rapid double-tap spawning duplicate sessions while
        // preserving active-session steering/queuing behavior.
        if (isDraftSend && state.isSendingPrompt) return

        val pendingDraftMode = if (isDraftSend) state.draftMode?.trim()?.ifBlank { null } else null
        val pendingDraftAutoApproveAll = if (isDraftSend) state.draftAutoApproveAll else false

        clearFileMention()
        cancelDraftPrewarm()
        val prevExplicitDraftMode = inExplicitDraftMode
        val originDraftKey = sessionDraftKey(serverId, state.activeSessionId)
        val draftPromptToken = if (isDraftSend) {
            inExplicitDraftMode = true
            ++pendingDraftPromptToken
        } else {
            null
        }
        _uiState.update {
            it.copy(
                isSendingPrompt = true,
                pendingDraftPromptText = if (isDraftSend) {
                    cleanText.ifBlank { null }
                } else {
                    it.pendingDraftPromptText
                }
            )
        }

        viewModelScope.launch {
            var targetDraftKey = originDraftKey
            try {
                val sessionId = state.activeSessionId ?: run {
                    val targetProjectId = state.effectiveDraftProjectId.takeUnless {
                        it == PROJECT_FILTER_NONE
                    }
                    val createRes = if (state.draftWorktreePath.isNullOrBlank()) {
                        repository.createSession(
                            serverId = serverId,
                            projectId = targetProjectId,
                            sandbox = false,
                            title = null
                        )
                    } else {
                        repository.createSession(
                            serverId = serverId,
                            projectId = targetProjectId,
                            sandbox = false,
                            title = null,
                            worktreePath = state.draftWorktreePath.trim()
                        )
                    }
                    if (createRes.isFailure) {
                        if (_uiState.value.activeSessionId == null) {
                            inExplicitDraftMode = prevExplicitDraftMode
                        }
                        val errMsg = createRes.exceptionOrNull()?.message ?: "请稍后重试"
                        restoreDraftFailure(
                            targetKey = originDraftKey,
                            text = cleanText,
                            attachments = attachments,
                            snackbarMessage = "自动创建会话失败：$errMsg"
                        )
                        return@launch
                    }
                    val created = createRes.getOrThrow()
                    originDraftKey?.let { removeDraftForKey(it) }
                    targetDraftKey = sessionDraftKey(serverId, created.sessionId)
                    if (currentDraftKey() == originDraftKey) {
                        inExplicitDraftMode = false
                        repository.markDraftConfigManuallySelected(serverId, false)
                        _uiState.update {
                            it.copy(
                                activeSessionId = created.sessionId,
                                parentSessionBreadcrumb = null,
                                selectedTab = WorkspaceTab.CHAT,
                                draftProjectId = null,
                                draftWorktreePath = null,
                                gitWorktreeOverridePath = null,
                                draftMode = null,
                                draftAutoApproveAll = false,
                                draftModelManuallySelected = false,
                                lastProjectByServer = it.lastProjectByServer + (
                                    serverId to created.projectId.ifBlank { PROJECT_FILTER_NONE }
                                    ),
                                diffFiles = emptyList(),
                                rawUnifiedDiff = "",
                                treeEntries = emptyList(),
                                openedFile = null,
                                gitStatus = null,
                                gitLog = emptyList()
                            )
                        }
                        bindActiveSession(serverId, created.sessionId, skipActivate = true)
                    }
                    applyDraftModeToCreatedSession(
                        serverId = serverId,
                        sessionId = created.sessionId,
                        draftMode = pendingDraftMode,
                        draftAutoApproveAll = pendingDraftAutoApproveAll
                    )
                    created.sessionId
                }

                val currentActiveSession = _uiState.value.sessions.firstOrNull { it.sessionId == sessionId }
                if (currentActiveSession != null && _uiState.value.parentSessionBreadcrumb == null) {
                    _uiState.update {
                        it.copy(
                            lastProjectByServer = it.lastProjectByServer + (
                                serverId to currentActiveSession.projectId.ifBlank { PROJECT_FILTER_NONE }
                                )
                        )
                    }
                }
                val uploadedIds = mutableListOf<String>()
                val uploadedSummaries = mutableListOf<AttachmentSummary>()

                for (att in attachments) {
                    val existingUpload = att.uploadedResult
                    if (existingUpload != null) {
                        uploadedIds.add(existingUpload.attachmentId)
                        uploadedSummaries.add(
                            AttachmentSummary(
                                attachmentId = existingUpload.attachmentId,
                                kind = existingUpload.kind,
                                filename = existingUpload.filename.ifBlank { att.filename },
                                mimeType = existingUpload.mimeType.ifBlank { att.mimeType },
                                size = existingUpload.size.takeIf { it > 0L } ?: att.sizeBytes,
                                localPreviewUri = att.uriString
                            )
                        )
                        continue
                    }
                    updateAttachmentState(att.localId, AttachmentUploadState.UPLOADING, targetKey = targetDraftKey)
                    val uploadRes = repository.uploadAttachment(serverId, sessionId, att)
                    if (uploadRes.isFailure) {
                        val msg = uploadRes.exceptionOrNull()?.message ?: "上传失败"
                        updateAttachmentState(att.localId, AttachmentUploadState.FAILED, error = msg, targetKey = targetDraftKey)
                        restoreDraftFailure(
                            targetKey = targetDraftKey,
                            text = cleanText,
                            attachments = attachments,
                            snackbarMessage = "附件 ${att.filename} 上传失败：$msg"
                        )
                        return@launch
                    }
                    val result = uploadRes.getOrThrow()
                    uploadedIds.add(result.attachmentId)
                    uploadedSummaries.add(
                        AttachmentSummary(
                            attachmentId = result.attachmentId,
                            kind = result.kind,
                            filename = result.filename.ifBlank { att.filename },
                            mimeType = result.mimeType.ifBlank { att.mimeType },
                            size = result.size.takeIf { it > 0L } ?: att.sizeBytes,
                            localPreviewUri = att.uriString
                        )
                    )
                    if (targetDraftKey == null || currentDraftKey() == targetDraftKey) {
                        _uiState.update { s ->
                            s.copy(
                                stagedAttachments = s.stagedAttachments.map {
                                    if (it.localId == att.localId) {
                                        it.copy(
                                            uploadState = AttachmentUploadState.UPLOADED,
                                            uploadedResult = result,
                                            errorMessage = null
                                        )
                                    } else {
                                        it
                                    }
                                }
                            )
                        }
                    }
                }

                targetDraftKey?.let { removeDraftForKey(it) }
                if (targetDraftKey == null || currentDraftKey() == targetDraftKey) {
                    _uiState.update {
                        it.copy(
                            composerText = "",
                            stagedAttachments = emptyList()
                        )
                    }
                }

                repository.sendPrompt(
                    serverId = serverId,
                    sessionId = sessionId,
                    text = cleanText,
                    attachmentIds = uploadedIds,
                    mode = mode,
                    attachments = uploadedSummaries
                ).onSuccess { resp ->
                    val hint = when {
                        resp.queued -> "已加入插话队列（第 ${resp.position.coerceAtLeast(1)} 位）"
                        mode == PromptMode.INTERRUPT -> "已打断当前生成并发送新指令"
                        else -> null
                    }
                    _uiState.update {
                        it.copy(
                            isSendingPrompt = if (targetDraftKey == null || currentDraftKey() == targetDraftKey) {
                                false
                            } else {
                                it.isSendingPrompt
                            },
                            snackbarMessage = hint ?: it.snackbarMessage
                        )
                    }
                }.onFailure { err ->
                    restoreDraftFailure(
                        targetKey = targetDraftKey,
                        text = cleanText,
                        attachments = attachments,
                        snackbarMessage = "发送失败：${err.message}"
                    )
                }
            } finally {
                if (draftPromptToken != null) {
                    clearPendingDraftPrompt(draftPromptToken)
                    if (pendingDraftPromptToken == draftPromptToken && _uiState.value.isSendingPrompt) {
                        _uiState.update { it.copy(isSendingPrompt = false) }
                    }
                }
            }
        }
    }

    /**
     * Cancels the currently running turn and immediately sends [text] as the next prompt.
     */
    fun interruptAndSend(text: String) {
        sendPrompt(text = text, mode = PromptMode.INTERRUPT)
    }

    /**
     * Cancels a queued mid-run interjection prompt by [queueId].
     */
    fun cancelQueuedPrompt(queueId: String) {
        val serverId = _uiState.value.activeServerId ?: return
        val sessionId = _uiState.value.activeSessionId ?: return
        viewModelScope.launch {
            repository.cancelQueuedPrompt(serverId, sessionId, queueId)
                .onSuccess {
                    _uiState.update { it.copy(snackbarMessage = "已取消排队插话") }
                }
                .onFailure { err ->
                    _uiState.update { it.copy(snackbarMessage = "取消排队失败：${err.message}") }
                }
        }
    }

    /**
     * Immediately dispatches a queued prompt via `POST /api/v1/sessions/{id}/queue/{queue_id}/send`,
     * gracefully falling back to cancel + interrupt send on older bridges returning 404.
     */
    fun sendQueuedPromptNow(queueId: String) {
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val sessionId = state.activeSessionId ?: return
        val queuedItem = state.queuedPrompts.firstOrNull { it.queueId == queueId }
        viewModelScope.launch {
            repository.sendQueuedPromptNow(serverId, sessionId, queueId)
                .onSuccess {
                    _uiState.update { it.copy(snackbarMessage = "已立即发送排队指令") }
                }
                .onFailure { err ->
                    val isNotFound = err is BridgeApiException && err.httpStatus == 404
                    if (isNotFound && queuedItem != null) {
                        interruptAndSendQueuedPrompt(queuedItem)
                    } else {
                        _uiState.update { it.copy(snackbarMessage = "立即发送失败：${err.message}") }
                    }
                }
        }
    }

    /**
     * Promotes a queued interjection immediately: cancels it from queue and dispatches via `mode = "interrupt"`.
     */
    fun interruptAndSendQueuedPrompt(item: QueuedPromptItem) {
        val serverId = _uiState.value.activeServerId ?: return
        val sessionId = _uiState.value.activeSessionId ?: return
        viewModelScope.launch {
            repository.cancelQueuedPrompt(serverId, sessionId, item.queueId)
            repository.sendPrompt(
                serverId = serverId,
                sessionId = sessionId,
                text = item.text,
                attachmentIds = item.attachments.mapNotNull { it.attachmentId.ifBlank { null } },
                mode = PromptMode.INTERRUPT,
                attachments = item.attachments
            ).onFailure { err ->
                _uiState.update { it.copy(snackbarMessage = "立即打断发送失败：${err.message}") }
            }
        }
    }

    /**
     * Manually refreshes subagent tracker, Swarm board, and queued interjections for the active session.
     */
    fun refreshSessionActivity() {
        val serverId = _uiState.value.activeServerId ?: return
        val sessionId = _uiState.value.activeSessionId ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingActivity = true) }
            repository.refreshSessionActivity(serverId, sessionId)
            _uiState.update { it.copy(isLoadingActivity = false) }
        }
    }

    private fun sessionDraftKey(serverId: String?, sessionId: String?): String? {
        val cleanServer = serverId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val cleanSession = sessionId?.trim()?.takeIf { it.isNotEmpty() } ?: "__draft__"
        return "$cleanServer::$cleanSession"
    }

    private fun currentDraftKey(): String? =
        sessionDraftKey(_uiState.value.activeServerId, _uiState.value.activeSessionId)

    private fun persistDraftForKey(key: String, draft: SessionDraft) {
        val serverPrefix = key.substringBefore("::") + "::"
        if (draft.composerText.isEmpty() && draft.stagedAttachments.isEmpty()) {
            clearedDraftKeys.add(key)
            draftsBySessionKey.remove(key)
        } else {
            removedDraftServerPrefixes.remove(serverPrefix)
            if (draft.composerText.isEmpty()) {
                clearedDraftKeys.add(key)
            } else {
                clearedDraftKeys.remove(key)
            }
            draftsBySessionKey[key] = draft
        }
        if (draftStore != null) {
            if (draft.composerText.isEmpty()) {
                draftStore.remove(key)
            } else {
                draftStore.put(key, draft.composerText)
            }
            scheduleDraftFlush()
        }
    }

    private fun removeDraftForKey(key: String) {
        clearedDraftKeys.add(key)
        draftsBySessionKey.remove(key)
        if (draftStore != null) {
            draftStore.remove(key)
            flushDraftStoreNow()
        }
    }

    private fun scheduleDraftFlush() {
        val store = draftStore ?: return
        draftPersistJob?.cancel()
        draftPersistJob = viewModelScope.launch {
            delay(DRAFT_PERSIST_DEBOUNCE_MS)
            withContext(draftIoDispatcher) { store.flush() }
        }
    }

    private fun flushDraftStoreNow() {
        val store = draftStore ?: return
        draftPersistJob?.cancel()
        draftPersistJob = viewModelScope.launch {
            withContext(draftIoDispatcher) { store.flush() }
        }
    }

    private fun switchDraftScope(fromKey: String?, toKey: String?, clearFrom: Boolean = false) {
        if (fromKey != null) {
            if (clearFrom) {
                removeDraftForKey(fromKey)
            } else if (fromKey != toKey) {
                val cur = _uiState.value
                val effectiveText = cur.composerText.ifEmpty {
                    draftsBySessionKey[fromKey]?.composerText.orEmpty()
                }
                persistDraftForKey(
                    fromKey,
                    SessionDraft(
                        composerText = effectiveText,
                        stagedAttachments = cur.stagedAttachments
                    )
                )
            }
        }
        if (fromKey != toKey) {
            val restored = toKey?.let { draftsBySessionKey[it] } ?: SessionDraft()
            _uiState.update {
                it.copy(
                    composerText = restored.composerText,
                    stagedAttachments = restored.stagedAttachments,
                    isSendingPrompt = false
                )
            }
        }
    }

    private fun restoreRejectedSlashInput(
        targetKey: String?,
        text: String,
        snackbarMessage: String
    ) {
        if (text.isBlank()) {
            _uiState.update { it.copy(snackbarMessage = snackbarMessage) }
            return
        }
        if (targetKey == null || currentDraftKey() == targetKey) {
            _uiState.update {
                it.copy(
                    composerText = text,
                    snackbarMessage = snackbarMessage
                )
            }
        } else {
            val existing = draftsBySessionKey[targetKey] ?: SessionDraft()
            persistDraftForKey(
                targetKey,
                SessionDraft(
                    composerText = existing.composerText.ifBlank { text },
                    stagedAttachments = existing.stagedAttachments
                )
            )
            _uiState.update { it.copy(snackbarMessage = snackbarMessage) }
        }
    }

    private fun restoreDraftFailure(
        targetKey: String?,
        text: String,
        attachments: List<PendingAttachment>,
        snackbarMessage: String
    ) {
        if (targetKey == null || currentDraftKey() == targetKey) {
            _uiState.update {
                it.copy(
                    isSendingPrompt = false,
                    composerText = it.composerText.ifBlank { text },
                    stagedAttachments = it.stagedAttachments.ifEmpty { attachments },
                    snackbarMessage = snackbarMessage
                )
            }
        } else {
            val existing = draftsBySessionKey[targetKey] ?: SessionDraft()
            persistDraftForKey(
                targetKey,
                SessionDraft(
                    composerText = existing.composerText.ifBlank { text },
                    stagedAttachments = existing.stagedAttachments.ifEmpty { attachments }
                )
            )
            _uiState.update { it.copy(snackbarMessage = snackbarMessage) }
        }
    }

    private fun updateAttachmentState(
        localId: String,
        newState: AttachmentUploadState,
        error: String? = null,
        targetKey: String? = currentDraftKey()
    ) {
        if (targetKey == null || currentDraftKey() == targetKey) {
            _uiState.update { s ->
                s.copy(
                    stagedAttachments = s.stagedAttachments.map {
                        if (it.localId == localId) {
                            it.copy(uploadState = newState, errorMessage = error)
                        } else {
                            it
                        }
                    }
                )
            }
        } else {
            val existing = draftsBySessionKey[targetKey] ?: return
            persistDraftForKey(
                targetKey,
                existing.copy(
                    stagedAttachments = existing.stagedAttachments.map {
                        if (it.localId == localId) {
                            it.copy(uploadState = newState, errorMessage = error)
                        } else {
                            it
                        }
                    }
                )
            )
        }
    }

    fun cancelActiveTurn(restoreDraftIfEmpty: Boolean = false) {
        val serverId = _uiState.value.activeServerId ?: return
        val sessionId = _uiState.value.activeSessionId ?: return
        val originKey = sessionDraftKey(serverId, sessionId)
        viewModelScope.launch {
            repository.cancelTurn(serverId, sessionId)
                .onSuccess { resp ->
                    if (restoreDraftIfEmpty && resp.lastUserMessage.isNotBlank()) {
                        if (originKey == null || currentDraftKey() == originKey) {
                            _uiState.update { state ->
                                state.copy(
                                    composerText = state.composerText.ifBlank { resp.lastUserMessage },
                                    snackbarMessage = "已停止并撤回上一条输入"
                                )
                            }
                        } else {
                            val existing = draftsBySessionKey[originKey] ?: SessionDraft()
                            persistDraftForKey(
                                originKey,
                                existing.copy(composerText = existing.composerText.ifBlank { resp.lastUserMessage })
                            )
                        }
                    }
                }
                .onFailure { err ->
                    _uiState.update { it.copy(snackbarMessage = "中断生成失败：${err.message}") }
                }
        }
    }

    // -------------------------------------------------------------------------
    // Stage 2: Message Rewind / Edit, Conversation Branching & `/btw` Side-Question
    // -------------------------------------------------------------------------

    /**
     * Rewinds the active session strictly before [targetSeq].
     * - When [editText] is null/blank: restores the rewound message text into `composerText`.
     * - When [editText] is non-blank: immediately re-submits [editText] on the rewound context.
     */
    fun rewindSession(targetSeq: Long, editText: String? = null) {
        val serverId = _uiState.value.activeServerId ?: return
        val sessionId = _uiState.value.activeSessionId ?: return
        if (targetSeq <= 0L) return
        val cleanEdit = editText?.trim()?.ifBlank { null }
        val originKey = sessionDraftKey(serverId, sessionId)
        viewModelScope.launch {
            _uiState.update { it.copy(isMutatingSessionBranch = true) }
            repository.rewindSession(
                serverId = serverId,
                sessionId = sessionId,
                targetSeq = targetSeq,
                editText = cleanEdit
            ).onSuccess { resp ->
                val msg = if (cleanEdit != null) "已修改并重新发送" else "已回退到该消息并恢复到输入框"
                if (cleanEdit == null && resp.restoredText.isNotBlank() && originKey != null && currentDraftKey() != originKey) {
                    val existing = draftsBySessionKey[originKey] ?: SessionDraft()
                    persistDraftForKey(originKey, existing.copy(composerText = resp.restoredText))
                    _uiState.update { it.copy(isMutatingSessionBranch = false, snackbarMessage = msg) }
                } else {
                    _uiState.update { state ->
                        val restored = if (cleanEdit == null && resp.restoredText.isNotBlank()) {
                            resp.restoredText
                        } else {
                            state.composerText
                        }
                        state.copy(
                            isMutatingSessionBranch = false,
                            composerText = restored,
                            snackbarMessage = msg
                        )
                    }
                }
            }.onFailure { err ->
                val isNotFound = err is BridgeApiException && err.httpStatus == 404
                _uiState.update {
                    it.copy(
                        isMutatingSessionBranch = false,
                        snackbarMessage = if (isNotFound) {
                            "当前 Bridge 版本暂不支持消息回退，请升级 agy-bridge"
                        } else {
                            "消息回退失败：${err.message}"
                        }
                    )
                }
            }
        }
    }

    /**
     * Forks the active session up to [upToSeq] (inclusive; null = full session) into a new branch
     * session and immediately switches into it.
     */
    fun forkSession(
        upToSeq: Long? = null,
        title: String? = null,
        branchLabel: String? = null
    ) {
        val serverId = _uiState.value.activeServerId ?: return
        val sessionId = _uiState.value.activeSessionId ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isMutatingSessionBranch = true) }
            repository.forkSession(
                serverId = serverId,
                sessionId = sessionId,
                upToSeq = upToSeq,
                title = title,
                branchLabel = branchLabel
            ).onSuccess { resp ->
                inExplicitDraftMode = false
                val forked = resp.session
                switchDraftScope(
                    fromKey = currentDraftKey(),
                    toKey = sessionDraftKey(serverId, forked.sessionId)
                )
                _uiState.update { state ->
                    state.copy(
                        isMutatingSessionBranch = false,
                        activeSessionId = forked.sessionId,
                        parentSessionBreadcrumb = null,
                        selectedTab = WorkspaceTab.CHAT,
                        openedFile = null,
                        snackbarMessage = "已创建分支：${forked.displayTitle}"
                    )
                }
                bindActiveSession(serverId, forked.sessionId)
            }.onFailure { err ->
                val isNotFound = err is BridgeApiException && err.httpStatus == 404
                _uiState.update {
                    it.copy(
                        isMutatingSessionBranch = false,
                        snackbarMessage = if (isNotFound) {
                            "当前 Bridge 版本暂不支持会话分支，请升级 agy-bridge"
                        } else {
                            "创建分支失败：${err.message}"
                        }
                    )
                }
            }
        }
    }

    fun refreshSessionBranches() {
        val serverId = _uiState.value.activeServerId ?: return
        val sessionId = _uiState.value.activeSessionId ?: return
        branchesJob?.cancel()
        branchesJob = viewModelScope.launch {
            loadSessionBranchesInternal(serverId, sessionId)
        }
    }

    private suspend fun loadSessionBranchesInternal(serverId: String, sessionId: String) {
        _uiState.update { it.copy(isLoadingBranches = true) }
        repository.listSessionBranches(serverId, sessionId)
            .onSuccess { resp ->
                if (_uiState.value.activeServerId == serverId && _uiState.value.activeSessionId == sessionId) {
                    _uiState.update {
                        it.copy(
                            sessionBranches = resp.branches,
                            rootBranchSessionId = resp.rootSessionId,
                            isLoadingBranches = false
                        )
                    }
                }
            }
            .onFailure {
                if (_uiState.value.activeServerId == serverId && _uiState.value.activeSessionId == sessionId) {
                    _uiState.update { it.copy(isLoadingBranches = false) }
                }
            }
    }

    /**
     * Runs an ephemeral `/btw` side-question against the active session without interrupting
     * an ongoing turn or mutating the session's persisted timeline.
     */
    fun askSessionBtw(question: String) {
        val cleanQuestion = question.trim()
        if (cleanQuestion.isBlank()) return
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val sessionId = state.activeSessionId
        if (sessionId.isNullOrBlank()) {
            restoreRejectedSlashInput(
                targetKey = sessionDraftKey(serverId, null),
                text = "/btw $cleanQuestion",
                snackbarMessage = "请先在已有会话中使用 /btw 侧边提问"
            )
            return
        }
        btwJob?.cancel()
        _uiState.update {
            it.copy(
                btwCard = BtwCardState(
                    question = cleanQuestion,
                    isLoading = true
                )
            )
        }
        btwJob = viewModelScope.launch {
            repository.askSessionBtw(serverId, sessionId, cleanQuestion)
                .onSuccess { resp ->
                    if (!isActive) return@launch
                    _uiState.update { current ->
                        current.copy(
                            btwCard = BtwCardState(
                                question = resp.question.ifBlank { cleanQuestion },
                                answer = resp.answer.ifBlank { "（无回复内容）" },
                                isLoading = false,
                                durationMs = resp.durationMs
                            )
                        )
                    }
                }
                .onFailure { err ->
                    if (!isActive) return@launch
                    val isNotFound = err is BridgeApiException && err.httpStatus == 404
                    val msg = if (isNotFound) {
                        "当前 Bridge 版本暂不支持 /btw 侧边提问，请升级 agy-bridge"
                    } else {
                        err.message ?: "侧边提问失败"
                    }
                    _uiState.update { current ->
                        current.copy(
                            btwCard = BtwCardState(
                                question = cleanQuestion,
                                isLoading = false,
                                error = msg
                            )
                        )
                    }
                }
        }
    }

    fun dismissBtwCard() {
        btwJob?.cancel()
        btwJob = null
        _uiState.update { it.copy(btwCard = null) }
    }

    fun promoteBtwToMainChat() {
        val card = _uiState.value.btwCard ?: return
        val question = card.question.trim()
        dismissBtwCard()
        if (question.isNotBlank()) {
            sendPrompt(text = question, mode = PromptMode.AUTO)
        }
    }

    /**
     * Triggers `/compact` on the active session when idle so the user can free context window space.
     */
    fun compactActiveSession() {
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val sessionId = state.activeSessionId ?: return
        val isRunning = state.activeSession?.parsedStatus == com.agymobile.model.SessionStatus.RUNNING
        if (isRunning || state.isSendingPrompt) {
            _uiState.update { it.copy(snackbarMessage = "当前会话正在运行中，请等待完成后再压缩上下文") }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isSendingPrompt = true) }
            repository.sendPrompt(
                serverId = serverId,
                sessionId = sessionId,
                text = "/compact",
                attachmentIds = emptyList()
            ).onSuccess {
                _uiState.update {
                    it.copy(
                        isSendingPrompt = false,
                        snackbarMessage = "已发送上下文压缩指令 (/compact)"
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isSendingPrompt = false,
                        snackbarMessage = "发送 /compact 失败：${err.message}"
                    )
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Graded Permission Approval
    // -------------------------------------------------------------------------

    fun openPermissionSheet(permission: PendingPermission) {
        if (_uiState.value.activeServerId != permission.serverId) {
            selectServer(permission.serverId)
        } else {
            viewModelScope.launch {
                repository.markServerConnected(permission.serverId)
            }
        }
        if (permission.sessionId.isNotBlank() && _uiState.value.activeSessionId != permission.sessionId) {
            _uiState.update { it.copy(activeSessionId = permission.sessionId, selectedTab = WorkspaceTab.CHAT) }
            bindActiveSession(permission.serverId, permission.sessionId)
        }
        _uiState.update { it.copy(activePermissionSheet = permission) }
    }

    fun openPermissionById(reqId: String, serverId: String? = null, sessionId: String? = null) {
        openPermissionJob?.cancel()
        openPermissionJob = null
        val requestedServerId = serverId?.trim()?.ifBlank { null }
        val existing = _uiState.value.allPendingPermissions.firstOrNull {
            it.reqId == reqId && (requestedServerId == null || it.serverId == requestedServerId)
        }
        if (existing != null) {
            openPermissionSheet(existing)
            return
        }
        openPermissionJob = viewModelScope.launch {
            val targetServer = requestedServerId ?: _uiState.value.activeServerId
            if (requestedServerId != null) {
                selectServer(requestedServerId)
                repository.markServerConnected(requestedServerId)
                repository.refreshServer(requestedServerId)
            } else if (targetServer != null) {
                repository.refreshServer(targetServer)
            }
            if (!isActive) return@launch
            if (targetServer != null && _uiState.value.activeServerId != targetServer) {
                return@launch
            }
            val refreshed = repository.allPendingPermissions.value.firstOrNull {
                it.reqId == reqId && (requestedServerId == null || it.serverId == requestedServerId)
            }
            if (refreshed != null) {
                openPermissionSheet(refreshed)
            } else if (!sessionId.isNullOrBlank() && targetServer != null) {
                openSession(serverId = targetServer, sessionId = sessionId)
                _uiState.update { it.copy(snackbarMessage = "该审批请求已处理或已取消") }
            }
        }
    }

    fun jumpToFirstPendingPermission() {
        val first = _uiState.value.allPendingPermissions.firstOrNull() ?: return
        openPermissionSheet(first)
    }

    fun dismissPermissionSheet() {
        _uiState.update { it.copy(activePermissionSheet = null) }
    }

    fun respondPermission(reqId: String, optionId: String) {
        val perm = _uiState.value.allPendingPermissions.firstOrNull { it.reqId == reqId }
            ?: _uiState.value.activePermissionSheet?.takeIf { it.reqId == reqId }
            ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(respondingPermissionIds = it.respondingPermissionIds + reqId) }
            repository.respondPermission(
                serverId = perm.serverId,
                reqId = reqId,
                optionId = optionId,
                source = "app"
            ).onSuccess {
                _uiState.update { state ->
                    state.copy(
                        respondingPermissionIds = state.respondingPermissionIds - reqId,
                        activePermissionSheet = state.activePermissionSheet?.takeUnless { it.reqId == reqId },
                        snackbarMessage = "审批决定已提交"
                    )
                }
            }.onFailure { err ->
                _uiState.update { state ->
                    state.copy(
                        respondingPermissionIds = state.respondingPermissionIds - reqId,
                        snackbarMessage = "提交审批失败：${err.message}"
                    )
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Diff Tab
    // -------------------------------------------------------------------------

    fun loadDiff(path: String? = null, staged: Boolean = _uiState.value.diffStaged) {
        val serverId = _uiState.value.activeServerId ?: return
        val projectId = _uiState.value.activeProject?.id
        val worktreePath = _uiState.value.activeSessionWorktreePath
        if (projectId == null) {
            _uiState.update {
                it.copy(
                    isLoadingDiff = false,
                    diffFiles = emptyList(),
                    rawUnifiedDiff = "",
                    selectedDiffFilePath = null,
                    diffError = null
                )
            }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingDiff = true, diffError = null, diffStaged = staged) }
            repository.fetchGitDiff(serverId, projectId, path, staged, worktreePath)
                .onSuccess { resp ->
                    val parsed = resp.parsedFiles()
                    _uiState.update { state ->
                        val nextSelected = path
                            ?: state.selectedDiffFilePath?.takeIf { p -> parsed.any { it.path == p } }
                            ?: parsed.firstOrNull()?.path
                        state.copy(
                            isLoadingDiff = false,
                            rawUnifiedDiff = resp.unifiedDiff,
                            diffFiles = parsed,
                            selectedDiffFilePath = nextSelected
                        )
                    }
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(
                            isLoadingDiff = false,
                            diffError = err.message ?: "加载 Diff 失败"
                        )
                    }
                }
        }
    }

    fun selectDiffFile(path: String?) {
        _uiState.update { it.copy(selectedDiffFilePath = path) }
    }

    fun toggleDiffStaged(staged: Boolean) {
        loadDiff(path = null, staged = staged)
    }

    // -------------------------------------------------------------------------
    // Files & Git Tab
    // -------------------------------------------------------------------------

    fun loadTree(path: String = "") {
        val serverId = _uiState.value.activeServerId ?: return
        val projectId = _uiState.value.activeProject?.id
        if (projectId == null) {
            _uiState.update {
                it.copy(
                    isLoadingTree = false,
                    currentTreePath = "",
                    treeEntries = emptyList(),
                    openedFile = null,
                    filesError = null
                )
            }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingTree = true, filesError = null) }
            repository.fetchProjectTree(serverId, projectId, path)
                .onSuccess { resp ->
                    _uiState.update {
                        it.copy(
                            isLoadingTree = false,
                            currentTreePath = resp.path,
                            treeEntries = resp.entries.sortedWith(
                                compareByDescending<com.agymobile.model.FileTreeEntry> { e -> e.isDir }
                                    .thenBy { e -> e.name.lowercase() }
                            )
                        )
                    }
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(isLoadingTree = false, filesError = err.message ?: "加载目录失败")
                    }
                }
        }
    }

    fun openFile(path: String) {
        val serverId = _uiState.value.activeServerId ?: return
        val projectId = _uiState.value.activeProject?.id ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingFile = true, filesError = null) }
            repository.fetchProjectFile(serverId, projectId, path)
                .onSuccess { fileResp ->
                    _uiState.update { it.copy(isLoadingFile = false, openedFile = fileResp) }
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(isLoadingFile = false, filesError = err.message ?: "读取文件失败")
                    }
                }
        }
    }

    fun closeOpenedFile() {
        _uiState.update { it.copy(openedFile = null) }
    }

    private fun cancelWave3Jobs() {
        commitDiffJob?.cancel()
        commitDiffJob = null
        gitBranchesJob?.cancel()
        gitBranchesJob = null
        gitCheckoutJob?.cancel()
        gitCheckoutJob = null
        checkpointsJob?.cancel()
        checkpointsJob = null
        checkpointDiffJob?.cancel()
        checkpointDiffJob = null
        restoreCheckpointJob?.cancel()
        restoreCheckpointJob = null
    }

    fun loadGitOverview() {
        val serverId = _uiState.value.activeServerId ?: return
        val projectId = _uiState.value.activeProject?.id
        val worktreePath = _uiState.value.activeSessionWorktreePath
        if (projectId == null) {
            _uiState.update {
                it.copy(
                    isLoadingGit = false,
                    gitStatus = null,
                    gitLog = emptyList(),
                    filesError = null
                )
            }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingGit = true, filesError = null) }
            val statusRes = repository.fetchGitStatus(serverId, projectId, worktreePath)
            val logRes = repository.fetchGitLog(serverId, projectId, limit = 30, worktreePath = worktreePath)
            _uiState.update { state ->
                state.copy(
                    isLoadingGit = false,
                    gitStatus = statusRes.getOrNull() ?: state.gitStatus,
                    gitLog = logRes.getOrNull()?.entries ?: state.gitLog,
                    filesError = statusRes.exceptionOrNull()?.message ?: logRes.exceptionOrNull()?.message
                )
            }
            if (!_uiState.value.gitBranchesUnsupported) {
                loadGitBranchesInternal(serverId, projectId, worktreePath)
            }
        }
    }

    fun inspectGitCommit(hash: String, shortHash: String = hash.take(7)) {
        val cleanHash = hash.trim()
        if (cleanHash.isEmpty()) return
        val serverId = _uiState.value.activeServerId ?: return
        val projectId = _uiState.value.activeProject?.id ?: return
        val worktreePath = _uiState.value.activeSessionWorktreePath
        commitDiffJob?.cancel()
        _uiState.update {
            it.copy(
                commitDiffSheet = CommitDiffSheetState(
                    hash = cleanHash,
                    shortHash = shortHash.ifBlank { cleanHash.take(7) },
                    isLoading = true
                )
            )
        }
        commitDiffJob = viewModelScope.launch {
            repository.fetchGitShow(serverId, projectId, cleanHash, worktreePath)
                .onSuccess { opt ->
                    if (!isActive || _uiState.value.activeServerId != serverId) return@onSuccess
                    when (opt) {
                        is BridgeOptionalResult.Success -> _uiState.update { state ->
                            state.copy(
                                commitDiffSheet = CommitDiffSheetState(
                                    hash = cleanHash,
                                    shortHash = opt.data.effectiveShortHash.ifBlank { shortHash },
                                    isLoading = false,
                                    data = opt.data
                                )
                            )
                        }
                        is BridgeOptionalResult.Unsupported -> _uiState.update { state ->
                            state.copy(
                                commitDiffSheet = CommitDiffSheetState(
                                    hash = cleanHash,
                                    shortHash = shortHash,
                                    isLoading = false,
                                    unsupported = true
                                )
                            )
                        }
                    }
                }
                .onFailure { err ->
                    if (!isActive || _uiState.value.activeServerId != serverId) return@onFailure
                    _uiState.update { state ->
                        state.copy(
                            commitDiffSheet = CommitDiffSheetState(
                                hash = cleanHash,
                                shortHash = shortHash,
                                isLoading = false,
                                error = err.message ?: "加载提交详情失败"
                            )
                        )
                    }
                }
        }
    }

    fun dismissCommitDiff() {
        commitDiffJob?.cancel()
        commitDiffJob = null
        _uiState.update { it.copy(commitDiffSheet = null) }
    }

    fun loadGitBranches() {
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val projectId = state.activeProject?.id ?: return
        val worktreePath = state.activeSessionWorktreePath
        gitBranchesJob?.cancel()
        gitBranchesJob = viewModelScope.launch {
            loadGitBranchesInternal(serverId, projectId, worktreePath)
        }
    }

    private suspend fun loadGitBranchesInternal(
        serverId: String,
        projectId: String,
        worktreePath: String?
    ) {
        _uiState.update { it.copy(isLoadingGitBranches = true, gitBranchesError = null) }
        repository.listGitBranches(serverId, projectId, worktreePath)
            .onSuccess { opt ->
                val current = _uiState.value
                if (current.activeServerId != serverId ||
                    current.activeProject?.id != projectId ||
                    current.activeSessionWorktreePath != worktreePath
                ) {
                    return@onSuccess
                }
                when (opt) {
                    is BridgeOptionalResult.Success -> _uiState.update {
                        it.copy(
                            gitBranches = opt.data,
                            isLoadingGitBranches = false,
                            gitBranchesError = null,
                            gitBranchesUnsupported = false
                        )
                    }
                    is BridgeOptionalResult.Unsupported -> _uiState.update {
                        it.copy(
                            gitBranches = null,
                            isLoadingGitBranches = false,
                            gitBranchesError = null,
                            gitBranchesUnsupported = true
                        )
                    }
                }
            }
            .onFailure { err ->
                val current = _uiState.value
                if (current.activeServerId != serverId || current.activeProject?.id != projectId) {
                    return@onFailure
                }
                _uiState.update {
                    it.copy(
                        isLoadingGitBranches = false,
                        gitBranchesError = err.message ?: "加载分支列表失败"
                    )
                }
            }
    }

    fun checkoutGitBranch(branch: String, create: Boolean = false) {
        val cleanBranch = branch.trim()
        if (cleanBranch.isEmpty()) return
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val projectId = state.activeProject?.id ?: return
        val worktreePath = state.activeSessionWorktreePath
        if (state.isCheckingOutBranch) return
        gitCheckoutJob?.cancel()
        gitCheckoutJob = viewModelScope.launch {
            _uiState.update { it.copy(isCheckingOutBranch = true, gitBranchesError = null) }
            val request = GitCheckoutRequest(
                branch = cleanBranch,
                create = create,
                worktreePath = worktreePath.orEmpty()
            )
            repository.checkoutGitBranch(serverId, projectId, request)
                .onSuccess { opt ->
                    if (!isActive || _uiState.value.activeServerId != serverId) return@onSuccess
                    when (opt) {
                        is BridgeOptionalResult.Success -> {
                            val switchedBranch = opt.data.branch.ifBlank { cleanBranch }
                            _uiState.update {
                                it.copy(
                                    isCheckingOutBranch = false,
                                    gitStatus = opt.data.status ?: it.gitStatus,
                                    gitBranchesError = null,
                                    snackbarMessage = if (create) {
                                        "已创建并切换到分支 $switchedBranch"
                                    } else {
                                        "已切换到分支 $switchedBranch"
                                    }
                                )
                            }
                            loadGitBranchesInternal(serverId, projectId, worktreePath)
                            loadGitOverview()
                            loadDiff(staged = _uiState.value.diffStaged)
                            repository.refreshServer(serverId)
                        }
                        is BridgeOptionalResult.Unsupported -> _uiState.update {
                            it.copy(
                                isCheckingOutBranch = false,
                                gitBranchesUnsupported = true
                            )
                        }
                    }
                }
                .onFailure { err ->
                    if (!isActive || _uiState.value.activeServerId != serverId) return@onFailure
                    _uiState.update {
                        it.copy(
                            isCheckingOutBranch = false,
                            gitBranchesError = err.message ?: "切换分支失败"
                        )
                    }
                }
        }
    }

    fun stageGitFiles(paths: List<String> = emptyList(), all: Boolean = false) {
        val cleanPaths = paths.map { it.trim() }.filter { it.isNotEmpty() }
        if (!all && cleanPaths.isEmpty()) return
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val projectId = state.activeProject?.id ?: return
        val worktreePath = state.activeSessionWorktreePath.orEmpty()
        runGitWriteMutation(
            serverId = serverId,
            projectId = projectId,
            fallbackError = "暂存变更失败"
        ) {
            repository.stageGitFiles(
                serverId,
                projectId,
                GitPathsRequest(
                    paths = if (all) emptyList() else cleanPaths,
                    all = all,
                    worktreePath = worktreePath
                )
            ).map { opt ->
                when (opt) {
                    is BridgeOptionalResult.Success -> BridgeOptionalResult.Success(
                        GitWriteOutcome(
                            status = opt.data.status,
                            feedback = when {
                                all -> "已暂存全部变更"
                                cleanPaths.size == 1 -> "已暂存 ${cleanPaths.single()}"
                                else -> "已暂存 ${cleanPaths.size} 项变更"
                            }
                        )
                    )
                    is BridgeOptionalResult.Unsupported -> BridgeOptionalResult.Unsupported(opt.httpStatus)
                }
            }
        }
    }

    fun unstageGitFiles(paths: List<String> = emptyList(), all: Boolean = false) {
        val cleanPaths = paths.map { it.trim() }.filter { it.isNotEmpty() }
        if (!all && cleanPaths.isEmpty()) return
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val projectId = state.activeProject?.id ?: return
        val worktreePath = state.activeSessionWorktreePath.orEmpty()
        runGitWriteMutation(
            serverId = serverId,
            projectId = projectId,
            fallbackError = "取消暂存失败"
        ) {
            repository.unstageGitFiles(
                serverId,
                projectId,
                GitPathsRequest(
                    paths = if (all) emptyList() else cleanPaths,
                    all = all,
                    worktreePath = worktreePath
                )
            ).map { opt ->
                when (opt) {
                    is BridgeOptionalResult.Success -> BridgeOptionalResult.Success(
                        GitWriteOutcome(
                            status = opt.data.status,
                            feedback = when {
                                all -> "已全部取消暂存"
                                cleanPaths.size == 1 -> "已取消暂存 ${cleanPaths.single()}"
                                else -> "已取消暂存 ${cleanPaths.size} 项变更"
                            }
                        )
                    )
                    is BridgeOptionalResult.Unsupported -> BridgeOptionalResult.Unsupported(opt.httpStatus)
                }
            }
        }
    }

    fun discardGitFiles(paths: List<String>) {
        val cleanPaths = paths.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleanPaths.isEmpty()) return
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val projectId = state.activeProject?.id ?: return
        val worktreePath = state.activeSessionWorktreePath.orEmpty()
        runGitWriteMutation(
            serverId = serverId,
            projectId = projectId,
            fallbackError = "放弃修改失败"
        ) {
            repository.discardGitFiles(
                serverId,
                projectId,
                GitDiscardRequest(
                    paths = cleanPaths,
                    worktreePath = worktreePath
                )
            ).map { opt ->
                when (opt) {
                    is BridgeOptionalResult.Success -> {
                        val effective = opt.data.discarded.ifEmpty { cleanPaths }
                        val feedback = if (effective.size == 1) {
                            "已放弃修改 ${effective.single()}"
                        } else {
                            "已放弃 ${effective.size} 项修改"
                        }
                        BridgeOptionalResult.Success(
                            GitWriteOutcome(
                                status = opt.data.status,
                                feedback = feedback
                            )
                        )
                    }
                    is BridgeOptionalResult.Unsupported -> BridgeOptionalResult.Unsupported(opt.httpStatus)
                }
            }
        }
    }

    fun commitGitChanges(message: String) {
        val cleanMessage = message.trim()
        if (cleanMessage.isEmpty()) return
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val projectId = state.activeProject?.id ?: return
        val worktreePath = state.activeSessionWorktreePath.orEmpty()
        runGitWriteMutation(
            serverId = serverId,
            projectId = projectId,
            fallbackError = "本地提交失败"
        ) {
            repository.commitGitChanges(
                serverId,
                projectId,
                GitCommitRequest(
                    message = cleanMessage,
                    worktreePath = worktreePath
                )
            ).map { opt ->
                when (opt) {
                    is BridgeOptionalResult.Success -> {
                        val hash = opt.data.commit?.shortHash?.takeIf { it.isNotBlank() }
                            ?: opt.data.commit?.hash?.take(7)
                        val feedback = if (!hash.isNullOrBlank()) {
                            "已在本地提交 ($hash)"
                        } else {
                            "已在本地创建提交"
                        }
                        BridgeOptionalResult.Success(
                            GitWriteOutcome(
                                status = opt.data.status,
                                feedback = feedback,
                                didCommit = true
                            )
                        )
                    }
                    is BridgeOptionalResult.Unsupported -> BridgeOptionalResult.Unsupported(opt.httpStatus)
                }
            }
        }
    }

    private data class GitWriteOutcome(
        val status: GitStatusResponse?,
        val feedback: String,
        val didCommit: Boolean = false
    )

    private fun runGitWriteMutation(
        serverId: String,
        projectId: String,
        fallbackError: String,
        execute: suspend () -> Result<BridgeOptionalResult<GitWriteOutcome>>
    ) {
        if (_uiState.value.isMutatingGitWrite || _uiState.value.gitWriteUnsupported) return
        gitWriteJob?.cancel()
        gitWriteJob = viewModelScope.launch {
            _uiState.update { it.copy(isMutatingGitWrite = true, gitWriteError = null) }
            execute()
                .onSuccess { opt ->
                    val current = _uiState.value
                    if (!isActive || current.activeServerId != serverId || current.activeProject?.id != projectId) {
                        return@onSuccess
                    }
                    when (opt) {
                        is BridgeOptionalResult.Success -> {
                            _uiState.update {
                                it.copy(
                                    isMutatingGitWrite = false,
                                    gitStatus = opt.data.status ?: it.gitStatus,
                                    gitWriteError = null,
                                    gitCommitSuccessCount = if (opt.data.didCommit) {
                                        it.gitCommitSuccessCount + 1
                                    } else {
                                        it.gitCommitSuccessCount
                                    },
                                    snackbarMessage = opt.data.feedback
                                )
                            }
                            if (opt.data.status == null || opt.data.didCommit) {
                                loadGitOverview()
                            }
                            loadDiff(staged = _uiState.value.diffStaged)
                            repository.refreshServer(serverId)
                        }
                        is BridgeOptionalResult.Unsupported -> _uiState.update {
                            it.copy(
                                isMutatingGitWrite = false,
                                gitWriteUnsupported = true
                            )
                        }
                    }
                }
                .onFailure { err ->
                    val current = _uiState.value
                    if (!isActive || current.activeServerId != serverId || current.activeProject?.id != projectId) {
                        return@onFailure
                    }
                    _uiState.update {
                        it.copy(
                            isMutatingGitWrite = false,
                            gitWriteError = err.message ?: fallbackError
                        )
                    }
                }
        }
    }

    fun loadCheckpoints() {
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val sessionId = state.activeSessionId ?: return
        if (state.activeProject == null) return
        checkpointsJob?.cancel()
        checkpointsJob = viewModelScope.launch {
            loadCheckpointsInternal(serverId, sessionId)
        }
    }

    private suspend fun loadCheckpointsInternal(serverId: String, sessionId: String) {
        _uiState.update { it.copy(isLoadingCheckpoints = true, checkpointsError = null) }
        repository.listCheckpoints(serverId, sessionId)
            .onSuccess { opt ->
                val current = _uiState.value
                if (current.activeServerId != serverId || current.activeSessionId != sessionId) return@onSuccess
                when (opt) {
                    is BridgeOptionalResult.Success -> _uiState.update {
                        it.copy(
                            checkpoints = opt.data.checkpoints,
                            isLoadingCheckpoints = false,
                            checkpointsError = null,
                            checkpointsUnsupported = false
                        )
                    }
                    is BridgeOptionalResult.Unsupported -> _uiState.update {
                        it.copy(
                            checkpoints = emptyList(),
                            isLoadingCheckpoints = false,
                            checkpointsError = null,
                            checkpointsUnsupported = true
                        )
                    }
                }
            }
            .onFailure { err ->
                val current = _uiState.value
                if (current.activeServerId != serverId || current.activeSessionId != sessionId) return@onFailure
                _uiState.update {
                    it.copy(
                        isLoadingCheckpoints = false,
                        checkpointsError = err.message ?: "加载检查点失败"
                    )
                }
            }
    }

    fun inspectCheckpointDiff(turnId: String) {
        val cleanTurn = turnId.trim()
        if (cleanTurn.isEmpty()) return
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val sessionId = state.activeSessionId ?: return
        if (state.selectedCheckpointTurnId == cleanTurn && state.checkpointDiff != null) {
            clearCheckpointDiff()
            return
        }
        checkpointDiffJob?.cancel()
        _uiState.update {
            it.copy(
                selectedCheckpointTurnId = cleanTurn,
                checkpointDiff = null,
                isLoadingCheckpointDiff = true,
                checkpointDiffError = null
            )
        }
        checkpointDiffJob = viewModelScope.launch {
            repository.fetchCheckpointDiff(serverId, sessionId, cleanTurn)
                .onSuccess { opt ->
                    val current = _uiState.value
                    if (!isActive ||
                        current.activeServerId != serverId ||
                        current.activeSessionId != sessionId ||
                        current.selectedCheckpointTurnId != cleanTurn
                    ) {
                        return@onSuccess
                    }
                    when (opt) {
                        is BridgeOptionalResult.Success -> _uiState.update {
                            it.copy(
                                isLoadingCheckpointDiff = false,
                                checkpointDiff = opt.data,
                                checkpointDiffError = null
                            )
                        }
                        is BridgeOptionalResult.Unsupported -> _uiState.update {
                            it.copy(
                                isLoadingCheckpointDiff = false,
                                checkpointsUnsupported = true,
                                checkpointDiffError = "当前服务端暂不支持检查点 Diff"
                            )
                        }
                    }
                }
                .onFailure { err ->
                    val current = _uiState.value
                    if (!isActive ||
                        current.activeServerId != serverId ||
                        current.activeSessionId != sessionId ||
                        current.selectedCheckpointTurnId != cleanTurn
                    ) {
                        return@onFailure
                    }
                    _uiState.update {
                        it.copy(
                            isLoadingCheckpointDiff = false,
                            checkpointDiffError = err.message ?: "加载检查点 Diff 失败"
                        )
                    }
                }
        }
    }

    fun clearCheckpointDiff() {
        checkpointDiffJob?.cancel()
        checkpointDiffJob = null
        _uiState.update {
            it.copy(
                selectedCheckpointTurnId = null,
                checkpointDiff = null,
                isLoadingCheckpointDiff = false,
                checkpointDiffError = null
            )
        }
    }

    fun restoreCheckpoint(turnId: String) {
        val cleanTurn = turnId.trim()
        if (cleanTurn.isEmpty()) return
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val sessionId = state.activeSessionId ?: return
        if (state.isActiveSessionRunning) {
            _uiState.update {
                it.copy(checkpointsError = "当前会话正在运行中，请先停止当前回合再恢复检查点。")
            }
            return
        }
        if (state.isRestoringCheckpoint) return
        restoreCheckpointJob?.cancel()
        restoreCheckpointJob = viewModelScope.launch {
            _uiState.update { it.copy(isRestoringCheckpoint = true, checkpointsError = null) }
            repository.restoreCheckpoint(serverId, sessionId, cleanTurn)
                .onSuccess { opt ->
                    if (!isActive ||
                        _uiState.value.activeServerId != serverId ||
                        _uiState.value.activeSessionId != sessionId
                    ) {
                        return@onSuccess
                    }
                    when (opt) {
                        is BridgeOptionalResult.Success -> {
                            val undoId = opt.data.undoTurnId
                            _uiState.update {
                                it.copy(
                                    isRestoringCheckpoint = false,
                                    checkpointsError = null,
                                    snackbarMessage = if (undoId.isNotBlank()) {
                                        "已恢复工作区文件（安全备份：$undoId）"
                                    } else {
                                        "已恢复工作区文件"
                                    }
                                )
                            }
                            loadCheckpointsInternal(serverId, sessionId)
                            loadGitOverview()
                            loadDiff(staged = _uiState.value.diffStaged)
                        }
                        is BridgeOptionalResult.Unsupported -> _uiState.update {
                            it.copy(
                                isRestoringCheckpoint = false,
                                checkpointsUnsupported = true
                            )
                        }
                    }
                }
                .onFailure { err ->
                    if (!isActive ||
                        _uiState.value.activeServerId != serverId ||
                        _uiState.value.activeSessionId != sessionId
                    ) {
                        return@onFailure
                    }
                    _uiState.update {
                        it.copy(
                            isRestoringCheckpoint = false,
                            checkpointsError = err.message ?: "恢复检查点失败"
                        )
                    }
                }
        }
    }

    // -------------------------------------------------------------------------
    // Account Quota & AI Credits
    // -------------------------------------------------------------------------

    /**
     * Fetches official Antigravity model quota, subscription tier, and AI credits
     * from `GET /api/v1/quota` (with `?refresh=true` when [forceRefresh] is true).
     */
    fun loadQuota(forceRefresh: Boolean = false) {
        val serverId = _uiState.value.activeServerId ?: return
        if (!forceRefresh && quotaJob?.isActive == true) return
        if (forceRefresh) {
            quotaJob?.cancel()
        }
        _uiState.update { it.copy(isLoadingQuota = true, quotaError = null) }
        quotaJob = viewModelScope.launch {
            val result = repository.getQuota(serverId, refresh = forceRefresh)
            if (!isActive || _uiState.value.activeServerId != serverId) return@launch
            result.onSuccess { snapshot ->
                _uiState.update {
                    it.copy(
                        quotaSnapshot = snapshot,
                        isLoadingQuota = false,
                        quotaError = null
                    )
                }
            }.onFailure { err ->
                val message = when {
                    err is BridgeApiException && err.httpStatus == 404 ->
                        "当前 Bridge 版本暂不支持额度查询，请升级 agy-bridge"
                    else -> err.message ?: "获取额度失败"
                }
                _uiState.update {
                    it.copy(
                        isLoadingQuota = false,
                        quotaError = message
                    )
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Remote Server Proxy Management
    // -------------------------------------------------------------------------

    fun loadProxyStatus(force: Boolean = false) {
        val serverId = _uiState.value.activeServerId ?: return
        if (!force && proxyJob?.isActive == true) return
        if (force) {
            proxyJob?.cancel()
        }
        _uiState.update { it.copy(isLoadingProxy = true, proxyError = null) }
        proxyJob = viewModelScope.launch {
            val result = repository.getProxyStatus(serverId)
            if (!isActive || _uiState.value.activeServerId != serverId) return@launch
            result.onSuccess { status ->
                _uiState.update {
                    it.copy(
                        proxyStatus = status,
                        isLoadingProxy = false,
                        proxyError = null,
                        proxyUnsupported = false
                    )
                }
            }.onFailure { err ->
                val isNotFound = err is BridgeApiException && err.httpStatus == 404
                _uiState.update {
                    it.copy(
                        isLoadingProxy = false,
                        proxyUnsupported = isNotFound,
                        proxyError = if (isNotFound) {
                            "当前 Bridge 版本暂不支持远程代理管理，请升级 agy-bridge"
                        } else {
                            err.message ?: "获取服务端代理状态失败"
                        }
                    )
                }
            }
        }
    }

    fun updateProxy(
        mode: String,
        manualUrl: String? = null,
        manualNoProxy: String? = null,
        applyNow: Boolean = true
    ) {
        val serverId = _uiState.value.activeServerId ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isUpdatingProxy = true, proxyError = null) }
            val result = repository.updateProxy(
                serverId = serverId,
                request = UpdateProxyRequest(
                    mode = mode,
                    manualUrl = manualUrl?.trim()?.takeIf { it.isNotEmpty() },
                    manualNoProxy = manualNoProxy?.trim()?.takeIf { it.isNotEmpty() },
                    applyNow = applyNow
                )
            )
            if (!isActive || _uiState.value.activeServerId != serverId) return@launch
            result.onSuccess { status ->
                val hint = if (status.reloadPending) {
                    "代理模式已更新，当前有任务运行中，空闲后将自动重载"
                } else {
                    "服务端代理配置已更新"
                }
                _uiState.update {
                    it.copy(
                        proxyStatus = status,
                        isUpdatingProxy = false,
                        proxyError = null,
                        proxyUnsupported = false,
                        snackbarMessage = hint
                    )
                }
            }.onFailure { err ->
                val isNotFound = err is BridgeApiException && err.httpStatus == 404
                val msg = if (isNotFound) {
                    "当前 Bridge 版本暂不支持远程代理管理"
                } else {
                    err.message ?: "更新代理配置失败"
                }
                _uiState.update {
                    it.copy(
                        isUpdatingProxy = false,
                        proxyUnsupported = isNotFound,
                        proxyError = msg,
                        snackbarMessage = msg
                    )
                }
            }
        }
    }

    fun reloadProxy(force: Boolean = false) {
        val serverId = _uiState.value.activeServerId ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isUpdatingProxy = true, proxyError = null) }
            val result = repository.reloadProxy(serverId = serverId, force = force)
            if (!isActive || _uiState.value.activeServerId != serverId) return@launch
            result.onSuccess { status ->
                val hint = if (status.reloadPending) {
                    "代理已检测更新，等待运行中任务结束后重载"
                } else {
                    "已重载服务端代理并同步到 agy 进程"
                }
                _uiState.update {
                    it.copy(
                        proxyStatus = status,
                        isUpdatingProxy = false,
                        proxyError = null,
                        proxyUnsupported = false,
                        snackbarMessage = hint
                    )
                }
            }.onFailure { err ->
                val isNotFound = err is BridgeApiException && err.httpStatus == 404
                val msg = if (isNotFound) {
                    "当前 Bridge 版本暂不支持代理重载"
                } else {
                    err.message ?: "重载服务端代理失败"
                }
                _uiState.update {
                    it.copy(
                        isUpdatingProxy = false,
                        proxyUnsupported = isNotFound,
                        proxyError = msg,
                        snackbarMessage = msg
                    )
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Official Antigravity Ecosystem (MCP / Plugins / Agents)
    // -------------------------------------------------------------------------

    fun loadEcosystemAll(force: Boolean = false) {
        loadMcpServers(force = force)
        loadPlugins(force = force)
        loadAgents(force = force)
    }

    fun loadMcpServers(force: Boolean = false) {
        val serverId = _uiState.value.activeServerId ?: return
        if (!force && mcpJob?.isActive == true) return
        if (force) {
            mcpJob?.cancel()
        }
        _uiState.update { it.copy(isLoadingMcp = true, mcpError = null) }
        mcpJob = viewModelScope.launch {
            val result = repository.listMcpServers(serverId)
            if (!isActive || _uiState.value.activeServerId != serverId) return@launch
            result.onSuccess { resp ->
                _uiState.update {
                    it.copy(
                        mcpResponse = resp,
                        isLoadingMcp = false,
                        mcpError = null,
                        mcpUnsupported = false
                    )
                }
            }.onFailure { err ->
                val isNotFound = err is BridgeApiException && err.httpStatus == 404
                _uiState.update {
                    it.copy(
                        isLoadingMcp = false,
                        mcpUnsupported = isNotFound,
                        mcpError = if (isNotFound) {
                            "当前 Bridge 版本暂不支持 MCP 管理，请升级 agy-bridge"
                        } else {
                            err.message ?: "获取 MCP 服务器列表失败"
                        }
                    )
                }
            }
        }
    }

    fun addMcpServer(request: AddMcpServerRequest, onSuccess: () -> Unit = {}) {
        val serverId = _uiState.value.activeServerId ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isAddingMcp = true, mcpError = null) }
            val result = repository.addMcpServer(serverId, request)
            if (!isActive || _uiState.value.activeServerId != serverId) return@launch
            result.onSuccess {
                _uiState.update {
                    it.copy(
                        isAddingMcp = false,
                        snackbarMessage = "已添加 MCP：${request.name}"
                    )
                }
                onSuccess()
                loadMcpServers(force = true)
            }.onFailure { err ->
                val msg = err.message ?: "添加 MCP 失败"
                _uiState.update {
                    it.copy(
                        isAddingMcp = false,
                        mcpError = msg,
                        snackbarMessage = "添加 MCP 失败：$msg"
                    )
                }
            }
        }
    }

    fun setMcpServerEnabled(name: String, enabled: Boolean) {
        val serverId = _uiState.value.activeServerId ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(mutatingMcpNames = it.mutatingMcpNames + name, mcpError = null) }
            val result = repository.setMcpServerEnabled(serverId, name, enabled)
            if (!isActive || _uiState.value.activeServerId != serverId) return@launch
            result.onSuccess {
                _uiState.update {
                    it.copy(
                        mutatingMcpNames = it.mutatingMcpNames - name,
                        snackbarMessage = if (enabled) "已启用 MCP：$name" else "已停用 MCP：$name"
                    )
                }
                loadMcpServers(force = true)
            }.onFailure { err ->
                val msg = err.message ?: "切换 MCP 状态失败"
                _uiState.update {
                    it.copy(
                        mutatingMcpNames = it.mutatingMcpNames - name,
                        mcpError = msg,
                        snackbarMessage = msg
                    )
                }
            }
        }
    }

    fun removeMcpServer(name: String) {
        val serverId = _uiState.value.activeServerId ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(mutatingMcpNames = it.mutatingMcpNames + name, mcpError = null) }
            val result = repository.removeMcpServer(serverId, name)
            if (!isActive || _uiState.value.activeServerId != serverId) return@launch
            result.onSuccess {
                _uiState.update {
                    it.copy(
                        mutatingMcpNames = it.mutatingMcpNames - name,
                        snackbarMessage = "已移除 MCP：$name"
                    )
                }
                loadMcpServers(force = true)
            }.onFailure { err ->
                val msg = err.message ?: "移除 MCP 失败"
                _uiState.update {
                    it.copy(
                        mutatingMcpNames = it.mutatingMcpNames - name,
                        mcpError = msg,
                        snackbarMessage = msg
                    )
                }
            }
        }
    }

    fun loadPlugins(force: Boolean = false) {
        val serverId = _uiState.value.activeServerId ?: return
        if (!force && pluginsJob?.isActive == true) return
        if (force) {
            pluginsJob?.cancel()
        }
        _uiState.update { it.copy(isLoadingPlugins = true, pluginsError = null) }
        pluginsJob = viewModelScope.launch {
            val result = repository.listPlugins(serverId)
            if (!isActive || _uiState.value.activeServerId != serverId) return@launch
            result.onSuccess { resp ->
                _uiState.update {
                    it.copy(
                        pluginsResponse = resp,
                        isLoadingPlugins = false,
                        pluginsError = null,
                        pluginsUnsupported = false
                    )
                }
            }.onFailure { err ->
                val isNotFound = err is BridgeApiException && err.httpStatus == 404
                _uiState.update {
                    it.copy(
                        isLoadingPlugins = false,
                        pluginsUnsupported = isNotFound,
                        pluginsError = if (isNotFound) {
                            "当前 Bridge 版本暂不支持插件管理，请升级 agy-bridge"
                        } else {
                            err.message ?: "获取插件列表失败"
                        }
                    )
                }
            }
        }
    }

    fun installPlugin(target: String, onSuccess: () -> Unit = {}) {
        val serverId = _uiState.value.activeServerId ?: return
        val cleanTarget = target.trim()
        if (cleanTarget.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isInstallingPlugin = true, pluginsError = null) }
            val result = repository.installPlugin(serverId, cleanTarget)
            if (!isActive || _uiState.value.activeServerId != serverId) return@launch
            result.onSuccess {
                _uiState.update {
                    it.copy(
                        isInstallingPlugin = false,
                        snackbarMessage = "已安装插件：$cleanTarget"
                    )
                }
                onSuccess()
                loadPlugins(force = true)
            }.onFailure { err ->
                val msg = err.message ?: "安装插件失败"
                _uiState.update {
                    it.copy(
                        isInstallingPlugin = false,
                        pluginsError = msg,
                        snackbarMessage = "安装插件失败：$msg"
                    )
                }
            }
        }
    }

    fun setPluginEnabled(name: String, enabled: Boolean) {
        val serverId = _uiState.value.activeServerId ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(mutatingPluginNames = it.mutatingPluginNames + name, pluginsError = null) }
            val result = repository.setPluginEnabled(serverId, name, enabled)
            if (!isActive || _uiState.value.activeServerId != serverId) return@launch
            result.onSuccess {
                _uiState.update {
                    it.copy(
                        mutatingPluginNames = it.mutatingPluginNames - name,
                        snackbarMessage = if (enabled) "已启用插件：$name" else "已停用插件：$name"
                    )
                }
                loadPlugins(force = true)
            }.onFailure { err ->
                val msg = err.message ?: "切换插件状态失败"
                _uiState.update {
                    it.copy(
                        mutatingPluginNames = it.mutatingPluginNames - name,
                        pluginsError = msg,
                        snackbarMessage = msg
                    )
                }
            }
        }
    }

    fun uninstallPlugin(name: String) {
        val serverId = _uiState.value.activeServerId ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(mutatingPluginNames = it.mutatingPluginNames + name, pluginsError = null) }
            val result = repository.uninstallPlugin(serverId, name)
            if (!isActive || _uiState.value.activeServerId != serverId) return@launch
            result.onSuccess {
                _uiState.update {
                    it.copy(
                        mutatingPluginNames = it.mutatingPluginNames - name,
                        snackbarMessage = "已卸载插件：$name"
                    )
                }
                loadPlugins(force = true)
            }.onFailure { err ->
                val msg = err.message ?: "卸载插件失败"
                _uiState.update {
                    it.copy(
                        mutatingPluginNames = it.mutatingPluginNames - name,
                        pluginsError = msg,
                        snackbarMessage = msg
                    )
                }
            }
        }
    }

    fun loadAgents(force: Boolean = false) {
        val serverId = _uiState.value.activeServerId ?: return
        if (!force && agentsJob?.isActive == true) return
        if (force) {
            agentsJob?.cancel()
        }
        _uiState.update { it.copy(isLoadingAgents = true, agentsError = null) }
        agentsJob = viewModelScope.launch {
            val result = repository.listAgents(serverId)
            if (!isActive || _uiState.value.activeServerId != serverId) return@launch
            result.onSuccess { resp ->
                _uiState.update {
                    it.copy(
                        agentsResponse = resp,
                        isLoadingAgents = false,
                        agentsError = null,
                        agentsUnsupported = false
                    )
                }
            }.onFailure { err ->
                val isNotFound = err is BridgeApiException && err.httpStatus == 404
                _uiState.update {
                    it.copy(
                        isLoadingAgents = false,
                        agentsUnsupported = isNotFound,
                        agentsError = if (isNotFound) {
                            "当前 Bridge 版本暂不支持代理列表，请升级 agy-bridge"
                        } else {
                            err.message ?: "获取代理列表失败"
                        }
                    )
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Settings & Notifications
    // -------------------------------------------------------------------------

    fun setHideLowRiskActionsOnLockscreen(hide: Boolean) {
        repository.setHideLowRiskOnLockscreen(hide)
    }

    fun setThemeMode(mode: ThemeMode) {
        _uiState.update { it.copy(themeMode = mode) }
        repository.setThemeMode(mode)
    }

    // -------------------------------------------------------------------------
    // Wave 2: Cross-Device Read Cursor & Drawer Grouping / Sort / Attention
    // -------------------------------------------------------------------------

    fun toggleDrawerAttentionFilter() {
        _uiState.update { it.copy(drawerAttentionOnly = !it.drawerAttentionOnly) }
    }

    fun setDrawerSortMode(mode: DrawerSortMode) {
        _uiState.update { it.copy(drawerSortMode = mode) }
        repository.setDrawerSortMode(mode)
    }

    fun toggleDrawerSortMode() {
        val next = if (_uiState.value.drawerSortMode == DrawerSortMode.ACTIVITY) {
            DrawerSortMode.RECENT
        } else {
            DrawerSortMode.ACTIVITY
        }
        setDrawerSortMode(next)
    }

    fun toggleDrawerProjectGroupCollapsed(groupKey: String) {
        val cleanKey = groupKey.trim().ifBlank { return }
        val current = _uiState.value.drawerCollapsedProjects
        val next = if (cleanKey in current) current - cleanKey else current + cleanKey
        _uiState.update { it.copy(drawerCollapsedProjects = next) }
        repository.setDrawerCollapsedProjects(next)
    }

    internal fun scheduleMarkSessionReadIfNeeded(serverId: String, session: SessionSummary?) {
        if (session == null || serverId.isBlank() || serverId in readCursorUnsupportedServers) return
        if (!session.needsReadCursorSync) return
        val sessionId = session.sessionId
        if (sessionId.isBlank()) return
        val targetSeq = session.latestSeq.coerceAtLeast(0L)
        val dedupKey = "$serverId::$sessionId"
        val sentSeq = lastSentReadSeqBySession[dedupKey]
        val dedupToken = if (targetSeq > 0L) targetSeq else -1L
        val epochRevision = readEpochRevisionByServer[serverId] ?: 0L
        if (sentSeq != null && ((targetSeq > 0L && sentSeq >= targetSeq) || (targetSeq == 0L && sentSeq == -1L))) {
            return
        }
        markReadJob?.cancel()
        markReadJob = viewModelScope.launch {
            delay(MARK_READ_DEBOUNCE_MS)
            val current = _uiState.value
            if (!isActive || current.activeServerId != serverId || current.activeSessionId != sessionId ||
                (readEpochRevisionByServer[serverId] ?: 0L) != epochRevision) {
                return@launch
            }
            val latestSent = lastSentReadSeqBySession[dedupKey]
            if (latestSent != null && ((targetSeq > 0L && latestSent >= targetSeq) || (targetSeq == 0L && latestSent == -1L))) {
                return@launch
            }
            lastSentReadSeqBySession[dedupKey] = dedupToken
            repository.markSessionRead(
                serverId = serverId,
                sessionId = sessionId,
                seq = targetSeq.takeIf { it > 0L }
            ).onSuccess { result ->
                if ((readEpochRevisionByServer[serverId] ?: 0L) != epochRevision) return@onSuccess
                when (result) {
                    is BridgeOptionalResult.Success -> {
                        val confirmed = result.data.lastReadSeq
                        if (confirmed > 0L) {
                            lastSentReadSeqBySession[dedupKey] = confirmed
                        }
                    }
                    is BridgeOptionalResult.Unsupported -> {
                        readCursorUnsupportedServers.add(serverId)
                    }
                }
            }.onFailure {
                if ((readEpochRevisionByServer[serverId] ?: 0L) != epochRevision) return@onFailure
                // Allow retry on next focus/update if the transient request failed.
                if (lastSentReadSeqBySession[dedupKey] == dedupToken) {
                    lastSentReadSeqBySession.remove(dedupKey)
                }
            }
        }
    }

    internal fun handleServerEpochReset(serverId: String) {
        readEpochRevisionByServer[serverId] = (readEpochRevisionByServer[serverId] ?: 0L) + 1L
        val prefix = "$serverId::"
        lastSentReadSeqBySession.keys.removeAll { it.startsWith(prefix) }
        readCursorUnsupportedServers.remove(serverId)
        val current = _uiState.value
        if (current.activeServerId == serverId) {
            markReadJob?.cancel()
            markReadJob = null
            scheduleMarkSessionReadIfNeeded(serverId, current.activeSession)
        }
    }

    fun markSessionAsReadNow(sessionId: String) {
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val session = state.sessions.firstOrNull { it.sessionId == sessionId }
        val targetSeq = session?.latestSeq?.takeIf { it > 0L }
        val dedupKey = "$serverId::$sessionId"
        val epochRevision = readEpochRevisionByServer[serverId] ?: 0L
        viewModelScope.launch {
            repository.markSessionRead(serverId = serverId, sessionId = sessionId, seq = targetSeq)
                .onSuccess { result ->
                    if ((readEpochRevisionByServer[serverId] ?: 0L) != epochRevision) return@onSuccess
                    when (result) {
                        is BridgeOptionalResult.Success -> {
                            val confirmed = result.data.lastReadSeq
                            if (confirmed > 0L) lastSentReadSeqBySession[dedupKey] = confirmed
                            _uiState.update { it.copy(snackbarMessage = "已标记为已读") }
                        }
                        is BridgeOptionalResult.Unsupported -> {
                            readCursorUnsupportedServers.add(serverId)
                            _uiState.update { it.copy(snackbarMessage = "当前 Bridge 版本暂不支持已读同步") }
                        }
                    }
                }
                .onFailure { err ->
                    if ((readEpochRevisionByServer[serverId] ?: 0L) != epochRevision) return@onFailure
                    _uiState.update { it.copy(snackbarMessage = "标记已读失败：${err.message}") }
                }
        }
    }

    fun markAllSessionsAsRead() {
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val targets = state.sessions.filter { !it.archived && it.needsReadCursorSync }
        if (targets.isEmpty()) return
        val epochRevision = readEpochRevisionByServer[serverId] ?: 0L
        viewModelScope.launch {
            var markedCount = 0
            var unsupported = false
            for (session in targets) {
                if ((readEpochRevisionByServer[serverId] ?: 0L) != epochRevision) return@launch
                val targetSeq = session.latestSeq.takeIf { it > 0L }
                val res = repository.markSessionRead(serverId, session.sessionId, targetSeq)
                if ((readEpochRevisionByServer[serverId] ?: 0L) != epochRevision) return@launch
                val opt = res.getOrNull()
                if (opt is BridgeOptionalResult.Unsupported) {
                    readCursorUnsupportedServers.add(serverId)
                    unsupported = true
                    break
                } else if (opt is BridgeOptionalResult.Success) {
                    val confirmed = opt.data.lastReadSeq
                    if (confirmed > 0L) {
                        lastSentReadSeqBySession["$serverId::${session.sessionId}"] = confirmed
                    }
                    markedCount++
                }
            }
            val msg = when {
                unsupported -> "当前 Bridge 版本暂不支持已读同步"
                markedCount > 0 -> "已全部标记为已读（$markedCount）"
                else -> "标记全部已读失败，请稍后重试"
            }
            _uiState.update { it.copy(snackbarMessage = msg) }
        }
    }

    // -------------------------------------------------------------------------
    // Wave 2: Prompt Queue Edit-in-Composer & Prompt Snippets
    // -------------------------------------------------------------------------

    /**
     * Cancels [item] from the remote FIFO queue and loads [resolvedComposerText] back into the
     * active composer (callers resolve merge vs replace whenever unsent draft text already exists).
     */
    fun editQueuedPrompt(item: QueuedPromptItem, resolvedComposerText: String = item.text) {
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val sessionId = state.activeSessionId ?: return
        val targetKey = sessionDraftKey(serverId, sessionId)
        viewModelScope.launch {
            repository.cancelQueuedPrompt(serverId, sessionId, item.queueId)
                .onSuccess {
                    if (targetKey != null) {
                        saveComposerDraft(targetKey, resolvedComposerText)
                    }
                    if (currentDraftKey() == targetKey) {
                        _uiState.update {
                            it.copy(
                                composerText = resolvedComposerText,
                                snackbarMessage = "已撤回排队指令到输入框"
                            )
                        }
                    }
                }
                .onFailure { err ->
                    _uiState.update { it.copy(snackbarMessage = "撤回排队指令失败：${err.message}") }
                }
        }
    }

    fun savePromptSnippet(
        id: String? = null,
        trigger: String,
        title: String,
        body: String
    ): Result<Unit> = runCatching {
        val updated = PromptSnippetHelper.upsert(
            existing = _uiState.value.promptSnippets,
            id = id,
            trigger = trigger,
            title = title,
            body = body
        )
        snippetsMutated = true
        _uiState.update {
            it.copy(
                promptSnippets = updated,
                snackbarMessage = if (id.isNullOrBlank()) "已保存常用片段" else "已更新常用片段"
            )
        }
        val store = snippetStore
        if (store != null) {
            viewModelScope.launch(draftIoDispatcher) {
                store.saveAll(updated)
            }
        }
    }

    fun deletePromptSnippet(id: String) {
        val updated = PromptSnippetHelper.delete(_uiState.value.promptSnippets, id)
        snippetsMutated = true
        _uiState.update {
            it.copy(
                promptSnippets = updated,
                snackbarMessage = "已删除常用片段"
            )
        }
        val store = snippetStore
        if (store != null) {
            viewModelScope.launch(draftIoDispatcher) {
                store.saveAll(updated)
            }
        }
    }

    fun resetPromptSnippets() {
        val defaults = PromptSnippetHelper.DEFAULT_SNIPPETS
        snippetsMutated = true
        _uiState.update {
            it.copy(
                promptSnippets = defaults,
                snackbarMessage = "已恢复默认片段"
            )
        }
        val store = snippetStore
        if (store != null) {
            viewModelScope.launch(draftIoDispatcher) {
                store.saveAll(defaults)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Wave 2: Git Worktree Management & New-Session Binding
    // -------------------------------------------------------------------------

    fun loadWorktrees(projectId: String? = null) {
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val targetPid = projectId?.trim()?.takeUnless { it.isEmpty() || it == PROJECT_FILTER_NONE }
            ?: state.activeProject?.id
            ?: state.effectiveDraftProject?.id
            ?: return
        worktreesJob?.cancel()
        worktreesJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    worktreesProjectId = targetPid,
                    isLoadingWorktrees = true,
                    worktreesError = null,
                    worktreesUnsupported = false
                )
            }
            repository.listWorktrees(serverId, targetPid)
                .onSuccess { opt ->
                    if (!isActive || _uiState.value.activeServerId != serverId) return@onSuccess
                    when (opt) {
                        is BridgeOptionalResult.Success -> _uiState.update {
                            it.copy(
                                worktreesProjectId = targetPid,
                                worktrees = opt.data.worktrees,
                                isLoadingWorktrees = false,
                                worktreesError = null,
                                worktreesUnsupported = false
                            )
                        }
                        is BridgeOptionalResult.Unsupported -> _uiState.update {
                            it.copy(
                                worktreesProjectId = targetPid,
                                worktrees = emptyList(),
                                isLoadingWorktrees = false,
                                worktreesError = null,
                                worktreesUnsupported = true
                            )
                        }
                    }
                }
                .onFailure { err ->
                    if (!isActive || _uiState.value.activeServerId != serverId) return@onFailure
                    _uiState.update {
                        it.copy(
                            worktreesProjectId = targetPid,
                            isLoadingWorktrees = false,
                            worktreesError = err.message ?: "加载 Worktree 列表失败"
                        )
                    }
                }
        }
    }

    fun createWorktree(
        projectId: String,
        branch: String,
        baseRef: String = "",
        name: String = "",
        createBranch: Boolean = true,
        onCreated: (WorktreeInfo) -> Unit = {}
    ) {
        val serverId = _uiState.value.activeServerId ?: return
        val cleanBranch = branch.trim()
        val cleanName = name.trim().ifBlank {
            cleanBranch.replace('/', '-').replace('\\', '-').replace(' ', '-')
        }
        if (cleanName.isEmpty()) {
            _uiState.update { it.copy(worktreesError = "请输入分支或 Worktree 名称") }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isMutatingWorktree = true, worktreesError = null) }
            val request = CreateWorktreeRequest(
                name = cleanName,
                branch = cleanBranch,
                baseRef = baseRef.trim(),
                createBranch = createBranch
            )
            repository.createWorktree(serverId, projectId, request)
                .onSuccess { opt ->
                    if (_uiState.value.activeServerId != serverId) return@onSuccess
                    when (opt) {
                        is BridgeOptionalResult.Success -> {
                            _uiState.update {
                                it.copy(
                                    isMutatingWorktree = false,
                                    worktreesError = null,
                                    snackbarMessage = "已创建 Worktree：${opt.data.worktree.slug.ifBlank { cleanName }}"
                                )
                            }
                            loadWorktrees(projectId)
                            onCreated(opt.data.worktree)
                        }
                        is BridgeOptionalResult.Unsupported -> _uiState.update {
                            it.copy(
                                isMutatingWorktree = false,
                                worktreesUnsupported = true
                            )
                        }
                    }
                }
                .onFailure { err ->
                    if (_uiState.value.activeServerId != serverId) return@onFailure
                    _uiState.update {
                        it.copy(
                            isMutatingWorktree = false,
                            worktreesError = err.message ?: "创建 Worktree 失败"
                        )
                    }
                }
        }
    }

    fun deleteWorktree(
        projectId: String,
        path: String,
        force: Boolean = false,
        deleteBranch: Boolean = false
    ) {
        val serverId = _uiState.value.activeServerId ?: return
        val cleanPath = path.trim()
        if (cleanPath.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isMutatingWorktree = true, worktreesError = null) }
            repository.deleteWorktree(
                serverId = serverId,
                projectId = projectId,
                path = cleanPath,
                force = force,
                deleteBranch = deleteBranch
            ).onSuccess { opt ->
                if (_uiState.value.activeServerId != serverId) return@onSuccess
                when (opt) {
                    is BridgeOptionalResult.Success -> {
                        val slug = WorktreePathHelper.slugFromWorktreePath(cleanPath) ?: cleanPath
                        _uiState.update { state ->
                            state.copy(
                                isMutatingWorktree = false,
                                worktreesError = null,
                                draftWorktreePath = state.draftWorktreePath?.takeUnless { it == cleanPath },
                                gitWorktreeOverridePath = state.gitWorktreeOverridePath?.takeUnless { it == cleanPath },
                                snackbarMessage = "已删除 Worktree：$slug"
                            )
                        }
                        loadWorktrees(projectId)
                    }
                    is BridgeOptionalResult.Unsupported -> _uiState.update {
                        it.copy(
                            isMutatingWorktree = false,
                            worktreesUnsupported = true
                        )
                    }
                }
            }.onFailure { err ->
                if (_uiState.value.activeServerId != serverId) return@onFailure
                _uiState.update {
                    it.copy(
                        isMutatingWorktree = false,
                        worktreesError = err.message ?: "删除 Worktree 失败"
                    )
                }
            }
        }
    }

    fun startNewSessionInWorktree(projectId: String, worktree: WorktreeInfo) {
        val targetWt = if (worktree.isMain) null else worktree.path.trim().ifBlank { null }
        createSession(
            projectId = projectId,
            sandbox = false,
            title = "",
            worktreePath = targetWt
        )
    }

    fun bindDraftToWorktree(projectId: String, worktree: WorktreeInfo) {
        val targetWt = if (worktree.isMain) null else worktree.path.trim().ifBlank { null }
        if (_uiState.value.activeSessionId != null) {
            startNewDraft()
        }
        setDraftWorktreePath(projectId = projectId, worktreePath = targetWt)
        val label = if (targetWt == null) {
            "新对话已切换回主工作区"
        } else {
            "新对话已绑定 Worktree：${worktree.slug.ifBlank { worktree.branch }}"
        }
        _uiState.update { it.copy(snackbarMessage = label) }
    }

    fun applyWorktreeToFilesAndGit(worktree: WorktreeInfo) {
        val nextOverride = if (worktree.isMain) null else worktree.path.trim().ifBlank { null }
        val label = if (nextOverride == null) {
            "已切换 Git / 变更视图至主工作区"
        } else {
            "已切换 Git / 变更视图至 wt:${worktree.slug.ifBlank { worktree.branch }}"
        }
        _uiState.update {
            it.copy(
                gitWorktreeOverridePath = nextOverride,
                snackbarMessage = label
            )
        }
        when (_uiState.value.selectedTab) {
            WorkspaceTab.DIFF -> loadDiff(staged = _uiState.value.diffStaged)
            WorkspaceTab.FILES -> loadGitOverview()
            WorkspaceTab.CHAT -> Unit
        }
    }

    // -------------------------------------------------------------------------
    // Wave 2: Session Export & Redacted Diagnostics
    // -------------------------------------------------------------------------

    fun exportSessionTranscript(sessionId: String, format: String) {
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        val normalizedFormat = if (format.trim().equals("json", ignoreCase = true)) "json" else "markdown"
        val session = state.sessions.firstOrNull { it.sessionId == sessionId }
        val localItems = if (state.activeSessionId == sessionId) {
            _activeChatItems.value
        } else {
            repository.getCachedChatItemsSnapshot(serverId, sessionId)
        }
        exportSessionJob?.cancel()
        exportSessionJob = viewModelScope.launch {
            _uiState.update { it.copy(isExportingSession = true) }
            repository.exportSession(serverId, sessionId, normalizedFormat)
                .onSuccess { opt ->
                    if (!isActive || _uiState.value.activeServerId != serverId) return@onSuccess
                    val exported = when (opt) {
                        is BridgeOptionalResult.Success -> opt.data
                        is BridgeOptionalResult.Unsupported -> SessionExportFormatter.formatLocalFallback(
                            sessionId = sessionId,
                            session = session,
                            items = localItems,
                            format = normalizedFormat
                        )
                    }
                    _uiState.update {
                        it.copy(
                            isExportingSession = false,
                            pendingSessionExport = exported
                        )
                    }
                }
                .onFailure { err ->
                    if (!isActive || _uiState.value.activeServerId != serverId) return@onFailure
                    val isUnsupported = err is BridgeApiException && err.isUnsupportedEndpoint()
                    if (isUnsupported) {
                        val fallback = SessionExportFormatter.formatLocalFallback(
                            sessionId = sessionId,
                            session = session,
                            items = localItems,
                            format = normalizedFormat
                        )
                        _uiState.update {
                            it.copy(
                                isExportingSession = false,
                                pendingSessionExport = fallback
                            )
                        }
                    } else {
                        _uiState.update {
                            it.copy(
                                isExportingSession = false,
                                snackbarMessage = "导出会话失败：${err.message}"
                            )
                        }
                    }
                }
        }
    }

    fun consumePendingSessionExport() {
        _uiState.update { it.copy(pendingSessionExport = null) }
    }

    fun loadDiagnostics(force: Boolean = false) {
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        if (!force && state.diagnosticsSnapshot != null && !state.isLoadingDiagnostics) return
        diagnosticsJob?.cancel()
        diagnosticsJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoadingDiagnostics = true,
                    diagnosticsError = null,
                    diagnosticsUnsupported = false
                )
            }
            repository.getDiagnostics(serverId)
                .onSuccess { opt ->
                    if (!isActive || _uiState.value.activeServerId != serverId) return@onSuccess
                    when (opt) {
                        is BridgeOptionalResult.Success -> _uiState.update {
                            it.copy(
                                diagnosticsSnapshot = opt.data,
                                isLoadingDiagnostics = false,
                                diagnosticsError = null,
                                diagnosticsUnsupported = false
                            )
                        }
                        is BridgeOptionalResult.Unsupported -> _uiState.update {
                            it.copy(
                                diagnosticsSnapshot = null,
                                isLoadingDiagnostics = false,
                                diagnosticsError = null,
                                diagnosticsUnsupported = true
                            )
                        }
                    }
                }
                .onFailure { err ->
                    if (!isActive || _uiState.value.activeServerId != serverId) return@onFailure
                    _uiState.update {
                        it.copy(
                            isLoadingDiagnostics = false,
                            diagnosticsError = err.message ?: "获取系统诊断失败"
                        )
                    }
                }
        }
    }

    // -------------------------------------------------------------------------
    // Wave 2: Project Whitelist CRUD & Pairing Info / Token Rotation
    // -------------------------------------------------------------------------

    fun clearProjectMutationError() {
        _uiState.update { it.copy(projectMutationError = null) }
    }

    fun addProject(path: String, name: String = "", onSuccess: () -> Unit = {}) {
        val serverId = _uiState.value.activeServerId ?: return
        val blockReason = FileLinkResolver.validateProjectRegistrationPath(path)
        if (blockReason != null) {
            _uiState.update { it.copy(projectMutationError = blockReason) }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isMutatingProject = true, projectMutationError = null) }
            repository.createProject(serverId = serverId, path = path.trim(), name = name.trim())
                .onSuccess { project ->
                    if (_uiState.value.activeServerId != serverId) return@onSuccess
                    _uiState.update {
                        it.copy(
                            isMutatingProject = false,
                            projectMutationError = null,
                            snackbarMessage = "已添加项目：${project.name}"
                        )
                    }
                    onSuccess()
                }
                .onFailure { err ->
                    if (_uiState.value.activeServerId != serverId) return@onFailure
                    _uiState.update {
                        it.copy(
                            isMutatingProject = false,
                            projectMutationError = err.message ?: "添加项目失败"
                        )
                    }
                }
        }
    }

    fun removeProject(projectId: String) {
        val serverId = _uiState.value.activeServerId ?: return
        val cleanId = projectId.trim()
        if (cleanId.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isMutatingProject = true, projectMutationError = null) }
            repository.deleteProject(serverId = serverId, projectId = cleanId)
                .onSuccess {
                    if (_uiState.value.activeServerId != serverId) return@onSuccess
                    _uiState.update { state ->
                        state.copy(
                            isMutatingProject = false,
                            projectMutationError = null,
                            selectedProjectId = state.selectedProjectId?.takeUnless { it == cleanId },
                            draftProjectId = state.draftProjectId?.takeUnless { it == cleanId },
                            snackbarMessage = "已从白名单移除项目（不会删除磁盘文件）"
                        )
                    }
                }
                .onFailure { err ->
                    if (_uiState.value.activeServerId != serverId) return@onFailure
                    _uiState.update {
                        it.copy(
                            isMutatingProject = false,
                            projectMutationError = err.message ?: "移除项目失败"
                        )
                    }
                }
        }
    }

    fun loadPairingInfo(force: Boolean = false) {
        val state = _uiState.value
        val serverId = state.activeServerId ?: return
        if (!force && state.pairingInfo != null && !state.isLoadingPairingInfo) return
        pairingInfoJob?.cancel()
        pairingInfoJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoadingPairingInfo = true,
                    pairingInfoError = null,
                    pairingInfoUnsupported = false
                )
            }
            repository.getPairingInfo(serverId)
                .onSuccess { opt ->
                    if (!isActive || _uiState.value.activeServerId != serverId) return@onSuccess
                    when (opt) {
                        is BridgeOptionalResult.Success -> _uiState.update {
                            it.copy(
                                pairingInfo = opt.data,
                                isLoadingPairingInfo = false,
                                pairingInfoError = null,
                                pairingInfoUnsupported = false
                            )
                        }
                        is BridgeOptionalResult.Unsupported -> _uiState.update {
                            it.copy(
                                pairingInfo = null,
                                isLoadingPairingInfo = false,
                                pairingInfoError = null,
                                pairingInfoUnsupported = true
                            )
                        }
                    }
                }
                .onFailure { err ->
                    if (!isActive || _uiState.value.activeServerId != serverId) return@onFailure
                    _uiState.update {
                        it.copy(
                            isLoadingPairingInfo = false,
                            pairingInfoError = err.message ?: "获取配对信息失败"
                        )
                    }
                }
        }
    }

    fun rotatePairingToken() {
        val serverId = _uiState.value.activeServerId ?: return
        if (_uiState.value.isRotatingPairingToken) return
        viewModelScope.launch {
            _uiState.update { it.copy(isRotatingPairingToken = true, pairingInfoError = null) }
            repository.rotatePairingToken(serverId)
                .onSuccess { opt ->
                    if (_uiState.value.activeServerId != serverId) return@onSuccess
                    when (opt) {
                        is BridgeOptionalResult.Success -> {
                            val hasNewToken = opt.data.rawToken.isNotBlank()
                            _uiState.update {
                                it.copy(
                                    isRotatingPairingToken = false,
                                    rotatedPairingResult = opt.data,
                                    pairingInfoError = null,
                                    snackbarMessage = if (hasNewToken) {
                                        "令牌已轮换，本机已自动保存并重连"
                                    } else {
                                        "令牌已轮换，请重新扫码或粘贴新令牌配对"
                                    }
                                )
                            }
                        }
                        is BridgeOptionalResult.Unsupported -> _uiState.update {
                            it.copy(
                                isRotatingPairingToken = false,
                                pairingInfoUnsupported = true,
                                snackbarMessage = "当前 Bridge 版本暂不支持令牌轮换"
                            )
                        }
                    }
                }
                .onFailure { err ->
                    if (_uiState.value.activeServerId != serverId) return@onFailure
                    _uiState.update {
                        it.copy(
                            isRotatingPairingToken = false,
                            pairingInfoError = err.message ?: "轮换令牌失败"
                        )
                    }
                }
        }
    }

    fun clearRotatedPairingResult() {
        _uiState.update { it.copy(rotatedPairingResult = null) }
    }

    fun showSnackbarMessage(message: String) {
        val clean = message.trim()
        if (clean.isNotBlank()) {
            _uiState.update { it.copy(snackbarMessage = clean) }
        }
    }

    private suspend fun applyDraftModeToCreatedSession(
        serverId: String,
        sessionId: String,
        draftMode: String?,
        draftAutoApproveAll: Boolean
    ) {
        val cleanMode = draftMode?.trim()?.ifBlank { null }
        if (cleanMode == null && !draftAutoApproveAll) return
        val isBypass = cleanMode?.lowercase() in BYPASS_MODE_IDS
        val createdCfg = repository.observeSessionConfig(serverId, sessionId).value
        val resolvedMode = when {
            cleanMode == null -> null
            isBypass -> cleanMode
            createdCfg.resolvedModes.isEmpty() -> cleanMode
            else -> createdCfg.resolvedModes.firstOrNull {
                it.id.equals(cleanMode, ignoreCase = true)
            }?.id
        }
        val resolvedAutoApprove = when {
            draftAutoApproveAll -> true
            resolvedMode != null -> false
            else -> null
        }
        if (resolvedMode == null && resolvedAutoApprove == null) return
        try {
            repository.updateSessionConfig(
                serverId = serverId,
                sessionId = sessionId,
                model = null,
                thinkingLevel = null,
                mode = resolvedMode,
                autoApproveAll = resolvedAutoApprove
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Post-create draft mode/bypass sync is best-effort and must never drop the first prompt.
        }
    }

    fun consumeSnackbar() {
        _uiState.update { it.copy(snackbarMessage = null) }
    }

    companion object {
        private val BYPASS_MODE_IDS = setOf("bypass", "allow-all", "allow_all", "auto_approve_all")

        /** Safety-net re-sync interval for the in-panel child transcript while the child is working. */
        private const val CHILD_INSPECTOR_POLL_MS = 4_000L

        /** Debounce window before emitting a silent warm-pool prewarm hint for draft changes. */
        internal const val DRAFT_PREWARM_DEBOUNCE_MS = 300L

        /** Debounce window before searching workspace files for `@` mentions (OpenCode pattern). */
        internal const val FILE_MENTION_DEBOUNCE_MS = 150L

        /** Debounce window before flushing composer text drafts to persistent storage. */
        internal const val DRAFT_PERSIST_DEBOUNCE_MS = 300L

        /** Debounce window before querying cross-session transcript matches in the drawer. */
        internal const val SESSION_SEARCH_DEBOUNCE_MS = 200L

        /** Debounce window before sending cross-device read cursor updates (`POST /sessions/{id}/read`). */
        internal const val MARK_READ_DEBOUNCE_MS = 400L

        fun provideFactory(
            repository: AgyRepositoryContract,
            draftStore: ComposerDraftStore? = null,
            snippetStore: PromptSnippetStore? = null
        ): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    require(modelClass.isAssignableFrom(AgyMainViewModel::class.java)) {
                        "Unknown ViewModel class: ${modelClass.name}"
                    }
                    return AgyMainViewModel(
                        repository = repository,
                        draftStore = draftStore,
                        snippetStore = snippetStore
                    ) as T
                }
            }
    }
}
