package com.agymobile.data.repository

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.OpenableColumns
import com.agymobile.data.local.AgyDatabase
import com.agymobile.data.local.CachedEventEntity
import com.agymobile.data.local.ProjectEntity
import com.agymobile.data.local.ServerEntity
import com.agymobile.data.local.SessionEntity
import com.agymobile.data.remote.BridgeRestClient
import com.agymobile.data.remote.BridgeWebSocketClient
import com.agymobile.data.remote.NetworkMonitor
import com.agymobile.data.remote.PairingUriParser
import com.agymobile.data.security.AndroidKeystoreTokenVault
import com.agymobile.data.security.TokenVault
import com.agymobile.model.AgyJson
import com.agymobile.model.ApiErrorCode
import com.agymobile.model.AttachmentUploadResult
import com.agymobile.model.BridgeApiException
import com.agymobile.model.ChatItem
import com.agymobile.model.ConnectionState
import com.agymobile.model.ContextUsage
import com.agymobile.model.CreateSessionRequest
import com.agymobile.model.EventEnvelope
import com.agymobile.model.EventType
import com.agymobile.model.FileContentResponse
import com.agymobile.model.FileTreeResponse
import com.agymobile.model.GitDiffResponse
import com.agymobile.model.GitLogResponse
import com.agymobile.model.GitStatusResponse
import com.agymobile.model.PatchSessionConfigRequest
import com.agymobile.model.PendingAttachment
import com.agymobile.model.PendingPermission
import com.agymobile.model.PendingPermissionWire
import com.agymobile.model.ProjectSummary
import com.agymobile.model.PromptRequest
import com.agymobile.model.RespondPermissionResponse
import com.agymobile.model.ServerProfile
import com.agymobile.model.SessionConfigOptions
import com.agymobile.model.SessionSummary
import com.agymobile.service.ActiveTaskMonitorService
import com.agymobile.service.NotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Full data & realtime orchestration repository connecting:
 * - Room cache (`AgyDatabase`)
 * - Android Keystore AES-256-GCM Bearer tokens (`TokenVault`)
 * - REST API (`BridgeRestClient`)
 * - Persistent WebSockets (`BridgeWebSocketClient`) with `after_seq` replay
 * - Network transition monitor (`NetworkMonitor`)
 * - Foreground service & graded permission notifications
 */
