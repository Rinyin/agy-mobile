package com.agymobile

import android.net.Uri
import com.agymobile.data.remote.BridgeRestClient
import com.agymobile.data.repository.AgyRepositoryContract
import com.agymobile.model.AddMcpServerRequest
import com.agymobile.model.AgentActivity
import com.agymobile.model.AgentListResponse
import com.agymobile.model.AgyJson
import com.agymobile.model.AttachmentPreviewState
import com.agymobile.model.AttachmentSummary
import com.agymobile.model.AttachmentUploadResult
import com.agymobile.model.BridgeApiException
import com.agymobile.model.BridgeOptionalResult
import com.agymobile.model.BtwResponse
import com.agymobile.model.CancelSessionResponse
import com.agymobile.model.ChatItem
import com.agymobile.model.ConnectionState
import com.agymobile.model.FileContentResponse
import com.agymobile.model.FileTreeResponse
import com.agymobile.model.ForkSessionResponse
import com.agymobile.model.GitDiffResponse
import com.agymobile.model.GitLogResponse
import com.agymobile.model.GitStatusResponse
import com.agymobile.model.McpListResponse
import com.agymobile.model.PendingAttachment
import com.agymobile.model.PendingPermission
import com.agymobile.model.PluginListResponse
import com.agymobile.model.ProjectSummary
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
import com.agymobile.model.SessionSearchHit
import com.agymobile.model.SessionSearchResponse
import com.agymobile.model.SessionSummary
import com.agymobile.model.SlashCommandItem
import com.agymobile.model.SystemPermissionsStatus
import com.agymobile.model.UpdateProxyRequest
import com.agymobile.state.AgyMainViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class Wave4SessionSearchTest {

    private lateinit var server: MockWebServer
    private lateinit var restClient: BridgeRestClient
    private lateinit var baseUrl: String

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        baseUrl = server.url("/").toString().trimEnd('/')
        restClient = BridgeRestClient()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `parses SessionSearchResponse and SessionSearchHit DTOs with defaults and unknown keys`() {
        val raw = """
            {
              "query": "worktree",
              "results": [
                {
                  "session_id": "s1",
                  "project_id": "p1",
                  "title": "Fix worktree isolation",
                  "archived": false,
                  "pinned": true,
                  "match_source": "message",
                  "seq": 42,
                  "snippet": "…hardened git worktree removal…",
                  "updated_at": "2026-12-11T06:00:00Z",
                  "future_field": "ignored"
                }
              ],
              "truncated": true
            }
        """.trimIndent()
        val parsed = AgyJson.decodeFromString(SessionSearchResponse.serializer(), raw)
        assertEquals("worktree", parsed.query)
        assertTrue(parsed.truncated)
        assertEquals(1, parsed.results.size)
        val hit = parsed.results.first()
        assertEquals("s1", hit.sessionId)
        assertEquals("p1", hit.projectId)
        assertEquals("Fix worktree isolation", hit.displayTitle)
        assertTrue(hit.pinned)
        assertEquals("message", hit.matchSource)
        assertEquals(42L, hit.seq)
        assertEquals("…hardened git worktree removal…", hit.snippet)
    }

    @Test
    fun `BridgeRestClient searchSessions short-circuits blank query, handles 404 unsupported, and surfaces 500`() = runBlocking {
        // 1. Empty/whitespace query must NOT make any HTTP call
        val blankRes = restClient.searchSessions(baseUrl, "tok", "   \t  ")
        assertTrue(blankRes is BridgeOptionalResult.Success)
        assertEquals(0, (blankRes as BridgeOptionalResult.Success).data.results.size)
        assertEquals(0, server.requestCount)

        // 2. Non-blank query sends expected query params and decodes hits
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"query":"auth","results":[{"session_id":"s2","project_id":"p1","title":"Login","match_source":"message","seq":9,"snippet":"…auth token…"}],"truncated":false}"""
            )
        )
        val okRes = restClient.searchSessions(baseUrl, "tok", " auth ", limit = 80, includeArchived = true)
        assertTrue(okRes is BridgeOptionalResult.Success)
        val req = server.takeRequest()
        assertEquals("/api/v1/sessions/search", req.requestUrl?.encodedPath)
        assertEquals("auth", req.requestUrl?.queryParameter("q"))
        assertEquals("50", req.requestUrl?.queryParameter("limit"))
        assertEquals("true", req.requestUrl?.queryParameter("include_archived"))
        assertEquals(1, (okRes as BridgeOptionalResult.Success).data.results.size)

        // 3. 404 route missing returns Unsupported cleanly
        server.enqueue(MockResponse().setResponseCode(404).setBody("404 page not found\n"))
        val unsupportedRes = restClient.searchSessions(baseUrl, "tok", "auth")
        assertTrue(unsupportedRes is BridgeOptionalResult.Unsupported)
        server.takeRequest()

        // 4. 500 error propagates instead of being swallowed
        server.enqueue(
            MockResponse().setResponseCode(500).setBody("""{"error":{"code":"INTERNAL_ERROR","message":"sqlite busy"}}""")
        )
        try {
            restClient.searchSessions(baseUrl, "tok", "auth")
            fail("Expected BridgeApiException on HTTP 500")
        } catch (e: BridgeApiException) {
            assertEquals(500, e.httpStatus)
        }
        server.takeRequest()
        Unit
    }

    @Test
    fun `AgyMainViewModel debounces 200ms remote drawer search, drops stale responses, and degrades on 404`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = SearchFakeRepository()
            repo.serversFlow.value = listOf(ServerProfile(id = "srv-1", name = "Dev", baseUrl = "http://127.0.0.1:8787", isOnline = true))
            repo.projectsByServer["srv-1"] = MutableStateFlow(listOf(ProjectSummary(id = "p1", name = "Tern")))
            repo.sessionsByServer["srv-1"] = MutableStateFlow(
                listOf(
                    SessionSummary(sessionId = "s1", projectId = "p1", title = "UI Layout"),
                    SessionSummary(sessionId = "s2", projectId = "p1", title = "Bridge Sync")
                )
            )

            val vm = AgyMainViewModel(repo)
            advanceUntilIdle()

            // Query < 2 chars skips remote search
            vm.updateDrawerSearchQuery("w")
            advanceTimeBy(300L)
            runCurrent()
            assertEquals(0, repo.searchQueries.size)

            // Rapid typing cancels old pending debounce and drops slow stale flight
            val slowOldDeferred = CompletableDeferred<BridgeOptionalResult<SessionSearchResponse>>()
            repo.deferredResults["work"] = slowOldDeferred
            vm.updateDrawerSearchQuery("work")
            advanceTimeBy(210L)
            runCurrent()
            assertEquals(listOf("work"), repo.searchQueries)

            val newerDeferred = CompletableDeferred<BridgeOptionalResult<SessionSearchResponse>>()
            repo.deferredResults["worktree"] = newerDeferred
            vm.updateDrawerSearchQuery("worktree")
            advanceTimeBy(210L)
            runCurrent()
            assertEquals(listOf("work", "worktree"), repo.searchQueries)

            // Resolve stale "work" first -> MUST be ignored
            slowOldDeferred.complete(
                BridgeOptionalResult.Success(
                    SessionSearchResponse(
                        query = "work",
                        results = listOf(SessionSearchHit(sessionId = "s1", projectId = "p1", title = "Stale", matchSource = "message", snippet = "stale"))
                    )
                )
            )
            runCurrent()
            assertTrue(vm.uiState.value.drawerMessageMatches.isEmpty())

            // Resolve active "worktree" -> populates drawerMessageMatches
            newerDeferred.complete(
                BridgeOptionalResult.Success(
                    SessionSearchResponse(
                        query = "worktree",
                        results = listOf(
                            SessionSearchHit(sessionId = "s2", projectId = "p1", title = "Bridge Sync", matchSource = "message", seq = 18L, snippet = "…worktree isolation…")
                        )
                    )
                )
            )
            runCurrent()
            assertEquals(1, vm.uiState.value.drawerMessageMatches.size)
            assertEquals("s2", vm.uiState.value.drawerMessageMatches.first().sessionId)

            // 404 unsupported degrades silently without error and prevents future remote probes
            val unsupportedDeferred = CompletableDeferred<BridgeOptionalResult<SessionSearchResponse>>()
            repo.deferredResults["legacy"] = unsupportedDeferred
            vm.updateDrawerSearchQuery("legacy")
            advanceTimeBy(210L)
            runCurrent()
            unsupportedDeferred.complete(BridgeOptionalResult.Unsupported(404))
            runCurrent()

            assertTrue(vm.uiState.value.sessionSearchUnsupported)
            assertNull(vm.uiState.value.drawerSearchRemoteError)
            assertTrue(vm.uiState.value.drawerMessageMatches.isEmpty())

            val countBefore = repo.searchQueries.size
            vm.updateDrawerSearchQuery("again")
            advanceTimeBy(250L)
            runCurrent()
            assertEquals(countBefore, repo.searchQueries.size)
        } finally {
            Dispatchers.resetMain()
        }
    }

    private class SearchFakeRepository : AgyRepositoryContract {
        val serversFlow = MutableStateFlow<List<ServerProfile>>(emptyList())
        val projectsByServer = mutableMapOf<String, MutableStateFlow<List<ProjectSummary>>>()
        val sessionsByServer = mutableMapOf<String, MutableStateFlow<List<SessionSummary>>>()
        val searchQueries = mutableListOf<String>()
        val deferredResults = mutableMapOf<String, CompletableDeferred<BridgeOptionalResult<SessionSearchResponse>>>()

        override val servers: Flow<List<ServerProfile>> = serversFlow
        override val connectionStates: StateFlow<Map<String, ConnectionState>> = MutableStateFlow(emptyMap())
        override val authBanners: StateFlow<Map<String, String?>> = MutableStateFlow(emptyMap())
        override val allPendingPermissions: StateFlow<List<PendingPermission>> = MutableStateFlow(emptyList())
        override val globalRunningCount: StateFlow<Int> = MutableStateFlow(0)
        override val hideLowRiskOnLockscreen: StateFlow<Boolean> = MutableStateFlow(true)
        override val proxyStatuses: StateFlow<Map<String, ProxyStatus?>> = MutableStateFlow(emptyMap())
        override val serverPlatforms: StateFlow<Map<String, String>> = MutableStateFlow(emptyMap())
        override val lastConnectedServerId: StateFlow<String?> = MutableStateFlow(null)
        override val recentSessionConfigs: StateFlow<Map<String, RecentSessionConfig>> = MutableStateFlow(emptyMap())

        override fun observeProjects(serverId: String): Flow<List<ProjectSummary>> =
            projectsByServer.getOrPut(serverId) { MutableStateFlow(emptyList()) }
        override fun observeSessions(serverId: String): Flow<List<SessionSummary>> =
            sessionsByServer.getOrPut(serverId) { MutableStateFlow(emptyList()) }
        override fun observeChatItems(serverId: String, sessionId: String): Flow<List<ChatItem>> = MutableStateFlow(emptyList())
        override fun observeSessionConfig(serverId: String, sessionId: String): StateFlow<SessionConfigOptions> =
            MutableStateFlow(SessionConfigOptions()).asStateFlow()
        override fun observeServerDraftConfig(serverId: String): StateFlow<SessionConfigOptions> =
            MutableStateFlow(SessionConfigOptions()).asStateFlow()
        override fun observeSessionCommands(serverId: String, sessionId: String): StateFlow<List<SlashCommandItem>> =
            MutableStateFlow(emptyList<SlashCommandItem>()).asStateFlow()
        override fun observeAgentActivity(serverId: String, sessionId: String): Flow<AgentActivity?> = MutableStateFlow(null)
        override fun observeQueuedPrompts(serverId: String, sessionId: String): StateFlow<List<QueuedPromptItem>> =
            MutableStateFlow(emptyList<QueuedPromptItem>()).asStateFlow()

        override suspend fun startMonitoringAllServers() = Unit
        override suspend fun connectServer(serverId: String) = Unit
        override suspend fun reconnectServerNow(serverId: String) = Unit
        override suspend fun refreshServer(serverId: String) = Unit
        override suspend fun markServerConnected(serverId: String, connectedAt: Long) = Unit
        override fun saveRecentSessionConfig(serverId: String, model: String?, thinkingLevel: String?) = Unit
        override suspend fun pairServerFromUri(rawUri: String): Result<ServerProfile> = Result.failure(UnsupportedOperationException())
        override suspend fun pairServerManual(name: String, baseUrl: String, token: String): Result<ServerProfile> = Result.failure(UnsupportedOperationException())
        override suspend fun removeServer(serverId: String) = Unit
        override suspend fun createSession(serverId: String, projectId: String?, sandbox: Boolean, title: String?): Result<SessionSummary> =
            Result.failure(UnsupportedOperationException())
        override suspend fun activateSession(serverId: String, sessionId: String): Result<SessionConfigOptions> =
            Result.success(SessionConfigOptions())
        override suspend fun openSubagentSession(serverId: String, parentSessionId: String, childSessionId: String, displayName: String, role: String): Result<SessionSummary> =
            Result.failure(UnsupportedOperationException())
        override suspend fun syncSessionEvents(serverId: String, sessionId: String): Result<Unit> = Result.success(Unit)
        override suspend fun refreshSessionActivity(serverId: String, sessionId: String): Result<SessionActivityResponse> =
            Result.success(SessionActivityResponse())
        override suspend fun deleteSession(serverId: String, sessionId: String): Result<Unit> = Result.success(Unit)
        override suspend fun searchSessions(
            serverId: String,
            query: String,
            limit: Int,
            includeArchived: Boolean
        ): Result<BridgeOptionalResult<SessionSearchResponse>> {
            searchQueries.add(query)
            val deferred = deferredResults[query]
            if (deferred != null) {
                return Result.success(deferred.await())
            }
            return Result.success(BridgeOptionalResult.Success(SessionSearchResponse(query = query)))
        }
        override suspend fun updateSessionConfig(serverId: String, sessionId: String, model: String?, thinkingLevel: String?, mode: String?, autoApproveAll: Boolean?): Result<SessionConfigOptions> =
            Result.success(SessionConfigOptions())
        override suspend fun resolveAttachmentMetadata(uriString: String): Result<PendingAttachment> = Result.failure(UnsupportedOperationException())
        override suspend fun uploadAttachment(serverId: String, sessionId: String, attachment: PendingAttachment): Result<AttachmentUploadResult> = Result.failure(UnsupportedOperationException())
        override suspend fun loadAttachmentPreview(serverId: String, sessionId: String, attachment: AttachmentSummary): AttachmentPreviewState =
            AttachmentPreviewState.Error(attachment.filename, "unsupported")
        override suspend fun loadPendingAttachmentPreview(pending: PendingAttachment): AttachmentPreviewState =
            AttachmentPreviewState.Error(pending.filename, "unsupported")
        override suspend fun ensureCachedAttachmentFile(serverId: String, sessionId: String, attachment: AttachmentSummary): String? = null
        override fun createShareableUriForFile(filePath: String): Uri? = null
        override suspend fun sendPrompt(serverId: String, sessionId: String, text: String, attachmentIds: List<String>, mode: String, attachments: List<AttachmentSummary>): Result<PromptResponse> =
            Result.success(PromptResponse())
        override suspend fun cancelQueuedPrompt(serverId: String, sessionId: String, queueId: String): Result<Unit> = Result.success(Unit)
        override suspend fun sendQueuedPromptNow(serverId: String, sessionId: String, queueId: String): Result<PromptResponse> = Result.success(PromptResponse())
        override suspend fun cancelTurn(serverId: String, sessionId: String, clearQueue: Boolean?, dispatchQueued: Boolean?): Result<CancelSessionResponse> = Result.success(CancelSessionResponse())
        override suspend fun rewindSession(serverId: String, sessionId: String, targetSeq: Long, editText: String?, attachmentIds: List<String>): Result<RewindSessionResponse> = Result.success(RewindSessionResponse())
        override suspend fun forkSession(serverId: String, sessionId: String, upToSeq: Long?, title: String?, branchLabel: String?, initialPrompt: String?): Result<ForkSessionResponse> = Result.failure(UnsupportedOperationException())
        override suspend fun listSessionBranches(serverId: String, sessionId: String): Result<SessionBranchesResponse> = Result.success(SessionBranchesResponse())
        override suspend fun askSessionBtw(serverId: String, sessionId: String, question: String): Result<BtwResponse> = Result.success(BtwResponse())
        override suspend fun respondPermission(serverId: String, reqId: String, optionId: String, source: String): Result<RespondPermissionResponse> = Result.success(RespondPermissionResponse(reqId = reqId))
        override suspend fun fetchProjectTree(serverId: String, projectId: String, path: String): Result<FileTreeResponse> = Result.success(FileTreeResponse())
        override suspend fun fetchProjectFile(serverId: String, projectId: String, path: String): Result<FileContentResponse> = Result.success(FileContentResponse())
        override suspend fun fetchGitStatus(serverId: String, projectId: String): Result<GitStatusResponse> = Result.success(GitStatusResponse())
        override suspend fun fetchGitDiff(serverId: String, projectId: String, path: String?, staged: Boolean): Result<GitDiffResponse> = Result.success(GitDiffResponse())
        override suspend fun fetchGitLog(serverId: String, projectId: String, limit: Int): Result<GitLogResponse> = Result.success(GitLogResponse())
        override suspend fun getQuota(serverId: String, refresh: Boolean): Result<QuotaSnapshot> = Result.success(QuotaSnapshot())
        override suspend fun getProxyStatus(serverId: String): Result<ProxyStatus> = Result.success(ProxyStatus())
        override suspend fun updateProxy(serverId: String, request: UpdateProxyRequest): Result<ProxyStatus> = Result.success(ProxyStatus())
        override suspend fun reloadProxy(serverId: String, force: Boolean): Result<ProxyStatus> = Result.success(ProxyStatus())
        override suspend fun getSystemPermissions(serverId: String): Result<SystemPermissionsStatus> = Result.success(SystemPermissionsStatus())
        override suspend fun updateSystemPermissions(serverId: String, autoApproveAll: Boolean): Result<SystemPermissionsStatus> = Result.success(SystemPermissionsStatus())
        override suspend fun getSessionCommands(serverId: String, sessionId: String): Result<List<SlashCommandItem>> = Result.success(emptyList())
        override suspend fun listMcpServers(serverId: String): Result<McpListResponse> = Result.success(McpListResponse())
        override suspend fun addMcpServer(serverId: String, request: AddMcpServerRequest): Result<Unit> = Result.success(Unit)
        override suspend fun setMcpServerEnabled(serverId: String, name: String, enabled: Boolean): Result<Unit> = Result.success(Unit)
        override suspend fun removeMcpServer(serverId: String, name: String): Result<Unit> = Result.success(Unit)
        override suspend fun listPlugins(serverId: String): Result<PluginListResponse> = Result.success(PluginListResponse())
        override suspend fun installPlugin(serverId: String, target: String): Result<Unit> = Result.success(Unit)
        override suspend fun setPluginEnabled(serverId: String, name: String, enabled: Boolean): Result<Unit> = Result.success(Unit)
        override suspend fun uninstallPlugin(serverId: String, name: String): Result<Unit> = Result.success(Unit)
        override suspend fun listAgents(serverId: String): Result<AgentListResponse> = Result.success(AgentListResponse())
        override fun setHideLowRiskOnLockscreen(hide: Boolean) = Unit
    }
}
