package com.agymobile.data.repository

import android.net.Uri
import com.agymobile.model.AddMcpServerRequest
import com.agymobile.model.AgentActivity
import com.agymobile.model.AgentListResponse
import com.agymobile.model.AttachmentPreviewState
import com.agymobile.model.AttachmentSummary
import com.agymobile.model.AttachmentUploadResult
import com.agymobile.model.BridgeOptionalResult
import com.agymobile.model.BtwResponse
import com.agymobile.model.CancelSessionResponse
import com.agymobile.model.ChatItem
import com.agymobile.model.CheckpointDiffResponse
import com.agymobile.model.CheckpointListResponse
import com.agymobile.model.CheckpointRestoreResponse
import com.agymobile.model.ConnectionState
import com.agymobile.model.CreateWorktreeRequest
import com.agymobile.model.CreateWorktreeResponse
import com.agymobile.model.DiagnosticsSnapshot
import com.agymobile.model.DrawerSortMode
import com.agymobile.model.FileContentResponse
import com.agymobile.model.FileTreeResponse
import com.agymobile.model.ForkSessionResponse
import com.agymobile.model.GitBranchesResponse
import com.agymobile.model.GitCheckoutRequest
import com.agymobile.model.GitCheckoutResponse
import com.agymobile.model.GitCommitRequest
import com.agymobile.model.GitCommitResponse
import com.agymobile.model.GitDiffResponse
import com.agymobile.model.GitDiscardRequest
import com.agymobile.model.GitDiscardResponse
import com.agymobile.model.GitLogResponse
import com.agymobile.model.GitPathsRequest
import com.agymobile.model.GitPathsStatusResponse
import com.agymobile.model.GitShowResponse
import com.agymobile.model.GitStatusResponse
import com.agymobile.model.MarkSessionReadResponse
import com.agymobile.model.McpListResponse
import com.agymobile.model.PairingInfoResponse
import com.agymobile.model.PairingRotateResponse
import com.agymobile.model.PendingAttachment
import com.agymobile.model.PendingPermission
import com.agymobile.model.PluginListResponse
import com.agymobile.model.ProjectFileSearchResult
import com.agymobile.model.ProjectSummary
import com.agymobile.model.PromptMode
import com.agymobile.model.PromptResponse
import com.agymobile.model.ProxyStatus
import com.agymobile.model.QueuedPromptItem
import com.agymobile.model.QuotaSnapshot
import com.agymobile.model.RecentSessionConfig
import com.agymobile.model.RespondPermissionResponse
import com.agymobile.model.RewindSessionResponse
import com.agymobile.model.ServerProfile
import com.agymobile.model.SessionActivityResponse
import com.agymobile.model.SessionBranchesResponse
import com.agymobile.model.SessionConfigOptions
import com.agymobile.model.SessionExportResponse
import com.agymobile.model.SessionSearchResponse
import com.agymobile.model.SessionSummary
import com.agymobile.model.SlashCommandItem
import com.agymobile.model.SystemPermissionsStatus
import com.agymobile.model.ThemeMode
import com.agymobile.model.UpdateProxyRequest
import com.agymobile.model.WarmPoolStatus
import com.agymobile.model.WorktreesListResponse
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow

data class SyncTruncatedSignal(
    val serverId: String,
    val latestSeq: Long = 0L
)

/** Shared empty registry used by the default [AgyRepositoryContract.childSessionRegistry] getter. */
private val EMPTY_CHILD_SESSION_REGISTRY: StateFlow<Map<String, Map<String, String>>> =
    MutableStateFlow<Map<String, Map<String, String>>>(emptyMap()).asStateFlow()

private val EMPTY_WARM_POOL_STATUSES: StateFlow<Map<String, WarmPoolStatus?>> =
    MutableStateFlow<Map<String, WarmPoolStatus?>>(emptyMap()).asStateFlow()

private val EMPTY_SLASH_COMMANDS: StateFlow<List<SlashCommandItem>> =
    MutableStateFlow<List<SlashCommandItem>>(emptyList()).asStateFlow()

private val DEFAULT_THEME_MODE_FLOW: StateFlow<ThemeMode> =
    MutableStateFlow(ThemeMode.SYSTEM).asStateFlow()

