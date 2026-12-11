package com.agymobile.data.repository

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.content.FileProvider
import androidx.room.withTransaction
import com.agymobile.data.local.AgyDatabase
import com.agymobile.data.local.CachedEventEntity
import com.agymobile.data.local.ProjectEntity
import com.agymobile.data.local.ServerEntity
import com.agymobile.data.local.SessionEntity
import com.agymobile.data.remote.BridgeRestClient
import com.agymobile.data.remote.BridgeWebSocketClient
import com.agymobile.data.remote.NetworkMonitor
import com.agymobile.data.remote.PairingUriParser
import com.agymobile.data.remote.ProjectFilesFetchResult
import com.agymobile.data.security.AndroidKeystoreTokenVault
import com.agymobile.data.security.TokenVault
import com.agymobile.model.AddMcpServerRequest
import com.agymobile.model.AgentActivity
import com.agymobile.model.AgentListResponse
import com.agymobile.model.AgyJson
import com.agymobile.model.ApiErrorCode
import com.agymobile.model.AttachmentPreviewState
import com.agymobile.model.AttachmentSummary
import com.agymobile.model.AttachmentUploadResult
import com.agymobile.model.BridgeApiException
import com.agymobile.model.BridgeOptionalResult
import com.agymobile.model.BtwResponse
import com.agymobile.model.CancelSessionRequest
import com.agymobile.model.CancelSessionResponse
import com.agymobile.model.ChatItem
import com.agymobile.model.CheckpointDiffResponse
import com.agymobile.model.CheckpointListResponse
import com.agymobile.model.CheckpointRestoreResponse
import com.agymobile.model.ConnectionState
import com.agymobile.model.ContextUsage
import com.agymobile.model.CreateProjectRequest
import com.agymobile.model.CreateSessionRequest
import com.agymobile.model.CreateWorktreeRequest
import com.agymobile.model.CreateWorktreeResponse
import com.agymobile.model.DiagnosticsSnapshot
import com.agymobile.model.DrawerSortMode
import com.agymobile.model.EventEnvelope
import com.agymobile.model.EventType
import com.agymobile.model.FileContentResponse
import com.agymobile.model.FileTreeResponse
import com.agymobile.model.ForkSessionRequest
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
import com.agymobile.model.IndexedFile
import com.agymobile.model.InstallPluginRequest
import com.agymobile.model.MarkSessionReadResponse
import com.agymobile.model.McpListResponse
import com.agymobile.model.PairingInfoResponse
import com.agymobile.model.PairingRotateResponse
import com.agymobile.model.PatchSessionConfigRequest
import com.agymobile.model.PatchSessionMetaRequest
import com.agymobile.model.PendingAttachment
import com.agymobile.model.PendingPermission
import com.agymobile.model.PendingPermissionWire
import com.agymobile.model.PluginListResponse
import com.agymobile.model.ProjectFileSearchResult
import com.agymobile.model.ProjectSummary
import com.agymobile.model.PromptMode
import com.agymobile.model.PromptRequest
import com.agymobile.model.PromptResponse
import com.agymobile.model.ProxyStatus
import com.agymobile.model.QueuedPromptItem
import com.agymobile.model.QuotaSnapshot
import com.agymobile.model.RecentSessionConfig
import com.agymobile.model.ReloadProxyRequest
import com.agymobile.model.RespondPermissionResponse
import com.agymobile.model.RewindSessionRequest
import com.agymobile.model.RewindSessionResponse
import com.agymobile.model.ServerInfo
import com.agymobile.model.ServerProfile
import com.agymobile.model.SessionActivityResponse
import com.agymobile.model.SessionAttentionState
import com.agymobile.model.SessionBranchesResponse
import com.agymobile.model.SessionConfigOptions
import com.agymobile.model.SessionConfigTemplate
import com.agymobile.model.SessionExportResponse
import com.agymobile.model.SessionMetrics
import com.agymobile.model.SessionSearchResponse
import com.agymobile.model.SessionStatus
import com.agymobile.model.SessionSummary
import com.agymobile.model.SessionUpdateKind
import com.agymobile.model.SlashCommandItem
import com.agymobile.model.SyncTruncatedPayload
import com.agymobile.model.SystemPermissionsStatus
import com.agymobile.model.ThemeMode
import com.agymobile.model.ToolCallStatus
import com.agymobile.model.TurnMetrics
import com.agymobile.model.UpdateProxyRequest
import com.agymobile.model.WarmPoolStatus
import com.agymobile.model.WorktreesListResponse
import com.agymobile.service.ActiveTaskMonitorService
import com.agymobile.service.NotificationHelper
import com.agymobile.state.PROJECT_FILTER_NONE
import com.agymobile.ui.components.FileLinkResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Full data & realtime orchestration repository connecting:
 * - Room cache (`AgyDatabase`, v3 with `context_usage_json` & `agent_activity_json`)
 * - Android Keystore AES-256-GCM Bearer tokens (`TokenVault`)
 * - REST API (`BridgeRestClient`)
 * - Persistent WebSockets (`BridgeWebSocketClient`) with `after_seq` replay
 * - Per-session incremental timeline with 40ms UI throttling and durable replay
 * - Optimistic user message rendering & mid-run interjection queue management
 * - Subagent tracker & Swarm panel live activity state
 * - Network transition monitor (`NetworkMonitor`) & Foreground service / graded notifications
 */