class AgyRepository(
    private val appContext: Context,
    private val db: AgyDatabase,
    private val tokenVault: TokenVault,
    private val restClient: BridgeRestClient
) : AgyRepositoryContract {

    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val appPrefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val serverDao = db.serverDao()
    private val projectDao = db.projectDao()
    private val sessionDao = db.sessionDao()
    private val cachedEventDao = db.cachedEventDao()

    private val wsClients = ConcurrentHashMap<String, BridgeWebSocketClient>()
    private val wsJobs = ConcurrentHashMap<String, Job>()
    private val sessionConfigs = ConcurrentHashMap<String, MutableStateFlow<SessionConfigOptions>>()
    private val notifiedPermissionIds = ConcurrentHashMap.newKeySet<String>()

    private val _connectionStates = MutableStateFlow<Map<String, ConnectionState>>(emptyMap())
    override val connectionStates: StateFlow<Map<String, ConnectionState>> = _connectionStates.asStateFlow()

    private val _authBanners = MutableStateFlow<Map<String, String?>>(emptyMap())
    override val authBanners: StateFlow<Map<String, String?>> = _authBanners.asStateFlow()

    private val _allPendingPermissions = MutableStateFlow<List<PendingPermission>>(emptyList())
    override val allPendingPermissions: StateFlow<List<PendingPermission>> = _allPendingPermissions.asStateFlow()

    private val _globalRunningCount = MutableStateFlow(0)
    override val globalRunningCount: StateFlow<Int> = _globalRunningCount.asStateFlow()

    private val _hideLowRiskOnLockscreen = MutableStateFlow(
        appPrefs.getBoolean(KEY_HIDE_LOW_RISK_LOCKSCREEN, true)
    )
    override val hideLowRiskOnLockscreen: StateFlow<Boolean> = _hideLowRiskOnLockscreen.asStateFlow()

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
        observeActiveTasksForForegroundService()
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
        sessionDao.observeByServer(serverId).map { list -> list.map { it.toDomain() } }

    override fun observeChatItems(serverId: String, sessionId: String): Flow<List<ChatItem>> =
        cachedEventDao.observeBySession(serverId, sessionId)
            .map { entities ->
                val envelopes = entities.map { it.toEnvelope() }
                val configFlow = configFlowFor(serverId, sessionId)
                val timeline = ChatEventAccumulator.accumulate(
                    events = envelopes,
                    initialConfig = configFlow.value
                )
                timeline.latestConfig?.let { cfg ->
                    if (cfg.configOptions.isNotEmpty() || cfg.modes.isNotEmpty() || cfg.currentModeId != null) {
                        configFlow.value = cfg
                    }
                }
                timeline.items
            }
            .flowOn(Dispatchers.Default)

    override fun observeSessionConfig(serverId: String, sessionId: String): StateFlow<SessionConfigOptions> =
        configFlowFor(serverId, sessionId).asStateFlow()

    private fun configFlowFor(serverId: String, sessionId: String): MutableStateFlow<SessionConfigOptions> =
        sessionConfigs.computeIfAbsent("$serverId::$sessionId") {
            MutableStateFlow(SessionConfigOptions())
        }

    // -------------------------------------------------------------------------
    // Server Lifecycle & WebSocket Management
    // -------------------------------------------------------------------------

    override suspend fun startMonitoringAllServers() {
        networkMonitor.start()
        val savedServers = serverDao.getAll()
        for (server in savedServers) {
            connectServer(server.id)
            repoScope.launch { refreshServer(server.id) }
        }
    }

    override suspend fun connectServer(serverId: String) {
        val server = serverDao.getById(serverId) ?: return
        if (wsClients.containsKey(serverId)) return

        val wsClient = BridgeWebSocketClient(
            serverId = serverId,
            baseUrl = server.baseUrl,
            tokenProvider = { tokenVault.getToken(serverId) },
            lastAckedSeqProvider = { serverDao.getLastAckedSeq(serverId) ?: 0L },
            scope = repoScope
        )
        wsClients[serverId] = wsClient

        val job = repoScope.launch {
            launch {
                wsClient.connectionState.collect { connState ->
                    _connectionStates.update { it + (serverId to connState) }
                    serverDao.updateOnlineState(serverId, connState == ConnectionState.CONNECTED)
                }
            }
            launch {
                wsClient.events.collect { envelope ->
                    handleWebSocketEvent(serverId, envelope)
                }
            }
        }
        wsJobs[serverId] = job
        wsClient.start()
    }

    override suspend fun reconnectServerNow(serverId: String) {
        val existing = wsClients[serverId]
        if (existing != null) {
            existing.reconnectNow()
        } else {
            connectServer(serverId)
        }
    }

    override suspend fun refreshServer(serverId: String) {
        val (server, token) = resolveServerCredentials(serverId) ?: return

        runCatching { restClient.getInfo(server.baseUrl, token) }
            .onSuccess { info ->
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
                updateAuthBannerFromStatus(serverId, info.authStatus)
            }
            .onFailure { handleAuthErrorIfNeeded(serverId, it) }

        runCatching { restClient.listProjects(server.baseUrl, token) }
            .onSuccess { projects ->
                projectDao.replaceForServer(
                    serverId = serverId,
                    projects = projects.map { ProjectEntity.fromDomain(serverId, it) }
                )
            }
            .onFailure { handleAuthErrorIfNeeded(serverId, it) }

        runCatching { restClient.listSessions(server.baseUrl, token) }
            .onSuccess { sessions ->
                val merged = mergeSessionsWithCachedUsage(serverId, sessions)
                sessionDao.replaceForServer(
                    serverId = serverId,
                    sessions = merged
                )
            }
            .onFailure { handleAuthErrorIfNeeded(serverId, it) }

        runCatching { restClient.getPendingPermissions(server.baseUrl, token, serverId) }
            .onSuccess { perms ->
                replaceServerPendingPermissions(serverId, perms, notifyNew = true)
            }
            .onFailure { handleAuthErrorIfNeeded(serverId, it) }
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

        val entity = ServerEntity(
            id = serverId,
            name = resolvedName,
            baseUrl = normalizedUrl,
            isOnline = true,
            lastSeenAt = now,
            lastAckedSeq = existing?.lastAckedSeq ?: info.latestSeq.coerceAtLeast(0L),
            agyVersion = info.agyVersion,
            bridgeVersion = info.bridgeVersion,
            authStatus = info.authStatus,
            agyReady = info.agyReady,
            activeTaskCount = info.activeTaskCount,
            pendingPermissionCount = info.pendingPermissionCount,
            createdAt = existing?.createdAt ?: now
        )
        serverDao.upsert(entity)
        updateAuthBannerFromStatus(serverId, info.authStatus)

        // Restart WS if credentials changed on an existing server
        disconnectServer(serverId)
        connectServer(serverId)
        refreshServer(serverId)

        entity.toDomain()
    }

    override suspend fun removeServer(serverId: String) {
        disconnectServer(serverId)
        tokenVault.deleteToken(serverId)
        cachedEventDao.deleteByServer(serverId)
        sessionDao.deleteByServer(serverId)
        projectDao.deleteByServer(serverId)
        serverDao.deleteById(serverId)
        replaceServerPendingPermissions(serverId, emptyList(), notifyNew = false)
        _connectionStates.update { it - serverId }
        _authBanners.update { it - serverId }
    }

    private fun disconnectServer(serverId: String) {
        wsClients.remove(serverId)?.stop()
        wsJobs.remove(serverId)?.cancel()
    }

    // -------------------------------------------------------------------------
    // Sessions, Prompts, Config, Attachments
    // -------------------------------------------------------------------------

    override suspend fun createSession(
        serverId: String,
        projectId: String,
        sandbox: Boolean,
        title: String?
    ): Result<SessionSummary> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        val resp = restClient.createSession(
            baseUrl = server.baseUrl,
            token = token,
            request = CreateSessionRequest(projectId = projectId, sandbox = sandbox, title = title)
        )
        val sid = resp.resolvedSessionId()
        require(sid.isNotBlank()) { "服务端未返回有效 session_id" }
        val cfg = resp.toSessionConfigOptions()
        configFlowFor(serverId, sid).value = cfg

        val summary = resp.session ?: SessionSummary(
            sessionId = sid,
            projectId = projectId,
            pool = if (sandbox) "sandbox" else "standard",
            title = title.orEmpty(),
            status = "idle",
            model = cfg.modelOption?.currentValue.orEmpty(),
            thinkingLevel = cfg.thinkingOption?.currentValue.orEmpty(),
            mode = cfg.resolvedCurrentModeId.orEmpty(),
            createdAt = Instant.now().toString(),
            updatedAt = Instant.now().toString()
        )
        sessionDao.upsert(SessionEntity.fromDomain(serverId, summary))
        summary
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun activateSession(
        serverId: String,
        sessionId: String
    ): Result<SessionConfigOptions> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        val resp = restClient.activateSession(server.baseUrl, token, sessionId)
        val cfg = resp.toSessionConfigOptions()
        configFlowFor(serverId, sessionId).value = cfg
        resp.session?.let { incomingSession ->
            val merged = mergeSessionsWithCachedUsage(serverId, listOf(incomingSession)).first()
            sessionDao.upsert(merged)
        }
        cfg
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun syncSessionEvents(serverId: String, sessionId: String): Result<Unit> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        var cursor = cachedEventDao.getMaxSeqForSession(serverId, sessionId)
        val pageSize = 200
        var pagesFetched = 0
        val maxPages = 25

        while (pagesFetched < maxPages) {
            val resp = restClient.getSessionEvents(
                baseUrl = server.baseUrl,
                token = token,
                sessionId = sessionId,
                afterSeq = cursor,
                limit = pageSize
            )
            if (resp.events.isEmpty()) break

            val entities = resp.events.map { ev ->
                val effectiveEnv = if (ev.sessionId.isBlank()) ev.copy(sessionId = sessionId) else ev
                CachedEventEntity.fromEnvelope(serverId, effectiveEnv)
            }
            cachedEventDao.upsertAll(entities)

            val maxInPage = resp.events.maxOfOrNull { it.seq } ?: cursor
            if (maxInPage > cursor) {
                cursor = maxInPage
                serverDao.advanceLastAckedSeq(serverId, maxInPage)
            } else {
                break
            }
            if (resp.events.size < pageSize) break
            pagesFetched++
        }

        // Hydrate ContextUsage from synced session events if not yet present on the session row.
        val synced = cachedEventDao.getBySession(serverId, sessionId)
        if (synced.isNotEmpty()) {
            val acc = ChatEventAccumulator.accumulate(synced.map { it.toEnvelope() })
            acc.latestContextUsage?.let { usage ->
                mergeSessionContextUsage(serverId, sessionId, usage, usage.updatedAt)
            }
        }
        Unit
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun deleteSession(serverId: String, sessionId: String): Result<Unit> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.deleteSession(server.baseUrl, token, sessionId)
        cachedEventDao.deleteBySession(serverId, sessionId)
        sessionDao.deleteById(serverId, sessionId)
        sessionConfigs.remove("$serverId::$sessionId")
        Unit
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun updateSessionConfig(
        serverId: String,
        sessionId: String,
        model: String?,
        thinkingLevel: String?,
        mode: String?
    ): Result<SessionConfigOptions> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        val resp = restClient.patchSessionConfig(
            baseUrl = server.baseUrl,
            token = token,
            sessionId = sessionId,
            request = PatchSessionConfigRequest(
                model = model,
                thinkingLevel = thinkingLevel,
                mode = mode
            )
        )
        val cfg = resp.toSessionConfigOptions()
        if (cfg.configOptions.isNotEmpty() || cfg.modes.isNotEmpty() || cfg.currentModeId != null) {
            configFlowFor(serverId, sessionId).value = cfg
        }
        sessionDao.updateConfig(
            serverId = serverId,
            sessionId = sessionId,
            model = model ?: cfg.modelOption?.currentValue.orEmpty(),
            thinkingLevel = thinkingLevel ?: cfg.thinkingOption?.currentValue.orEmpty(),
            mode = mode ?: cfg.resolvedCurrentModeId.orEmpty(),
            updatedAt = Instant.now().toString()
        )
        configFlowFor(serverId, sessionId).value
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun resolveAttachmentMetadata(uriString: String): Result<PendingAttachment> =
        withContext(Dispatchers.IO) {
            runCatching {
                val uri = Uri.parse(uriString)
                val resolver = appContext.contentResolver
                val mimeType = resolver.getType(uri) ?: "application/octet-stream"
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
                val data = stream.readBytes()
                if (data.size > MAX_ATTACHMENT_BYTES) {
                    throw IllegalArgumentException("附件超过 20 MB 上限")
                }
                data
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

    override suspend fun sendPrompt(
        serverId: String,
        sessionId: String,
        text: String,
        attachmentIds: List<String>
    ): Result<String> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        val resp = restClient.sendPrompt(
            baseUrl = server.baseUrl,
            token = token,
            sessionId = sessionId,
            request = PromptRequest(text = text, attachmentIds = attachmentIds)
        )
        sessionDao.updateStatus(serverId, sessionId, "running", Instant.now().toString())
        ActiveTaskMonitorService.startOrUpdate(
            context = appContext,
            runningCount = (_globalRunningCount.value + 1).coerceAtLeast(1),
            pendingPermissionCount = _allPendingPermissions.value.size
        )
        resp.turnId
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

    override suspend fun cancelTurn(serverId: String, sessionId: String): Result<Unit> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.cancelTurn(server.baseUrl, token, sessionId)
    }.onFailure { handleAuthErrorIfNeeded(serverId, it) }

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
        removePendingPermission(reqId)
        NotificationHelper.cancelPermissionNotification(appContext, reqId)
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
    ): Result<GitStatusResponse> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.getGitStatus(server.baseUrl, token, projectId)
    }

    override suspend fun fetchGitDiff(
        serverId: String,
        projectId: String,
        path: String?,
        staged: Boolean
    ): Result<GitDiffResponse> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.getGitDiff(server.baseUrl, token, projectId, path, staged)
    }

    override suspend fun fetchGitLog(
        serverId: String,
        projectId: String,
        limit: Int
    ): Result<GitLogResponse> = runCatching {
        val (server, token) = requireServerCredentials(serverId)
        restClient.getGitLog(server.baseUrl, token, projectId, limit)
    }

    override fun setHideLowRiskOnLockscreen(hide: Boolean) {
        _hideLowRiskOnLockscreen.value = hide
        appPrefs.edit().putBoolean(KEY_HIDE_LOW_RISK_LOCKSCREEN, hide).apply()
    }

    // -------------------------------------------------------------------------
    // Realtime WebSocket Event Handling
    // -------------------------------------------------------------------------

    private suspend fun handleWebSocketEvent(serverId: String, envelope: EventEnvelope) {
        when (envelope.type) {
            EventType.SYNC_SNAPSHOT -> handleSyncSnapshot(serverId, envelope)

            EventType.TURN_STARTED -> {
                if (envelope.sessionId.isNotBlank() && envelope.seq > 0L) {
                    cachedEventDao.upsert(CachedEventEntity.fromEnvelope(serverId, envelope))
                    sessionDao.updateStatus(
                        serverId = serverId,
                        sessionId = envelope.sessionId,
                        status = "running",
                        updatedAt = envelope.ts.ifBlank { Instant.now().toString() }
                    )
                }
            }

            EventType.SESSION_UPDATE -> {
                if (envelope.sessionId.isNotBlank() && envelope.seq > 0L) {
                    cachedEventDao.upsert(CachedEventEntity.fromEnvelope(serverId, envelope))
                }
                applySessionUpdateSideEffects(serverId, envelope)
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
                    val resolvedPerm = _allPendingPermissions.value.firstOrNull { it.reqId == reqId }
                    removePendingPermission(reqId)
                    NotificationHelper.cancelPermissionNotification(appContext, reqId)

                    val sid = resolvedPerm?.sessionId?.ifBlank { envelope.sessionId } ?: envelope.sessionId
                    if (sid.isNotBlank()) {
                        val stillWaiting = _allPendingPermissions.value.any {
                            it.serverId == serverId && it.sessionId == sid
                        }
                        if (!stillWaiting) {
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

            EventType.TURN_COMPLETED -> {
                if (envelope.sessionId.isNotBlank() && envelope.seq > 0L) {
                    cachedEventDao.upsert(CachedEventEntity.fromEnvelope(serverId, envelope))
                    val ts = envelope.ts.ifBlank { Instant.now().toString() }
                    sessionDao.updateStatus(
                        serverId = serverId,
                        sessionId = envelope.sessionId,
                        status = "idle",
                        updatedAt = ts
                    )
                    ChatEventAccumulator.extractContextUsage(envelope.payload, ts)?.let { usage ->
                        mergeSessionContextUsage(serverId, envelope.sessionId, usage, ts)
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

            EventType.TURN_FAILED -> {
                if (envelope.sessionId.isNotBlank() && envelope.seq > 0L) {
                    cachedEventDao.upsert(CachedEventEntity.fromEnvelope(serverId, envelope))
                    val errorCode = (envelope.payload["error_code"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val message = (envelope.payload["message"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val isCancelled = errorCode.equals("CANCELLED", ignoreCase = true) ||
                        errorCode.equals("CANCELED", ignoreCase = true)
                    sessionDao.updateStatus(
                        serverId = serverId,
                        sessionId = envelope.sessionId,
                        status = if (isCancelled) "idle" else "error",
                        updatedAt = envelope.ts.ifBlank { Instant.now().toString() }
                    )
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

            EventType.SERVER_STATUS -> {
                val authStatus = (envelope.payload["auth_status"] ?: envelope.payload["authStatus"])
                    ?.let { (it as? JsonPrimitive)?.contentOrNull }
                    ?: "unknown"
                val agyReady = (envelope.payload["agy_ready"] ?: envelope.payload["agyReady"])
                    ?.let { (it as? JsonPrimitive)?.booleanOrNull }
                    ?: false
                updateAuthBannerFromStatus(serverId, authStatus)
                serverDao.getById(serverId)?.let { srv ->
                    serverDao.upsert(srv.copy(authStatus = authStatus, agyReady = agyReady))
                }
            }
        }

        // Advance durable watermark ONLY after persisting/handling real events (NEVER on sync.snapshot,
        // because ServeWS sends sync.snapshot before replaying events with seq > after_seq).
        if (shouldAdvanceAckedSeq(envelope)) {
            serverDao.advanceLastAckedSeq(serverId, envelope.seq)
        }
    }

    private suspend fun handleSyncSnapshot(serverId: String, envelope: EventEnvelope) {
        val payload = envelope.payload
        // Do NOT advance last_acked_seq to latest_seq here because ServeWS sends sync.snapshot
        // BEFORE replaying events with seq > after_seq. Watermark advances per processed event.

        val sessionsArr = (payload["sessions_summary"] ?: payload["sessionsSummary"] ?: payload["sessions"]) as? JsonArray
        if (sessionsArr != null) {
            val summaries = runCatching {
                AgyJson.decodeFromJsonElement<List<SessionSummary>>(sessionsArr)
            }.getOrNull()
            if (summaries != null) {
                sessionDao.upsertAll(mergeSessionsWithCachedUsage(serverId, summaries))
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
    }

    private suspend fun applySessionUpdateSideEffects(serverId: String, envelope: EventEnvelope) {
        if (envelope.sessionId.isBlank()) return
        val accumulated = ChatEventAccumulator.accumulate(
            events = listOf(envelope),
            initialConfig = configFlowFor(serverId, envelope.sessionId).value
        )
        accumulated.latestConfig?.let { cfg ->
            if (cfg.configOptions.isNotEmpty() || cfg.modes.isNotEmpty() || cfg.currentModeId != null) {
                configFlowFor(serverId, envelope.sessionId).value = cfg
                sessionDao.updateConfig(
                    serverId = serverId,
                    sessionId = envelope.sessionId,
                    model = cfg.modelOption?.currentValue.orEmpty(),
                    thinkingLevel = cfg.thinkingOption?.currentValue.orEmpty(),
                    mode = cfg.resolvedCurrentModeId.orEmpty(),
                    updatedAt = envelope.ts.ifBlank { Instant.now().toString() }
                )
            }
        }
        accumulated.latestTitle?.let { newTitle ->
            val existing = sessionDao.getById(serverId, envelope.sessionId)
            if (existing != null && existing.title != newTitle) {
                sessionDao.upsert(existing.copy(title = newTitle))
            }
        }
        accumulated.latestContextUsage?.let { usage ->
            mergeSessionContextUsage(
                serverId = serverId,
                sessionId = envelope.sessionId,
                incoming = usage,
                timestamp = envelope.ts.ifBlank { Instant.now().toString() }
            )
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

    private suspend fun mergeSessionsWithCachedUsage(
        serverId: String,
        summaries: List<SessionSummary>
    ): List<SessionEntity> {
        val existingById = sessionDao.getByServer(serverId).associateBy { it.sessionId }
        return summaries.map { summary ->
            val existingUsage = existingById[summary.sessionId]
                ?.let { SessionEntity.decodeContextUsage(it.contextUsageJson) }
            val mergedUsage = when {
                summary.contextUsage != null && existingUsage != null ->
                    existingUsage.mergeWith(summary.contextUsage)
                summary.contextUsage != null -> summary.contextUsage
                else -> existingUsage
            }
            SessionEntity.fromDomain(serverId, summary.copy(contextUsage = mergedUsage))
        }
    }

    private fun addOrUpdatePendingPermission(permission: PendingPermission, notify: Boolean) {
        _allPendingPermissions.update { list ->
            val filtered = list.filterNot { it.reqId == permission.reqId }
            listOf(permission) + filtered
        }
        if (notify && notifiedPermissionIds.add(permission.reqId)) {
            NotificationHelper.showPermissionNotification(
                context = appContext,
                permission = permission,
                hideLowRiskOnLockscreen = _hideLowRiskOnLockscreen.value
            )
        }
    }

    private fun removePendingPermission(reqId: String) {
        notifiedPermissionIds.remove(reqId)
        _allPendingPermissions.update { list -> list.filterNot { it.reqId == reqId } }
    }

    private fun replaceServerPendingPermissions(
        serverId: String,
        newPermsForServer: List<PendingPermission>,
        notifyNew: Boolean
    ) {
        val currentForServer = _allPendingPermissions.value.filter { it.serverId == serverId }
        val newIds = newPermsForServer.map { it.reqId }.toSet()

        // Cancel notifications for permissions resolved while disconnected
        for (old in currentForServer) {
            if (old.reqId !in newIds) {
                notifiedPermissionIds.remove(old.reqId)
                NotificationHelper.cancelPermissionNotification(appContext, old.reqId)
            }
        }

        _allPendingPermissions.update { list ->
            list.filterNot { it.serverId == serverId } + newPermsForServer
        }

        if (notifyNew) {
            for (perm in newPermsForServer) {
                if (notifiedPermissionIds.add(perm.reqId)) {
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
        private const val MAX_ATTACHMENT_BYTES = 20 * 1024 * 1024

        /**
         * Determines whether an incoming WebSocket envelope may advance the durable `last_acked_seq`.
         * `sync.snapshot` MUST NOT advance the watermark because missed replay events follow it.
         */
        fun shouldAdvanceAckedSeq(envelope: EventEnvelope): Boolean =
            envelope.type != EventType.SYNC_SNAPSHOT && envelope.seq > 0L

        fun create(application: Application): AgyRepository {
            val db = AgyDatabase.getInstance(application)
            val vault = AndroidKeystoreTokenVault(application)
            val restClient = BridgeRestClient()
            return AgyRepository(
                appContext = application.applicationContext,
                db = db,
                tokenVault = vault,
                restClient = restClient
            )
        }
    }
}