private val DEFAULT_DRAWER_SORT_MODE_FLOW: StateFlow<DrawerSortMode> =
    MutableStateFlow(DrawerSortMode.ACTIVITY).asStateFlow()

private val DEFAULT_DRAWER_COLLAPSED_PROJECTS_FLOW: StateFlow<Set<String>> =
    MutableStateFlow<Set<String>>(emptySet()).asStateFlow()

/**
 * Contract between ViewModel/Service layer and the data/network/storage orchestration layer.
 */
interface AgyRepositoryContract {
    val servers: Flow<List<ServerProfile>>
    val connectionStates: StateFlow<Map<String, ConnectionState>>
    val authBanners: StateFlow<Map<String, String?>>
    val allPendingPermissions: StateFlow<List<PendingPermission>>
    val globalRunningCount: StateFlow<Int>
    val hideLowRiskOnLockscreen: StateFlow<Boolean>
    val themeMode: StateFlow<ThemeMode>
        get() = DEFAULT_THEME_MODE_FLOW
    val drawerSortMode: StateFlow<DrawerSortMode>
        get() = DEFAULT_DRAWER_SORT_MODE_FLOW
    val drawerCollapsedProjects: StateFlow<Set<String>>
        get() = DEFAULT_DRAWER_COLLAPSED_PROJECTS_FLOW
    val proxyStatuses: StateFlow<Map<String, ProxyStatus?>>
    val serverPlatforms: StateFlow<Map<String, String>>
    val lastConnectedServerId: StateFlow<String?>
    val recentSessionConfigs: StateFlow<Map<String, RecentSessionConfig>>
    val warmPoolStatuses: StateFlow<Map<String, WarmPoolStatus?>>
        get() = EMPTY_WARM_POOL_STATUSES

    /** Emits `"serverId::sessionId"` when a `turn.checkpoint` WS event is received. */
    val turnCheckpointSignals: Flow<String>
        get() = emptyFlow()

    /** Emits when WebSocket replay is truncated (`sync.truncated`) and requires an authoritative refresh. */
    val syncTruncatedSignals: Flow<SyncTruncatedSignal>
        get() = emptyFlow()

    /** Emits the server ID after a database epoch reset invalidates its history and read cursors. */
    val epochResetSignals: Flow<String>
        get() = emptyFlow()

    /**
     * Locally persisted registry of inspected child Subagent / Swarm worker sessions, keyed by
     * serverId → (childSessionId → parentSessionId). Used only to hide children from the drawer.
     */
    val childSessionRegistry: StateFlow<Map<String, Map<String, String>>>
        get() = EMPTY_CHILD_SESSION_REGISTRY

    /** Records (additively) that [childSessionId] is a child of [parentSessionId] on [serverId]. */
    fun registerChildSession(serverId: String, childSessionId: String, parentSessionId: String) {}

    fun observeProjects(serverId: String): Flow<List<ProjectSummary>>
    fun observeSessions(serverId: String): Flow<List<SessionSummary>>
    fun observeChatItems(serverId: String, sessionId: String): Flow<List<ChatItem>>
    fun observeSessionConfig(serverId: String, sessionId: String): StateFlow<SessionConfigOptions>
    fun observeServerDraftConfig(serverId: String): StateFlow<SessionConfigOptions>
    fun observeServerDraftCommands(serverId: String): StateFlow<List<SlashCommandItem>> =
        EMPTY_SLASH_COMMANDS
    fun observeSessionCommands(serverId: String, sessionId: String): StateFlow<List<SlashCommandItem>>
    fun observeAgentActivity(serverId: String, sessionId: String): Flow<AgentActivity?>
    fun observeQueuedPrompts(serverId: String, sessionId: String): StateFlow<List<QueuedPromptItem>>

    suspend fun startMonitoringAllServers()
    suspend fun connectServer(serverId: String)
    suspend fun reconnectServerNow(serverId: String)
    suspend fun refreshServer(serverId: String)
    suspend fun markServerConnected(serverId: String, connectedAt: Long = System.currentTimeMillis())
    fun saveRecentSessionConfig(
        serverId: String,
        model: String? = null,
        thinkingLevel: String? = null
    )

    /**
     * Marks whether the user explicitly chose draft model/thinking on [serverId] so background
     * `GET /api/v1/info` `recent_config` sync does not clobber the active draft choice.
     */
    fun markDraftConfigManuallySelected(serverId: String, selected: Boolean) {}

