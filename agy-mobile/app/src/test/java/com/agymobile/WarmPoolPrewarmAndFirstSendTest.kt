package com.agymobile

import android.net.Uri
import com.agymobile.data.remote.BridgeRestClient
import com.agymobile.data.repository.AgyRepository
import com.agymobile.data.repository.AgyRepositoryContract
import com.agymobile.data.repository.RecentSessionConfigHelper
import com.agymobile.model.AddMcpServerRequest
import com.agymobile.model.AgentActivity
import com.agymobile.model.AgentListResponse
import com.agymobile.model.AgyJson
import com.agymobile.model.AttachmentPreviewState
import com.agymobile.model.AttachmentSummary
import com.agymobile.model.AttachmentUploadResult
import com.agymobile.model.BtwResponse
import com.agymobile.model.CancelSessionResponse
import com.agymobile.model.ChatItem
import com.agymobile.model.ConfigOption
import com.agymobile.model.ConfigOptionChoice
import com.agymobile.model.ConnectionState
import com.agymobile.model.CreateSessionRequest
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
import com.agymobile.model.PrewarmSessionRequest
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
import com.agymobile.model.SessionSummary
import com.agymobile.model.SlashCommandItem
import com.agymobile.model.SystemPermissionsStatus
import com.agymobile.model.UpdateProxyRequest
import com.agymobile.state.AgyMainViewModel
import com.agymobile.state.PROJECT_FILTER_NONE
import kotlinx.coroutines.CancellationException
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

@OptIn(ExperimentalCoroutinesApi::class)
class WarmPoolPrewarmAndFirstSendTest {

