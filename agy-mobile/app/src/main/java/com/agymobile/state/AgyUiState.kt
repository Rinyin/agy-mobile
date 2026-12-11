package com.agymobile.state

import androidx.compose.runtime.Immutable
import com.agymobile.data.local.PromptSnippet
import com.agymobile.data.local.PromptSnippetHelper
import com.agymobile.model.AgentActivity
import com.agymobile.model.AgentItem
import com.agymobile.model.AgentListResponse
import com.agymobile.model.AttachmentPreviewState
import com.agymobile.model.ChatItem
import com.agymobile.model.CheckpointDiffResponse
import com.agymobile.model.CheckpointInfo
import com.agymobile.model.ConnectionState
import com.agymobile.model.ContextUsage
import com.agymobile.model.DiagnosticsSnapshot
import com.agymobile.model.DrawerSortMode
import com.agymobile.model.FileContentResponse
import com.agymobile.model.FileTreeEntry
import com.agymobile.model.GitBranchesResponse
import com.agymobile.model.GitDiffFile
import com.agymobile.model.GitLogEntry
import com.agymobile.model.GitShowResponse
import com.agymobile.model.GitStatusResponse
import com.agymobile.model.IndexedFileMatch
import com.agymobile.model.McpListResponse
import com.agymobile.model.McpServerItem
import com.agymobile.model.PairingInfoResponse
import com.agymobile.model.PairingRotateResponse
import com.agymobile.model.PendingAttachment
import com.agymobile.model.PendingPermission
import com.agymobile.model.PluginItem
import com.agymobile.model.PluginListResponse
import com.agymobile.model.ProjectSummary
import com.agymobile.model.ProxyStatus
import com.agymobile.model.QueuedPromptItem
import com.agymobile.model.QuotaSnapshot
import com.agymobile.model.RecentSessionConfig
import com.agymobile.model.ServerProfile
import com.agymobile.model.SessionConfigOptions
import com.agymobile.model.SessionExportResponse
import com.agymobile.model.SessionMetrics
import com.agymobile.model.SessionSearchHit
import com.agymobile.model.SessionStatus
import com.agymobile.model.SessionSummary
import com.agymobile.model.SlashCommandItem
import com.agymobile.model.ThemeMode
import com.agymobile.model.WarmPoolStatus
import com.agymobile.model.WorktreeInfo
import com.agymobile.model.WorktreePathHelper

enum class WorkspaceTab {
    CHAT,
    DIFF,
    FILES
}

/**
 * Sentinel filter value for `AgyUiState.selectedProjectId` matching projectless (CLI) sessions
 * whose `projectId` is blank. `null` means all sessions.
 */
const val PROJECT_FILTER_NONE = "__none__"

/**
 * Breadcrumb stored when the user drills down from a parent/coordinator session into
 * a child Subagent or Swarm worker session, allowing one-tap return.
 */
@Immutable
data class ParentSessionBreadcrumb(
    val serverId: String,
    val sessionId: String,
    val title: String
)

/**
 * Read-only transcript of a child Subagent / Swarm worker session shown INSIDE the Swarm panel.
 * Kept separate from the main chat so the active session, composer and breadcrumb stay untouched.
 */
@Immutable
data class ChildInspectorState(
    val serverId: String,
    val sessionId: String,
    val parentSessionId: String,
    val title: String,
    val role: String = "",
    val items: List<ChatItem> = emptyList(),
    val isLoading: Boolean = true,
    val isActivated: Boolean = false,
    val error: String? = null
)

/**
 * Floating ephemeral `/btw` side-question state rendered above the chat composer without
 * mutating the main conversation timeline or interrupting active turns.
 */
@Immutable
data class BtwCardState(
    val question: String,
    val answer: String = "",
    val isLoading: Boolean = false,
    val error: String? = null,
    val durationMs: Long = 0L
)

/**
 * In-chat modal preview state for a tapped Markdown file link (`file://` or workspace-relative path),
 * isolated from the Files tab's `openedFile` so dismissing returns the user to the exact chat scroll offset.
 */