    suspend fun pairServerFromUri(rawUri: String): Result<ServerProfile>
    suspend fun pairServerManual(name: String, baseUrl: String, token: String): Result<ServerProfile>
    suspend fun removeServer(serverId: String)

    suspend fun createSession(
        serverId: String,
        projectId: String? = null,
        sandbox: Boolean = false,
        title: String? = null
    ): Result<SessionSummary>

    suspend fun createSession(
        serverId: String,
        projectId: String?,
        sandbox: Boolean,
        title: String?,
        worktreePath: String?
    ): Result<SessionSummary> = createSession(serverId, projectId, sandbox, title)

    /** Best-effort silent warm-pool hint; defaults to no-op for test doubles. */
    suspend fun prewarmSession(
        serverId: String,
        projectId: String?,
        sandbox: Boolean = false
    ) {}

    suspend fun activateSession(serverId: String, sessionId: String): Result<SessionConfigOptions>
    suspend fun openSubagentSession(
        serverId: String,
        parentSessionId: String,
        childSessionId: String,
        displayName: String,
        role: String = ""
    ): Result<SessionSummary>
    suspend fun syncSessionEvents(serverId: String, sessionId: String): Result<Unit>
    suspend fun refreshSessionActivity(serverId: String, sessionId: String): Result<SessionActivityResponse>
    suspend fun deleteSession(serverId: String, sessionId: String): Result<Unit>

    suspend fun searchSessions(
        serverId: String,
        query: String,
        limit: Int = 20,
        includeArchived: Boolean = false
    ): Result<BridgeOptionalResult<SessionSearchResponse>> =
        Result.success(BridgeOptionalResult.Unsupported(404))

    suspend fun patchSessionMeta(
        serverId: String,
        sessionId: String,
        title: String? = null,
        pinned: Boolean? = null,
        archived: Boolean? = null
    ): Result<SessionSummary> = Result.failure(UnsupportedOperationException("patchSessionMeta unsupported"))

    suspend fun updateSessionConfig(
        serverId: String,
        sessionId: String,
        model: String?,
        thinkingLevel: String?,
        mode: String?,
        autoApproveAll: Boolean? = null
    ): Result<SessionConfigOptions>

    suspend fun resolveAttachmentMetadata(uriString: String): Result<PendingAttachment>

    suspend fun uploadAttachment(
        serverId: String,
        sessionId: String,
        attachment: PendingAttachment
    ): Result<AttachmentUploadResult>

    suspend fun loadAttachmentPreview(
        serverId: String,
        sessionId: String,
        attachment: AttachmentSummary
    ): AttachmentPreviewState

    suspend fun loadPendingAttachmentPreview(pending: PendingAttachment): AttachmentPreviewState

    suspend fun ensureCachedAttachmentFile(
        serverId: String,
        sessionId: String,
        attachment: AttachmentSummary
    ): String?

    fun createShareableUriForFile(filePath: String): Uri?

    suspend fun sendPrompt(
        serverId: String,
        sessionId: String,
        text: String,
        attachmentIds: List<String>,
        mode: String = PromptMode.AUTO,
        attachments: List<AttachmentSummary> = emptyList()
    ): Result<PromptResponse>

    suspend fun cancelQueuedPrompt(serverId: String, sessionId: String, queueId: String): Result<Unit>

    suspend fun sendQueuedPromptNow(
        serverId: String,
        sessionId: String,
        queueId: String
    ): Result<PromptResponse>

    suspend fun cancelTurn(
        serverId: String,
        sessionId: String,
        clearQueue: Boolean? = null,
        dispatchQueued: Boolean? = null
    ): Result<CancelSessionResponse>

    suspend fun rewindSession(
        serverId: String,
        sessionId: String,
        targetSeq: Long,
        editText: String? = null,
        attachmentIds: List<String> = emptyList()
    ): Result<RewindSessionResponse>

    suspend fun forkSession(
        serverId: String,
        sessionId: String,
        upToSeq: Long? = null,
        title: String? = null,
        branchLabel: String? = null,
        initialPrompt: String? = null
    ): Result<ForkSessionResponse>