class AgyRepository(
    private val appContext: Context,
    private val db: AgyDatabase,
    private val tokenVault: TokenVault,
    private val restClient: BridgeRestClient
) : AgyRepositoryContract {

    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val computeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val appPrefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val serverDao = db.serverDao()
    private val projectDao = db.projectDao()
    private val sessionDao = db.sessionDao()
    private val cachedEventDao = db.cachedEventDao()

    private val wsClients = ConcurrentHashMap<String, BridgeWebSocketClient>()
    private val wsJobs = ConcurrentHashMap<String, Job>()
    private val refreshJobs = ConcurrentHashMap<String, Job>()
    private val removedServerIds = ConcurrentHashMap.newKeySet<String>()
    private val lastAppliedSeqByServer = ConcurrentHashMap<String, AtomicLong>()
    private val persistedEventsSinceTrim = ConcurrentHashMap<String, AtomicInteger>()
    private val sessionIndexMutex = Mutex()
    private val sessionIndexRevisions = mutableMapOf<String, Long>()
    private val sessionConfigs = ConcurrentHashMap<String, MutableStateFlow<SessionConfigOptions>>()
    private val serverConfigTemplates = ConcurrentHashMap<String, SessionConfigOptions>()
    private val serverDraftConfigs = ConcurrentHashMap<String, MutableStateFlow<SessionConfigOptions>>()
    private val draftManuallySelectedServers = ConcurrentHashMap.newKeySet<String>()
    private val serverCommandTemplates = ConcurrentHashMap<String, List<SlashCommandItem>>()
    private val serverDraftCommands = ConcurrentHashMap<String, MutableStateFlow<List<SlashCommandItem>>>()
    private val sessionCommands = ConcurrentHashMap<String, MutableStateFlow<List<SlashCommandItem>>>()
    private val sessionStreams = ConcurrentHashMap<String, SessionStreamController>()
    private val serverHistoryStates = ConcurrentHashMap<String, SessionHistoryState>()
    private val notifiedPermissionIds = ConcurrentHashMap.newKeySet<String>()
    private val parkedIdleSessions = ConcurrentHashMap.newKeySet<String>()
    private val prewarmUnsupportedServers: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val filesEndpointUnsupportedServers: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val projectFileIndexCache = ConcurrentHashMap<String, CachedProjectFileIndex>()
    private val sessionWorktreePaths = ConcurrentHashMap<String, String>()
    private val sessionReadOverrides = ConcurrentHashMap<String, MarkSessionReadResponse>()
    private val sessionReadVersion = MutableStateFlow(0L)
    private val rotatingTokenServerIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val hideLowRiskMutated = AtomicBoolean(false)
    private val themeModeMutated = AtomicBoolean(false)
    private val drawerSortModeMutated = AtomicBoolean(false)
    private val drawerCollapsedMutated = AtomicBoolean(false)
    private val lastConnectedMutated = AtomicBoolean(false)

    private data class CachedProjectFileIndex(
        val fetchedAtMs: Long,
        val files: List<IndexedFile>,
        val total: Int,
        val truncated: Boolean,
        val isFallbackRootTree: Boolean
    )

    private val _connectionStates = MutableStateFlow<Map<String, ConnectionState>>(emptyMap())
    override val connectionStates: StateFlow<Map<String, ConnectionState>> = _connectionStates.asStateFlow()

    private val _authBanners = MutableStateFlow<Map<String, String?>>(emptyMap())
    override val authBanners: StateFlow<Map<String, String?>> = _authBanners.asStateFlow()

    private val _allPendingPermissions = MutableStateFlow<List<PendingPermission>>(emptyList())
    override val allPendingPermissions: StateFlow<List<PendingPermission>> = _allPendingPermissions.asStateFlow()

    private val _globalRunningCount = MutableStateFlow(0)
    override val globalRunningCount: StateFlow<Int> = _globalRunningCount.asStateFlow()

    private val _hideLowRiskOnLockscreen = MutableStateFlow(true)
    override val hideLowRiskOnLockscreen: StateFlow<Boolean> = _hideLowRiskOnLockscreen.asStateFlow()

    private val _themeMode = MutableStateFlow(ThemeMode.SYSTEM)
    override val themeMode: StateFlow<ThemeMode> = _themeMode.asStateFlow()

    private val _drawerSortMode = MutableStateFlow(DrawerSortMode.ACTIVITY)
    override val drawerSortMode: StateFlow<DrawerSortMode> = _drawerSortMode.asStateFlow()

    private val _drawerCollapsedProjects = MutableStateFlow<Set<String>>(emptySet())
    override val drawerCollapsedProjects: StateFlow<Set<String>> = _drawerCollapsedProjects.asStateFlow()

    private val _proxyStatuses = MutableStateFlow<Map<String, ProxyStatus?>>(emptyMap())
    override val proxyStatuses: StateFlow<Map<String, ProxyStatus?>> = _proxyStatuses.asStateFlow()

    private val _serverPlatforms = MutableStateFlow<Map<String, String>>(emptyMap())
    override val serverPlatforms: StateFlow<Map<String, String>> = _serverPlatforms.asStateFlow()

    private val _lastConnectedServerId = MutableStateFlow<String?>(null)
    override val lastConnectedServerId: StateFlow<String?> = _lastConnectedServerId.asStateFlow()

    private val _recentSessionConfigs = MutableStateFlow<Map<String, RecentSessionConfig>>(emptyMap())
    override val recentSessionConfigs: StateFlow<Map<String, RecentSessionConfig>> =
        _recentSessionConfigs.asStateFlow()

    private val _warmPoolStatuses = MutableStateFlow<Map<String, WarmPoolStatus?>>(emptyMap())
    override val warmPoolStatuses: StateFlow<Map<String, WarmPoolStatus?>> =
        _warmPoolStatuses.asStateFlow()

    private val _turnCheckpointSignals = MutableSharedFlow<String>(extraBufferCapacity = 16)
    override val turnCheckpointSignals: Flow<String> = _turnCheckpointSignals.asSharedFlow()

    private val _syncTruncatedSignals = MutableSharedFlow<SyncTruncatedSignal>(extraBufferCapacity = 16)
    override val syncTruncatedSignals: Flow<SyncTruncatedSignal> = _syncTruncatedSignals.asSharedFlow()

    private val _epochResetSignals = MutableSharedFlow<String>(extraBufferCapacity = 16)
    override val epochResetSignals: Flow<String> = _epochResetSignals.asSharedFlow()

    private val childRegistryLock = Any()
    private val _childSessionRegistry = MutableStateFlow<Map<String, Map<String, String>>>(emptyMap())
    override val childSessionRegistry: StateFlow<Map<String, Map<String, String>>> =
        _childSessionRegistry.asStateFlow()

    private val networkMonitor = NetworkMonitor(
        context = appContext,
        scope = repoScope,
        onNetworkChanged = {
            wsClients.values.forEach { it.reconnectNow() }
        }
    )

    override val servers: Flow<List<ServerProfile>> =
        serverDao.observeAll().map { list -> list.map { it.toDomain() } }

    init {
        repoScope.launch(Dispatchers.IO) {
            hydratePrefsCachesAsync()
        }
        observeActiveTasksForForegroundService()
    }

    private fun hydratePrefsCachesAsync() {
        val loadedHideLowRisk = runCatching {
            appPrefs.getBoolean(KEY_HIDE_LOW_RISK_LOCKSCREEN, true)
        }.getOrDefault(true)
        if (!hideLowRiskMutated.get()) {
            _hideLowRiskOnLockscreen.value = loadedHideLowRisk
        }

        val loadedTheme = runCatching {
            ThemeMode.fromStorage(appPrefs.getString(KEY_THEME_MODE, null))
        }.getOrDefault(ThemeMode.SYSTEM)
        if (!themeModeMutated.get()) {
            _themeMode.value = loadedTheme
        }

        val loadedSortMode = runCatching {
            DrawerSortMode.fromStorage(appPrefs.getString(KEY_DRAWER_SORT_MODE, null))
        }.getOrDefault(DrawerSortMode.ACTIVITY)
        if (!drawerSortModeMutated.get()) {
            _drawerSortMode.value = loadedSortMode
        }

        val loadedCollapsed = runCatching {
            appPrefs.getStringSet(KEY_DRAWER_COLLAPSED_PROJECTS, emptySet())
                ?.mapNotNull { it.trim().ifBlank { null } }
                ?.toSet()
                .orEmpty()
        }.getOrDefault(emptySet())
        if (!drawerCollapsedMutated.get()) {
            _drawerCollapsedProjects.value = loadedCollapsed
        }

        val loadedLastConnected = runCatching {
            appPrefs.getString(KEY_LAST_CONNECTED_SERVER_ID, null)?.trim()?.ifBlank { null }
        }.getOrNull()
        if (!lastConnectedMutated.get() && (loadedLastConnected == null || loadedLastConnected !in removedServerIds)) {
            _lastConnectedServerId.value = loadedLastConnected
        }

        val loadedConfigs = loadConfigTemplatesFromPrefs(appPrefs)
        for ((srvId, cfg) in loadedConfigs) {
            if (srvId in removedServerIds) continue
            if (serverConfigTemplates.putIfAbsent(srvId, cfg) == null) {
                refreshDraftConfigFlow(srvId)
            }
        }

        val loadedCommands = loadCommandTemplatesFromPrefs(appPrefs)
        for ((srvId, cmds) in loadedCommands) {
            if (srvId in removedServerIds) continue
            if (serverCommandTemplates.putIfAbsent(srvId, cmds) == null) {
                serverDraftCommands[srvId]?.update { existing -> existing.ifEmpty { cmds } }
            }
        }

        val loadedRecent = loadAllRecentSessionConfigsFromPrefs()
            .filterKeys { it !in removedServerIds }
        if (loadedRecent.isNotEmpty()) {
            _recentSessionConfigs.update { current -> loadedRecent + current }
            for (srvId in loadedRecent.keys) {
                refreshDraftConfigFlow(srvId)
            }
        }

        val loadedChildren = loadChildSessionRegistryFromPrefs()
        if (loadedChildren.isNotEmpty()) {
            synchronized(childRegistryLock) {
                val current = _childSessionRegistry.value
                val merged = LinkedHashMap<String, Map<String, String>>()
                for ((srvId, diskMap) in loadedChildren) {
                    if (srvId in removedServerIds) continue
                    val inMem = current[srvId]
                    merged[srvId] = if (inMem != null) diskMap + inMem else diskMap
                }
                for ((srvId, inMem) in current) {
                    if (srvId !in merged && srvId !in removedServerIds) {
                        merged[srvId] = inMem
                    }
                }
                _childSessionRegistry.value = merged
            }
        }
    }

    private fun observeActiveTasksForForegroundService() {
        repoScope.launch {
            sessionDao.observeGlobalRunningCount().collect { count ->
                _globalRunningCount.value = count
            }
        }
        repoScope.launch {
            combine(
                _globalRunningCount,
                _allPendingPermissions
            ) { running, perms ->
                running to perms.size
            }.collect { (running, permCount) ->
                if (running > 0 || permCount > 0) {
                    ActiveTaskMonitorService.startOrUpdate(appContext, running, permCount)
                }
            }
        }
    }

    override fun observeProjects(serverId: String): Flow<List<ProjectSummary>> =
        projectDao.observeByServer(serverId).map { list -> list.map { it.toDomain() } }

    override fun observeSessions(serverId: String): Flow<List<SessionSummary>> =
        combine(sessionDao.observeByServer(serverId), sessionReadVersion) { list, _ ->
            list.map { entity ->
                var domain = entity.toDomain()
                val key = sessionKey(serverId, domain.sessionId)
                val wt = sessionWorktreePaths[key]
                if (!wt.isNullOrBlank()) {
                    domain = domain.copy(worktreePath = wt)
                }
                val readCursor = sessionReadOverrides[key]
                if (readCursor != null) {
                    domain = domain.copy(
                        lastReadSeq = readCursor.lastReadSeq,
                        latestSeq = readCursor.latestSeq,
                        hasUnread = readCursor.hasUnread,
                        pendingPermissionCount = readCursor.pendingPermissionCount,
                        attentionState = readCursor.attentionState
                    )
                }
                domain
            }
        }

    override fun observeChatItems(serverId: String, sessionId: String): Flow<List<ChatItem>> {
        val controller = streamFor(serverId, sessionId)
        computeScope.launch { controller.ensureHydrated() }
        return controller.chatItems.asStateFlow()
    }

    override fun observeSessionConfig(serverId: String, sessionId: String): StateFlow<SessionConfigOptions> =
        configFlowFor(serverId, sessionId).asStateFlow()

    override fun observeServerDraftConfig(serverId: String): StateFlow<SessionConfigOptions> =
        serverDraftConfigs.computeIfAbsent(serverId) {
            val template = serverConfigTemplates[serverId] ?: SessionConfigOptions()
            val pref = _recentSessionConfigs.value[serverId]
            MutableStateFlow(RecentSessionConfigHelper.buildDraftConfig(template, pref))
        }.asStateFlow()

    override fun observeServerDraftCommands(serverId: String): StateFlow<List<SlashCommandItem>> {
        val cleanServerId = serverId.trim()
        if (cleanServerId.isEmpty()) {
            return MutableStateFlow<List<SlashCommandItem>>(emptyList()).asStateFlow()
        }
        return serverDraftCommands.computeIfAbsent(cleanServerId) {
            MutableStateFlow(serverCommandTemplates[cleanServerId].orEmpty())
        }.asStateFlow()
    }

    override fun observeSessionCommands(serverId: String, sessionId: String): StateFlow<List<SlashCommandItem>> =
        commandsFlowFor(serverId, sessionId).asStateFlow()

    override fun observeAgentActivity(serverId: String, sessionId: String): Flow<AgentActivity?> {
        val controller = streamFor(serverId, sessionId)
        computeScope.launch { controller.ensureHydrated() }
        return controller.agentActivity.asStateFlow()
    }

    override fun observeQueuedPrompts(serverId: String, sessionId: String): StateFlow<List<QueuedPromptItem>> =
        streamFor(serverId, sessionId).queuedPrompts.asStateFlow()

    private fun sessionKey(serverId: String, sessionId: String): String = "$serverId::$sessionId"

    private fun configFlowFor(serverId: String, sessionId: String): MutableStateFlow<SessionConfigOptions> =
        sessionConfigs.computeIfAbsent(sessionKey(serverId, sessionId)) {
            MutableStateFlow(SessionConfigOptions())
        }

    private fun commandsFlowFor(serverId: String, sessionId: String): MutableStateFlow<List<SlashCommandItem>> =
        sessionCommands.computeIfAbsent(sessionKey(serverId, sessionId)) {
            MutableStateFlow(emptyList())
        }

    private fun streamFor(serverId: String, sessionId: String): SessionStreamController =
        sessionStreams.computeIfAbsent(sessionKey(serverId, sessionId)) {
            SessionStreamController(serverId = serverId, sessionId = sessionId)
        }

    private fun loadChildSessionRegistryFromPrefs(): Map<String, Map<String, String>> {
        val raw = runCatching { appPrefs.getStringSet(KEY_CHILD_SESSION_REGISTRY, emptySet()) }
            .getOrNull()
            .orEmpty()
        if (raw.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, MutableMap<String, String>>()
        for (entry in raw) {
            val parts = entry.split(CHILD_REGISTRY_SEPARATOR)
            if (parts.size != 3) continue
            val (srvId, childId, parentId) = parts.map { it.trim() }
            if (srvId.isEmpty() || childId.isEmpty() || parentId.isEmpty()) continue
            result.getOrPut(srvId) { mutableMapOf() }[childId] = parentId
        }
        return result
    }

    override fun registerChildSession(serverId: String, childSessionId: String, parentSessionId: String) {
        val srvId = serverId.trim()
        val childId = childSessionId.trim()
        val parentId = parentSessionId.trim()
        if (srvId.isEmpty() || childId.isEmpty() || parentId.isEmpty() || childId == parentId) return
        synchronized(childRegistryLock) {
            val current = _childSessionRegistry.value
            if (current[srvId]?.get(childId) == parentId) return
            val serverMap = current[srvId].orEmpty() + (childId to parentId)
            val next = current + (srvId to serverMap)
            _childSessionRegistry.value = next
            val encoded = next.flatMap { (sid, children) ->
                children.map { (cid, pid) ->
                    listOf(sid, cid, pid).joinToString(CHILD_REGISTRY_SEPARATOR)
                }
            }.toSet()
            appPrefs.edit().putStringSet(KEY_CHILD_SESSION_REGISTRY, encoded).apply()
        }
    }

    private fun loadAllRecentSessionConfigsFromPrefs(): Map<String, RecentSessionConfig> {
        val all = appPrefs.all.orEmpty()
        if (all.isEmpty()) return emptyMap()
        val serverIds = linkedSetOf<String>()
        for (key in all.keys) {
            when {
                key.startsWith(KEY_RECENT_MODEL_PREFIX) -> {
                    val id = key.removePrefix(KEY_RECENT_MODEL_PREFIX).trim()
                    if (id.isNotEmpty()) serverIds.add(id)
                }
                key.startsWith(KEY_RECENT_THINKING_PREFIX) -> {
                    val id = key.removePrefix(KEY_RECENT_THINKING_PREFIX).trim()
                    if (id.isNotEmpty()) serverIds.add(id)
                }
            }
        }
        return buildMap {
            for (srvId in serverIds) {
                val model = appPrefs.getString("$KEY_RECENT_MODEL_PREFIX$srvId", null)?.trim().orEmpty()
                val thinking = appPrefs.getString("$KEY_RECENT_THINKING_PREFIX$srvId", null)?.trim().orEmpty()
                val pref = RecentSessionConfig(model = model, thinkingLevel = thinking)
                if (pref.hasAny) {
                    put(srvId, pref)
                }
            }
        }
    }

    private fun refreshDraftConfigFlow(serverId: String) {
        val flow = serverDraftConfigs[serverId] ?: return
        val template = serverConfigTemplates[serverId] ?: SessionConfigOptions()
        val pref = _recentSessionConfigs.value[serverId]
        flow.value = RecentSessionConfigHelper.buildDraftConfig(template, pref)
    }

    private fun recordServerConfigTemplate(serverId: String, cfg: SessionConfigOptions) {
        if (cfg.configOptions.isEmpty() && cfg.modes.isEmpty()) return
        val cleanServerId = serverId.trim()
        if (cleanServerId.isEmpty()) return
        val existing = serverConfigTemplates[cleanServerId]
        val merged = if (existing == null) {
            cfg
        } else {
            SessionConfigOptions(
                configOptions = cfg.configOptions.ifEmpty { existing.configOptions },
                modes = cfg.modes.ifEmpty { existing.modes },
                currentModeId = cfg.currentModeId?.trim()?.ifBlank { null } ?: existing.currentModeId
            )
        }
        if (merged == existing) return
        serverConfigTemplates[cleanServerId] = merged
        persistConfigTemplateToPrefs(appPrefs, cleanServerId, merged)
        refreshDraftConfigFlow(cleanServerId)
    }

    private fun recordServerCommandTemplate(serverId: String, commands: List<SlashCommandItem>) {
        val cleanServerId = serverId.trim()
        if (cleanServerId.isEmpty()) return
        val normalized = normalizeCommandTemplate(commands)
        if (normalized.isEmpty()) return
        val existing = serverCommandTemplates[cleanServerId]
        if (normalized == existing) return
        serverCommandTemplates[cleanServerId] = normalized
        persistCommandTemplateToPrefs(appPrefs, cleanServerId, normalized)
        serverDraftCommands[cleanServerId]?.value = normalized
    }

    override fun markDraftConfigManuallySelected(serverId: String, selected: Boolean) {
        val clean = serverId.trim()
        if (clean.isEmpty()) return
        if (selected) {
            draftManuallySelectedServers.add(clean)
        } else {
            draftManuallySelectedServers.remove(clean)
        }
    }

    private fun setLastConnectedServerId(serverId: String?) {
        val clean = serverId?.trim()?.ifBlank { null }
        lastConnectedMutated.set(true)
        _lastConnectedServerId.value = clean
        appPrefs.edit().apply {
            if (clean == null) {
                remove(KEY_LAST_CONNECTED_SERVER_ID)
            } else {
                putString(KEY_LAST_CONNECTED_SERVER_ID, clean)
            }
        }.apply()
    }

    override suspend fun markServerConnected(serverId: String, connectedAt: Long) {
        val clean = serverId.trim()
        if (clean.isEmpty()) return
        setLastConnectedServerId(clean)
        serverDao.updateLastConnectedAt(clean, connectedAt)
    }

    override fun saveRecentSessionConfig(
        serverId: String,
        model: String?,
        thinkingLevel: String?
    ) {
        val cleanServerId = serverId.trim()
        if (cleanServerId.isEmpty()) return
        val cleanModel = model?.trim()?.ifBlank { null }
        val cleanThinking = thinkingLevel?.trim()?.ifBlank { null }
        if (cleanModel == null && cleanThinking == null) return

        val updated = RecentSessionConfigHelper.mergePreference(
            existing = _recentSessionConfigs.value[cleanServerId],
            model = cleanModel,
            thinkingLevel = cleanThinking
        )
        if (!updated.hasAny) return
        _recentSessionConfigs.update { it + (cleanServerId to updated) }
        appPrefs.edit().apply {
            updated.normalizedModel?.let { putString("$KEY_RECENT_MODEL_PREFIX$cleanServerId", it) }
            updated.normalizedThinkingLevel?.let { putString("$KEY_RECENT_THINKING_PREFIX$cleanServerId", it) }
        }.apply()
        refreshDraftConfigFlow(cleanServerId)
    }

    private fun clearRecentSessionConfig(serverId: String) {
        val cleanServerId = serverId.trim()
        val keys = buildSet {
            add(serverId)
            if (cleanServerId.isNotEmpty()) add(cleanServerId)
        }
        _recentSessionConfigs.update { it - keys }
        for (k in keys) {
            serverConfigTemplates.remove(k)
            serverDraftConfigs.remove(k)
            serverCommandTemplates.remove(k)
            serverDraftCommands.remove(k)?.value = emptyList()
            draftManuallySelectedServers.remove(k)
        }
        appPrefs.edit().apply {
            for (k in keys) {
                remove("$KEY_RECENT_MODEL_PREFIX$k")
                remove("$KEY_RECENT_THINKING_PREFIX$k")
                remove("$KEY_CONFIG_TEMPLATE_PREFIX$k")
                remove("$KEY_COMMAND_TEMPLATE_PREFIX$k")
            }
        }.apply()
    }

    // -------------------------------------------------------------------------
    // Per-Session Incremental O(1) Timeline + Throttled UI + Batched Room Writer
    // -------------------------------------------------------------------------

    private inner class SessionStreamController(
        private val serverId: String,
        private val sessionId: String
    ) {
        val historyState = SessionHistoryState()
        val historyMutex = historyState.mutex
        val historyRevision: Long get() = historyState.revision
        var hasSyncedHistory = false
        private val mutex = Mutex()
        @Volatile
        private var hydrated = false
        private val accumulator = IncrementalChatAccumulator()
        private val optimisticMessages = ArrayList<OptimisticUserMessage>()
        private var uiFlushJob: Job? = null

        val chatItems = MutableStateFlow<List<ChatItem>>(emptyList())
        val queuedPrompts = MutableStateFlow<List<QueuedPromptItem>>(emptyList())
        val agentActivity = MutableStateFlow<AgentActivity?>(null)

        suspend fun ensureHydrated() {
            if (hydrated) return
            serverHistoryState(serverId).mutex.withLock { hydrateFromCache() }
        }

        private suspend fun hydrateFromCache() {
            if (hydrated) return
            val existingEntities = withContext(Dispatchers.IO) {
                cachedEventDao.getBySession(serverId, sessionId)
            }
            val sessionRow = withContext(Dispatchers.IO) {
                sessionDao.getById(serverId, sessionId)
            }
            withContext(Dispatchers.Default) {
                mutex.withLock {
                    if (hydrated) return@withLock
                    hydrated = true
                    val envelopes = existingEntities.map { it.toEnvelope() }
                    val cfgFlow = configFlowFor(serverId, sessionId)
                    accumulator.reset(events = envelopes, initialConfig = cfgFlow.value)
                    pruneConfirmedOptimisticsLocked()
                    val sessionStatus = SessionStatus.fromWire(sessionRow?.status)
                    val snap = accumulator.snapshot(
                        optimisticMessages = optimisticMessages,
                        settleNonTerminal = !sessionStatus.isActive
                    )
                    chatItems.value = snap.items
                    snap.latestConfig?.let { cfg ->
                        if (cfg.configOptions.isNotEmpty() || cfg.modes.isNotEmpty() || cfg.currentModeId != null) {
                            cfgFlow.value = cfg
                            recordServerConfigTemplate(serverId, cfg)
                        }
                    }
                    snap.latestAvailableCommands?.let { cmds ->
                        if (cmds.isNotEmpty()) {
                            val cmdFlow = commandsFlowFor(serverId, sessionId)
                            if (cmdFlow.value.isEmpty()) {
                                cmdFlow.value = cmds
                            }
                            recordServerCommandTemplate(serverId, cmds)
                        }
                    }
                    val cachedActivity = sessionRow?.let { SessionEntity.decodeAgentActivity(it.agentActivityJson) }
                    val resolvedActivity = (snap.latestAgentActivity ?: cachedActivity)
                        ?.reconciledForSessionStatus(sessionStatus)
                    if (resolvedActivity != null && agentActivity.value == null) {
                        agentActivity.value = resolvedActivity
                    }
                }
            }
        }

        suspend fun appendLiveEvent(envelope: EventEnvelope, immediateUi: Boolean) {
            ensureHydrated()
            withContext(Dispatchers.Default) {
                mutex.withLock {
                    val prevActivity = accumulator.latestAgentActivity
                    val changed = accumulator.append(envelope)
                    if (envelope.type == EventType.TURN_STARTED) {
                        pruneConfirmedOptimisticsLocked()
                    }
                    val nextActivity = accumulator.latestAgentActivity
                    if (nextActivity != null && nextActivity !== prevActivity && agentActivity.value != nextActivity) {
                        agentActivity.value = nextActivity
                    }
                    if (immediateUi) {
                        uiFlushJob?.cancel()
                        uiFlushJob = null
                        chatItems.value = accumulator.snapshot(optimisticMessages).items
                    } else if (changed && uiFlushJob?.isActive != true) {
                        uiFlushJob = computeScope.launch {
                            delay(STREAM_UI_THROTTLE_MS)
                            mutex.withLock {
                                chatItems.value = accumulator.snapshot(optimisticMessages).items
                                uiFlushJob = null
                            }
                        }
                    }

                }
            }
        }

        suspend fun resetForEpochReset() {
            // The caller holds historyMutex, fencing every previously started /events load.
            historyState.invalidate()
            withContext(Dispatchers.Default) {
                mutex.withLock {
                    uiFlushJob?.cancel()
                    uiFlushJob = null
                    hydrated = true
                    hasSyncedHistory = false
                    optimisticMessages.clear()
                    accumulator.reset(
                        events = emptyList(),
                        initialConfig = configFlowFor(serverId, sessionId).value
                    )
                    chatItems.value = emptyList()
                    agentActivity.value = null
                    queuedPrompts.value = emptyList()
                }
            }
        }

        suspend fun resetAfterRewind(events: List<EventEnvelope>): AccumulatedSessionTimeline {
            return withContext(Dispatchers.Default) {
                mutex.withLock {
                    hydrated = true
                    uiFlushJob?.cancel()
                    uiFlushJob = null
                    val cfgFlow = configFlowFor(serverId, sessionId)
                    accumulator.reset(events = events, initialConfig = cfgFlow.value)
                    pruneConfirmedOptimisticsLocked()
                    val snap = accumulator.snapshot(optimisticMessages)
                    chatItems.value = snap.items
                    agentActivity.value = snap.latestAgentActivity
                    snap
                }
            }
        }

        suspend fun appendSyncedEvents(
            events: List<EventEnvelope>,
            settleNonTerminal: Boolean = false
        ): AccumulatedSessionTimeline {
            ensureHydrated()
            return withContext(Dispatchers.Default) {
                mutex.withLock {
                    accumulator.appendAll(events)
                    pruneConfirmedOptimisticsLocked()
                    uiFlushJob?.cancel()
                    uiFlushJob = null
                    val snap = accumulator.snapshot(
                        optimisticMessages = optimisticMessages,
                        settleNonTerminal = settleNonTerminal
                    )
                    chatItems.value = snap.items
                    snap.latestAgentActivity?.let { agentActivity.value = it }
                    snap
                }
            }
        }

        suspend fun addOptimisticMessage(
            text: String,
            attachments: List<AttachmentSummary>
        ): String {
            ensureHydrated()
            val localId = UUID.randomUUID().toString()
            withContext(Dispatchers.Default) {
                mutex.withLock {
                    optimisticMessages.add(
                        OptimisticUserMessage(
                            localId = localId,
                            text = text,
                            attachments = attachments,
                            baselineMaxSeq = accumulator.currentMaxSeq(),
                            timestamp = Instant.now().toString()
                        )
                    )
                    uiFlushJob?.cancel()
                    uiFlushJob = null
                    chatItems.value = accumulator.snapshot(optimisticMessages).items
                }
            }
            return localId
        }

        suspend fun markOptimisticTurnId(localId: String, turnId: String) {
            withContext(Dispatchers.Default) {
                mutex.withLock {
                    val idx = optimisticMessages.indexOfFirst { it.localId == localId }
                    if (idx >= 0) {
                        optimisticMessages[idx] = optimisticMessages[idx].copy(turnId = turnId)
                    }
                    pruneConfirmedOptimisticsLocked()
                    chatItems.value = accumulator.snapshot(optimisticMessages).items
                }
            }
        }

        suspend fun removeOptimisticMessage(localId: String) {
            withContext(Dispatchers.Default) {
                mutex.withLock {
                    val removed = optimisticMessages.removeAll { it.localId == localId }
                    if (removed) {
                        uiFlushJob?.cancel()
                        uiFlushJob = null
                        chatItems.value = accumulator.snapshot(optimisticMessages).items
                    }
                }
            }
        }

        fun upsertQueuedPrompt(item: QueuedPromptItem) {
            queuedPrompts.update { current ->
                val filtered = current.filterNot { it.queueId == item.queueId }
                (filtered + item).sortedBy { it.position }
            }
        }

        fun removeQueuedPrompt(queueId: String) {
            if (queueId.isBlank()) return
            queuedPrompts.update { current ->
                current.filterNot { it.queueId == queueId }
                    .mapIndexed { idx, item -> item.copy(position = idx + 1) }
            }
        }

        fun replaceQueuedPrompts(items: List<QueuedPromptItem>) {
            queuedPrompts.value = items.sortedBy { it.position }
        }

        fun updateAgentActivity(activity: AgentActivity?) {
            if (activity != null) {
                agentActivity.value = activity
            }
        }

        suspend fun reconcileActivityForIdle(): AgentActivity? = mutex.withLock {
            val settledItems = ChatEventAccumulator.reconcileItemsForIdle(chatItems.value)
            if (settledItems !== chatItems.value) {
                chatItems.value = settledItems
            }
            val current = agentActivity.value ?: return@withLock null
            val reconciled = current.reconciledForIdle()
            if (reconciled != current) {
                agentActivity.value = reconciled
            }
            reconciled
        }

        fun dispose() {
            uiFlushJob?.cancel()
        }

        private fun pruneConfirmedOptimisticsLocked() {
            if (optimisticMessages.isEmpty()) return
            optimisticMessages.removeAll { opt -> accumulator.isConfirmedByServer(opt) }
        }
    }

    // -------------------------------------------------------------------------
    // Server Lifecycle & WebSocket Management
    // -------------------------------------------------------------------------

    override suspend fun startMonitoringAllServers() {
        networkMonitor.start()
        val savedServers = serverDao.getAll()
        for (server in savedServers) {
            removedServerIds.remove(server.id)
            connectServer(server.id)
            launchServerRefresh(server.id)
        }
    }

    private fun launchServerRefresh(
        serverId: String,
        afterRefresh: (suspend () -> Unit)? = null
    ) {
        val job = repoScope.launch {
            if (serverId in removedServerIds) return@launch
            refreshServer(serverId)
            if (serverId in removedServerIds) return@launch
            afterRefresh?.invoke()
        }
        refreshJobs.put(serverId, job)?.cancel()
    }

    private fun appliedSeqCounter(serverId: String, initialValue: Long = 0L): AtomicLong =
        lastAppliedSeqByServer.computeIfAbsent(serverId) { AtomicLong(initialValue.coerceAtLeast(0L)) }

    private fun serverHistoryState(serverId: String): SessionHistoryState =
        serverHistoryStates.computeIfAbsent(serverId) { SessionHistoryState() }

    private suspend fun reconcileServerEpochAndSeq(
        serverId: String,
        observedEpoch: String?,
        remoteLatestSeq: Long?,
        resetTargetSeq: Long
    ): Boolean = serverHistoryState(serverId).mutex.withLock {
        reconcileServerEpochAndSeqLocked(serverId, observedEpoch, remoteLatestSeq, resetTargetSeq)
    }

    // The caller holds the server history mutex through reset and every admitted refresh write.
    private suspend fun reconcileServerEpochAndSeqLocked(
        serverId: String,
        observedEpoch: String?,
        remoteLatestSeq: Long?,
        resetTargetSeq: Long
    ): Boolean {
        val cleanEpoch = observedEpoch?.trim().orEmpty()
        val epochKey = "$KEY_DB_EPOCH_PREFIX$serverId"
        val storedEpoch = appPrefs.getString(epochKey, null)?.trim().orEmpty()
        val dbSeq = serverDao.getLastAckedSeq(serverId) ?: 0L
        val memSeq = lastAppliedSeqByServer[serverId]?.get() ?: 0L
        val effectiveLocalSeq = maxOf(dbSeq, memSeq)
        val shouldReset = shouldResetSequenceCursor(
            storedEpoch = storedEpoch,
            observedEpoch = cleanEpoch,
            localSeq = effectiveLocalSeq,
            remoteLatestSeq = remoteLatestSeq
        )
        if (shouldReset) {
            val target = resetTargetSeq.coerceAtLeast(0L)
            // History merges take this server lock too, so an admitted old write is cleared
            // before the lock is released and a later old response cannot be admitted.
            serverHistoryState(serverId).invalidate()
            val prefix = "$serverId::"
            for ((key, controller) in sessionStreams.entries) {
                if (key.startsWith(prefix)) {
                    controller.historyMutex.withLock { controller.resetForEpochReset() }
                }
            }
            db.withTransaction {
                cachedEventDao.deleteByServer(serverId)
                serverDao.setLastAckedSeq(serverId, target)
            }
            appliedSeqCounter(serverId, target).set(target)
            var clearedReadOverride = false
            for (key in sessionReadOverrides.keys.toList()) {
                if (key.startsWith(prefix) && sessionReadOverrides.remove(key) != null) {
                    clearedReadOverride = true
                }
            }
            if (clearedReadOverride) {
                sessionReadVersion.update { it + 1L }
            }
            _epochResetSignals.emit(serverId)
            Log.i("AgyRepository", "Reset durable seq cursor for server $serverId from $effectiveLocalSeq to $target")
        }
        if (cleanEpoch.isNotEmpty() && cleanEpoch != storedEpoch) {
            appPrefs.edit().putString(epochKey, cleanEpoch).apply()
        }
        return shouldReset
    }

    override suspend fun connectServer(serverId: String) {
        val server = serverDao.getById(serverId) ?: return
        removedServerIds.remove(serverId)
        val wsClient = BridgeWebSocketClient(
            serverId = serverId,
            baseUrl = server.baseUrl,
            tokenProvider = {
                tokenVault.getToken(serverId).also { tok ->
                    if (tok.isNullOrBlank()) {
                        tokenVault.getRepairReason(serverId)?.let { reason ->
                            _authBanners.update { it + (serverId to reason) }
                        }
                    }
                }
            },
            lastAckedSeqProvider = { serverDao.getLastAckedSeq(serverId) ?: 0L },
            scope = repoScope,
            baseHttpClient = restClient.directBaseClient,
            onTokenRotated = {
                if (serverId !in rotatingTokenServerIds) {
                    _authBanners.update { it + (serverId to TOKEN_ROTATED_BANNER_MESSAGE) }
                    repoScope.launch {
                        serverDao.updateOnlineState(serverId, false)
                    }
                }
            }
        )
        if (wsClients.putIfAbsent(serverId, wsClient) != null) return

        val job = repoScope.launch {
            launch {
                wsClient.connectionState.collect { connState ->
                    _connectionStates.update { it + (serverId to connState) }
                    serverDao.updateOnlineState(serverId, connState == ConnectionState.CONNECTED)
                }
            }
            launch {
                val initialSeq = serverDao.getLastAckedSeq(serverId) ?: 0L
                val appliedSeq = appliedSeqCounter(serverId, initialSeq)
                appliedSeq.set(initialSeq)
                wsClient.events.collect { envelope ->
                    val durable = shouldAdvanceAckedSeq(envelope)
                    if (durable && envelope.seq <= appliedSeq.get()) return@collect
                    try {
                        applyWebSocketEvent(serverId, envelope, durable)
                        if (durable) {
                            appliedSeq.accumulateAndGet(envelope.seq) { prev, next -> maxOf(prev, next) }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w("AgyRepository", "Could not apply bridge event ${envelope.seq}", e)
                        wsClient.retryFromDurableCursor()
                    }
                }
            }
        }
        wsJobs[serverId] = job
        wsClient.start()
    }

    override suspend fun reconnectServerNow(serverId: String) {
        filesEndpointUnsupportedServers.remove(serverId)
        clearProjectFileIndexCache(serverId)
        val existing = wsClients[serverId]
        if (existing != null) {
            existing.reconnectNow()
        } else {
            connectServer(serverId)
        }
    }

    override suspend fun refreshServer(serverId: String) {
        if (serverId in removedServerIds) return
        val (server, token) = resolveServerCredentials(serverId) ?: return
        val history = serverHistoryState(serverId)
        val epochRevision = history.mutex.withLock { history.revision }
        val connection = wsClients[serverId]
        val indexRevision = sessionIndexMutex.withLock { sessionIndexRevisions[serverId] }

        var shouldReconnectForEpochReset = false
        coroutineScope {
            val infoDeferred = async {
                runCatching { restClient.getInfo(server.baseUrl, token) }
            }
            val permsDeferred = async {
                runCatching { restClient.getPendingPermissions(server.baseUrl, token, serverId) }
            }
            // Fetch sessions BEFORE projects so bridge ACP session/list auto-discovery finishes
            // registering newly discovered workspaces before GET /api/v1/projects runs.
            val sessionsAndProjectsDeferred = async {
                val sessionsRes = runCatching { restClient.listSessions(server.baseUrl, token) }
                if (sessionsRes.exceptionOrNull() is CancellationException) {
                    throw sessionsRes.exceptionOrNull() as CancellationException
                }
                val projectsRes = runCatching { restClient.listProjects(server.baseUrl, token) }
                if (projectsRes.exceptionOrNull() is CancellationException) {
                    throw projectsRes.exceptionOrNull() as CancellationException
                }
                sessionsRes to projectsRes
            }

            val infoRes = infoDeferred.await()
            infoRes.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            val permsRes = permsDeferred.await()
            permsRes.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            val (sessionsRes, projectsRes) = sessionsAndProjectsDeferred.await()

            history.applyIfCurrent(epochRevision) {
                if (serverId in removedServerIds || serverDao.getById(serverId) == null ||
                    wsClients[serverId] !== connection) return@applyIfCurrent

                infoRes
                    .onSuccess { info ->
                        val didReset = reconcileServerEpochAndSeqLocked(
                            serverId = serverId,
                            observedEpoch = info.dbEpoch,
                            remoteLatestSeq = info.latestSeq,
                            resetTargetSeq = 0L
                        )
                        if (didReset) {
                            shouldReconnectForEpochReset = true
                        }
                        serverDao.updateServerInfo(
                            serverId = serverId,
                            isOnline = true,
                            lastSeenAt = System.currentTimeMillis(),
                            agyVersion = info.agyVersion,
                            bridgeVersion = info.bridgeVersion,
                            authStatus = info.authStatus,
                            agyReady = info.agyReady,
                            activeTaskCount = info.activeTaskCount,
                            pendingPermissionCount = info.pendingPermissionCount
                        )
                        if (info.platform.isNotBlank()) {
                            _serverPlatforms.update { it + (serverId to info.platform) }
                        }
                        if (info.proxy != null) {
                            _proxyStatuses.update { it + (serverId to info.proxy) }
                        }
                        _warmPoolStatuses.update { it + (serverId to info.warmPool) }
                        applyServerInfoConfig(
                            serverId = serverId,
                            info = info,
                            manuallySelectedServers = draftManuallySelectedServers,
                            onRecordTemplate = { cfg -> recordServerConfigTemplate(serverId, cfg) },
                            onRecordCommands = { cmds -> recordServerCommandTemplate(serverId, cmds) },
                            onSaveRecentConfig = { model, thinking ->
                                saveRecentSessionConfig(
                                    serverId = serverId,
                                    model = model,
                                    thinkingLevel = thinking
                                )
                            }
                        )
                        updateAuthBannerFromStatus(serverId, info.authStatus)
                    }
                    .onFailure { handleAuthErrorIfNeeded(serverId, it) }

                sessionsRes
                    .onSuccess { sessions ->
                        if (serverId !in removedServerIds) {
                            sessionIndexMutex.withLock {
                                if (serverId !in removedServerIds && sessionIndexRevisions[serverId] == indexRevision) {
                                    val merged = mergeSessionsWithCachedMetadata(serverId, sessions)
                                    db.withTransaction {
                                        sessionDao.replaceForServer(serverId, merged)
                                        cachedEventDao.deleteOrphanedForServer(serverId)
                                    }
                                }
                            }
                        }
                    }
                    .onFailure { handleAuthErrorIfNeeded(serverId, it) }

                projectsRes
                    .onSuccess { projects ->
                        if (serverId !in removedServerIds && serverDao.getById(serverId) != null) {
                            projectDao.replaceForServer(
                                serverId = serverId,
                                projects = projects.map { ProjectEntity.fromDomain(serverId, it) }
                            )
                        }
                    }
                    .onFailure { handleAuthErrorIfNeeded(serverId, it) }

                permsRes
                    .onSuccess { perms ->
                        if (serverId !in removedServerIds) {
                            replaceServerPendingPermissions(serverId, perms, notifyNew = true)
                        }
                    }
                    .onFailure { handleAuthErrorIfNeeded(serverId, it) }
            }
        }

        if (shouldReconnectForEpochReset && serverId !in removedServerIds) {
            wsClients[serverId]?.reconnectNow()
        }
    }

    // -------------------------------------------------------------------------
    // Pairing & Server Management
    // -------------------------------------------------------------------------

    override suspend fun pairServerFromUri(rawUri: String): Result<ServerProfile> {
        val payload = PairingUriParser.parse(rawUri).getOrElse { return Result.failure(it) }
        return pairServerManual(
            name = payload.name,
            baseUrl = payload.baseUrl,
            token = payload.token
        )
    }

    override suspend fun pairServerManual(
        name: String,
        baseUrl: String,
        token: String
    ): Result<ServerProfile> = runCatching {
        val normalizedUrl = PairingUriParser.normalizeBaseUrl(baseUrl).getOrThrow()
        val cleanToken = token.trim()
        require(cleanToken.isNotEmpty()) { "Bearer Token 不能为空" }

        // Verify connectivity & auth via GET /api/v1/info before persisting (DESIGN_SPEC 6.7)
        val info = restClient.getInfo(normalizedUrl, cleanToken)
        val existing = serverDao.getByBaseUrl(normalizedUrl)
        val serverId = existing?.id ?: UUID.randomUUID().toString()
        val resolvedName = name.trim().ifBlank { info.name.ifBlank { normalizedUrl } }
        val now = System.currentTimeMillis()

        // Store Bearer token encrypted in Android Keystore ONLY (never in Room)
        tokenVault.saveToken(serverId, cleanToken)
        removedServerIds.remove(serverId)

        val storedEpoch = existing?.let { appPrefs.getString("$KEY_DB_EPOCH_PREFIX${it.id}", null) }
        val shouldResetCursor = existing != null && shouldResetSequenceCursor(
            storedEpoch = storedEpoch,
            observedEpoch = info.dbEpoch,
            localSeq = maxOf(existing.lastAckedSeq, lastAppliedSeqByServer[serverId]?.get() ?: 0L),
            remoteLatestSeq = info.latestSeq
        )
        val resolvedLastAckedSeq = if (existing == null || shouldResetCursor) {
            info.latestSeq.coerceAtLeast(0L)
        } else {
            existing.lastAckedSeq
        }

        val entity = ServerEntity(
            id = serverId,
            name = resolvedName,
            baseUrl = normalizedUrl,
            isOnline = true,
            lastSeenAt = now,
            lastAckedSeq = resolvedLastAckedSeq,
            agyVersion = info.agyVersion,
            bridgeVersion = info.bridgeVersion,
            authStatus = info.authStatus,
            agyReady = info.agyReady,
            activeTaskCount = info.activeTaskCount,
            pendingPermissionCount = info.pendingPermissionCount,
            createdAt = existing?.createdAt ?: now,
            lastConnectedAt = now
        )
        db.withTransaction {
            if (shouldResetCursor) {
                cachedEventDao.deleteByServer(serverId)
            }
            serverDao.upsert(entity)
        }
        appliedSeqCounter(serverId, resolvedLastAckedSeq).set(resolvedLastAckedSeq)
        if (info.dbEpoch.isNotBlank()) {
            appPrefs.edit().putString("$KEY_DB_EPOCH_PREFIX$serverId", info.dbEpoch.trim()).apply()
        }
        setLastConnectedServerId(serverId)
        if (info.platform.isNotBlank()) {
            _serverPlatforms.update { it + (serverId to info.platform) }
        }
        if (info.proxy != null) {
            _proxyStatuses.update { it + (serverId to info.proxy) }
        }
        _warmPoolStatuses.update { it + (serverId to info.warmPool) }
        applyServerInfoConfig(
            serverId = serverId,
            info = info,
            manuallySelectedServers = draftManuallySelectedServers,
            onRecordTemplate = { cfg -> recordServerConfigTemplate(serverId, cfg) },
            onRecordCommands = { cmds -> recordServerCommandTemplate(serverId, cmds) },
            onSaveRecentConfig = { model, thinking ->
                saveRecentSessionConfig(
                    serverId = serverId,
                    model = model,
                    thinkingLevel = thinking
                )
            }
        )
        updateAuthBannerFromStatus(serverId, info.authStatus)

        // Restart WS and clear cached prewarm capability if credentials/endpoint changed
        prewarmUnsupportedServers.remove(serverId)
        filesEndpointUnsupportedServers.remove(serverId)
        clearProjectFileIndexCache(serverId)
        disconnectServer(serverId)
        connectServer(serverId)
        refreshServer(serverId)

        entity.toDomain()
    }

    override suspend fun removeServer(serverId: String) {
        val cleanServerId = serverId.trim()
        removedServerIds.add(serverId)
        if (cleanServerId.isNotEmpty()) {
            removedServerIds.add(cleanServerId)
        }
        disconnectServer(serverId)
        val prefix = "$serverId::"
        sessionStreams.keys.filter { it.startsWith(prefix) }.forEach { key ->
            sessionStreams.remove(key)?.dispose()
        }
        sessionConfigs.keys.filter { it.startsWith(prefix) }.forEach { key ->
            sessionConfigs.remove(key)
        }
        sessionCommands.keys.filter { it.startsWith(prefix) }.forEach { key ->
            sessionCommands.remove(key)
        }
        parkedIdleSessions.removeIf { it.startsWith(prefix) }
        notifiedPermissionIds.removeIf { it.startsWith(prefix) }
        persistedEventsSinceTrim.keys.filter { it.startsWith(prefix) }.forEach {
            persistedEventsSinceTrim.remove(it)
        }
        sessionReadOverrides.keys.filter { it.startsWith(prefix) }.forEach {
            sessionReadOverrides.remove(it)
        }
        sessionReadVersion.update { it + 1L }
        lastAppliedSeqByServer.remove(serverId)
        sessionIndexMutex.withLock {
            sessionIndexRevisions.remove(serverId)
        }
        synchronized(childRegistryLock) {
            val current = _childSessionRegistry.value
            val updated = current - serverId - cleanServerId
            if (updated.size != current.size) {
                _childSessionRegistry.value = updated
                val encoded = updated.flatMap { (sid, children) ->
                    children.map { (cid, pid) ->
                        listOf(sid, cid, pid).joinToString(CHILD_REGISTRY_SEPARATOR)
                    }
                }.toSet()
                appPrefs.edit().putStringSet(KEY_CHILD_SESSION_REGISTRY, encoded).apply()
            }
        }
        appPrefs.edit().apply {
            remove("$KEY_DB_EPOCH_PREFIX$serverId")
            if (cleanServerId.isNotEmpty()) remove("$KEY_DB_EPOCH_PREFIX$cleanServerId")
        }.apply()
        tokenVault.deleteToken(serverId)
        cachedEventDao.deleteByServer(serverId)
        sessionDao.deleteByServer(serverId)
        projectDao.deleteByServer(serverId)
        serverDao.deleteById(serverId)
        replaceServerPendingPermissions(serverId, emptyList(), notifyNew = false)
        _connectionStates.update { it - serverId }
        _authBanners.update { it - serverId }
        _proxyStatuses.update { it - serverId }
        _serverPlatforms.update { it - serverId }
        _warmPoolStatuses.update { it - serverId }
        sessionWorktreePaths.keys.filter { it.startsWith(prefix) }.forEach {
            sessionWorktreePaths.remove(it)
        }
        if (_lastConnectedServerId.value == serverId) {
            setLastConnectedServerId(null)
        }
        clearRecentSessionConfig(serverId)
        prewarmUnsupportedServers.remove(serverId)
        filesEndpointUnsupportedServers.remove(serverId)
        clearProjectFileIndexCache(serverId)
    }

    private fun clearProjectFileIndexCache(serverId: String) {
        val prefix = "$serverId::"
        projectFileIndexCache.keys.filter { it.startsWith(prefix) }.forEach {
            projectFileIndexCache.remove(it)
        }
    }

    private suspend fun disconnectServer(serverId: String) {
        refreshJobs.remove(serverId)?.cancel()
        wsClients.remove(serverId)?.stop()
        wsJobs.remove(serverId)?.cancel()
    }

    // -------------------------------------------------------------------------
    // Sessions, Prompts, Mid-Run Interjection, Config, Attachments, Activity
    // -------------------------------------------------------------------------

    override suspend fun createSession(
        serverId: String,
        projectId: String?,
        sandbox: Boolean,
        title: String?
    ): Result<SessionSummary> = createSession(
        serverId = serverId,
        projectId = projectId,
        sandbox = sandbox,
        title = title,
        worktreePath = null
    )

    override suspend fun createSession(
        serverId: String,
        projectId: String?,
        sandbox: Boolean,
        title: String?,
        worktreePath: String?
    ): Result<SessionSummary> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        val effectiveProjectId = projectId?.trim()
            ?.takeUnless { it.isEmpty() || it == PROJECT_FILTER_NONE }
            .orEmpty()
        val recentPref = _recentSessionConfigs.value[serverId]
        val resp = restClient.createSession(
            baseUrl = server.baseUrl,
            token = token,
            request = CreateSessionRequest(
                projectId = effectiveProjectId,
                sandbox = sandbox,
                title = title,
                model = recentPref?.normalizedModel,
                thinkingLevel = recentPref?.normalizedThinkingLevel,
                worktreePath = worktreePath?.trim()?.ifBlank { null }
            )
        )
        val sid = resp.resolvedSessionId()
        require(sid.isNotBlank()) { "服务端未返回有效 session_id" }
        val initialCfg = resp.toSessionConfigOptions()
        var patchedCommands = emptyList<SlashCommandItem>()
        val applied = RecentSessionConfigHelper.applyRecentConfigToNewSession(
            initialConfig = initialCfg,
            initialSummary = resp.session,
            preference = recentPref,
            applyPatch = { desiredModel, desiredThinking ->
                runCatching {
                    val patchResp = restClient.patchSessionConfig(
                        baseUrl = server.baseUrl,
                        token = token,
                        sessionId = sid,
                        request = PatchSessionConfigRequest(
                            model = desiredModel,
                            thinkingLevel = desiredThinking
                        )
                    )
                    if (patchResp.availableCommands.isNotEmpty()) {
                        patchedCommands = patchResp.availableCommands
                    }
                    patchResp.toSessionConfigOptions() to patchResp.session
                }
            }
        )
        val cfg = applied.config
        configFlowFor(serverId, sid).value = cfg
        recordServerConfigTemplate(serverId, cfg)
        val initialCommands = patchedCommands.ifEmpty { resp.availableCommands }
        if (initialCommands.isNotEmpty()) {
            commandsFlowFor(serverId, sid).value = initialCommands
            recordServerCommandTemplate(serverId, initialCommands)
        }

        val summary = applied.summary ?: SessionSummary(
            sessionId = sid,
            projectId = effectiveProjectId,
            pool = if (sandbox) "sandbox" else "standard",
            title = title.orEmpty(),
            status = "idle",
            model = cfg.modelOption?.currentValue.orEmpty(),
            thinkingLevel = RecentSessionConfigHelper.resolveThinkingOption(cfg)?.currentValue.orEmpty(),
            mode = cfg.resolvedCurrentModeId.orEmpty(),
            createdAt = Instant.now().toString(),
            updatedAt = Instant.now().toString()
        )
        sessionDao.upsert(SessionEntity.fromDomain(serverId, summary))
        summary
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun prewarmSession(
        serverId: String,
        projectId: String?,
        sandbox: Boolean
    ) {
        val effectiveProjectId = projectId?.trim()
            ?.takeUnless { it.isEmpty() || it == PROJECT_FILTER_NONE }
            .orEmpty()
        dispatchPrewarmWithMemoization(
            serverId = serverId,
            unsupportedServers = prewarmUnsupportedServers
        ) {
            val cleanServerId = serverId.trim()
            val creds = resolveServerCredentials(cleanServerId)
            if (creds == null) {
                true
            } else {
                val result = restClient.prewarmSessionWithResult(
                    baseUrl = creds.first.baseUrl,
                    token = creds.second,
                    projectId = effectiveProjectId,
                    sandbox = sandbox
                )
                if (result.availableCommands.isNotEmpty()) {
                    recordServerCommandTemplate(cleanServerId, result.availableCommands)
                }
                result.supported
            }
        }
    }

    override suspend fun activateSession(
        serverId: String,
        sessionId: String
    ): Result<SessionConfigOptions> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        val resp = restClient.activateSession(server.baseUrl, token, sessionId)
        val cfg = resp.toSessionConfigOptions()
        configFlowFor(serverId, sessionId).value = cfg
        recordServerConfigTemplate(serverId, cfg)
        if (resp.availableCommands.isNotEmpty()) {
            commandsFlowFor(serverId, sessionId).value = resp.availableCommands
            recordServerCommandTemplate(serverId, resp.availableCommands)
        }
        resp.session?.let { incomingSession ->
            val merged = mergeSessionsWithCachedMetadata(serverId, listOf(incomingSession)).first()
            sessionDao.upsert(merged)
            merged.toDomain().agentActivity?.let { streamFor(serverId, sessionId).updateAgentActivity(it) }
        }
        cfg
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun openSubagentSession(
        serverId: String,
        parentSessionId: String,
        childSessionId: String,
        displayName: String,
        role: String
    ): Result<SessionSummary> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        val resp = restClient.activateSession(
            baseUrl = server.baseUrl,
            token = token,
            sessionId = childSessionId,
            parentSessionId = parentSessionId,
            title = displayName.ifBlank { null },
            role = role.ifBlank { null }
        )
        val cfg = resp.toSessionConfigOptions()
        configFlowFor(serverId, childSessionId).value = cfg
        recordServerConfigTemplate(serverId, cfg)
        if (resp.availableCommands.isNotEmpty()) {
            commandsFlowFor(serverId, childSessionId).value = resp.availableCommands
            recordServerCommandTemplate(serverId, resp.availableCommands)
        }

        val parentRow = sessionDao.getById(serverId, parentSessionId)
        val summary = resp.session ?: SessionSummary(
            sessionId = childSessionId,
            projectId = parentRow?.projectId.orEmpty(),
            cwd = parentRow?.cwd.orEmpty(),
            pool = parentRow?.pool ?: "standard",
            title = displayName.ifBlank { role.ifBlank { "子代理 ${childSessionId.take(8)}" } },
            status = "idle",
            model = cfg.modelOption?.currentValue.orEmpty(),
            thinkingLevel = cfg.thinkingOption?.currentValue.orEmpty(),
            mode = cfg.resolvedCurrentModeId.orEmpty(),
            createdAt = Instant.now().toString(),
            updatedAt = Instant.now().toString()
        )
        val merged = mergeSessionsWithCachedMetadata(serverId, listOf(summary)).first()
        sessionDao.upsert(merged)
        val domain = merged.toDomain()
        domain.agentActivity?.let { streamFor(serverId, childSessionId).updateAgentActivity(it) }
        domain
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun syncSessionEvents(serverId: String, sessionId: String): Result<Unit> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        val controller = streamFor(serverId, sessionId)
        val serverHistory = serverHistoryState(serverId)
        controller.ensureHydrated()
        val (startingCursor, revision, epochRevision) = serverHistory.mutex.withLock {
            controller.historyMutex.withLock {
                // Older versions could acknowledge events that never reached Room. Scan the
                // retained history once per opened session to repair gaps in that cache.
                val cursor = if (controller.hasSyncedHistory) cachedEventDao.getMaxSeqForSession(serverId, sessionId) else 0L
                Triple(cursor, controller.historyRevision, serverHistory.revision)
            }
        }
        var cursor = startingCursor
        var upperBound: Long? = null
        val pageSize = 200
        val fetchedEnvelopes = ArrayList<EventEnvelope>()

        while (true) {
            val resp = restClient.getSessionEvents(
                baseUrl = server.baseUrl,
                token = token,
                sessionId = sessionId,
                afterSeq = cursor,
                limit = pageSize
            )
            val head = upperBound ?: resp.latestSeq.takeIf { it > 0 } ?: Long.MAX_VALUE
            upperBound = head
            if (resp.events.isEmpty()) break

            val normalized = resp.events.map { ev ->
                if (ev.sessionId.isBlank()) ev.copy(sessionId = sessionId) else ev
            }
            fetchedEnvelopes.addAll(normalized.filter { it.seq > cursor && it.seq <= head })

            val maxInPage = normalized.maxOfOrNull { it.seq } ?: cursor
            if (maxInPage <= cursor || maxInPage >= head || resp.events.size < pageSize) break
            cursor = maxInPage
        }

        serverHistory.mutex.withLock serverLock@{
            if (!serverHistory.isCurrent(epochRevision)) return@serverLock
            controller.historyMutex.withLock {
                if (controller.historyRevision != revision || sessionStreams[sessionKey(serverId, sessionId)] !== controller) {
                    return@withLock
                }
                mergeSessionHistory(serverId, sessionId, controller, fetchedEnvelopes)
                controller.hasSyncedHistory = true
            }
        }
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    private suspend fun mergeSessionHistory(
        serverId: String,
        sessionId: String,
        controller: SessionStreamController,
        fetchedEnvelopes: List<EventEnvelope>
    ) {
        val sessionStatus = SessionStatus.fromWire(sessionDao.getById(serverId, sessionId)?.status)
        if (fetchedEnvelopes.isNotEmpty()) {
            cachedEventDao.upsertAll(fetchedEnvelopes.map { CachedEventEntity.fromEnvelope(serverId, it) })
            cachedEventDao.trimSessionEvents(serverId, sessionId, CachedEventEntity.MAX_CACHED_EVENTS_PER_SESSION)
            val rewinds = fetchedEnvelopes.filter { it.type == EventType.SESSION_REWOUND }
            val acc = if (rewinds.isNotEmpty()) {
                reconcileRewindHistory(serverId, sessionId, rewinds)
            } else {
                controller.appendSyncedEvents(fetchedEnvelopes, settleNonTerminal = !sessionStatus.isActive).also { timeline ->
                    timeline.latestContextUsage?.let { mergeSessionContextUsage(serverId, sessionId, it, it.updatedAt) }
                    timeline.latestSessionMetrics?.let { persistSessionMetrics(serverId, sessionId, it, Instant.now().toString()) }
                }
            }
            acc.latestAvailableCommands?.let { cmds ->
                if (cmds.isNotEmpty()) {
                    commandsFlowFor(serverId, sessionId).value = cmds
                    recordServerCommandTemplate(serverId, cmds)
                }
            }
            acc.latestAgentActivity?.let { rawActivity ->
                val activity = rawActivity.reconciledForSessionStatus(sessionStatus)
                controller.updateAgentActivity(activity)
                persistSessionAgentActivity(serverId, sessionId, activity, activity.updatedAt)
            } ?: run {
                if (!sessionStatus.isActive) {
                    controller.reconcileActivityForIdle()?.let { reconciled ->
                        persistSessionAgentActivity(serverId, sessionId, reconciled, reconciled.updatedAt)
                    }
                }
            }
        } else if (!sessionStatus.isActive) {
            controller.reconcileActivityForIdle()
        }
    }

    override suspend fun refreshSessionActivity(
        serverId: String,
        sessionId: String
    ): Result<SessionActivityResponse> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        val resp = restClient.getSessionActivity(server.baseUrl, token, sessionId)
        val controller = streamFor(serverId, sessionId)
        controller.replaceQueuedPrompts(resp.queuedPrompts)
        val sessionStatus = SessionStatus.fromWire(sessionDao.getById(serverId, sessionId)?.status)
        resp.activity?.let { rawAct ->
            val act = rawAct.reconciledForSessionStatus(sessionStatus)
            controller.updateAgentActivity(act)
            persistSessionAgentActivity(serverId, sessionId, act, act.updatedAt)
        }
        resp
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun deleteSession(serverId: String, sessionId: String): Result<Unit> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.deleteSession(server.baseUrl, token, sessionId)
        val controller = sessionStreams[sessionKey(serverId, sessionId)]
        if (controller != null) {
            controller.historyMutex.withLock { removeCachedSession(serverId, sessionId) }
        } else {
            removeCachedSession(serverId, sessionId)
        }
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun searchSessions(
        serverId: String,
        query: String,
        limit: Int,
        includeArchived: Boolean
    ): Result<BridgeOptionalResult<SessionSearchResponse>> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return Result.success(BridgeOptionalResult.Success(SessionSearchResponse()))
        }
        return runCatching {
            val (server, token) = requireServerCredentials(serverId)
            restClient.searchSessions(server.baseUrl, token, trimmed, limit, includeArchived)
        }.onFailure { handleAuthErrorIfNeeded(serverId, it) }
    }

    override suspend fun patchSessionMeta(
        serverId: String,
        sessionId: String,
        title: String?,
        pinned: Boolean?,
        archived: Boolean?
    ): Result<SessionSummary> = runCatching {
        val cleanTitle = title?.trim()
        if (title != null) {
            require(!cleanTitle.isNullOrEmpty()) { "会话标题不能为空" }
        }
        require(cleanTitle != null || pinned != null || archived != null) {
            "至少需要修改一项会话属性"
        }
        val (server, token) = requireServerCredentials(serverId)
        val updated = restClient.patchSessionMeta(
            baseUrl = server.baseUrl,
            token = token,
            sessionId = sessionId,
            request = PatchSessionMetaRequest(
                title = cleanTitle,
                pinned = pinned,
                archived = archived
            )
        )
        sessionIndexMutex.withLock {
            val existing = sessionDao.getById(serverId, updated.sessionId)
            if (existing != null) {
                sessionDao.updateSessionMeta(
                    serverId = serverId,
                    sessionId = updated.sessionId,
                    title = updated.title,
                    pinned = updated.pinned,
                    pinnedAt = updated.pinnedAt,
                    archived = updated.archived,
                    archivedAt = updated.archivedAt,
                    updatedAt = updated.updatedAt
                )
            } else {
                sessionDao.upsert(SessionEntity.fromDomain(serverId, updated))
            }
        }
        updated
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    private suspend fun removeCachedSession(serverId: String, sessionId: String) {
        db.withTransaction {
            cachedEventDao.deleteBySession(serverId, sessionId)
            sessionDao.deleteById(serverId, sessionId)
        }
        val key = sessionKey(serverId, sessionId)
        sessionStreams.remove(key)?.dispose()
        sessionConfigs.remove(key)
        sessionCommands.remove(key)
        sessionWorktreePaths.remove(key)
        sessionReadOverrides.remove(key)
        persistedEventsSinceTrim.remove(key)
        parkedIdleSessions.remove(key)
    }

    override suspend fun updateSessionConfig(
        serverId: String,
        sessionId: String,
        model: String?,
        thinkingLevel: String?,
        mode: String?,
        autoApproveAll: Boolean?
    ): Result<SessionConfigOptions> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        val resp = restClient.patchSessionConfig(
            baseUrl = server.baseUrl,
            token = token,
            sessionId = sessionId,
            request = PatchSessionConfigRequest(
                model = model,
                thinkingLevel = thinkingLevel,
                mode = mode,
                autoApproveAll = autoApproveAll
            )
        )
        val cfg = resp.toSessionConfigOptions()
        if (cfg.configOptions.isNotEmpty() || cfg.modes.isNotEmpty() || cfg.currentModeId != null) {
            configFlowFor(serverId, sessionId).value = cfg
            recordServerConfigTemplate(serverId, cfg)
        }
        if (resp.availableCommands.isNotEmpty()) {
            commandsFlowFor(serverId, sessionId).value = resp.availableCommands
            recordServerCommandTemplate(serverId, resp.availableCommands)
        }
        val requestedModel = model?.trim()?.ifBlank { null }
        val requestedThinking = thinkingLevel?.trim()?.ifBlank { null }
        if (requestedModel != null || requestedThinking != null) {
            val persistedModel = requestedModel?.let {
                cfg.modelOption?.currentValue?.trim()?.ifBlank { null } ?: it
            }
            val persistedThinking = requestedThinking?.let {
                RecentSessionConfigHelper.resolveThinkingOption(cfg)?.currentValue?.trim()?.ifBlank { null } ?: it
            }
            saveRecentSessionConfig(
                serverId = serverId,
                model = persistedModel,
                thinkingLevel = persistedThinking
            )
        }
        val ts = Instant.now().toString()
        sessionDao.updateConfig(
            serverId = serverId,
            sessionId = sessionId,
            model = model ?: cfg.modelOption?.currentValue.orEmpty(),
            thinkingLevel = thinkingLevel ?: RecentSessionConfigHelper.resolveThinkingOption(cfg)?.currentValue.orEmpty(),
            mode = mode ?: cfg.resolvedCurrentModeId.orEmpty(),
            updatedAt = ts
        )
        val resolvedAutoApprove = resp.session?.autoApproveAll ?: resp.autoApproveAll ?: autoApproveAll
        if (resolvedAutoApprove != null) {
            sessionDao.updateAutoApproveAll(
                serverId = serverId,
                sessionId = sessionId,
                autoApproveAll = resolvedAutoApprove,
                updatedAt = ts
            )
            if (resolvedAutoApprove) {
                runCatching { restClient.getPendingPermissions(server.baseUrl, token, serverId) }
                    .onSuccess { perms -> replaceServerPendingPermissions(serverId, perms, notifyNew = false) }
            }
        }
        configFlowFor(serverId, sessionId).value
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun resolveAttachmentMetadata(uriString: String): Result<PendingAttachment> =
        withContext(Dispatchers.IO) {
            runCatching {
                val uri = Uri.parse(uriString)
                val resolver = appContext.contentResolver
                val rawMime = resolver.getType(uri)
                var filename = uri.lastPathSegment?.substringAfterLast('/') ?: "attachment"
                var sizeBytes = -1L

                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (nameIdx >= 0) {
                                cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { filename = it }
                            }
                            if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                                sizeBytes = cursor.getLong(sizeIdx)
                            }
                        }
                    }

                val mimeType = if (rawMime.isNullOrBlank() || rawMime.equals("application/octet-stream", ignoreCase = true)) {
                    PastedImageHelper.normalizeImageMimeType(rawMime, filename) ?: rawMime ?: "application/octet-stream"
                } else {
                    PastedImageHelper.normalizeImageMimeType(rawMime, filename) ?: rawMime
                }

                if (sizeBytes > MAX_ATTACHMENT_BYTES) {
                    throw IllegalArgumentException("单文件大小不能超过 20 MB")
                }

                PendingAttachment(
                    localId = UUID.randomUUID().toString(),
                    uriString = uriString,
                    filename = filename,
                    mimeType = mimeType,
                    sizeBytes = sizeBytes.coerceAtLeast(0L)
                )
            }
        }

    override suspend fun uploadAttachment(
        serverId: String,
        sessionId: String,
        attachment: PendingAttachment
    ): Result<AttachmentUploadResult> = withContext(Dispatchers.IO) {
        runCatching {
            val (server, token) = requireServerCredentials(serverId)
            val uri = Uri.parse(attachment.uriString)
            val bytes = appContext.contentResolver.openInputStream(uri)?.use { stream ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val read = stream.read(buffer)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_ATTACHMENT_BYTES) {
                        throw IllegalArgumentException("附件超过 20 MB 上限")
                    }
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            } ?: throw IllegalStateException("无法读取所选附件内容")

            restClient.uploadAttachment(
                baseUrl = server.baseUrl,
                token = token,
                sessionId = sessionId,
                filename = attachment.filename,
                mimeType = attachment.mimeType,
                bytes = bytes
            )
        }.onFailure { handleAuthErrorIfNeeded(serverId, it) }
    }

    override suspend fun loadAttachmentPreview(
        serverId: String,
        sessionId: String,
        attachment: AttachmentSummary
    ): AttachmentPreviewState = withContext(Dispatchers.IO) {
        val displayName = attachment.filename.ifBlank { attachment.attachmentId.ifBlank { "附件" } }
        val localUriStr = attachment.localPreviewUri?.takeIf { it.isNotBlank() }

        // 1. Prefer locally readable content URI (e.g., just sent from this device) if available
        if (localUriStr != null) {
            val stagedCopy = runCatching {
                val safeKey = attachment.attachmentId.ifBlank { UUID.randomUUID().toString() }
                copyContentUriToPreviewCache(
                    uriString = localUriStr,
                    cachePrefix = "sent_${AttachmentPreviewClassifier.sanitizeFilenameComponent(safeKey)}",
                    filename = displayName
                )
            }.getOrNull()
            if (stagedCopy != null && stagedCopy.exists() && stagedCopy.length() > 0L) {
                return@withContext AttachmentPreviewClassifier.classifyFileForPreview(
                    file = stagedCopy,
                    filename = displayName,
                    kind = attachment.kind,
                    mimeType = attachment.mimeType,
                    declaredSize = attachment.size,
                    localUri = localUriStr
                )
            }
        }

        // 2. Otherwise reuse cached download or fetch authenticated from Bridge
        if (attachment.attachmentId.isBlank()) {
            return@withContext AttachmentPreviewState.Error(displayName, "附件标识缺失，无法加载预览")
        }

        runCatching {
            val cacheFile = attachmentCacheFile(serverId, sessionId, attachment.attachmentId, displayName)
            var resolvedMime = attachment.mimeType
            var resolvedSize = attachment.size
            if (!cacheFile.exists() || cacheFile.length() == 0L) {
                val (server, token) = requireServerCredentials(serverId)
                val downloaded = restClient.downloadAttachment(
                    baseUrl = server.baseUrl,
                    token = token,
                    sessionId = sessionId,
                    attachmentId = attachment.attachmentId,
                    destFile = cacheFile
                )
                if (resolvedMime.isBlank() || resolvedMime == "application/octet-stream") {
                    resolvedMime = downloaded.mimeType
                }
                if (resolvedSize <= 0L) {
                    resolvedSize = downloaded.sizeBytes
                }
            }
            AttachmentPreviewClassifier.classifyFileForPreview(
                file = cacheFile,
                filename = displayName,
                kind = attachment.kind,
                mimeType = resolvedMime,
                declaredSize = resolvedSize
            )
        }.getOrElse { err ->
            handleAuthErrorIfNeeded(serverId, err)
            val msg = when {
                err is BridgeApiException && err.httpStatus == 404 ->
                    "该附件已过期或不存在（服务端超过 7 天会自动清理）"
                err is BridgeApiException && (err.httpStatus == 401 || err.httpStatus == 403) ->
                    "无权访问该附件：${err.message}"
                else -> err.message ?: "加载附件预览失败"
            }
            AttachmentPreviewState.Error(filename = displayName, message = msg)
        }
    }

    override suspend fun loadPendingAttachmentPreview(
        pending: PendingAttachment
    ): AttachmentPreviewState = withContext(Dispatchers.IO) {
        val displayName = pending.filename.ifBlank { "待发送附件" }
        runCatching {
            val cached = copyContentUriToPreviewCache(
                uriString = pending.uriString,
                cachePrefix = "pending_${AttachmentPreviewClassifier.sanitizeFilenameComponent(pending.localId)}",
                filename = displayName
            )
            AttachmentPreviewClassifier.classifyFileForPreview(
                file = cached,
                filename = displayName,
                kind = pending.kind,
                mimeType = pending.mimeType,
                declaredSize = pending.sizeBytes,
                localUri = pending.uriString
            )
        }.getOrElse { err ->
            AttachmentPreviewState.Error(
                filename = displayName,
                message = err.message ?: "无法读取本地附件预览"
            )
        }
    }

    override suspend fun ensureCachedAttachmentFile(
        serverId: String,
        sessionId: String,
        attachment: AttachmentSummary
    ): String? = withContext(Dispatchers.IO) {
        if (attachment.attachmentId.isBlank()) return@withContext null
        val displayName = attachment.filename.ifBlank { attachment.attachmentId }
        val cacheFile = attachmentCacheFile(serverId, sessionId, attachment.attachmentId, displayName)
        if (cacheFile.exists() && cacheFile.length() > 0L) {
            return@withContext cacheFile.absolutePath
        }
        val (server, token) = resolveServerCredentials(serverId) ?: return@withContext null
        runCatching {
            restClient.downloadAttachment(
                baseUrl = server.baseUrl,
                token = token,
                sessionId = sessionId,
                attachmentId = attachment.attachmentId,
                destFile = cacheFile
            )
            cacheFile.absolutePath
        }.getOrNull()
    }

    override fun createShareableUriForFile(filePath: String): Uri? {
        if (filePath.isBlank()) return null
        val file = File(filePath)
        if (!file.exists()) return null
        return runCatching {
            FileProvider.getUriForFile(
                appContext,
                "${appContext.packageName}.fileprovider",
                file
            )
        }.getOrNull()
    }

    private fun previewCacheDir(): File =
        File(appContext.cacheDir, ATTACHMENT_PREVIEW_CACHE_DIR).apply { mkdirs() }

    private fun attachmentCacheFile(
        serverId: String,
        sessionId: String,
        attachmentId: String,
        filename: String
    ): File {
        val safeServer = AttachmentPreviewClassifier.sanitizeFilenameComponent(serverId.take(12), "srv")
        val safeSession = AttachmentPreviewClassifier.sanitizeFilenameComponent(sessionId.take(12), "sess")
        val safeAtt = AttachmentPreviewClassifier.sanitizeFilenameComponent(attachmentId, "att")
        val safeName = AttachmentPreviewClassifier.sanitizeFilenameComponent(filename, "file")
        return File(previewCacheDir(), "${safeServer}_${safeSession}_${safeAtt}_${safeName}")
    }

    private fun copyContentUriToPreviewCache(
        uriString: String,
        cachePrefix: String,
        filename: String
    ): File {
        val safeName = AttachmentPreviewClassifier.sanitizeFilenameComponent(filename, "file")
        val destFile = File(previewCacheDir(), "${cachePrefix}_${safeName}")
        if (destFile.exists() && destFile.length() > 0L) {
            return destFile
        }
        val uri = Uri.parse(uriString)
        val tempFile = File(destFile.parentFile, "${destFile.name}.${UUID.randomUUID().toString().take(8)}.tmp")
        var written = 0L
        try {
            val stream = appContext.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("无法打开所选附件")
            stream.use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        written += read
                        if (written > MAX_ATTACHMENT_BYTES) {
                            throw IllegalArgumentException("附件超过 20 MB 预览上限")
                        }
                        output.write(buf, 0, read)
                    }
                    output.flush()
                }
            }
            if (destFile.exists()) destFile.delete()
            if (!tempFile.renameTo(destFile)) {
                tempFile.copyTo(destFile, overwrite = true)
                tempFile.delete()
            }
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        }
        return destFile
    }

    override suspend fun sendPrompt(
        serverId: String,
        sessionId: String,
        text: String,
        attachmentIds: List<String>,
        mode: String,
        attachments: List<AttachmentSummary>
    ): Result<PromptResponse> {
        val controller = streamFor(serverId, sessionId)
        val optimisticLocalId = if (mode != PromptMode.QUEUE) {
            controller.addOptimisticMessage(text = text, attachments = attachments)
        } else {
            null
        }

        val result = runCatching {
            val (server, token) = requireServerCredentials(serverId)
            val resp = restClient.sendPrompt(
                baseUrl = server.baseUrl,
                token = token,
                sessionId = sessionId,
                request = PromptRequest(
                    text = text,
                    attachmentIds = attachmentIds,
                    mode = mode
                )
            )
            if (resp.queued) {
                // Move out of live chat optimistic bubble into the visible queuedPrompts bar
                if (optimisticLocalId != null) {
                    controller.removeOptimisticMessage(optimisticLocalId)
                }
                if (resp.queueId.isNotBlank()) {
                    controller.upsertQueuedPrompt(
                        QueuedPromptItem(
                            queueId = resp.queueId,
                            text = text,
                            attachments = attachments,
                            position = resp.position.coerceAtLeast(1),
                            createdAt = Instant.now().toString()
                        )
                    )
                }
            } else {
                if (optimisticLocalId != null && resp.turnId.isNotBlank()) {
                    controller.markOptimisticTurnId(optimisticLocalId, resp.turnId)
                }
                sessionDao.updateStatus(serverId, sessionId, "running", Instant.now().toString())
                ActiveTaskMonitorService.startOrUpdate(
                    context = appContext,
                    runningCount = (_globalRunningCount.value + 1).coerceAtLeast(1),
                    pendingPermissionCount = _allPendingPermissions.value.size
                )
                // If WebSocket isn't currently open, backfill events cleanly in background
                if (_connectionStates.value[serverId] != ConnectionState.CONNECTED) {
                    repoScope.launch { syncSessionEvents(serverId, sessionId) }
                }
            }
            resp
        }

        if (result.isFailure) {
            if (optimisticLocalId != null) {
                controller.removeOptimisticMessage(optimisticLocalId)
            }
            handleAuthErrorIfNeeded(serverId, result.exceptionOrNull()!!)
        }
        return result
    }

    override suspend fun cancelQueuedPrompt(
        serverId: String,
        sessionId: String,
        queueId: String
    ): Result<Unit> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.cancelQueuedPrompt(server.baseUrl, token, sessionId, queueId)
        streamFor(serverId, sessionId).removeQueuedPrompt(queueId)
        Unit
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun sendQueuedPromptNow(
        serverId: String,
        sessionId: String,
        queueId: String
    ): Result<PromptResponse> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        val resp = restClient.sendQueuedPromptNow(server.baseUrl, token, sessionId, queueId)
        streamFor(serverId, sessionId).removeQueuedPrompt(queueId)
        if (!resp.queued) {
            parkedIdleSessions.remove(sessionKey(serverId, sessionId))
            sessionDao.updateStatus(serverId, sessionId, "running", Instant.now().toString())
        }
        resp
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun cancelTurn(
        serverId: String,
        sessionId: String,
        clearQueue: Boolean?,
        dispatchQueued: Boolean?
    ): Result<CancelSessionResponse> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        val req = if (clearQueue != null || dispatchQueued != null) {
            CancelSessionRequest(clearQueue = clearQueue, dispatchQueued = dispatchQueued)
        } else {
            null
        }
        val resp = restClient.cancelTurn(server.baseUrl, token, sessionId, req)
        if (clearQueue == true) {
            streamFor(serverId, sessionId).replaceQueuedPrompts(emptyList())
        }
        resp
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun rewindSession(
        serverId: String,
        sessionId: String,
        targetSeq: Long,
        editText: String?,
        attachmentIds: List<String>
    ): Result<RewindSessionResponse> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        val resp = restClient.rewindSession(
            baseUrl = server.baseUrl,
            token = token,
            sessionId = sessionId,
            request = RewindSessionRequest(
                targetSeq = targetSeq,
                editText = editText?.takeIf { it.isNotBlank() },
                attachmentIds = attachmentIds
            )
        )
        // The authoritative marker is part of both WS replay and REST history.
        // Synchronizing history leaves already-received edit turns intact.
        if (resp.rewindEventSeq <= 0L ||
            cachedEventDao.getMaxSeqForSession(serverId, sessionId) < resp.rewindEventSeq
        ) {
            syncSessionEvents(serverId, sessionId)
        }
        resp
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun forkSession(
        serverId: String,
        sessionId: String,
        upToSeq: Long?,
        title: String?,
        branchLabel: String?,
        initialPrompt: String?
    ): Result<ForkSessionResponse> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        val resp = restClient.forkSession(
            baseUrl = server.baseUrl,
            token = token,
            sessionId = sessionId,
            request = ForkSessionRequest(
                upToSeq = upToSeq?.takeIf { it > 0L },
                title = title?.takeIf { it.isNotBlank() },
                branchLabel = branchLabel?.takeIf { it.isNotBlank() },
                initialPrompt = initialPrompt?.takeIf { it.isNotBlank() }
            )
        )
        sessionDao.upsert(SessionEntity.fromDomain(serverId, resp.session))
        syncSessionEvents(serverId, resp.session.sessionId)
        resp
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun listSessionBranches(
        serverId: String,
        sessionId: String
    ): Result<SessionBranchesResponse> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.listSessionBranches(server.baseUrl, token, sessionId)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun askSessionBtw(
        serverId: String,
        sessionId: String,
        question: String
    ): Result<BtwResponse> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.askSessionBtw(server.baseUrl, token, sessionId, question)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    // The caller holds the stream history mutex across persistence and replay.
    private suspend fun reconcileRewindHistory(
        serverId: String,
        sessionId: String,
        markerEvents: List<EventEnvelope>
    ): AccumulatedSessionTimeline {
        val controller = streamFor(serverId, sessionId)
        controller.historyState.invalidate()
        val events = db.withTransaction {
            for (marker in markerEvents.sortedBy { it.seq }) {
                val discarded = marker.rewoundSequenceRange() ?: continue
                cachedEventDao.deleteSeqRange(serverId, sessionId, discarded.first, marker.seq)
                cachedEventDao.upsert(CachedEventEntity.fromEnvelope(serverId, marker))
            }
            cachedEventDao.getBySession(serverId, sessionId).map { it.toEnvelope() }
        }
        val timeline = controller.resetAfterRewind(events)
        db.withTransaction {
            sessionDao.updateContextUsage(
                serverId, sessionId, SessionEntity.encodeContextUsage(timeline.latestContextUsage), ""
            )
            sessionDao.updateSessionMetrics(
                serverId, sessionId, SessionEntity.encodeSessionMetrics(timeline.latestSessionMetrics), ""
            )
        }
        return timeline
    }

    override suspend fun respondPermission(
        serverId: String,
        reqId: String,
        optionId: String,
        source: String
    ): Result<RespondPermissionResponse> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        val resp = restClient.respondPermission(
            baseUrl = server.baseUrl,
            token = token,
            reqId = reqId,
            optionId = optionId,
            source = source
        )
        removePendingPermission(serverId, reqId)
        NotificationHelper.cancelPermissionNotification(appContext, reqId, serverId = serverId)
        resp
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    // -------------------------------------------------------------------------
    // Read-Only Files & Git
    // -------------------------------------------------------------------------

    override suspend fun fetchProjectTree(
        serverId: String,
        projectId: String,
        path: String
    ): Result<FileTreeResponse> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.getProjectTree(server.baseUrl, token, projectId, path)
    }

    override suspend fun searchProjectFiles(
        serverId: String,
        projectId: String,
        query: String,
        limit: Int
    ): Result<ProjectFileSearchResult> = runCatching {
        val cleanProjectId = projectId.trim()
        require(cleanProjectId.isNotEmpty() && cleanProjectId != PROJECT_FILTER_NONE) {
            "未绑定工作区项目"
        }
        val cleanQuery = query.trim()
        val (server, token) = requireServerCredentials(serverId)
        val cacheKey = sessionKey(serverId, cleanProjectId)
        val now = System.currentTimeMillis()
        val cached = projectFileIndexCache[cacheKey]?.takeIf {
            now - it.fetchedAtMs <= FILE_INDEX_CACHE_TTL_MS
        }

        if (cached != null && !cached.truncated) {
            return@runCatching ProjectFileSearchResult(
                files = cached.files,
                total = cached.total,
                truncated = false,
                isFallbackRootTree = cached.isFallbackRootTree
            )
        }

        if (serverId !in filesEndpointUnsupportedServers) {
            val requestedLimit = if (cleanQuery.isEmpty()) maxOf(limit, 500) else limit
            when (
                val res = restClient.listProjectFiles(
                    baseUrl = server.baseUrl,
                    token = token,
                    projectId = cleanProjectId,
                    path = "",
                    query = cleanQuery,
                    limit = requestedLimit
                )
            ) {
                is ProjectFilesFetchResult.Success -> {
                    val resp = res.response
                    if (cleanQuery.isEmpty()) {
                        projectFileIndexCache[cacheKey] = CachedProjectFileIndex(
                            fetchedAtMs = now,
                            files = resp.files,
                            total = resp.total,
                            truncated = resp.truncated,
                            isFallbackRootTree = false
                        )
                        return@runCatching ProjectFileSearchResult(
                            files = resp.files,
                            total = resp.total,
                            truncated = resp.truncated,
                            isFallbackRootTree = false
                        )
                    }
                    if (resp.files.isEmpty() && cached == null) {
                        // Server-side `q` does substring filtering; if user typed a subsequence
                        // like `amvm`, fetch the un-filtered index once when it fits under 1000 rows.
                        val fullRes = restClient.listProjectFiles(
                            baseUrl = server.baseUrl,
                            token = token,
                            projectId = cleanProjectId,
                            path = "",
                            query = "",
                            limit = 1000
                        )
                        if (fullRes is ProjectFilesFetchResult.Success) {
                            val full = fullRes.response
                            projectFileIndexCache[cacheKey] = CachedProjectFileIndex(
                                fetchedAtMs = System.currentTimeMillis(),
                                files = full.files,
                                total = full.total,
                                truncated = full.truncated,
                                isFallbackRootTree = false
                            )
                            return@runCatching ProjectFileSearchResult(
                                files = full.files,
                                total = full.total,
                                truncated = full.truncated,
                                isFallbackRootTree = false
                            )
                        }
                    }
                    val merged = if (resp.files.isEmpty() && cached != null) {
                        cached.files
                    } else {
                        resp.files
                    }
                    return@runCatching ProjectFileSearchResult(
                        files = merged,
                        total = resp.total,
                        truncated = resp.truncated,
                        isFallbackRootTree = false
                    )
                }
                is ProjectFilesFetchResult.Unsupported -> {
                    filesEndpointUnsupportedServers.add(serverId)
                }
            }
        }

        // Legacy fallback ONLY on HTTP 404/405: use single-level root listing cached per project
        val tree = restClient.getProjectTree(server.baseUrl, token, cleanProjectId, path = "")
        val mapped = tree.entries.map { entry ->
            val cleanPath = entry.path.ifBlank { entry.name }
            IndexedFile(
                path = cleanPath,
                name = entry.name,
                dir = if (cleanPath.contains('/')) cleanPath.substringBeforeLast('/') else "",
                isDir = entry.isDir
            )
        }
        projectFileIndexCache[cacheKey] = CachedProjectFileIndex(
            fetchedAtMs = System.currentTimeMillis(),
            files = mapped,
            total = mapped.size,
            truncated = false,
            isFallbackRootTree = true
        )
        ProjectFileSearchResult(
            files = mapped,
            total = mapped.size,
            truncated = false,
            isFallbackRootTree = true
        )
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun fetchProjectFile(
        serverId: String,
        projectId: String,
        path: String
    ): Result<FileContentResponse> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.getProjectFile(server.baseUrl, token, projectId, path)
    }

    override suspend fun fetchGitStatus(
        serverId: String,
        projectId: String
    ): Result<GitStatusResponse> = fetchGitStatus(serverId, projectId, worktreePath = null)

    override suspend fun fetchGitStatus(
        serverId: String,
        projectId: String,
        worktreePath: String?
    ): Result<GitStatusResponse> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.getGitStatus(server.baseUrl, token, projectId, worktreePath)
    }

    override suspend fun fetchGitDiff(
        serverId: String,
        projectId: String,
        path: String?,
        staged: Boolean
    ): Result<GitDiffResponse> = fetchGitDiff(serverId, projectId, path, staged, worktreePath = null)

    override suspend fun fetchGitDiff(
        serverId: String,
        projectId: String,
        path: String?,
        staged: Boolean,
        worktreePath: String?
    ): Result<GitDiffResponse> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.getGitDiff(server.baseUrl, token, projectId, path, staged, worktreePath)
    }

    override suspend fun fetchGitLog(
        serverId: String,
        projectId: String,
        limit: Int
    ): Result<GitLogResponse> = fetchGitLog(serverId, projectId, limit, worktreePath = null)

    override suspend fun fetchGitLog(
        serverId: String,
        projectId: String,
        limit: Int,
        worktreePath: String?
    ): Result<GitLogResponse> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.getGitLog(server.baseUrl, token, projectId, limit, worktreePath)
    }

    override suspend fun fetchGitShow(
        serverId: String,
        projectId: String,
        hash: String,
        worktreePath: String?
    ): Result<BridgeOptionalResult<GitShowResponse>> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.getGitShow(server.baseUrl, token, projectId, hash, worktreePath)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun listGitBranches(
        serverId: String,
        projectId: String,
        worktreePath: String?
    ): Result<BridgeOptionalResult<GitBranchesResponse>> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.listGitBranches(server.baseUrl, token, projectId, worktreePath)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun checkoutGitBranch(
        serverId: String,
        projectId: String,
        request: GitCheckoutRequest
    ): Result<BridgeOptionalResult<GitCheckoutResponse>> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.checkoutGitBranch(server.baseUrl, token, projectId, request)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun stageGitFiles(
        serverId: String,
        projectId: String,
        request: GitPathsRequest
    ): Result<BridgeOptionalResult<GitPathsStatusResponse>> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.stageGitFiles(server.baseUrl, token, projectId, request)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun unstageGitFiles(
        serverId: String,
        projectId: String,
        request: GitPathsRequest
    ): Result<BridgeOptionalResult<GitPathsStatusResponse>> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.unstageGitFiles(server.baseUrl, token, projectId, request)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun discardGitFiles(
        serverId: String,
        projectId: String,
        request: GitDiscardRequest
    ): Result<BridgeOptionalResult<GitDiscardResponse>> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.discardGitFiles(server.baseUrl, token, projectId, request)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun commitGitChanges(
        serverId: String,
        projectId: String,
        request: GitCommitRequest
    ): Result<BridgeOptionalResult<GitCommitResponse>> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.commitGitChanges(server.baseUrl, token, projectId, request)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun listCheckpoints(
        serverId: String,
        sessionId: String
    ): Result<BridgeOptionalResult<CheckpointListResponse>> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.listCheckpoints(server.baseUrl, token, sessionId)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun fetchCheckpointDiff(
        serverId: String,
        sessionId: String,
        turnId: String,
        path: String?
    ): Result<BridgeOptionalResult<CheckpointDiffResponse>> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.getCheckpointDiff(server.baseUrl, token, sessionId, turnId, path)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun restoreCheckpoint(
        serverId: String,
        sessionId: String,
        turnId: String
    ): Result<BridgeOptionalResult<CheckpointRestoreResponse>> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.restoreCheckpoint(server.baseUrl, token, sessionId, turnId)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun getQuota(
        serverId: String,
        refresh: Boolean
    ): Result<QuotaSnapshot> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.getQuota(server.baseUrl, token, refresh = refresh)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    // -------------------------------------------------------------------------
    // System Proxy, Session Slash Commands & Official Ecosystem
    // -------------------------------------------------------------------------

    override suspend fun getProxyStatus(serverId: String): Result<ProxyStatus> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        val status = restClient.getProxyStatus(server.baseUrl, token)
        _proxyStatuses.update { it + (serverId to status) }
        status
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun updateProxy(
        serverId: String,
        request: UpdateProxyRequest
    ): Result<ProxyStatus> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        val status = restClient.updateProxy(server.baseUrl, token, request)
        _proxyStatuses.update { it + (serverId to status) }
        status
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun reloadProxy(
        serverId: String,
        force: Boolean
    ): Result<ProxyStatus> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        val status = restClient.reloadProxy(server.baseUrl, token, ReloadProxyRequest(force = force))
        _proxyStatuses.update { it + (serverId to status) }
        status
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun getSystemPermissions(serverId: String): Result<SystemPermissionsStatus> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.getSystemPermissions(server.baseUrl, token)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun updateSystemPermissions(
        serverId: String,
        autoApproveAll: Boolean
    ): Result<SystemPermissionsStatus> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        val updated = restClient.updateSystemPermissions(server.baseUrl, token, autoApproveAll)
        if (updated.autoApproveAll) {
            runCatching { restClient.getPendingPermissions(server.baseUrl, token, serverId) }
                .onSuccess { perms -> replaceServerPendingPermissions(serverId, perms, notifyNew = false) }
        }
        updated
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun getSessionCommands(
        serverId: String,
        sessionId: String
    ): Result<List<SlashCommandItem>> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        val resp = restClient.getSessionCommands(server.baseUrl, token, sessionId)
        val flow = commandsFlowFor(serverId, sessionId)
        if (resp.commands.isNotEmpty()) {
            flow.value = resp.commands
            recordServerCommandTemplate(serverId, resp.commands)
        } else if (flow.value.isEmpty()) {
            flow.value = resp.commands
        }
        flow.value
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun listMcpServers(serverId: String): Result<McpListResponse> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.listMcpServers(server.baseUrl, token)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun addMcpServer(
        serverId: String,
        request: AddMcpServerRequest
    ): Result<Unit> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.addMcpServer(server.baseUrl, token, request)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun setMcpServerEnabled(
        serverId: String,
        name: String,
        enabled: Boolean
    ): Result<Unit> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.setMcpServerEnabled(server.baseUrl, token, name, enabled)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun removeMcpServer(
        serverId: String,
        name: String
    ): Result<Unit> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.removeMcpServer(server.baseUrl, token, name)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun listPlugins(serverId: String): Result<PluginListResponse> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.listPlugins(server.baseUrl, token)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun installPlugin(
        serverId: String,
        target: String
    ): Result<Unit> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.installPlugin(server.baseUrl, token, InstallPluginRequest(target = target.trim()))
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun setPluginEnabled(
        serverId: String,
        name: String,
        enabled: Boolean
    ): Result<Unit> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.setPluginEnabled(server.baseUrl, token, name, enabled)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun uninstallPlugin(
        serverId: String,
        name: String
    ): Result<Unit> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.uninstallPlugin(server.baseUrl, token, name)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun listAgents(serverId: String): Result<AgentListResponse> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.listAgents(server.baseUrl, token)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun markSessionRead(
        serverId: String,
        sessionId: String,
        seq: Long?
    ): Result<BridgeOptionalResult<MarkSessionReadResponse>> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        val history = serverHistoryState(serverId)
        val epochRevision = history.mutex.withLock { history.revision }
        restClient.markSessionRead(server.baseUrl, token, sessionId, seq).also { res ->
            history.mutex.withLock {
                if (!history.isCurrent(epochRevision)) throw CancellationException("Database epoch changed")
                if (res is BridgeOptionalResult.Success) {
                    val sid = res.data.sessionId.ifBlank { sessionId }
                    if (sid.isNotBlank()) {
                        applyMonotonicSessionReadOverride(serverId, sid, res.data.copy(sessionId = sid))
                    }
                }
            }
        }
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun exportSession(
        serverId: String,
        sessionId: String,
        format: String
    ): Result<BridgeOptionalResult<SessionExportResponse>> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.exportSession(server.baseUrl, token, sessionId, format)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun getDiagnostics(
        serverId: String
    ): Result<BridgeOptionalResult<DiagnosticsSnapshot>> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.getDiagnostics(server.baseUrl, token)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun listWorktrees(
        serverId: String,
        projectId: String
    ): Result<BridgeOptionalResult<WorktreesListResponse>> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.listWorktrees(server.baseUrl, token, projectId)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun createWorktree(
        serverId: String,
        projectId: String,
        request: CreateWorktreeRequest
    ): Result<BridgeOptionalResult<CreateWorktreeResponse>> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        clearProjectFileIndexCache(serverId)
        restClient.createWorktree(server.baseUrl, token, projectId, request)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun deleteWorktree(
        serverId: String,
        projectId: String,
        path: String,
        force: Boolean,
        deleteBranch: Boolean
    ): Result<BridgeOptionalResult<Unit>> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        clearProjectFileIndexCache(serverId)
        restClient.deleteWorktree(server.baseUrl, token, projectId, path, force, deleteBranch)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override fun setHideLowRiskOnLockscreen(hide: Boolean) {
        hideLowRiskMutated.set(true)
        _hideLowRiskOnLockscreen.value = hide
        appPrefs.edit().putBoolean(KEY_HIDE_LOW_RISK_LOCKSCREEN, hide).apply()
    }

    override fun setThemeMode(mode: ThemeMode) {
        themeModeMutated.set(true)
        _themeMode.value = mode
        appPrefs.edit().putString(KEY_THEME_MODE, mode.storageValue).apply()
    }

    override fun setDrawerSortMode(mode: DrawerSortMode) {
        drawerSortModeMutated.set(true)
        _drawerSortMode.value = mode
        appPrefs.edit().putString(KEY_DRAWER_SORT_MODE, mode.storageValue).apply()
    }

    override fun setDrawerCollapsedProjects(keys: Set<String>) {
        val clean = keys.mapNotNull { it.trim().ifBlank { null } }.toSet()
        drawerCollapsedMutated.set(true)
        _drawerCollapsedProjects.value = clean
        appPrefs.edit().putStringSet(KEY_DRAWER_COLLAPSED_PROJECTS, clean).apply()
    }

    override fun getCachedChatItemsSnapshot(serverId: String, sessionId: String): List<ChatItem> =
        sessionStreams[sessionKey(serverId, sessionId)]?.chatItems?.value.orEmpty()

    override suspend fun createProject(
        serverId: String,
        path: String,
        name: String
    ): Result<ProjectSummary> = runCatching {
        val blockReason = FileLinkResolver.validateProjectRegistrationPath(path)
        require(blockReason == null) { blockReason ?: "无效路径" }
        val (server, token) = requireServerCredentials(serverId)
        val created = restClient.createProject(
            baseUrl = server.baseUrl,
            token = token,
            request = CreateProjectRequest(path = path.trim(), name = name.trim())
        )
        projectDao.upsert(ProjectEntity.fromDomain(serverId, created))
        clearProjectFileIndexCache(serverId)
        created
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun deleteProject(
        serverId: String,
        projectId: String
    ): Result<Unit> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.deleteProject(server.baseUrl, token, projectId)
        projectDao.deleteById(serverId, projectId)
        clearProjectFileIndexCache(serverId)
        Unit
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun getPairingInfo(
        serverId: String
    ): Result<BridgeOptionalResult<PairingInfoResponse>> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.getPairingInfo(server.baseUrl, token)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun rotatePairingToken(
        serverId: String
    ): Result<BridgeOptionalResult<PairingRotateResponse>> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        rotatingTokenServerIds.add(serverId)
        try {
            val result = restClient.rotatePairingToken(server.baseUrl, token)
            if (result is BridgeOptionalResult.Success && result.data.rawToken.isNotBlank()) {
                tokenVault.saveToken(serverId, result.data.rawToken.trim())
                _authBanners.update { current ->
                    if (current[serverId] == TOKEN_ROTATED_BANNER_MESSAGE) {
                        current - serverId
                    } else {
                        current
                    }
                }
                reconnectServerNow(serverId)
            }
            result
        } finally {
            rotatingTokenServerIds.remove(serverId)
        }
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    private fun applyMonotonicSessionReadOverride(
        serverId: String,
        sessionId: String,
        incoming: MarkSessionReadResponse,
        bumpVersion: Boolean = true
    ) {
        val key = sessionKey(serverId, sessionId)
        mergeSessionReadCursorAtomically(sessionReadOverrides, key, incoming.copy(sessionId = sessionId))
        if (bumpVersion) {
            sessionReadVersion.update { it + 1L }
        }
    }

    private fun recordLiveSessionTurnOutcome(
        serverId: String,
        sessionId: String,
        eventSeq: Long,
        status: SessionStatus
    ) {
        val key = sessionKey(serverId, sessionId)
        val pendingCount = _allPendingPermissions.value.count {
            it.serverId == serverId && it.sessionId == sessionId
        }
        sessionReadOverrides.compute(key) { _, prev ->
            val nextLatest = maxOf(prev?.latestSeq ?: 0L, eventSeq.coerceAtLeast(0L))
            val prevRead = prev?.lastReadSeq ?: 0L
            val nextUnread = if (nextLatest > 0L) nextLatest > prevRead else (prev?.hasUnread == true)
            val nextAttention = SessionAttentionState.compute(
                pendingPermissionCount = pendingCount,
                status = status,
                hasUnread = nextUnread
            )
            MarkSessionReadResponse(
                sessionId = sessionId,
                lastReadSeq = prevRead,
                latestSeq = nextLatest,
                hasUnread = nextUnread,
                pendingPermissionCount = pendingCount,
                attentionState = nextAttention.wireValue
            )
        }
        sessionReadVersion.update { it + 1L }
    }

    // -------------------------------------------------------------------------
    // Realtime WebSocket Event Handling
    // -------------------------------------------------------------------------

    private suspend fun applyWebSocketEvent(serverId: String, envelope: EventEnvelope, durable: Boolean) {
        val apply: suspend () -> Unit = {
            handleWebSocketEvent(serverId, envelope)
            if (durable) persistWebSocketCursor(serverId, envelope)
        }
        val controller = when {
            envelope.sessionId.isBlank() || envelope.type == EventType.SESSION_CREATED ||
                envelope.type == EventType.SYNC_SNAPSHOT || envelope.type == EventType.SYNC_TRUNCATED -> null
            envelope.type == EventType.SESSION_DELETED -> sessionStreams[sessionKey(serverId, envelope.sessionId)]
            else -> streamFor(serverId, envelope.sessionId)
        }
        if (controller == null) {
            apply()
        } else {
            controller.ensureHydrated()
            serverHistoryState(serverId).mutex.withLock {
                controller.historyMutex.withLock { apply() }
            }
        }
    }

    private suspend fun persistWebSocketCursor(serverId: String, envelope: EventEnvelope) {
        db.withTransaction {
            if (envelope.sessionId.isNotBlank() && envelope.type in cachedTranscriptEventTypes) {
                cachedEventDao.upsert(CachedEventEntity.fromEnvelope(serverId, envelope))
                val sKey = sessionKey(serverId, envelope.sessionId)
                val count = persistedEventsSinceTrim
                    .computeIfAbsent(sKey) { AtomicInteger(0) }
                    .incrementAndGet()
                if (count >= EVENT_CACHE_TRIM_INTERVAL) {
                    persistedEventsSinceTrim[sKey]?.set(0)
                    cachedEventDao.trimSessionEvents(
                        serverId = serverId,
                        sessionId = envelope.sessionId,
                        maxKeep = CachedEventEntity.MAX_CACHED_EVENTS_PER_SESSION
                    )
                }
            }
            serverDao.advanceLastAckedSeq(serverId, envelope.seq)
        }
    }

    private suspend fun handleWebSocketEvent(serverId: String, envelope: EventEnvelope) {
        when (envelope.type) {
            EventType.SYNC_SNAPSHOT -> handleSyncSnapshot(serverId, envelope)

            EventType.SYNC_TRUNCATED -> handleSyncTruncated(serverId, envelope)

            EventType.SESSION_CREATED -> {
                val session = envelope.payload["session"]?.let {
                    AgyJson.decodeFromJsonElement<SessionSummary>(it)
                }
                if (session != null && session.sessionId.isNotBlank()) {
                    sessionIndexMutex.withLock {
                        if (sessionDao.getById(serverId, session.sessionId) == null) {
                            sessionDao.upsert(SessionEntity.fromDomain(serverId, session))
                        }
                        sessionIndexRevisions[serverId] = envelope.seq
                    }
                }
            }

            EventType.SESSION_UPDATED -> {
                val session = (envelope.payload["session"]?.let {
                    runCatching { AgyJson.decodeFromJsonElement<SessionSummary>(it) }.getOrNull()
                } ?: runCatching {
                    AgyJson.decodeFromJsonElement<SessionSummary>(envelope.payload)
                }.getOrNull())?.takeIf { it.sessionId.isNotBlank() }
                if (session != null) {
                    sessionIndexMutex.withLock {
                        val merged = mergeSessionsWithCachedMetadata(serverId, listOf(session)).first()
                        sessionDao.upsert(merged)
                        if (envelope.seq > 0L) {
                            sessionIndexRevisions[serverId] = envelope.seq
                        }
                    }
                }
            }

            EventType.SESSION_DELETED -> {
                if (envelope.sessionId.isNotBlank()) {
                    sessionIndexMutex.withLock {
                        removeCachedSession(serverId, envelope.sessionId)
                        sessionIndexRevisions[serverId] = envelope.seq
                    }
                }
            }

            EventType.TURN_STARTED -> {
                if (envelope.sessionId.isNotBlank()) {
                    parkedIdleSessions.remove(sessionKey(serverId, envelope.sessionId))
                    val controller = streamFor(serverId, envelope.sessionId)
                    controller.appendLiveEvent(envelope, immediateUi = true)
                    sessionDao.updateStatus(
                        serverId = serverId,
                        sessionId = envelope.sessionId,
                        status = "running",
                        updatedAt = envelope.ts.ifBlank { Instant.now().toString() }
                    )
                }
            }

            EventType.TURN_QUEUED -> {
                if (envelope.sessionId.isNotBlank()) {
                    val item = runCatching {
                        AgyJson.decodeFromJsonElement<QueuedPromptItem>(envelope.payload)
                    }.getOrNull()
                    if (item != null && item.queueId.isNotBlank()) {
                        streamFor(serverId, envelope.sessionId).upsertQueuedPrompt(item)
                    }
                }
            }

            EventType.TURN_DEQUEUED, EventType.TURN_QUEUE_CANCELLED -> {
                if (envelope.sessionId.isNotBlank()) {
                    val queueId = (envelope.payload["queue_id"] ?: envelope.payload["queueId"])
                        ?.let { (it as? JsonPrimitive)?.contentOrNull }
                        .orEmpty()
                    if (queueId.isNotBlank()) {
                        streamFor(serverId, envelope.sessionId).removeQueuedPrompt(queueId)
                    }
                }
            }

            EventType.SESSION_UPDATE -> {
                if (envelope.sessionId.isNotBlank()) {
                    val body = (envelope.payload["update"] as? JsonObject) ?: envelope.payload
                    val rawKind = (
                        (envelope.payload["kind"] ?: envelope.payload["sessionUpdate"]
                            ?: body["kind"] ?: body["sessionUpdate"]) as? JsonPrimitive
                        )?.contentOrNull.orEmpty().lowercase()

                    val isTerminalToolUpdate = rawKind == SessionUpdateKind.TOOL_CALL_UPDATE &&
                        ToolCallStatus.isTerminal(
                            ((body["status"] ?: envelope.payload["status"]) as? JsonPrimitive)?.contentOrNull
                        )
                    val isHighFreqChunk = rawKind == SessionUpdateKind.MESSAGE_CHUNK ||
                        rawKind == "agent_message_chunk" ||
                        rawKind == SessionUpdateKind.THOUGHT_CHUNK ||
                        rawKind == "agent_thought_chunk" ||
                        rawKind == SessionUpdateKind.USER_MESSAGE_CHUNK ||
                        (rawKind == SessionUpdateKind.TOOL_CALL_UPDATE && !isTerminalToolUpdate)

                    val controller = streamFor(serverId, envelope.sessionId)
                    controller.appendLiveEvent(envelope, immediateUi = !isHighFreqChunk)

                    // If a coordinator was previously parked in `swarm_wait` (idle) and resumes
                    // generating non-swarm_wait work, immediately restore Room status to `running`.
                    val sKey = sessionKey(serverId, envelope.sessionId)
                    if (sKey in parkedIdleSessions) {
                        val toolName = ((body["tool_name"] ?: body["toolName"] ?: body["name"]
                            ?: envelope.payload["tool_name"] ?: envelope.payload["toolName"]) as? JsonPrimitive)
                            ?.contentOrNull.orEmpty()
                        val isActiveResume = rawKind == SessionUpdateKind.MESSAGE_CHUNK ||
                            rawKind == "agent_message_chunk" ||
                            rawKind == SessionUpdateKind.THOUGHT_CHUNK ||
                            rawKind == "agent_thought_chunk" ||
                            (rawKind == SessionUpdateKind.TOOL_CALL && !toolName.contains("swarm_wait", ignoreCase = true))
                        if (isActiveResume && parkedIdleSessions.remove(sKey)) {
                            sessionDao.updateStatus(
                                serverId = serverId,
                                sessionId = envelope.sessionId,
                                status = "running",
                                updatedAt = envelope.ts.ifBlank { Instant.now().toString() }
                            )
                        }
                    }

                    if (!isHighFreqChunk) {
                        applySessionUpdateSideEffects(serverId, envelope, body, rawKind)
                    }
                }
            }

            EventType.PERMISSION_REQUESTED -> {
                val wire = runCatching {
                    AgyJson.decodeFromJsonElement<PendingPermissionWire>(envelope.payload)
                }.getOrNull() ?: return
                val domain = wire.toDomain(serverId = serverId, fallbackSessionId = envelope.sessionId)
                addOrUpdatePendingPermission(domain, notify = true)
                if (domain.sessionId.isNotBlank()) {
                    sessionDao.updateStatus(
                        serverId = serverId,
                        sessionId = domain.sessionId,
                        status = "waiting_permission",
                        updatedAt = envelope.ts.ifBlank { Instant.now().toString() }
                    )
                }
            }

            EventType.PERMISSION_RESOLVED -> {
                val reqId = (envelope.payload["req_id"] ?: envelope.payload["reqId"])
                    ?.let { (it as? JsonPrimitive)?.contentOrNull }
                    .orEmpty()
                if (reqId.isNotBlank()) {
                    val resolvedPerm = _allPendingPermissions.value.firstOrNull {
                        it.serverId == serverId && it.reqId == reqId
                    }
                    removePendingPermission(serverId, reqId)
                    NotificationHelper.cancelPermissionNotification(appContext, reqId, serverId = serverId)

                    val sid = resolvedPerm?.sessionId?.ifBlank { envelope.sessionId } ?: envelope.sessionId
                    if (sid.isNotBlank()) {
                        val stillWaiting = _allPendingPermissions.value.any {
                            it.serverId == serverId && it.sessionId == sid
                        }
                        if (!stillWaiting) {
                            val existingRow = sessionDao.getById(serverId, sid)
                            if (existingRow != null &&
                                SessionStatus.fromWire(existingRow.status) == SessionStatus.WAITING_PERMISSION
                            ) {
                                sessionDao.updateStatus(
                                    serverId = serverId,
                                    sessionId = sid,
                                    status = "running",
                                    updatedAt = envelope.ts.ifBlank { Instant.now().toString() }
                                )
                            }
                        }
                    }
                }
            }

            EventType.TURN_COMPLETED -> {
                if (envelope.sessionId.isNotBlank()) {
                    parkedIdleSessions.remove(sessionKey(serverId, envelope.sessionId))
                    val ts = envelope.ts.ifBlank { Instant.now().toString() }
                    val controller = streamFor(serverId, envelope.sessionId)
                    controller.appendLiveEvent(envelope, immediateUi = true)
                    sessionDao.updateStatus(
                        serverId = serverId,
                        sessionId = envelope.sessionId,
                        status = "idle",
                        updatedAt = ts
                    )
                    recordLiveSessionTurnOutcome(
                        serverId = serverId,
                        sessionId = envelope.sessionId,
                        eventSeq = envelope.seq,
                        status = SessionStatus.IDLE
                    )
                    reconcileSessionActivityOnIdle(serverId, envelope.sessionId, controller, ts)
                    val parsedUsage = ChatEventAccumulator.extractContextUsage(envelope.payload, ts)
                    parsedUsage?.let { usage ->
                        mergeSessionContextUsage(serverId, envelope.sessionId, usage, ts)
                    }
                    val parsedSessionMetrics = ChatEventAccumulator.extractSessionMetrics(envelope.payload)
                    if (parsedSessionMetrics != null) {
                        persistSessionMetrics(serverId, envelope.sessionId, parsedSessionMetrics, ts)
                    } else {
                        val turnMetrics = ChatEventAccumulator.extractTurnMetrics(envelope.payload)
                            ?: parsedUsage?.takeIf { it.hasBreakdownData }?.let { TurnMetrics.fromUsageFallback(it) }
                        if (turnMetrics != null && turnMetrics.hasDisplayableMetrics) {
                            accumulateAndPersistSessionMetrics(serverId, envelope.sessionId, turnMetrics, ts)
                        }
                    }
                    val session = sessionDao.getById(serverId, envelope.sessionId)
                    val changedFiles = (envelope.payload["changed_files_count"] as? JsonPrimitive)
                        ?.contentOrNull?.toIntOrNull() ?: 0
                    val detail = if (changedFiles > 0) {
                        "已完成回复，工作区有 $changedFiles 个文件变更"
                    } else {
                        "Agent 已完成本轮回复"
                    }
                    NotificationHelper.showTaskCompletedNotification(
                        context = appContext,
                        serverId = serverId,
                        sessionId = envelope.sessionId,
                        sessionTitle = session?.toDomain()?.displayTitle ?: "远程会话",
                        failed = false,
                        detail = detail
                    )
                }
            }

            EventType.TURN_CHECKPOINT -> {
                if (envelope.sessionId.isNotBlank()) {
                    _turnCheckpointSignals.tryEmit(sessionKey(serverId, envelope.sessionId))
                }
            }

            EventType.TURN_FAILED -> {
                if (envelope.sessionId.isNotBlank()) {
                    parkedIdleSessions.remove(sessionKey(serverId, envelope.sessionId))
                    val controller = streamFor(serverId, envelope.sessionId)
                    controller.appendLiveEvent(envelope, immediateUi = true)
                    val errorCode = (envelope.payload["error_code"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val message = (envelope.payload["message"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val isCancelled = errorCode.equals("CANCELLED", ignoreCase = true) ||
                        errorCode.equals("CANCELED", ignoreCase = true)
                    val ts = envelope.ts.ifBlank { Instant.now().toString() }
                    sessionDao.updateStatus(
                        serverId = serverId,
                        sessionId = envelope.sessionId,
                        status = if (isCancelled) "idle" else "error",
                        updatedAt = ts
                    )
                    if (!isCancelled) {
                        recordLiveSessionTurnOutcome(
                            serverId = serverId,
                            sessionId = envelope.sessionId,
                            eventSeq = envelope.seq,
                            status = SessionStatus.ERROR
                        )
                    }
                    reconcileSessionActivityOnIdle(serverId, envelope.sessionId, controller, ts)
                    if (errorCode == ApiErrorCode.AGY_AUTH_REQUIRED) {
                        updateAuthBannerFromStatus(serverId, "unauthenticated")
                    }
                    if (!isCancelled) {
                        val session = sessionDao.getById(serverId, envelope.sessionId)
                        NotificationHelper.showTaskCompletedNotification(
                            context = appContext,
                            serverId = serverId,
                            sessionId = envelope.sessionId,
                            sessionTitle = session?.toDomain()?.displayTitle ?: "远程会话",
                            failed = true,
                            detail = message.ifBlank { errorCode }
                        )
                    }
                }
            }

            EventType.SESSION_REWOUND -> {
                if (envelope.sessionId.isNotBlank() && envelope.rewoundSequenceRange() != null) {
                    parkedIdleSessions.remove(sessionKey(serverId, envelope.sessionId))
                    streamFor(serverId, envelope.sessionId).replaceQueuedPrompts(emptyList())
                    reconcileRewindHistory(serverId, envelope.sessionId, listOf(envelope))
                }
            }

            EventType.SESSION_READ -> {
                val parsed = runCatching {
                    AgyJson.decodeFromJsonElement<MarkSessionReadResponse>(envelope.payload)
                }.getOrNull()
                val sid = parsed?.sessionId?.ifBlank { envelope.sessionId } ?: envelope.sessionId
                if (parsed != null && sid.isNotBlank()) {
                    applyMonotonicSessionReadOverride(serverId, sid, parsed.copy(sessionId = sid))
                }
            }

            EventType.SERVER_STATUS -> {
                val authStatus = (envelope.payload["auth_status"] ?: envelope.payload["authStatus"])
                    ?.let { (it as? JsonPrimitive)?.contentOrNull }
                    ?: "unknown"
                val agyReady = (envelope.payload["agy_ready"] ?: envelope.payload["agyReady"])
                    ?.let { (it as? JsonPrimitive)?.booleanOrNull }
                    ?: false
                val wasReady = serverDao.getById(serverId)?.agyReady == true
                updateAuthBannerFromStatus(serverId, authStatus)
                serverDao.updateAuthStatus(
                    serverId = serverId,
                    authStatus = authStatus,
                    agyReady = agyReady
                )
                if (!wasReady && agyReady && serverId !in removedServerIds) {
                    launchServerRefresh(serverId)
                }
            }

            EventType.PROXY_UPDATED -> {
                val updatedProxy = parseProxyUpdatedPayload(envelope.payload)
                if (updatedProxy != null) {
                    _proxyStatuses.update { it + (serverId to updatedProxy) }
                }
            }
        }

    }

    private suspend fun handleSyncSnapshot(serverId: String, envelope: EventEnvelope) {
        val payload = envelope.payload
        // Do NOT advance last_acked_seq to latest_seq here because ServeWS sends sync.snapshot
        // BEFORE replaying events with seq > after_seq. Watermark advances per processed event.
        val snapshotEpoch = (payload["db_epoch"] ?: payload["dbEpoch"])
            ?.let { (it as? JsonPrimitive)?.contentOrNull }
        val snapshotLatestSeq = (payload["latest_seq"] ?: payload["latestSeq"])
            ?.let { (it as? JsonPrimitive)?.longOrNull }
        val didReset = reconcileServerEpochAndSeq(
            serverId = serverId,
            observedEpoch = snapshotEpoch,
            remoteLatestSeq = snapshotLatestSeq,
            resetTargetSeq = 0L
        )

        val sessionsArr = (payload["sessions_summary"] ?: payload["sessionsSummary"] ?: payload["sessions"]) as? JsonArray
        if (sessionsArr != null && serverId !in removedServerIds) {
            val summaries = runCatching {
                AgyJson.decodeFromJsonElement<List<SessionSummary>>(sessionsArr)
            }.getOrNull()
            if (summaries != null) {
                sessionIndexMutex.withLock {
                    if (serverId !in removedServerIds) {
                        val merged = mergeSessionsWithCachedMetadata(serverId, summaries)
                        db.withTransaction {
                            sessionDao.replaceForServer(serverId, merged)
                            cachedEventDao.deleteOrphanedForServer(serverId)
                        }
                        if (envelope.seq > 0L) {
                            sessionIndexRevisions[serverId] = envelope.seq
                        }
                    }
                }
            }
        }

        val permsArr = (payload["pending_permissions"] ?: payload["pendingPermissions"]) as? JsonArray
        if (permsArr != null) {
            val wires = runCatching {
                AgyJson.decodeFromJsonElement<List<PendingPermissionWire>>(permsArr)
            }.getOrDefault(emptyList())
            val domainPerms = wires.map { it.toDomain(serverId = serverId) }
            replaceServerPendingPermissions(serverId, domainPerms, notifyNew = true)
        }

        // Hydrate queued_prompts (flat array with session_id per item, map keyed by session_id,
        // or omitted when Go serializes an empty slice with omitempty -> clears stale local queues).
        val queuedElem = payload["queued_prompts"] ?: payload["queuedPrompts"]
        val grouped = parseSnapshotQueuedPrompts(queuedElem, envelope.sessionId)
        val prefix = "$serverId::"
        // Clear stale queues for any loaded session streams absent from the authoritative snapshot
        for ((key, controller) in sessionStreams.entries) {
            if (!key.startsWith(prefix)) continue
            val sid = key.removePrefix(prefix)
            if (sid !in grouped) {
                controller.replaceQueuedPrompts(emptyList())
            }
        }
        for ((sid, items) in grouped) {
            streamFor(serverId, sid).replaceQueuedPrompts(items)
        }
        if (didReset && serverId !in removedServerIds) {
            val activeStreamIds = sessionStreams.keys
                .filter { it.startsWith(prefix) }
                .map { it.removePrefix(prefix) }
            wsClients[serverId]?.reconnectNow()
            if (activeStreamIds.isNotEmpty()) {
                launchServerRefresh(serverId) {
                    for (sid in activeStreamIds) {
                        syncSessionEvents(serverId, sid)
                        refreshSessionActivity(serverId, sid)
                    }
                }
            }
        }
    }

    private suspend fun handleSyncTruncated(serverId: String, envelope: EventEnvelope) {
        val payload = runCatching {
            AgyJson.decodeFromJsonElement<SyncTruncatedPayload>(envelope.payload)
        }.getOrNull()
        val latestSeq = payload?.latestSeq ?: 0L
        val didReset = reconcileServerEpochAndSeq(
            serverId = serverId,
            observedEpoch = payload?.dbEpoch,
            remoteLatestSeq = payload?.latestSeq,
            resetTargetSeq = latestSeq
        )
        if (!didReset && latestSeq > 0L) {
            serverDao.advanceLastAckedSeq(serverId, latestSeq)
            appliedSeqCounter(serverId, latestSeq).accumulateAndGet(latestSeq) { prev, next ->
                maxOf(prev, next)
            }
        }
        val prefix = "$serverId::"
        val loadedSessionIds = mutableListOf<String>()
        for ((key, controller) in sessionStreams.entries) {
            if (!key.startsWith(prefix)) continue
            controller.hasSyncedHistory = false
            loadedSessionIds.add(key.removePrefix(prefix))
        }
        _syncTruncatedSignals.tryEmit(SyncTruncatedSignal(serverId = serverId, latestSeq = latestSeq))
        launchServerRefresh(serverId) {
            for (sid in loadedSessionIds) {
                syncSessionEvents(serverId, sid)
                refreshSessionActivity(serverId, sid)
            }
        }
    }

    private suspend fun applySessionUpdateSideEffects(
        serverId: String,
        envelope: EventEnvelope,
        body: JsonObject,
        rawKind: String
    ) {
        if (envelope.sessionId.isBlank()) return
        val ts = envelope.ts.ifBlank { Instant.now().toString() }

        when (rawKind) {
            SessionUpdateKind.CONFIG_UPDATE,
            "config_option_update",
            "current_mode_update" -> {
                val flow = configFlowFor(serverId, envelope.sessionId)
                val merged = ChatEventAccumulator.mergeConfigUpdate(
                    current = flow.value,
                    payload = body,
                    outerPayload = envelope.payload
                )
                if (merged != flow.value &&
                    (merged.configOptions.isNotEmpty() || merged.modes.isNotEmpty() || merged.currentModeId != null)
                ) {
                    flow.value = merged
                    recordServerConfigTemplate(serverId, merged)
                    sessionDao.updateConfig(
                        serverId = serverId,
                        sessionId = envelope.sessionId,
                        model = merged.modelOption?.currentValue.orEmpty(),
                        thinkingLevel = RecentSessionConfigHelper.resolveThinkingOption(merged)?.currentValue.orEmpty(),
                        mode = merged.resolvedCurrentModeId.orEmpty(),
                        updatedAt = ts
                    )
                }
            }

            "session_info_update" -> {
                val newTitle = ((body["title"] ?: envelope.payload["title"]) as? JsonPrimitive)
                    ?.contentOrNull?.takeIf { it.isNotBlank() }
                if (newTitle != null) {
                    val existing = sessionDao.getById(serverId, envelope.sessionId)
                    if (existing != null && existing.title != newTitle) {
                        sessionDao.upsert(existing.copy(title = newTitle))
                    }
                }
            }

            SessionUpdateKind.USAGE_UPDATE -> {
                val usage = ChatEventAccumulator.extractContextUsage(body, ts)
                    ?: ChatEventAccumulator.extractContextUsage(envelope.payload, ts)
                if (usage != null) {
                    mergeSessionContextUsage(serverId, envelope.sessionId, usage, ts)
                }
            }

            SessionUpdateKind.AGENT_ACTIVITY_UPDATE -> {
                val rawActivity = ChatEventAccumulator.extractAgentActivity(body)
                    ?: ChatEventAccumulator.extractAgentActivity(envelope.payload)
                if (rawActivity != null) {
                    val sessionStatus = SessionStatus.fromWire(
                        sessionDao.getById(serverId, envelope.sessionId)?.status
                    )
                    val activity = rawActivity.reconciledForSessionStatus(sessionStatus)
                    streamFor(serverId, envelope.sessionId).updateAgentActivity(activity)
                    persistSessionAgentActivity(serverId, envelope.sessionId, activity, ts)
                }
            }

            SessionUpdateKind.AVAILABLE_COMMANDS,
            "available_commands_update" -> {
                val commands = ChatEventAccumulator.extractAvailableCommands(body)
                    ?: ChatEventAccumulator.extractAvailableCommands(envelope.payload)
                if (commands != null) {
                    commandsFlowFor(serverId, envelope.sessionId).value = commands
                    if (commands.isNotEmpty()) {
                        recordServerCommandTemplate(serverId, commands)
                    }
                }
            }

            SessionUpdateKind.SESSION_STATUS -> {
                val statusUpdate = ChatEventAccumulator.extractSessionStatusUpdate(body, envelope.payload)
                if (statusUpdate != null) {
                    val sKey = sessionKey(serverId, envelope.sessionId)
                    val targetStatus = if (statusUpdate.parkedWaitingSubagents) {
                        "idle"
                    } else {
                        SessionStatus.fromWire(statusUpdate.status).wireValue
                    }
                    sessionDao.updateStatus(
                        serverId = serverId,
                        sessionId = envelope.sessionId,
                        status = targetStatus,
                        updatedAt = ts
                    )
                    if (targetStatus == "idle" || statusUpdate.parkedWaitingSubagents) {
                        parkedIdleSessions.add(sKey)
                        val controller = streamFor(serverId, envelope.sessionId)
                        reconcileSessionActivityOnIdle(serverId, envelope.sessionId, controller, ts)
                    } else {
                        parkedIdleSessions.remove(sKey)
                    }
                }
            }
        }
    }

    private suspend fun mergeSessionContextUsage(
        serverId: String,
        sessionId: String,
        incoming: ContextUsage,
        timestamp: String
    ) {
        val existing = sessionDao.getById(serverId, sessionId) ?: return
        val existingUsage = SessionEntity.decodeContextUsage(existing.contextUsageJson)
        val merged = existingUsage?.mergeWith(incoming) ?: incoming
        sessionDao.updateContextUsage(
            serverId = serverId,
            sessionId = sessionId,
            contextUsageJson = SessionEntity.encodeContextUsage(merged),
            updatedAt = timestamp
        )
    }

    private suspend fun persistSessionMetrics(
        serverId: String,
        sessionId: String,
        metrics: SessionMetrics,
        timestamp: String
    ) {
        sessionDao.updateSessionMetrics(
            serverId = serverId,
            sessionId = sessionId,
            metricsJson = SessionEntity.encodeSessionMetrics(metrics),
            updatedAt = timestamp
        )
    }

    private suspend fun accumulateAndPersistSessionMetrics(
        serverId: String,
        sessionId: String,
        turnMetrics: TurnMetrics,
        timestamp: String
    ) {
        val existing = sessionDao.getById(serverId, sessionId) ?: return
        val base = SessionEntity.decodeSessionMetrics(existing.metricsJson) ?: SessionMetrics()
        persistSessionMetrics(serverId, sessionId, base.accumulateTurn(turnMetrics), timestamp)
    }

    private suspend fun persistSessionAgentActivity(
        serverId: String,
        sessionId: String,
        activity: AgentActivity,
        timestamp: String
    ) {
        sessionDao.updateAgentActivity(
            serverId = serverId,
            sessionId = sessionId,
            agentActivityJson = SessionEntity.encodeAgentActivity(activity),
            subagentCount = activity.subagents.size,
            runningSubagentCount = activity.runningSubagentCount,
            hasSwarm = activity.hasSwarm,
            swarmWorkingCount = activity.swarm?.workingCount ?: 0,
            swarmMemberCount = activity.swarm?.activeMemberCount ?: 0,
            updatedAt = timestamp
        )
    }

    private suspend fun reconcileSessionActivityOnIdle(
        serverId: String,
        sessionId: String,
        controller: SessionStreamController,
        timestamp: String
    ) {
        controller.reconcileActivityForIdle()
        val current = controller.agentActivity.value
            ?: sessionDao.getById(serverId, sessionId)
                ?.let { SessionEntity.decodeAgentActivity(it.agentActivityJson) }
            ?: return
        val reconciled = current.reconciledForIdle()
        controller.updateAgentActivity(reconciled)
        persistSessionAgentActivity(serverId, sessionId, reconciled, timestamp)
    }

    private suspend fun mergeSessionsWithCachedMetadata(
        serverId: String,
        summaries: List<SessionSummary>
    ): List<SessionEntity> {
        val existingById = sessionDao.getByServer(serverId).associateBy { it.sessionId }
        return summaries.map { summary ->
            val wtKey = sessionKey(serverId, summary.sessionId)
            if (summary.worktreePath.isNotBlank()) {
                sessionWorktreePaths[wtKey] = summary.worktreePath.trim()
            } else {
                sessionWorktreePaths.remove(wtKey)
            }
            if (summary.lastReadSeq > 0L ||
                summary.latestSeq > 0L ||
                summary.hasUnread ||
                summary.pendingPermissionCount > 0 ||
                summary.attentionState.isNotBlank()
            ) {
                applyMonotonicSessionReadOverride(
                    serverId = serverId,
                    sessionId = summary.sessionId,
                    incoming = MarkSessionReadResponse(
                        sessionId = summary.sessionId,
                        lastReadSeq = summary.lastReadSeq,
                        latestSeq = summary.latestSeq,
                        hasUnread = summary.hasUnread,
                        pendingPermissionCount = summary.pendingPermissionCount,
                        attentionState = summary.attentionState
                    ),
                    bumpVersion = false
                )
            }
            val parsedStatus = summary.parsedStatus
            val existingRow = existingById[summary.sessionId]
            val existingUsage = existingRow?.let { SessionEntity.decodeContextUsage(it.contextUsageJson) }
            val mergedUsage = when {
                summary.contextUsage != null && existingUsage != null ->
                    existingUsage.mergeWith(summary.contextUsage)
                summary.contextUsage != null -> summary.contextUsage
                else -> existingUsage
            }
            val normalizedSummary = if (parsedStatus.isActive) {
                summary
            } else {
                sessionStreams[sessionKey(serverId, summary.sessionId)]?.reconcileActivityForIdle()
                summary.copy(
                    runningSubagentCount = 0,
                    swarmWorkingCount = 0,
                    agentActivity = summary.agentActivity?.reconciledForIdle()
                )
            }
            val existingActivity = existingRow
                ?.let { SessionEntity.decodeAgentActivity(it.agentActivityJson) }
                ?.reconciledForSessionStatus(parsedStatus)
            val countersMatchCached = existingActivity != null &&
                normalizedSummary.subagentCount == existingActivity.subagents.size &&
                normalizedSummary.runningSubagentCount == existingActivity.runningSubagentCount &&
                normalizedSummary.hasSwarm == existingActivity.hasSwarm &&
                normalizedSummary.swarmWorkingCount == (existingActivity.swarm?.workingCount ?: 0) &&
                normalizedSummary.swarmMemberCount == (existingActivity.swarm?.activeMemberCount ?: 0)
            val mergedActivity = when {
                normalizedSummary.agentActivity != null -> normalizedSummary.agentActivity
                countersMatchCached -> existingActivity
                else -> null
            }
            val existingMetrics = existingRow?.let { SessionEntity.decodeSessionMetrics(it.metricsJson) }
            val mergedMetrics = summary.metrics ?: existingMetrics
            SessionEntity.fromDomain(
                serverId,
                normalizedSummary.copy(
                    contextUsage = mergedUsage,
                    metrics = mergedMetrics,
                    agentActivity = mergedActivity
                )
            )
        }
    }

    private fun addOrUpdatePendingPermission(permission: PendingPermission, notify: Boolean) {
        _allPendingPermissions.update { list ->
            val filtered = list.filterNot {
                it.serverId == permission.serverId && it.reqId == permission.reqId
            }
            listOf(permission) + filtered
        }
        if (notify && notifiedPermissionIds.add(sessionKey(permission.serverId, permission.reqId))) {
            NotificationHelper.showPermissionNotification(
                context = appContext,
                permission = permission,
                hideLowRiskOnLockscreen = _hideLowRiskOnLockscreen.value
            )
        }
    }

    private fun removePendingPermission(serverId: String, reqId: String) {
        notifiedPermissionIds.remove(sessionKey(serverId, reqId))
        _allPendingPermissions.update { list ->
            list.filterNot { it.serverId == serverId && it.reqId == reqId }
        }
    }

    private fun replaceServerPendingPermissions(
        serverId: String,
        newPermsForServer: List<PendingPermission>,
        notifyNew: Boolean
    ) {
        val currentForServer = _allPendingPermissions.value.filter { it.serverId == serverId }
        val newIds = newPermsForServer.map { it.reqId }.toSet()

        for (old in currentForServer) {
            if (old.reqId !in newIds) {
                notifiedPermissionIds.remove(sessionKey(serverId, old.reqId))
                NotificationHelper.cancelPermissionNotification(appContext, old.reqId, serverId = serverId)
            }
        }

        _allPendingPermissions.update { list ->
            list.filterNot { it.serverId == serverId } + newPermsForServer
        }

        if (notifyNew) {
            for (perm in newPermsForServer) {
                if (notifiedPermissionIds.add(sessionKey(serverId, perm.reqId))) {
                    NotificationHelper.showPermissionNotification(
                        context = appContext,
                        permission = perm,
                        hideLowRiskOnLockscreen = _hideLowRiskOnLockscreen.value
                    )
                }
            }
        }
    }

    private fun updateAuthBannerFromStatus(serverId: String, authStatus: String) {
        val banner = if (authStatus.equals("unauthenticated", ignoreCase = true) ||
            authStatus.equals("auth_required", ignoreCase = true)
        ) {
            "服务器 agy 登录态已失效，请通过 SSH 登录服务器执行 agy acp --login"
        } else {
            null
        }
        _authBanners.update { it + (serverId to banner) }
    }

    private fun handleAuthErrorIfNeeded(serverId: String, error: Throwable) {
        if (error is BridgeApiException && error.errorCode == ApiErrorCode.AGY_AUTH_REQUIRED) {
            updateAuthBannerFromStatus(serverId, "unauthenticated")
        }
    }

    private suspend fun resolveServerCredentials(serverId: String): Pair<ServerEntity, String>? {
        val server = serverDao.getById(serverId) ?: return null
        val token = tokenVault.getToken(serverId)?.takeIf { it.isNotBlank() } ?: return null
        return server to token
    }

    private suspend fun requireServerCredentials(serverId: String): Pair<ServerEntity, String> {
        val server = serverDao.getById(serverId)
            ?: throw IllegalStateException("找不到对应服务器配置")
        val token = tokenVault.getToken(serverId)?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("该服务器认证令牌缺失，请重新扫码配对")
        return server to token
    }

    companion object {
        private const val PREFS_NAME = "agy_mobile_settings"
        private const val KEY_HIDE_LOW_RISK_LOCKSCREEN = "hide_low_risk_lockscreen"
        internal const val KEY_THEME_MODE = "tern_theme_mode"
        internal const val KEY_DRAWER_SORT_MODE = "tern_drawer_sort_mode"
        internal const val KEY_DRAWER_COLLAPSED_PROJECTS = "tern_drawer_collapsed_projects"
        private const val KEY_LAST_CONNECTED_SERVER_ID = "last_connected_server_id"
        private const val KEY_RECENT_MODEL_PREFIX = "recent_model_"
        private const val KEY_RECENT_THINKING_PREFIX = "recent_thinking_"
        private const val KEY_CONFIG_TEMPLATE_PREFIX = "config_template_v1_"
        private const val KEY_COMMAND_TEMPLATE_PREFIX = "command_template_v1_"
        private const val KEY_DB_EPOCH_PREFIX = "db_epoch_v1_"
        private const val KEY_CHILD_SESSION_REGISTRY = "child_session_registry_v1"
        private const val CHILD_REGISTRY_SEPARATOR = "\u001F"
        private const val ATTACHMENT_PREVIEW_CACHE_DIR = "attachment_previews"
        private const val MAX_ATTACHMENT_BYTES = 20 * 1024 * 1024
        private const val FILE_INDEX_CACHE_TTL_MS = 30_000L
        private const val EVENT_CACHE_TRIM_INTERVAL = 50
        internal const val TOKEN_ROTATED_BANNER_MESSAGE = "认证令牌已轮换，请重新配对"
        internal const val STREAM_UI_THROTTLE_MS = 40L

        /**
         * Monotonically merges an incoming read-cursor/attention snapshot with an existing in-memory
         * override so a slower in-flight `refreshServer()` cannot roll back a newer `markSessionRead`
         * or live `session.read` WebSocket update and resurrect cleared unread dots.
         */
        internal fun mergeSessionReadCursor(
            existing: MarkSessionReadResponse?,
            incoming: MarkSessionReadResponse
        ): MarkSessionReadResponse {
            val nextLastRead = maxOf(existing?.lastReadSeq ?: 0L, incoming.lastReadSeq)
            val nextLatest = maxOf(existing?.latestSeq ?: 0L, incoming.latestSeq)
            val nextHasUnread = if (nextLatest > 0L) nextLatest > nextLastRead else incoming.hasUnread
            val incomingIsOlder = existing != null && incoming.latestSeq < existing.latestSeq
            val nextPending = if (incomingIsOlder) existing!!.pendingPermissionCount else incoming.pendingPermissionCount
            val previousAttention = SessionAttentionState.fromWire(existing?.attentionState)
            val incomingAttention = SessionAttentionState.fromWire(incoming.attentionState)
            val rawAttention = if (existing != null && incoming.latestSeq <= existing.latestSeq &&
                previousAttention != null && previousAttention.priority < SessionAttentionState.UNREAD_DONE.priority) {
                previousAttention
            } else {
                incomingAttention ?: previousAttention
            }
            val nextAttention = when {
                nextPending > 0 -> SessionAttentionState.PERMISSION_PENDING
                rawAttention != null && rawAttention.priority < SessionAttentionState.UNREAD_DONE.priority -> rawAttention
                nextHasUnread -> SessionAttentionState.UNREAD_DONE
                else -> SessionAttentionState.IDLE
            }.wireValue
            return incoming.copy(
                lastReadSeq = nextLastRead,
                latestSeq = nextLatest,
                hasUnread = nextHasUnread,
                pendingPermissionCount = nextPending,
                attentionState = nextAttention
            )
        }

        internal fun mergeSessionReadCursorAtomically(
            overrides: ConcurrentHashMap<String, MarkSessionReadResponse>,
            key: String,
            incoming: MarkSessionReadResponse
        ): MarkSessionReadResponse = overrides.compute(key) { _, existing ->
            mergeSessionReadCursor(existing, incoming)
        }!!

        /**
         * Detects when a remote bridge SQLite database was recreated (`db_epoch` mismatch)
         * or rewound to an earlier monotonic sequence epoch (`remoteLatestSeq < localSeq`).
         */
        internal fun shouldResetSequenceCursor(
            storedEpoch: String?,
            observedEpoch: String?,
            localSeq: Long,
            remoteLatestSeq: Long?
        ): Boolean {
            val cleanStored = storedEpoch?.trim().orEmpty()
            val cleanObserved = observedEpoch?.trim().orEmpty()
            if (cleanStored.isNotEmpty() && cleanObserved.isNotEmpty()) {
                return cleanStored != cleanObserved
            }
            if (remoteLatestSeq != null && remoteLatestSeq >= 0L && localSeq > 0L && remoteLatestSeq < localSeq) {
                return true
            }
            return false
        }
        private val cachedTranscriptEventTypes = setOf(
            EventType.TURN_STARTED, EventType.SESSION_UPDATE, EventType.TURN_COMPLETED, EventType.TURN_FAILED
        )

        /**
         * Dispatches a silent warm-pool hint while memoizing legacy servers whose endpoint returns
         * `false` (HTTP 404/405). Rethrows [CancellationException] for structured concurrency and
         * swallows all other transient failures without marking [serverId] unsupported.
         */
        internal suspend fun dispatchPrewarmWithMemoization(
            serverId: String,
            unsupportedServers: MutableSet<String>,
            performRequest: suspend () -> Boolean
        ) {
            val cleanServerId = serverId.trim()
            if (cleanServerId.isEmpty() || cleanServerId in unsupportedServers) return
            try {
                val supported = performRequest()
                if (!supported) {
                    unsupportedServers.add(cleanServerId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (ignored: Exception) {
                // Best-effort hint: ignore transient failures silently with no banner/toast.
            }
        }

        /**
         * Determines whether an incoming WebSocket envelope may advance the durable `last_acked_seq`.
         * `sync.snapshot` MUST NOT advance the watermark because missed replay events follow it.
         */
        fun shouldAdvanceAckedSeq(envelope: EventEnvelope): Boolean =
            envelope.type != EventType.SYNC_SNAPSHOT &&
                envelope.type != EventType.SYNC_TRUNCATED &&
                envelope.seq > 0L

        /**
         * Parses the payload of a WebSocket `proxy.updated` event (supports both flat fields
         * and nested `"proxy"` / `"status"` objects).
         */
        fun parseProxyUpdatedPayload(payload: JsonObject): ProxyStatus? =
            ProxyStatus.decodeFromJsonObject(payload)

        /**
         * Parses `queued_prompts` from `sync.snapshot` whether encoded as a flat array of items
         * carrying `session_id` (matching `agy-bridge` `hub.go`) or a map keyed by `session_id`.
         */
        fun parseSnapshotQueuedPrompts(
            queuedElem: JsonElement?,
            fallbackSessionId: String = ""
        ): Map<String, List<QueuedPromptItem>> = when (queuedElem) {
            is JsonObject -> {
                buildMap {
                    for ((sid, arr) in queuedElem) {
                        if (arr is JsonArray && sid.isNotBlank()) {
                            val items = runCatching {
                                AgyJson.decodeFromJsonElement<List<QueuedPromptItem>>(arr)
                            }.getOrDefault(emptyList())
                            put(sid, items.sortedBy { it.position })
                        }
                    }
                }
            }
            is JsonArray -> {
                val decoded = runCatching {
                    AgyJson.decodeFromJsonElement<List<QueuedPromptItem>>(queuedElem)
                }.getOrDefault(emptyList())
                decoded
                    .groupBy { it.sessionId.ifBlank { fallbackSessionId } }
                    .filterKeys { it.isNotBlank() }
                    .mapValues { (_, list) -> list.sortedBy { it.position } }
            }
            else -> emptyMap()
        }

        internal fun loadConfigTemplatesFromPrefs(prefs: SharedPreferences): Map<String, SessionConfigOptions> {
            val all = runCatching { prefs.all }.getOrNull().orEmpty()
            if (all.isEmpty()) return emptyMap()
            return buildMap {
                for ((key, value) in all) {
                    if (!key.startsWith(KEY_CONFIG_TEMPLATE_PREFIX)) continue
                    val serverId = key.removePrefix(KEY_CONFIG_TEMPLATE_PREFIX).trim()
                    if (serverId.isEmpty()) continue
                    val rawJson = value as? String ?: continue
                    val decoded = runCatching {
                        AgyJson.decodeFromString(SessionConfigTemplate.serializer(), rawJson)
                    }.getOrNull() ?: continue
                    if (decoded.hasAnyOptions) {
                        put(serverId, decoded.toSessionConfigOptions())
                    }
                }
            }
        }

        internal fun persistConfigTemplateToPrefs(
            prefs: SharedPreferences,
            serverId: String,
            config: SessionConfigOptions
        ) {
            val cleanServerId = serverId.trim()
            if (cleanServerId.isEmpty()) return
            if (config.configOptions.isEmpty() && config.modes.isEmpty()) return
            val encoded = runCatching {
                AgyJson.encodeToString(
                    SessionConfigTemplate.serializer(),
                    SessionConfigTemplate.fromSessionConfigOptions(config)
                )
            }.getOrNull() ?: return
            prefs.edit().putString("$KEY_CONFIG_TEMPLATE_PREFIX$cleanServerId", encoded).apply()
        }

        internal fun removeConfigTemplateFromPrefs(prefs: SharedPreferences, serverId: String) {
            val cleanServerId = serverId.trim()
            if (cleanServerId.isEmpty()) return
            prefs.edit().remove("$KEY_CONFIG_TEMPLATE_PREFIX$cleanServerId").apply()
        }

        internal fun normalizeCommandTemplate(commands: List<SlashCommandItem>): List<SlashCommandItem> {
            if (commands.isEmpty()) return emptyList()
            val seen = HashSet<String>(commands.size)
            val normalized = ArrayList<SlashCommandItem>(commands.size)
            for (cmd in commands) {
                val bare = cmd.bareName
                if (bare.isEmpty()) continue
                if (seen.add(bare.lowercase())) {
                    normalized.add(
                        SlashCommandItem(
                            name = bare,
                            description = cmd.description.trim(),
                            inputHint = cmd.inputHint.trim()
                        )
                    )
                }
            }
            return normalized
        }

        internal fun loadCommandTemplatesFromPrefs(prefs: SharedPreferences): Map<String, List<SlashCommandItem>> {
            val all = runCatching { prefs.all }.getOrNull().orEmpty()
            if (all.isEmpty()) return emptyMap()
            return buildMap {
                for ((key, value) in all) {
                    if (!key.startsWith(KEY_COMMAND_TEMPLATE_PREFIX)) continue
                    val serverId = key.removePrefix(KEY_COMMAND_TEMPLATE_PREFIX).trim()
                    if (serverId.isEmpty()) continue
                    val rawJson = value as? String ?: continue
                    val decoded = runCatching {
                        AgyJson.decodeFromString(ListSerializer(SlashCommandItem.serializer()), rawJson)
                    }.getOrNull() ?: continue
                    val normalized = normalizeCommandTemplate(decoded)
                    if (normalized.isNotEmpty()) {
                        put(serverId, normalized)
                    }
                }
            }
        }

        internal fun persistCommandTemplateToPrefs(
            prefs: SharedPreferences,
            serverId: String,
            commands: List<SlashCommandItem>
        ) {
            val cleanServerId = serverId.trim()
            if (cleanServerId.isEmpty()) return
            val normalized = normalizeCommandTemplate(commands)
            if (normalized.isEmpty()) return
            val encoded = runCatching {
                AgyJson.encodeToString(ListSerializer(SlashCommandItem.serializer()), normalized)
            }.getOrNull() ?: return
            prefs.edit().putString("$KEY_COMMAND_TEMPLATE_PREFIX$cleanServerId", encoded).apply()
        }

        internal fun removeCommandTemplateFromPrefs(prefs: SharedPreferences, serverId: String) {
            val cleanServerId = serverId.trim()
            if (cleanServerId.isEmpty()) return
            prefs.edit().remove("$KEY_COMMAND_TEMPLATE_PREFIX$cleanServerId").apply()
        }

        internal fun shouldSyncRecentConfigFromServer(
            serverId: String,
            manuallySelectedServers: Set<String>
        ): Boolean = serverId.trim() !in manuallySelectedServers

        internal fun applyServerInfoConfig(
            serverId: String,
            info: ServerInfo,
            manuallySelectedServers: Set<String>,
            onRecordTemplate: (SessionConfigOptions) -> Unit,
            onSaveRecentConfig: (model: String?, thinkingLevel: String?) -> Unit,
            onRecordCommands: (List<SlashCommandItem>) -> Unit = {}
        ) {
            info.configTemplate?.takeIf { it.hasAnyOptions }?.let { template ->
                onRecordTemplate(template.toSessionConfigOptions())
            }
            val normalizedCommands = normalizeCommandTemplate(info.availableCommands)
            if (normalizedCommands.isNotEmpty()) {
                onRecordCommands(normalizedCommands)
            }
            info.recentConfig?.takeIf { it.hasAny }?.let { serverRecent ->
                if (shouldSyncRecentConfigFromServer(serverId, manuallySelectedServers)) {
                    onSaveRecentConfig(
                        serverRecent.normalizedModel,
                        serverRecent.normalizedThinkingLevel
                    )
                }
            }
        }

        fun create(
            application: Application,
            baseHttpClient: OkHttpClient = BridgeRestClient.defaultHttpClient()
        ): AgyRepository {
            val db = AgyDatabase.getInstance(application)
            val vault = AndroidKeystoreTokenVault(application)
            val restClient = BridgeRestClient(baseClient = baseHttpClient)
            return AgyRepository(
                appContext = application.applicationContext,
                db = db,
                tokenVault = vault,
                restClient = restClient
            )
        }
    }
}