@Immutable
data class FileLinkPreviewState(
    val projectId: String,
    val projectName: String,
    val relativePath: String,
    val startLine: Int? = null,
    val endLine: Int? = null,
    val rawLink: String = "",
    val isLoading: Boolean = true,
    val file: FileContentResponse? = null,
    val error: String? = null
) {
    val fileName: String
        get() = relativePath.substringAfterLast('/').ifBlank { relativePath }

    val parentDir: String
        get() = if (relativePath.contains('/')) relativePath.substringBeforeLast('/') else ""

    val lineRangeLabel: String?
        get() = when {
            startLine == null -> null
            endLine != null && endLine > startLine -> "L$startLine-L$endLine"
            else -> "L$startLine"
        }

    val highlightLineRange: IntRange?
        get() = startLine?.let { start ->
            val end = (endLine ?: start).coerceAtLeast(start)
            start..end
        }
}

@Immutable
data class CommitDiffSheetState(
    val hash: String,
    val shortHash: String = hash.take(7),
    val isLoading: Boolean = true,
    val data: GitShowResponse? = null,
    val error: String? = null,
    val unsupported: Boolean = false
)

enum class MentionSearchStatus {
    IDLE,
    DEBOUNCING,
    LOADING,
    SETTLED,
    ERROR
}

/**
 * Stale-guarded `@` workspace file mention search state (OpenCode `mention-search-machine.ts` pattern).
 * Holds prior settled [items] while debouncing/loading so popover height never collapses or jumps.
 */
@Immutable
data class FileMentionState(
    val isOpen: Boolean = false,
    val projectId: String = "",
    val activeQuery: String = "",
    val settledQuery: String? = null,
    val status: MentionSearchStatus = MentionSearchStatus.IDLE,
    val items: List<IndexedFileMatch> = emptyList(),
    val isFallbackRootTree: Boolean = false,
    val isTruncated: Boolean = false,
    val error: String? = null
) {
    val isStale: Boolean
        get() = !isOpen || status == MentionSearchStatus.IDLE || settledQuery != activeQuery
}

/**
 * Navigation & deep-link extras shared between MainActivity, NotificationHelper, and UI.
 */
object AgyIntentExtras {
    const val EXTRA_PERMISSION_REQ_ID = "com.agymobile.extra.PERMISSION_REQ_ID"
    const val EXTRA_SERVER_ID = "com.agymobile.extra.SERVER_ID"
    const val EXTRA_SESSION_ID = "com.agymobile.extra.SESSION_ID"
}

/**
 * Immutable top-level UI state observed by Jetpack Compose screens via StateFlow.
 */