    suspend fun listSessionBranches(
        serverId: String,
        sessionId: String
    ): Result<SessionBranchesResponse>

    suspend fun askSessionBtw(
        serverId: String,
        sessionId: String,
        question: String
    ): Result<BtwResponse>

    suspend fun respondPermission(
        serverId: String,
        reqId: String,
        optionId: String,
        source: String = "app"
    ): Result<RespondPermissionResponse>

    suspend fun fetchProjectTree(serverId: String, projectId: String, path: String): Result<FileTreeResponse>
    suspend fun searchProjectFiles(
        serverId: String,
        projectId: String,
        query: String = "",
        limit: Int = 200
    ): Result<ProjectFileSearchResult> = Result.success(ProjectFileSearchResult(emptyList()))
    suspend fun fetchProjectFile(serverId: String, projectId: String, path: String): Result<FileContentResponse>
    suspend fun fetchGitStatus(serverId: String, projectId: String): Result<GitStatusResponse>
    suspend fun fetchGitStatus(
        serverId: String,
        projectId: String,
        worktreePath: String?
    ): Result<GitStatusResponse> = fetchGitStatus(serverId, projectId)
    suspend fun fetchGitDiff(
        serverId: String,
        projectId: String,
        path: String?,
        staged: Boolean
    ): Result<GitDiffResponse>
    suspend fun fetchGitDiff(
        serverId: String,
        projectId: String,
        path: String?,
        staged: Boolean,
        worktreePath: String?
    ): Result<GitDiffResponse> = fetchGitDiff(serverId, projectId, path, staged)

    suspend fun fetchGitLog(serverId: String, projectId: String, limit: Int = 30): Result<GitLogResponse>
    suspend fun fetchGitLog(
        serverId: String,
        projectId: String,
        limit: Int = 30,
        worktreePath: String?
    ): Result<GitLogResponse> = fetchGitLog(serverId, projectId, limit)

    suspend fun fetchGitShow(
        serverId: String,
        projectId: String,
        hash: String,
        worktreePath: String? = null
    ): Result<BridgeOptionalResult<GitShowResponse>> =
        Result.success(BridgeOptionalResult.Unsupported(404))

    suspend fun listGitBranches(
        serverId: String,
        projectId: String,
        worktreePath: String? = null
    ): Result<BridgeOptionalResult<GitBranchesResponse>> =
        Result.success(BridgeOptionalResult.Unsupported(404))

    suspend fun checkoutGitBranch(
        serverId: String,
        projectId: String,
        request: GitCheckoutRequest
    ): Result<BridgeOptionalResult<GitCheckoutResponse>> =
        Result.success(BridgeOptionalResult.Unsupported(404))

    suspend fun stageGitFiles(
        serverId: String,
        projectId: String,
        request: GitPathsRequest
    ): Result<BridgeOptionalResult<GitPathsStatusResponse>> =
        Result.success(BridgeOptionalResult.Unsupported(404))

    suspend fun unstageGitFiles(
        serverId: String,
        projectId: String,
        request: GitPathsRequest
    ): Result<BridgeOptionalResult<GitPathsStatusResponse>> =
        Result.success(BridgeOptionalResult.Unsupported(404))

    suspend fun discardGitFiles(
        serverId: String,
        projectId: String,
        request: GitDiscardRequest
    ): Result<BridgeOptionalResult<GitDiscardResponse>> =
        Result.success(BridgeOptionalResult.Unsupported(404))

    suspend fun commitGitChanges(
        serverId: String,
        projectId: String,
        request: GitCommitRequest
    ): Result<BridgeOptionalResult<GitCommitResponse>> =
        Result.success(BridgeOptionalResult.Unsupported(404))

    suspend fun listCheckpoints(
        serverId: String,
        sessionId: String
    ): Result<BridgeOptionalResult<CheckpointListResponse>> =
        Result.success(BridgeOptionalResult.Unsupported(404))

    suspend fun fetchCheckpointDiff(
        serverId: String,
        sessionId: String,
        turnId: String,
        path: String? = null
    ): Result<BridgeOptionalResult<CheckpointDiffResponse>> =
        Result.success(BridgeOptionalResult.Unsupported(404))