    @Test
    fun `CreateSessionRequest omits null model and thinking_level and serializes snake_case when set`() {
        val minimal = AgyJson.encodeToString(
            CreateSessionRequest.serializer(),
            CreateSessionRequest(projectId = "proj_1", sandbox = false)
        )
        assertTrue(minimal.contains(""""project_id":"proj_1""""))
        assertTrue(minimal.contains(""""sandbox":false"""))
        assertFalse(minimal.contains(""""title""""))
        assertFalse(minimal.contains(""""model""""))
        assertFalse(minimal.contains(""""thinking_level""""))

        val withPrefs = AgyJson.encodeToString(
            CreateSessionRequest.serializer(),
            CreateSessionRequest(
                projectId = "",
                sandbox = true,
                title = "Fix crash",
                model = "claude-sonnet",
                thinkingLevel = "high"
            )
        )
        assertTrue(withPrefs.contains("\"project_id\":\"\""))
        assertTrue(withPrefs.contains("\"sandbox\":true"))
        assertTrue(withPrefs.contains("\"title\":\"Fix crash\""))
        assertTrue(withPrefs.contains("\"model\":\"claude-sonnet\""))
        assertTrue(withPrefs.contains("\"thinking_level\":\"high\""))
    }

    @Test
    fun `PrewarmSessionRequest serializes project_id and defaults sandbox to false`() {
        val defaultSandbox = AgyJson.encodeToString(
            PrewarmSessionRequest.serializer(),
            PrewarmSessionRequest(projectId = "proj_alpha")
        )
        assertEquals("""{"project_id":"proj_alpha","sandbox":false}""", defaultSandbox)

        val sandboxedProjectless = AgyJson.encodeToString(
            PrewarmSessionRequest.serializer(),
            PrewarmSessionRequest(projectId = "", sandbox = true)
        )
        assertEquals("""{"project_id":"","sandbox":true}""", sandboxedProjectless)
    }

    @Test
    fun `BridgeRestClient prewarmSession normalizes PROJECT_FILTER_NONE and returns false only for 404 or 405`(): Unit = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val restClient = BridgeRestClient()

            server.enqueue(MockResponse().setResponseCode(202).setBody("""{"status":"queued"}"""))
            val projectlessOk = restClient.prewarmSession(baseUrl, "tok_1", PROJECT_FILTER_NONE, false)
            assertTrue(projectlessOk)
            val req1 = server.takeRequest()
            assertEquals("POST", req1.method)
            assertEquals("/api/v1/sessions/prewarm", req1.path)
            assertEquals("Bearer tok_1", req1.getHeader("Authorization"))
            assertEquals("""{"project_id":"","sandbox":false}""", req1.body.readUtf8())

            server.enqueue(MockResponse().setResponseCode(202).setBody("""{"status":"hit_ready"}"""))
            assertTrue(restClient.prewarmSession(baseUrl, "tok_1", "repo_a", true))
            val req2 = server.takeRequest()
            assertEquals("""{"project_id":"repo_a","sandbox":true}""", req2.body.readUtf8())

            server.enqueue(MockResponse().setResponseCode(404))
            assertFalse(restClient.prewarmSession(baseUrl, "tok_1", "repo_a", false))

            server.enqueue(MockResponse().setResponseCode(405))
            assertFalse(restClient.prewarmSession(baseUrl, "tok_1", "repo_a", false))

            server.enqueue(MockResponse().setResponseCode(503))
            assertTrue(restClient.prewarmSession(baseUrl, "tok_1", "repo_a", false))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `BridgeRestClient createSession trims model and thinking_level and omits blanks`(): Unit = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val restClient = BridgeRestClient()
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"session_id":"sess_1"}"""))

            restClient.createSession(
                baseUrl = baseUrl,
                token = "tok_1",
                request = CreateSessionRequest(
                    projectId = PROJECT_FILTER_NONE,
                    sandbox = false,
                    model = "  claude-sonnet  ",
                    thinkingLevel = "   "
                )
            )
            val body = server.takeRequest().body.readUtf8()
            assertTrue(body.contains("\"project_id\":\"\""))
            assertTrue(body.contains("\"model\":\"claude-sonnet\""))
            assertFalse(body.contains("thinking_level"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `dispatchPrewarmWithMemoization caches unsupported server, ignores transient IO errors, and rethrows cancellation`() = runTest {
        val unsupported = ConcurrentHashMap.newKeySet<String>()
        var attempts = 0

        // Transient IOException does not poison server capability cache
        AgyRepository.dispatchPrewarmWithMemoization("srv_1", unsupported) {
            attempts++
            throw IOException("temporary timeout")
        }
        assertEquals(1, attempts)
        assertFalse("srv_1" in unsupported)

        // HTTP 404/405 signaled as false memoizes the server and suppresses later hints
        AgyRepository.dispatchPrewarmWithMemoization("srv_1", unsupported) {
            attempts++
            false
        }
        AgyRepository.dispatchPrewarmWithMemoization("srv_1", unsupported) {
            attempts++
            true
        }
        assertEquals(2, attempts)
        assertTrue("srv_1" in unsupported)

        // Clearing the cache entry (e.g. after re-pair) re-enables prewarm hints
        unsupported.remove("srv_1")
        AgyRepository.dispatchPrewarmWithMemoization("srv_1", unsupported) {
            attempts++
            true
        }
        assertEquals(3, attempts)

        // CancellationException propagates cleanly without marking the server unsupported
        var caughtCancellation = false
        try {
            AgyRepository.dispatchPrewarmWithMemoization("srv_1", unsupported) {
                throw CancellationException("cancelled")
            }
        } catch (e: CancellationException) {
            caughtCancellation = true
        }
        assertTrue(caughtCancellation)
        assertFalse("srv_1" in unsupported)
    }

    @Test
    fun `RecentSessionConfigHelper skips PATCH when POST createSession already applied preferred config`() = runTest {
        val serverApplied = SessionConfigOptions(
            configOptions = listOf(
                ConfigOption(
                    id = "model",
                    category = "model",
                    currentValue = "Claude-Sonnet",
                    options = listOf(
                        ConfigOptionChoice("gemini-default", "Gemini"),
                        ConfigOptionChoice("Claude-Sonnet", "Claude Sonnet")
                    )
                ),
                ConfigOption(
                    id = "thought_level",
                    category = "thought_level",
                    currentValue = "HIGH",
                    options = listOf(
                        ConfigOptionChoice("low", "Low"),
                        ConfigOptionChoice("HIGH", "High")
                    )
                )
            )
        )

        var patchCalls = 0
        val result = RecentSessionConfigHelper.applyRecentConfigToNewSession(
            initialConfig = serverApplied,
            initialSummary = SessionSummary(sessionId = "sess_warm", model = "Claude-Sonnet", thinkingLevel = "HIGH"),
            preference = RecentSessionConfig(model = "claude-sonnet", thinkingLevel = "high"),
            applyPatch = { _, _ ->
                patchCalls++
                Result.success(serverApplied to null)
            }
        )
        assertEquals(0, patchCalls)
        assertEquals("Claude-Sonnet", result.config.modelOption?.currentValue)
        assertEquals("HIGH", RecentSessionConfigHelper.resolveThinkingOption(result.config)?.currentValue)
    }

    @Test
    fun `AgyMainViewModel debounces draft prewarm hints and cancels on sendPrompt or selectSession`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = PrewarmFakeRepository()
            repo.serversFlow.value = listOf(
                ServerProfile(id = "srv_1", name = "Dev", baseUrl = "http://10.0.0.1:8787")
            )
            repo.projectsByServer["srv_1"] = MutableStateFlow(
                listOf(
                    ProjectSummary(id = "proj_a", name = "Alpha"),
                    ProjectSummary(id = "proj_b", name = "Beta")
                )
            )
            repo.sessionsByServer["srv_1"] = MutableStateFlow(
                listOf(SessionSummary(sessionId = "sess_1", projectId = "proj_a", title = "Existing"))
            )

            val vm = AgyMainViewModel(repo)
            advanceUntilIdle()
            assertEquals("sess_1", vm.uiState.value.activeSessionId)
            assertTrue(repo.prewarmCalls.isEmpty())

            // Rapid draft target changes coalesce into a single normalized hint after 300ms
            vm.startNewDraft()
            runCurrent()
            advanceTimeBy(200L)
            runCurrent()
            assertTrue(repo.prewarmCalls.isEmpty())

            vm.selectDraftProject("proj_b")
            runCurrent()
            advanceTimeBy(200L)
            runCurrent()
            assertTrue(repo.prewarmCalls.isEmpty())

            vm.selectDraftProject(PROJECT_FILTER_NONE)
            runCurrent()
            advanceTimeBy(AgyMainViewModel.DRAFT_PREWARM_DEBOUNCE_MS)
            runCurrent()
            assertEquals(listOf(PrewarmCall("srv_1", null, false)), repo.prewarmCalls)

            // Sending cancels any pending debounce timer before it fires
            vm.scheduleDraftPrewarm("proj_a", sandbox = true)
            runCurrent()
            advanceTimeBy(150L)
            runCurrent()
            vm.sendPrompt("Hello warm pool")
            advanceUntilIdle()
            assertEquals(1, repo.prewarmCalls.size)

            // Returning to an existing session also cancels any pending draft prewarm
            vm.startNewDraft()
            runCurrent()
            advanceTimeBy(100L)
            runCurrent()
            vm.selectSession("sess_1")
            advanceUntilIdle()
            assertEquals(1, repo.prewarmCalls.size)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `AgyMainViewModel prewarms default draft project when active server has no sessions`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = PrewarmFakeRepository()
            repo.serversFlow.value = listOf(
                ServerProfile(id = "srv_1", name = "EmptyBox", baseUrl = "http://10.0.0.1:8787")
            )
            repo.projectsByServer["srv_1"] = MutableStateFlow(
                listOf(ProjectSummary(id = "proj_a", name = "Alpha"))
            )
            repo.sessionsByServer["srv_1"] = MutableStateFlow(emptyList())

            val vm = AgyMainViewModel(repo)
            advanceUntilIdle()
            assertNull(vm.uiState.value.activeSessionId)
            assertEquals(listOf(PrewarmCall("srv_1", "proj_a", false)), repo.prewarmCalls)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `AgyMainViewModel eager createSession cancels prewarm and skips redundant activateSession`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = PrewarmFakeRepository()
            repo.serversFlow.value = listOf(
                ServerProfile(id = "srv_1", name = "Dev", baseUrl = "http://10.0.0.1:8787")
            )
            repo.projectsByServer["srv_1"] = MutableStateFlow(
                listOf(ProjectSummary(id = "proj_a", name = "Alpha"))
            )
            repo.sessionsByServer["srv_1"] = MutableStateFlow(emptyList())

            val vm = AgyMainViewModel(repo)
            runCurrent()
            vm.scheduleDraftPrewarm("proj_a", sandbox = true)
            runCurrent()
            vm.createSession(projectId = "proj_a", sandbox = true, title = "Sandboxed")
            advanceUntilIdle()

            assertTrue(repo.prewarmCalls.isEmpty())
            assertTrue(repo.activateCalls.isEmpty())
            assertEquals("sess_created_1", vm.uiState.value.activeSessionId)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `AgyMainViewModel ignores unrelated session emissions on draft and during eager createSession`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = PrewarmFakeRepository()
            repo.serversFlow.value = listOf(
                ServerProfile(id = "srv_1", name = "Dev", baseUrl = "http://10.0.0.1:8787")
            )
            repo.projectsByServer["srv_1"] = MutableStateFlow(
                listOf(ProjectSummary(id = "proj_a", name = "Alpha"))
            )
            repo.sessionsByServer["srv_1"] = MutableStateFlow(
                listOf(SessionSummary(sessionId = "sess_existing", projectId = "proj_a", title = "Existing"))
            )

            val vm = AgyMainViewModel(repo)
            advanceUntilIdle()
            assertEquals("sess_existing", vm.uiState.value.activeSessionId)
            assertTrue(repo.prewarmCalls.isEmpty())
            repo.activateCalls.clear()

            vm.startNewDraft()
            advanceUntilIdle()
            assertNull(vm.uiState.value.activeSessionId)
            assertEquals(listOf(PrewarmCall("srv_1", "proj_a", false)), repo.prewarmCalls)
            repo.prewarmCalls.clear()

            // Unrelated Room session updates while staying on draft do not re-trigger prewarm
            repo.sessionsByServer["srv_1"]!!.value = listOf(
                SessionSummary(sessionId = "sess_existing", projectId = "proj_a", title = "Updated"),
                SessionSummary(sessionId = "sess_bg", projectId = "proj_a", title = "Background")
            )
            advanceUntilIdle()
            assertNull(vm.uiState.value.activeSessionId)
            assertTrue(repo.prewarmCalls.isEmpty())

            // Unrelated Room emission mid-debounce does not cancel a pending NewSessionDialog sandbox prewarm
            vm.scheduleDraftPrewarm("proj_a", sandbox = true)
            runCurrent()
            advanceTimeBy(150L)
            runCurrent()
            repo.sessionsByServer["srv_1"]!!.value = listOf(
                SessionSummary(sessionId = "sess_bg", projectId = "proj_a", title = "Background 2")
            )
            advanceUntilIdle()
            assertEquals(listOf(PrewarmCall("srv_1", "proj_a", true)), repo.prewarmCalls)
            repo.prewarmCalls.clear()

            // Early Room emission during eager createSession from draft does not re-arm prewarm or activate
            val draftCreate = CompletableDeferred<Result<SessionSummary>>()
            repo.nextCreateDeferred = draftCreate
            vm.scheduleDraftPrewarm("proj_a", sandbox = true)
            runCurrent()
            vm.createSession(projectId = "proj_a", sandbox = true, title = "From Draft")
            runCurrent()

            val draftCreated = SessionSummary(
                sessionId = "sess_from_draft",
                projectId = "proj_a",
                pool = "sandbox",
                title = "From Draft"
            )
            repo.sessionsByServer["srv_1"]!!.value = listOf(
                draftCreated,
                SessionSummary(sessionId = "sess_bg", projectId = "proj_a", title = "Background 2")
            )
            advanceTimeBy(500L)
            runCurrent()
            assertTrue(repo.prewarmCalls.isEmpty())
            assertTrue(repo.activateCalls.isEmpty())

            draftCreate.complete(Result.success(draftCreated))
            advanceUntilIdle()
            assertEquals("sess_from_draft", vm.uiState.value.activeSessionId)
            assertTrue(repo.prewarmCalls.isEmpty())
            assertTrue(repo.activateCalls.isEmpty())

            // Transitioning to empty sessions or changing default project while eager createSession is in flight
            // must not schedule a draft prewarm; the in-flight guard resets once creation completes.
            val eagerRepo = PrewarmFakeRepository()
            eagerRepo.serversFlow.value = listOf(
                ServerProfile(id = "srv_1", name = "Dev", baseUrl = "http://10.0.0.1:8787")
            )
            eagerRepo.projectsByServer["srv_1"] = MutableStateFlow(
                listOf(ProjectSummary(id = "proj_a", name = "Alpha"))
            )
            eagerRepo.sessionsByServer["srv_1"] = MutableStateFlow(
                listOf(SessionSummary(sessionId = "sess_1", projectId = "proj_a", title = "One"))
            )

            val eagerVm = AgyMainViewModel(eagerRepo)
            advanceUntilIdle()
            assertEquals("sess_1", eagerVm.uiState.value.activeSessionId)
            assertTrue(eagerRepo.prewarmCalls.isEmpty())
            eagerRepo.activateCalls.clear()

            val eagerCreate = CompletableDeferred<Result<SessionSummary>>()
            eagerRepo.nextCreateDeferred = eagerCreate
            eagerVm.createSession(projectId = "proj_a", sandbox = true, title = "Eager")
            runCurrent()

            eagerRepo.sessionsByServer["srv_1"]!!.value = emptyList()
            advanceTimeBy(500L)
            runCurrent()
            assertTrue(eagerRepo.prewarmCalls.isEmpty())

            eagerRepo.projectsByServer["srv_1"]!!.value = listOf(
                ProjectSummary(id = "proj_b", name = "Beta")
            )
            advanceTimeBy(500L)
            runCurrent()
            assertTrue(eagerRepo.prewarmCalls.isEmpty())

            val eagerCreated = SessionSummary(
                sessionId = "sess_eager",
                projectId = "proj_b",
                pool = "sandbox",
                title = "Eager"
            )
            eagerCreate.complete(Result.success(eagerCreated))
            runCurrent()
            eagerRepo.sessionsByServer["srv_1"]!!.value = listOf(eagerCreated)
            advanceUntilIdle()
            assertEquals("sess_eager", eagerVm.uiState.value.activeSessionId)
            assertTrue(eagerRepo.prewarmCalls.isEmpty())
            assertTrue(eagerRepo.activateCalls.isEmpty())

            // After eager createSession settles, falling back to an empty session list resumes draft prewarm
            eagerRepo.sessionsByServer["srv_1"]!!.value = emptyList()
            advanceUntilIdle()
            assertNull(eagerVm.uiState.value.activeSessionId)
            assertEquals(listOf(PrewarmCall("srv_1", "proj_b", false)), eagerRepo.prewarmCalls)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `AgyMainViewModel sets pendingDraftPromptText immediately, blocks draft double-tap, and clears on completion or failure`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = PrewarmFakeRepository()
            repo.serversFlow.value = listOf(
                ServerProfile(id = "srv_1", name = "Dev", baseUrl = "http://10.0.0.1:8787")
            )
            repo.sessionsByServer["srv_1"] = MutableStateFlow(emptyList())

            val firstCreate = CompletableDeferred<Result<SessionSummary>>()
            repo.nextCreateDeferred = firstCreate

            val vm = AgyMainViewModel(repo)
            advanceUntilIdle()

            vm.sendPrompt("  First draft message  ")
            assertEquals("First draft message", vm.uiState.value.pendingDraftPromptText)
            assertTrue(vm.uiState.value.isSendingPrompt)

            // Second rapid submit while draft session creation is in flight is ignored
            vm.sendPrompt("Duplicate submit")
            runCurrent()
            assertEquals(1, repo.createCallCount)

            val created = SessionSummary(sessionId = "sess_first", title = "First")
            repo.sessionsByServer["srv_1"]!!.value = listOf(created)
            firstCreate.complete(Result.success(created))
            advanceUntilIdle()

            assertNull(vm.uiState.value.pendingDraftPromptText)
            assertFalse(vm.uiState.value.isSendingPrompt)
            assertEquals("sess_first", vm.uiState.value.activeSessionId)
            assertEquals(listOf("First draft message"), repo.sentPrompts)
            assertTrue(repo.activateCalls.isEmpty())

            // Failure clears pendingDraftPromptText and rolls composerText back
            val failingCreate = CompletableDeferred<Result<SessionSummary>>()
            repo.nextCreateDeferred = failingCreate
            vm.startNewDraft()
            vm.sendPrompt("Retry me")
            assertEquals("Retry me", vm.uiState.value.pendingDraftPromptText)

            failingCreate.complete(Result.failure(RuntimeException("bridge down")))
            advanceUntilIdle()

            assertNull(vm.uiState.value.pendingDraftPromptText)
            assertFalse(vm.uiState.value.isSendingPrompt)
            assertEquals("Retry me", vm.uiState.value.composerText)
        } finally {
            Dispatchers.resetMain()
        }
    }

    private data class PrewarmCall(
        val serverId: String,
        val projectId: String?,
        val sandbox: Boolean
    )

    private class PrewarmFakeRepository : AgyRepositoryContract {
        val serversFlow = MutableStateFlow<List<ServerProfile>>(emptyList())
        val connectionStatesFlow = MutableStateFlow<Map<String, ConnectionState>>(emptyMap())
        val authBannersFlow = MutableStateFlow<Map<String, String?>>(emptyMap())
        val pendingPermissionsFlow = MutableStateFlow<List<PendingPermission>>(emptyList())
        val globalRunningFlow = MutableStateFlow(0)
        val hideLowRiskFlow = MutableStateFlow(true)
        val proxyStatusesFlow = MutableStateFlow<Map<String, ProxyStatus?>>(emptyMap())
        val serverPlatformsFlow = MutableStateFlow<Map<String, String>>(emptyMap())
        val lastConnectedServerIdFlow = MutableStateFlow<String?>(null)
        val recentSessionConfigsFlow = MutableStateFlow<Map<String, RecentSessionConfig>>(emptyMap())

        val projectsByServer = mutableMapOf<String, MutableStateFlow<List<ProjectSummary>>>()
        val sessionsByServer = mutableMapOf<String, MutableStateFlow<List<SessionSummary>>>()
        val prewarmCalls = mutableListOf<PrewarmCall>()
        val activateCalls = mutableListOf<String>()
        val sentPrompts = mutableListOf<String>()
        var createCallCount = 0
        var nextCreateDeferred: CompletableDeferred<Result<SessionSummary>>? = null

        override val servers: Flow<List<ServerProfile>> = serversFlow
        override val connectionStates: StateFlow<Map<String, ConnectionState>> = connectionStatesFlow.asStateFlow()
        override val authBanners: StateFlow<Map<String, String?>> = authBannersFlow.asStateFlow()
        override val allPendingPermissions: StateFlow<List<PendingPermission>> = pendingPermissionsFlow.asStateFlow()
        override val globalRunningCount: StateFlow<Int> = globalRunningFlow.asStateFlow()
        override val hideLowRiskOnLockscreen: StateFlow<Boolean> = hideLowRiskFlow.asStateFlow()
        override val proxyStatuses: StateFlow<Map<String, ProxyStatus?>> = proxyStatusesFlow.asStateFlow()
        override val serverPlatforms: StateFlow<Map<String, String>> = serverPlatformsFlow.asStateFlow()
        override val lastConnectedServerId: StateFlow<String?> = lastConnectedServerIdFlow.asStateFlow()
        override val recentSessionConfigs: StateFlow<Map<String, RecentSessionConfig>> =
            recentSessionConfigsFlow.asStateFlow()

        override fun observeProjects(serverId: String): Flow<List<ProjectSummary>> =
            projectsByServer.getOrPut(serverId) { MutableStateFlow(emptyList()) }

        override fun observeSessions(serverId: String): Flow<List<SessionSummary>> =
            sessionsByServer.getOrPut(serverId) { MutableStateFlow(emptyList()) }

        override fun observeChatItems(serverId: String, sessionId: String): Flow<List<ChatItem>> =
            MutableStateFlow(emptyList())

        override fun observeSessionConfig(serverId: String, sessionId: String): StateFlow<SessionConfigOptions> =
            MutableStateFlow(SessionConfigOptions()).asStateFlow()

        override fun observeServerDraftConfig(serverId: String): StateFlow<SessionConfigOptions> =
            MutableStateFlow(SessionConfigOptions()).asStateFlow()

        override fun observeSessionCommands(serverId: String, sessionId: String): StateFlow<List<SlashCommandItem>> =
            MutableStateFlow(emptyList<SlashCommandItem>()).asStateFlow()

        override fun observeAgentActivity(serverId: String, sessionId: String): Flow<AgentActivity?> =
            MutableStateFlow(null)

        override fun observeQueuedPrompts(serverId: String, sessionId: String): StateFlow<List<QueuedPromptItem>> =
            MutableStateFlow(emptyList<QueuedPromptItem>()).asStateFlow()

        override suspend fun startMonitoringAllServers() = Unit
        override suspend fun connectServer(serverId: String) = Unit
        override suspend fun reconnectServerNow(serverId: String) = Unit
        override suspend fun refreshServer(serverId: String) = Unit
        override suspend fun markServerConnected(serverId: String, connectedAt: Long) = Unit
        override fun saveRecentSessionConfig(serverId: String, model: String?, thinkingLevel: String?) = Unit
        override suspend fun pairServerFromUri(rawUri: String): Result<ServerProfile> =
            Result.failure(UnsupportedOperationException())
        override suspend fun pairServerManual(name: String, baseUrl: String, token: String): Result<ServerProfile> =
            Result.failure(UnsupportedOperationException())
        override suspend fun removeServer(serverId: String) = Unit

        override suspend fun createSession(
            serverId: String,
            projectId: String?,
            sandbox: Boolean,
            title: String?
        ): Result<SessionSummary> {
            createCallCount++
            val deferred = nextCreateDeferred
            if (deferred != null) {
                nextCreateDeferred = null
                return deferred.await()
            }
            val session = SessionSummary(
                sessionId = "sess_created_$createCallCount",
                projectId = projectId.orEmpty(),
                pool = if (sandbox) "sandbox" else "standard",
                title = title.orEmpty()
            )
            val flow = sessionsByServer.getOrPut(serverId) { MutableStateFlow(emptyList()) }
            flow.value = listOf(session) + flow.value
            return Result.success(session)
        }

        override suspend fun prewarmSession(serverId: String, projectId: String?, sandbox: Boolean) {
            prewarmCalls.add(PrewarmCall(serverId, projectId, sandbox))
        }

        override suspend fun activateSession(serverId: String, sessionId: String): Result<SessionConfigOptions> {
            activateCalls.add(sessionId)
            return Result.success(SessionConfigOptions())
        }

        override suspend fun openSubagentSession(
            serverId: String,
            parentSessionId: String,
            childSessionId: String,
            displayName: String,
            role: String
        ): Result<SessionSummary> = Result.failure(UnsupportedOperationException())

        override suspend fun syncSessionEvents(serverId: String, sessionId: String): Result<Unit> = Result.success(Unit)
        override suspend fun refreshSessionActivity(serverId: String, sessionId: String): Result<SessionActivityResponse> =
            Result.success(SessionActivityResponse())
        override suspend fun deleteSession(serverId: String, sessionId: String): Result<Unit> = Result.success(Unit)
        override suspend fun updateSessionConfig(
            serverId: String,
            sessionId: String,
            model: String?,
            thinkingLevel: String?,
            mode: String?,
            autoApproveAll: Boolean?
        ): Result<SessionConfigOptions> = Result.success(SessionConfigOptions())
        override suspend fun resolveAttachmentMetadata(uriString: String): Result<PendingAttachment> =
            Result.failure(UnsupportedOperationException())
        override suspend fun uploadAttachment(
            serverId: String,
            sessionId: String,
            attachment: PendingAttachment
        ): Result<AttachmentUploadResult> = Result.failure(UnsupportedOperationException())
        override suspend fun loadAttachmentPreview(
            serverId: String,
            sessionId: String,
            attachment: AttachmentSummary
        ): AttachmentPreviewState = AttachmentPreviewState.Error(attachment.filename, "unsupported")
        override suspend fun loadPendingAttachmentPreview(pending: PendingAttachment): AttachmentPreviewState =
            AttachmentPreviewState.Error(pending.filename, "unsupported")
        override suspend fun ensureCachedAttachmentFile(
            serverId: String,
            sessionId: String,
            attachment: AttachmentSummary
        ): String? = null
        override fun createShareableUriForFile(filePath: String): Uri? = null
        override suspend fun sendPrompt(
            serverId: String,
            sessionId: String,
            text: String,
            attachmentIds: List<String>,
            mode: String,
            attachments: List<AttachmentSummary>
        ): Result<PromptResponse> {
            sentPrompts.add(text)
            return Result.success(PromptResponse())
        }
        override suspend fun cancelQueuedPrompt(serverId: String, sessionId: String, queueId: String): Result<Unit> =
            Result.success(Unit)
        override suspend fun sendQueuedPromptNow(
            serverId: String,
            sessionId: String,
            queueId: String
        ): Result<PromptResponse> = Result.success(PromptResponse())
        override suspend fun cancelTurn(
            serverId: String,
            sessionId: String,
            clearQueue: Boolean?,
            dispatchQueued: Boolean?
        ): Result<CancelSessionResponse> = Result.success(CancelSessionResponse())
        override suspend fun rewindSession(
            serverId: String,
            sessionId: String,
            targetSeq: Long,
            editText: String?,
            attachmentIds: List<String>
        ): Result<RewindSessionResponse> = Result.success(RewindSessionResponse())
        override suspend fun forkSession(
            serverId: String,
            sessionId: String,
            upToSeq: Long?,
            title: String?,
            branchLabel: String?,
            initialPrompt: String?
        ): Result<ForkSessionResponse> = Result.failure(UnsupportedOperationException())
        override suspend fun listSessionBranches(
            serverId: String,
            sessionId: String
        ): Result<SessionBranchesResponse> = Result.success(SessionBranchesResponse())
        override suspend fun askSessionBtw(
            serverId: String,
            sessionId: String,
            question: String
        ): Result<BtwResponse> = Result.success(BtwResponse())
        override suspend fun respondPermission(
            serverId: String,
            reqId: String,
            optionId: String,
            source: String
        ): Result<RespondPermissionResponse> = Result.success(RespondPermissionResponse(reqId = reqId))
        override suspend fun fetchProjectTree(serverId: String, projectId: String, path: String): Result<FileTreeResponse> =
            Result.success(FileTreeResponse())
        override suspend fun fetchProjectFile(serverId: String, projectId: String, path: String): Result<FileContentResponse> =
            Result.success(FileContentResponse())
        override suspend fun fetchGitStatus(serverId: String, projectId: String): Result<GitStatusResponse> =
            Result.success(GitStatusResponse())
        override suspend fun fetchGitDiff(
            serverId: String,
            projectId: String,
            path: String?,
            staged: Boolean
        ): Result<GitDiffResponse> = Result.success(GitDiffResponse())
        override suspend fun fetchGitLog(serverId: String, projectId: String, limit: Int): Result<GitLogResponse> =
            Result.success(GitLogResponse())
        override suspend fun getQuota(serverId: String, refresh: Boolean): Result<QuotaSnapshot> =
            Result.success(QuotaSnapshot())
        override suspend fun getProxyStatus(serverId: String): Result<ProxyStatus> = Result.success(ProxyStatus())
        override suspend fun updateProxy(serverId: String, request: UpdateProxyRequest): Result<ProxyStatus> =
            Result.success(ProxyStatus())
        override suspend fun reloadProxy(serverId: String, force: Boolean): Result<ProxyStatus> =
            Result.success(ProxyStatus())
        override suspend fun getSystemPermissions(serverId: String): Result<SystemPermissionsStatus> =
            Result.success(SystemPermissionsStatus())
        override suspend fun updateSystemPermissions(
            serverId: String,
            autoApproveAll: Boolean
        ): Result<SystemPermissionsStatus> = Result.success(SystemPermissionsStatus(autoApproveAll = autoApproveAll))
        override suspend fun getSessionCommands(serverId: String, sessionId: String): Result<List<SlashCommandItem>> =
            Result.success(emptyList())
        override suspend fun listMcpServers(serverId: String): Result<McpListResponse> = Result.success(McpListResponse())
        override suspend fun addMcpServer(serverId: String, request: AddMcpServerRequest): Result<Unit> = Result.success(Unit)
        override suspend fun setMcpServerEnabled(serverId: String, name: String, enabled: Boolean): Result<Unit> =
            Result.success(Unit)
        override suspend fun removeMcpServer(serverId: String, name: String): Result<Unit> = Result.success(Unit)
        override suspend fun listPlugins(serverId: String): Result<PluginListResponse> = Result.success(PluginListResponse())
        override suspend fun installPlugin(serverId: String, target: String): Result<Unit> = Result.success(Unit)
        override suspend fun setPluginEnabled(serverId: String, name: String, enabled: Boolean): Result<Unit> =
            Result.success(Unit)
        override suspend fun uninstallPlugin(serverId: String, name: String): Result<Unit> = Result.success(Unit)
        override suspend fun listAgents(serverId: String): Result<AgentListResponse> = Result.success(AgentListResponse())
        override fun setHideLowRiskOnLockscreen(hide: Boolean) {
            hideLowRiskFlow.value = hide
        }
    }
}