@Immutable
data class AgyUiState(
    // Multi-server & connection status
    val servers: List<ServerProfile> = emptyList(),
    val activeServerId: String? = null,
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val authBannerMessage: String? = null,

    // Global active task bar (across all connected servers)
    val globalRunningCount: Int = 0,
    val globalPendingPermissionCount: Int = 0,
    val allPendingPermissions: List<PendingPermission> = emptyList(),

    // Projects & sessions on active server
    val projects: List<ProjectSummary> = emptyList(),
    val selectedProjectId: String? = null,
    val draftProjectId: String? = null,
    val draftWorktreePath: String? = null,
    val gitWorktreeOverridePath: String? = null,
    val lastProjectByServer: Map<String, String> = emptyMap(),
    val sessions: List<SessionSummary> = emptyList(),
    val drawerSearchQuery: String = "",
    val drawerSearchRemoteHits: List<SessionSearchHit> = emptyList(),
    val isSearchingRemoteSessions: Boolean = false,
    val sessionSearchUnsupported: Boolean = false,
    val drawerSearchRemoteError: String? = null,
    val showArchivedSessions: Boolean = false,
    val drawerAttentionOnly: Boolean = false,
    val drawerSortMode: DrawerSortMode = DrawerSortMode.ACTIVITY,
    val drawerCollapsedProjects: Set<String> = emptySet(),
    val activeSessionId: String? = null,
    val activeSessionConfig: SessionConfigOptions = SessionConfigOptions(),
    val recentSessionConfig: RecentSessionConfig? = null,
    val draftMode: String? = null,
    val draftAutoApproveAll: Boolean = false,
    val draftModelManuallySelected: Boolean = false,
    val availableCommands: List<SlashCommandItem> = emptyList(),
    val promptSnippets: List<PromptSnippet> = PromptSnippetHelper.DEFAULT_SNIPPETS,
    val isExportingSession: Boolean = false,
    val pendingSessionExport: SessionExportResponse? = null,
    val parentSessionBreadcrumb: ParentSessionBreadcrumb? = null,
    val sessionBranches: List<SessionSummary> = emptyList(),
    val rootBranchSessionId: String = "",
    val isLoadingBranches: Boolean = false,
    val isMutatingSessionBranch: Boolean = false,
    val btwCard: BtwCardState? = null,

    // Workspace tabs & chat stream
    val selectedTab: WorkspaceTab = WorkspaceTab.CHAT,
    val chatItems: List<ChatItem> = emptyList(),
    val isLoadingHistory: Boolean = false,
    val isSendingPrompt: Boolean = false,
    val pendingDraftPromptText: String? = null,
    val composerText: String = "",
    val stagedAttachments: List<PendingAttachment> = emptyList(),
    val queuedPrompts: List<QueuedPromptItem> = emptyList(),
    val attachmentPreview: AttachmentPreviewState? = null,
    val fileLinkPreview: FileLinkPreviewState? = null,
    val fileMentionState: FileMentionState = FileMentionState(),
    val cachedAttachmentFiles: Map<String, String> = emptyMap(),

    // Subagent tracker & Swarm panel
    val activeAgentActivity: AgentActivity? = null,
    val isLoadingActivity: Boolean = false,
    val childInspector: ChildInspectorState? = null,
    /** Locally persisted childId → parentId registry for the active server. */
    val childSessionRegistry: Map<String, String> = emptyMap(),

    // Permission approval sheet
    val activePermissionSheet: PendingPermission? = null,
    val respondingPermissionIds: Set<String> = emptySet(),

    // Diff tab
    val diffFiles: List<GitDiffFile> = emptyList(),
    val rawUnifiedDiff: String = "",
    val selectedDiffFilePath: String? = null,
    val diffStaged: Boolean = false,
    val isLoadingDiff: Boolean = false,
    val diffError: String? = null,

    // Files & Git tab
    val currentTreePath: String = "",
    val treeEntries: List<FileTreeEntry> = emptyList(),
    val isLoadingTree: Boolean = false,
    val openedFile: FileContentResponse? = null,
    val isLoadingFile: Boolean = false,
    val gitStatus: GitStatusResponse? = null,
    val gitLog: List<GitLogEntry> = emptyList(),
    val isLoadingGit: Boolean = false,
    val filesError: String? = null,
    val commitDiffSheet: CommitDiffSheetState? = null,
    val gitBranches: GitBranchesResponse? = null,
    val isLoadingGitBranches: Boolean = false,
    val isCheckingOutBranch: Boolean = false,
    val gitBranchesError: String? = null,
    val gitBranchesUnsupported: Boolean = false,
    val gitWriteUnsupported: Boolean = false,
    val isMutatingGitWrite: Boolean = false,
    val gitWriteError: String? = null,
    val gitCommitSuccessCount: Int = 0,
    val checkpoints: List<CheckpointInfo> = emptyList(),
    val isLoadingCheckpoints: Boolean = false,
    val checkpointsError: String? = null,
    val checkpointsUnsupported: Boolean = false,
    val selectedCheckpointTurnId: String? = null,
    val checkpointDiff: CheckpointDiffResponse? = null,
    val isLoadingCheckpointDiff: Boolean = false,
    val checkpointDiffError: String? = null,
    val isRestoringCheckpoint: Boolean = false,

    // Git Worktrees sheet
    val worktreesProjectId: String? = null,
    val worktrees: List<WorktreeInfo> = emptyList(),
    val isLoadingWorktrees: Boolean = false,
    val isMutatingWorktree: Boolean = false,
    val worktreesError: String? = null,
    val worktreesUnsupported: Boolean = false,

    // Account quota & AI credits
    val quotaSnapshot: QuotaSnapshot? = null,
    val isLoadingQuota: Boolean = false,
    val quotaError: String? = null,

    // Remote server platform, proxy status & ACP warm pool
    val activeServerPlatform: String = "",
    val warmPoolStatus: WarmPoolStatus? = null,
    val proxyStatus: ProxyStatus? = null,
    val isLoadingProxy: Boolean = false,
    val isUpdatingProxy: Boolean = false,
    val proxyError: String? = null,
    val proxyUnsupported: Boolean = false,

    // Official Antigravity Ecosystem (MCP / Plugins / Agents)
    val mcpResponse: McpListResponse? = null,
    val isLoadingMcp: Boolean = false,
    val mcpError: String? = null,
    val mcpUnsupported: Boolean = false,
    val mutatingMcpNames: Set<String> = emptySet(),
    val isAddingMcp: Boolean = false,

    val pluginsResponse: PluginListResponse? = null,
    val isLoadingPlugins: Boolean = false,
    val pluginsError: String? = null,
    val pluginsUnsupported: Boolean = false,
    val mutatingPluginNames: Set<String> = emptySet(),
    val isInstallingPlugin: Boolean = false,

    val agentsResponse: AgentListResponse? = null,
    val isLoadingAgents: Boolean = false,
    val agentsError: String? = null,
    val agentsUnsupported: Boolean = false,

    // Pairing & settings
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val isPairingInProgress: Boolean = false,
    val pairingError: String? = null,
    val pairingSuccessServerName: String? = null,
    val pairingInfo: PairingInfoResponse? = null,
    val isLoadingPairingInfo: Boolean = false,
    val pairingInfoError: String? = null,
    val pairingInfoUnsupported: Boolean = false,
    val isRotatingPairingToken: Boolean = false,
    val rotatedPairingResult: PairingRotateResponse? = null,
    val isMutatingProject: Boolean = false,
    val projectMutationError: String? = null,
    val diagnosticsSnapshot: DiagnosticsSnapshot? = null,
    val isLoadingDiagnostics: Boolean = false,
    val diagnosticsError: String? = null,
    val diagnosticsUnsupported: Boolean = false,
    val hideLowRiskActionsOnLockscreen: Boolean = true,
    val globalAutoApproveAll: Boolean = false,
    val isLoadingSystemPermissions: Boolean = false,
    val isUpdatingSystemPermissions: Boolean = false,
    val systemPermissionsUnsupported: Boolean = false,
    val snackbarMessage: String? = null
) {
    val activeServer: ServerProfile?
        get() = servers.firstOrNull { it.id == activeServerId }

    val activeSession: SessionSummary?
        get() = sessions.firstOrNull { it.sessionId == activeSessionId }

    val isActiveSessionRunning: Boolean
        get() = activeSession?.parsedStatus?.isActive == true

    val hasBranchTree: Boolean
        get() = sessionBranches.size > 1 || activeSession?.isBranch == true

    val effectiveActiveAgentActivity: AgentActivity?
        get() {
            val raw = activeAgentActivity ?: activeSession?.agentActivity ?: return null
            val status = activeSession?.parsedStatus ?: SessionStatus.IDLE
            return raw.reconciledForSessionStatus(status)
        }

    val activeContextUsage: ContextUsage?
        get() = activeSession?.contextUsage

    val activeSessionMetrics: SessionMetrics?
        get() = activeSession?.metrics

    val activeProject: ProjectSummary?
        get() {
            val session = activeSession
            if (session != null) {
                val pid = session.projectId.ifBlank { null } ?: return null
                return projects.firstOrNull { it.id == pid }
            }
            val filterId = selectedProjectId?.takeUnless { it == PROJECT_FILTER_NONE }
            return projects.firstOrNull { it.id == filterId }
        }

    val activeSessionWorktreePath: String?
        get() = gitWorktreeOverridePath?.trim()?.ifBlank { null }
            ?: WorktreePathHelper.deriveSessionWorktreePath(activeSession, activeProject?.path)

    val activeSessionWorktreeSlug: String?
        get() = activeSessionWorktreePath?.let { WorktreePathHelper.slugFromWorktreePath(it) }

    val draftWorktreeSlug: String?
        get() = WorktreePathHelper.slugFromWorktreePath(draftWorktreePath)

    val activeBranchName: String?
        get() = gitBranches?.current?.ifBlank { null }
            ?: gitStatus?.branch?.ifBlank { null }
            ?: activeProject?.gitBranch?.ifBlank { null }

    /**
     * Resolves the target workspace for starting a zero-session draft conversation:
     * 1. Explicit draft selection (`No Project` or existing project)
     * 2. Last active conversation's project on this server
     * 3. Most recently updated session's project (or `No Project`)
     * 4. Active sidebar filter (if explicit project or `No Project`)
     * 5. First workspace if any, else `No Project`.
     */
    val effectiveDraftProjectId: String
        get() {
            val explicit = draftProjectId
            if (explicit != null) {
                if (explicit == PROJECT_FILTER_NONE) return PROJECT_FILTER_NONE
                if (projects.any { it.id == explicit }) return explicit
            }

            val lastForServer = activeServerId?.let { lastProjectByServer[it] }
            if (lastForServer != null) {
                if (lastForServer == PROJECT_FILTER_NONE) return PROJECT_FILTER_NONE
                if (projects.any { it.id == lastForServer }) return lastForServer
            }

            val latestSession = sessions.maxByOrNull { it.safeUpdatedAt }
            if (latestSession != null) {
                if (latestSession.isProjectless) return PROJECT_FILTER_NONE
                if (projects.any { it.id == latestSession.projectId }) return latestSession.projectId
            }

            val filter = selectedProjectId
            if (filter == PROJECT_FILTER_NONE) return PROJECT_FILTER_NONE
            if (filter != null && projects.any { it.id == filter }) return filter

            return projects.firstOrNull()?.id ?: PROJECT_FILTER_NONE
        }

    val effectiveDraftProject: ProjectSummary?
        get() = effectiveDraftProjectId
            .takeUnless { it == PROJECT_FILTER_NONE }
            ?.let { pid -> projects.firstOrNull { it.id == pid } }

    val mentionContextProjectId: String?
        get() {
            val active = activeSession
            if (active != null) {
                return active.projectId.trim().ifBlank { null }
            }
            return effectiveDraftProjectId.takeUnless { it == PROJECT_FILTER_NONE }
        }

    /** Subagent / Swarm worker session ids that must not appear as top-level drawer entries. */
    val childSessionIds: Set<String>
        get() = ChildSessionDetector.detectChildSessionIds(
            sessions = sessions,
            extraActivities = listOf(activeAgentActivity),
            registry = childSessionRegistry
        )

    val isChildInspectorRunning: Boolean
        get() {
            val inspector = childInspector ?: return false
            return ChildSessionDetector.isChildRunning(
                childSessionId = inspector.sessionId,
                sessions = sessions,
                parentActivity = effectiveActiveAgentActivity
            )
        }

    private val projectScopedTopLevelSessions: List<SessionSummary>
        get() {
            val topLevel = ChildSessionDetector.visibleTopLevelSessions(
                sessions = sessions,
                childIds = childSessionIds,
                activeSessionId = activeSessionId
            )
            return when (selectedProjectId) {
                null -> topLevel
                PROJECT_FILTER_NONE -> topLevel.filter { it.isProjectless }
                else -> topLevel.filter { it.projectId == selectedProjectId }
            }
        }

    val archivedCountInScope: Int
        get() = projectScopedTopLevelSessions.count { it.archived }

    private fun pendingCountsForActiveServer(): Map<String, Int> {
        val srvId = activeServerId ?: return emptyMap()
        if (allPendingPermissions.isEmpty()) return emptyMap()
        return allPendingPermissions
            .asSequence()
            .filter { it.serverId == srvId }
            .groupingBy { it.sessionId }
            .eachCount()
    }

    val attentionCountInScope: Int
        get() {
            val pendingBySession = pendingCountsForActiveServer()
            return projectScopedTopLevelSessions.count { session ->
                if (session.archived) return@count false
                val livePending = maxOf(session.pendingPermissionCount, pendingBySession[session.sessionId] ?: 0)
                session.effectiveAttentionState(livePending).needsAttention
            }
        }

    val unreadCountInScope: Int
        get() = projectScopedTopLevelSessions.count { !it.archived && it.effectiveHasUnread }

    val filteredSessions: List<SessionSummary>
        get() {
            val base = projectScopedTopLevelSessions
            val pendingBySession = pendingCountsForActiveServer()
            val afterArchive = if (showArchivedSessions) {
                base
            } else {
                base.filterNot { it.archived }
            }
            val afterAttention = if (!drawerAttentionOnly) {
                afterArchive
            } else {
                afterArchive.filter { session ->
                    val livePending = maxOf(session.pendingPermissionCount, pendingBySession[session.sessionId] ?: 0)
                    session.effectiveAttentionState(livePending).needsAttention
                }
            }
            val q = drawerSearchQuery.trim().lowercase()
            val afterSearch = if (q.isEmpty()) {
                afterAttention
            } else {
                val projectsById = projects.associateBy { it.id }
                afterAttention.filter { session ->
                    val proj = projectsById[session.projectId]
                    session.title.contains(q, ignoreCase = true) ||
                        session.displayTitle.contains(q, ignoreCase = true) ||
                        session.sessionId.contains(q, ignoreCase = true) ||
                        session.branchLabel.contains(q, ignoreCase = true) ||
                        session.cwd.contains(q, ignoreCase = true) ||
                        (proj != null && (
                            proj.name.contains(q, ignoreCase = true) ||
                                proj.gitBranch.contains(q, ignoreCase = true) ||
                                proj.path.contains(q, ignoreCase = true)
                            ))
                }
            }
            val comparator = when (drawerSortMode) {
                DrawerSortMode.RECENT -> compareBy<SessionSummary> { it.archived }
                    .thenByDescending { it.pinned }
                    .thenByDescending { it.pinnedAt }
                    .thenByDescending { it.safeUpdatedAt }
                DrawerSortMode.ACTIVITY -> compareBy<SessionSummary> { it.archived }
                    .thenBy { session ->
                        val livePending = maxOf(session.pendingPermissionCount, pendingBySession[session.sessionId] ?: 0)
                        session.effectiveAttentionState(livePending).priority
                    }
                    .thenByDescending { it.pinned }
                    .thenByDescending { it.pinnedAt }
                    .thenByDescending { it.safeUpdatedAt }
            }
            return afterSearch.sortedWith(comparator)
        }

    val drawerMessageMatches: List<SessionSearchHit>
        get() {
            if (drawerSearchQuery.trim().length < 2 || sessionSearchUnsupported) return emptyList()
            val childIds = childSessionIds
            val localVisibleIds = filteredSessions.mapTo(hashSetOf()) { it.sessionId }
            return drawerSearchRemoteHits.filter { hit ->
                if (hit.sessionId.isBlank() || hit.sessionId in childIds) return@filter false
                val matchesProjectFilter = when (selectedProjectId) {
                    null -> true
                    PROJECT_FILTER_NONE -> hit.projectId.isBlank()
                    else -> hit.projectId == selectedProjectId
                }
                if (!matchesProjectFilter) return@filter false
                if (!showArchivedSessions && hit.archived) return@filter false
                hit.matchSource.equals("message", ignoreCase = true) || hit.sessionId !in localVisibleIds
            }
        }

    val activeSessionPendingPermissions: List<PendingPermission>
        get() {
            val sid = activeSessionId ?: return emptyList()
            val srvId = activeServerId ?: return emptyList()
            return allPendingPermissions.filter { it.serverId == srvId && it.sessionId == sid }
        }

    val hasGlobalActiveTasks: Boolean
        get() = globalRunningCount > 0 || globalPendingPermissionCount > 0

    val mcpServers: List<McpServerItem>
        get() = mcpResponse?.servers.orEmpty()

    val plugins: List<PluginItem>
        get() = pluginsResponse?.plugins.orEmpty()

    val agents: List<AgentItem>
        get() = agentsResponse?.agents.orEmpty()

    val showProxyEntryInDrawer: Boolean
        get() = activeServer != null && (
            proxyStatus != null || activeServerPlatform.startsWith("windows", ignoreCase = true)
            )

    companion object {
        const val PROJECT_FILTER_NONE = "__none__"
    }
}