    suspend fun restoreCheckpoint(
        serverId: String,
        sessionId: String,
        turnId: String
    ): Result<BridgeOptionalResult<CheckpointRestoreResponse>> =
        Result.success(BridgeOptionalResult.Unsupported(404))

    suspend fun getQuota(serverId: String, refresh: Boolean = false): Result<QuotaSnapshot>

    suspend fun getProxyStatus(serverId: String): Result<ProxyStatus>
    suspend fun updateProxy(serverId: String, request: UpdateProxyRequest): Result<ProxyStatus>
    suspend fun reloadProxy(serverId: String, force: Boolean = false): Result<ProxyStatus>

    suspend fun getSystemPermissions(serverId: String): Result<SystemPermissionsStatus>
    suspend fun updateSystemPermissions(
        serverId: String,
        autoApproveAll: Boolean
    ): Result<SystemPermissionsStatus>

    suspend fun getSessionCommands(serverId: String, sessionId: String): Result<List<SlashCommandItem>>

    suspend fun listMcpServers(serverId: String): Result<McpListResponse>
    suspend fun addMcpServer(serverId: String, request: AddMcpServerRequest): Result<Unit>
    suspend fun setMcpServerEnabled(serverId: String, name: String, enabled: Boolean): Result<Unit>
    suspend fun removeMcpServer(serverId: String, name: String): Result<Unit>

    suspend fun listPlugins(serverId: String): Result<PluginListResponse>
    suspend fun installPlugin(serverId: String, target: String): Result<Unit>
    suspend fun setPluginEnabled(serverId: String, name: String, enabled: Boolean): Result<Unit>
    suspend fun uninstallPlugin(serverId: String, name: String): Result<Unit>

    suspend fun listAgents(serverId: String): Result<AgentListResponse>

    suspend fun markSessionRead(
        serverId: String,
        sessionId: String,
        seq: Long? = null
    ): Result<BridgeOptionalResult<MarkSessionReadResponse>> =
        Result.success(BridgeOptionalResult.Unsupported(404))

    suspend fun exportSession(
        serverId: String,
        sessionId: String,
        format: String = "markdown"
    ): Result<BridgeOptionalResult<SessionExportResponse>> =
        Result.success(BridgeOptionalResult.Unsupported(404))

    suspend fun getDiagnostics(
        serverId: String
    ): Result<BridgeOptionalResult<DiagnosticsSnapshot>> =
        Result.success(BridgeOptionalResult.Unsupported(404))

    suspend fun listWorktrees(
        serverId: String,
        projectId: String
    ): Result<BridgeOptionalResult<WorktreesListResponse>> =
        Result.success(BridgeOptionalResult.Unsupported(404))

    suspend fun createWorktree(
        serverId: String,
        projectId: String,
        request: CreateWorktreeRequest
    ): Result<BridgeOptionalResult<CreateWorktreeResponse>> =
        Result.success(BridgeOptionalResult.Unsupported(404))

    suspend fun deleteWorktree(
        serverId: String,
        projectId: String,
        path: String,
        force: Boolean = false,
        deleteBranch: Boolean = false
    ): Result<BridgeOptionalResult<Unit>> =
        Result.success(BridgeOptionalResult.Unsupported(404))

    fun setHideLowRiskOnLockscreen(hide: Boolean)

    fun setThemeMode(mode: ThemeMode) {}
    fun setDrawerSortMode(mode: DrawerSortMode) {}
    fun setDrawerCollapsedProjects(keys: Set<String>) {}

    fun getCachedChatItemsSnapshot(serverId: String, sessionId: String): List<ChatItem> = emptyList()

    suspend fun createProject(
        serverId: String,
        path: String,
        name: String = ""
    ): Result<ProjectSummary> =
        Result.failure(UnsupportedOperationException("createProject unsupported"))

    suspend fun deleteProject(
        serverId: String,
        projectId: String
    ): Result<Unit> =
        Result.failure(UnsupportedOperationException("deleteProject unsupported"))

    suspend fun getPairingInfo(
        serverId: String
    ): Result<BridgeOptionalResult<PairingInfoResponse>> =
        Result.success(BridgeOptionalResult.Unsupported(404))

    suspend fun rotatePairingToken(
        serverId: String
    ): Result<BridgeOptionalResult<PairingRotateResponse>> =
        Result.success(BridgeOptionalResult.Unsupported(404))
}
