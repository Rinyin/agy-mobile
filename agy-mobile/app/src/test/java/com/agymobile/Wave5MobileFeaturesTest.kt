package com.agymobile

import android.net.Uri
import com.agymobile.data.remote.BridgeRestClient
import com.agymobile.data.repository.AgyRepositoryContract
import com.agymobile.data.repository.IncrementalChatAccumulator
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
import com.agymobile.model.EventEnvelope
import com.agymobile.model.EventType
import com.agymobile.model.FileContentResponse
import com.agymobile.model.FileTreeResponse
import com.agymobile.model.ForkSessionResponse
import com.agymobile.model.GitCommitRequest
import com.agymobile.model.GitCommitResponse
import com.agymobile.model.GitDiffResponse
import com.agymobile.model.GitDiscardRequest
import com.agymobile.model.GitDiscardResponse
import com.agymobile.model.GitLogEntry
import com.agymobile.model.GitLogResponse
import com.agymobile.model.GitPathsRequest
import com.agymobile.model.GitPathsStatusResponse
import com.agymobile.model.GitStatusEntry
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
import com.agymobile.model.SessionSummary
import com.agymobile.model.SessionUpdateKind
import com.agymobile.model.SlashCommandItem
import com.agymobile.model.SystemPermissionsStatus
import com.agymobile.model.ToolCallStatus
import com.agymobile.model.ToolDurationFormatter
import com.agymobile.model.TwoTapStopDecision
import com.agymobile.model.TwoTapStopGuard
import com.agymobile.model.TwoTapStopState
import com.agymobile.model.UpdateProxyRequest
import com.agymobile.state.AgyMainViewModel
import com.agymobile.ui.components.ChatTimelineEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class Wave5MobileFeaturesTest {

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
    fun `BridgeRestClient posts git stage unstage discard commit payloads and parses responses`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"status":{"branch":"dev","staged":[{"path":"a.kt","status":"M"}],"unstaged":[],"untracked":[]}}""")
        )
        val stageRes = restClient.stageGitFiles(
            baseUrl = baseUrl,
            token = "tok",
            projectId = "p1",
            request = GitPathsRequest(paths = listOf("a.kt"), all = false, worktreePath = "/repo/.worktrees/wt-1")
        )
        assertTrue(stageRes is BridgeOptionalResult.Success)
        assertEquals(1, (stageRes as BridgeOptionalResult.Success).data.status?.staged?.size)
        val stageReq = server.takeRequest()
        assertEquals("POST", stageReq.method)
        assertEquals("/api/v1/projects/p1/git/stage", stageReq.path)
        val stageBody = stageReq.body.readUtf8()
        assertTrue(stageBody.contains(""""paths":["a.kt"]"""))
        assertTrue(stageBody.contains(""""worktree_path":"/repo/.worktrees/wt-1""""))

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"status":{"branch":"dev","staged":[],"unstaged":[{"path":"a.kt","status":"M"}],"untracked":[]}}""")
        )
        val unstageRes = restClient.unstageGitFiles(
            baseUrl = baseUrl,
            token = "tok",
            projectId = "p1",
            request = GitPathsRequest(all = true)
        )
        assertTrue(unstageRes is BridgeOptionalResult.Success)
        val unstageReq = server.takeRequest()
        assertEquals("/api/v1/projects/p1/git/unstage", unstageReq.path)
        assertTrue(unstageReq.body.readUtf8().contains(""""all":true"""))

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"discarded":["a.kt"],"status":{"branch":"dev","staged":[],"unstaged":[],"untracked":[]}}""")
        )
        val discardRes = restClient.discardGitFiles(
            baseUrl = baseUrl,
            token = "tok",
            projectId = "p1",
            request = GitDiscardRequest(paths = listOf("a.kt"))
        )
        assertTrue(discardRes is BridgeOptionalResult.Success)
        assertEquals(listOf("a.kt"), (discardRes as BridgeOptionalResult.Success).data.discarded)
        val discardReq = server.takeRequest()
        assertEquals("/api/v1/projects/p1/git/discard", discardReq.path)

        server.enqueue(
            MockResponse()
                .setResponseCode(201)
                .setBody("""{"commit":{"hash":"abcdef1234567","short_hash":"abcdef1","message":"feat: local save"},"status":{"branch":"dev","staged":[],"unstaged":[],"untracked":[]}}""")
        )
        val commitRes = restClient.commitGitChanges(
            baseUrl = baseUrl,
            token = "tok",
            projectId = "p1",
            request = GitCommitRequest(message = "feat: local save")
        )
        assertTrue(commitRes is BridgeOptionalResult.Success)
        val commitData = (commitRes as BridgeOptionalResult.Success).data
        assertEquals("abcdef1", commitData.commit?.shortHash)
        val commitReq = server.takeRequest()
        assertEquals("/api/v1/projects/p1/git/commit", commitReq.path)
        assertTrue(commitReq.body.readUtf8().contains(""""message":"feat: local save""""))
    }

    @Test
    fun `BridgeRestClient treats route 404 or 405 as Unsupported while propagating 409 and 500`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":"not found"}"""))
        val missing = restClient.stageGitFiles(baseUrl, "tok", "p1", GitPathsRequest(all = true))
        assertTrue(missing is BridgeOptionalResult.Unsupported)
        server.takeRequest()

        server.enqueue(MockResponse().setResponseCode(405).setBody("""{"error":"method not allowed"}"""))
        val disallowed = restClient.commitGitChanges(baseUrl, "tok", "p1", GitCommitRequest(message = "msg"))
        assertTrue(disallowed is BridgeOptionalResult.Unsupported)
        server.takeRequest()

        server.enqueue(
            MockResponse()
                .setResponseCode(409)
                .setBody("""{"error":{"code":"CONFLICT","message":"nothing staged to commit"}}""")
        )
        try {
            restClient.commitGitChanges(baseUrl, "tok", "p1", GitCommitRequest(message = "empty"))
            fail("Expected BridgeApiException on HTTP 409")
        } catch (e: BridgeApiException) {
            assertEquals(409, e.httpStatus)
            assertTrue(e.message?.contains("nothing staged") == true)
        }
        server.takeRequest()

        server.enqueue(
            MockResponse()
                .setResponseCode(500)
                .setBody("""{"error":{"code":"INTERNAL_ERROR","message":"git failed"}}""")
        )
        try {
            restClient.discardGitFiles(baseUrl, "tok", "p1", GitDiscardRequest(paths = listOf("a.kt")))
            fail("Expected BridgeApiException on HTTP 500")
        } catch (e: BridgeApiException) {
            assertEquals(500, e.httpStatus)
        }
        server.takeRequest()
        Unit
    }

    @Test
    fun `AgyMainViewModel forwards worktree_path, clears commit on success only, and respects 404 unsupported`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = Wave5FakeRepository()
            repo.serversFlow.value = listOf(ServerProfile(id = "srv-1", name = "Dev", baseUrl = "http://127.0.0.1:8787", isOnline = true))
            repo.projectsByServer["srv-1"] = MutableStateFlow(listOf(ProjectSummary(id = "p1", name = "Tern", path = "/repo")))
            repo.sessionsByServer["srv-1"] = MutableStateFlow(
                listOf(
                    SessionSummary(
                        sessionId = "s1",
                        projectId = "p1",
                        title = "WT",
                        worktreePath = "/repo/.worktrees/wt-1"
                    )
                )
            )

            val vm = AgyMainViewModel(repo)
            advanceUntilIdle()
            vm.selectSession("s1")
            advanceUntilIdle()

            // Stage forwards worktree_path and updates gitStatus
            vm.stageGitFiles(paths = listOf("a.kt"), all = false)
            advanceUntilIdle()
            assertEquals("/repo/.worktrees/wt-1", repo.lastStageRequest?.worktreePath)
            assertEquals(1, vm.uiState.value.gitStatus?.staged?.size)
            assertNull(vm.uiState.value.gitWriteError)

            // Unstage forwards worktree_path and moves entry back to unstaged
            vm.unstageGitFiles(all = true)
            advanceUntilIdle()
            assertEquals(true, repo.lastUnstageRequest?.all)
            assertEquals("/repo/.worktrees/wt-1", repo.lastUnstageRequest?.worktreePath)
            assertEquals(0, vm.uiState.value.gitStatus?.staged?.size)
            assertEquals(1, vm.uiState.value.gitStatus?.unstaged?.size)

            // Re-stage before commit tests
            vm.stageGitFiles(paths = listOf("a.kt"), all = false)
            advanceUntilIdle()

            // Commit failure keeps commitSuccessCount unchanged and records gitWriteError
            repo.failCommitWith = BridgeApiException(409, "CONFLICT", "nothing staged")
            vm.commitGitChanges("wip commit")
            advanceUntilIdle()
            assertEquals(0, vm.uiState.value.gitCommitSuccessCount)
            assertEquals("nothing staged", vm.uiState.value.gitWriteError)

            // Commit success increments gitCommitSuccessCount and clears error
            repo.failCommitWith = null
            vm.commitGitChanges("feat: clean commit")
            advanceUntilIdle()
            assertEquals("/repo/.worktrees/wt-1", repo.lastCommitRequest?.worktreePath)
            assertEquals(1, vm.uiState.value.gitCommitSuccessCount)
            assertNull(vm.uiState.value.gitWriteError)

            // 404 marks gitWriteUnsupported and blocks follow-up writes until reconnect
            repo.discardUnsupported = true
            vm.discardGitFiles(listOf("b.kt"))
            advanceUntilIdle()
            assertTrue(vm.uiState.value.gitWriteUnsupported)
            val countBefore = repo.stageCalls
            vm.stageGitFiles(all = true)
            advanceUntilIdle()
            assertEquals(countBefore, repo.stageCalls)

            vm.reconnectActiveServer()
            advanceUntilIdle()
            assertFalse(vm.uiState.value.gitWriteUnsupported)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `ToolDurationFormatter formats ms, seconds, minutes, hours and rejects negative spans`() {
        assertNull(ToolDurationFormatter.formatDuration(null, 1000L))
        assertNull(ToolDurationFormatter.formatDuration(1000L, null))
        assertNull(ToolDurationFormatter.formatDuration(2000L, 1000L))
        assertEquals("420ms", ToolDurationFormatter.formatDuration(1000L, 1420L))
        assertEquals("1.4s", ToolDurationFormatter.formatDuration(1000L, 2400L))
        assertEquals("2m 5s", ToolDurationFormatter.formatDuration(0L, 125_000L))
        assertEquals("1h 1m", ToolDurationFormatter.formatDuration(0L, 3_660_000L))
    }

    @Test
    fun `IncrementalChatAccumulator stamps start and completion durations on tool calls and turn settle`() {
        val acc = IncrementalChatAccumulator()
        acc.appendAll(
            listOf(
                EventEnvelope(
                    seq = 1L,
                    ts = "2026-12-10T10:00:00.000Z",
                    sessionId = "s1",
                    type = EventType.SESSION_UPDATE,
                    payload = buildJsonObject {
                        put("kind", JsonPrimitive(SessionUpdateKind.TOOL_CALL))
                        put("tool_call_id", JsonPrimitive("tc1"))
                        put("tool_name", JsonPrimitive("read_file"))
                        put("title", JsonPrimitive("Read Foo.kt"))
                        put("status", JsonPrimitive("running"))
                    }
                ),
                EventEnvelope(
                    seq = 2L,
                    ts = "2026-12-10T10:00:01.400Z",
                    sessionId = "s1",
                    type = EventType.SESSION_UPDATE,
                    payload = buildJsonObject {
                        put("kind", JsonPrimitive(SessionUpdateKind.TOOL_CALL_UPDATE))
                        put("tool_call_id", JsonPrimitive("tc1"))
                        put("status", JsonPrimitive("completed"))
                        put("output", JsonPrimitive("done"))
                    }
                ),
                EventEnvelope(
                    seq = 3L,
                    ts = "2026-12-10T10:00:02.000Z",
                    sessionId = "s1",
                    type = EventType.SESSION_UPDATE,
                    payload = buildJsonObject {
                        put("kind", JsonPrimitive(SessionUpdateKind.TOOL_CALL))
                        put("tool_call_id", JsonPrimitive("tc2"))
                        put("tool_name", JsonPrimitive("run_tests"))
                        put("status", JsonPrimitive("running"))
                    }
                ),
                EventEnvelope(
                    seq = 4L,
                    ts = "2026-12-10T10:00:02.450Z",
                    sessionId = "s1",
                    type = EventType.TURN_COMPLETED,
                    payload = buildJsonObject {
                        put("stop_reason", JsonPrimitive("end_turn"))
                    }
                )
            )
        )

        val cards = acc.snapshot().items.filterIsInstance<ChatItem.ToolCallCard>()
        assertEquals(2, cards.size)
        assertEquals("1.4s", cards[0].formattedDuration)
        assertEquals(ToolCallStatus.COMPLETED, cards[1].normalizedStatus)
        assertEquals("450ms", cards[1].formattedDuration)
    }

    @Test
    fun `OperationGroup exposes hasFailure accurately for auto-expand decisions`() {
        val healthy = ChatTimelineEntry.OperationGroup(
            groupId = "g_ok",
            items = listOf(
                ChatItem.ToolCallCard(
                    id = "t1",
                    seq = 1L,
                    timestamp = "",
                    toolCallId = "t1",
                    toolName = "bash",
                    status = ToolCallStatus.COMPLETED
                )
            ),
            isActive = false
        )
        assertFalse(healthy.hasFailure)

        val failing = ChatTimelineEntry.OperationGroup(
            groupId = "g_fail",
            items = listOf(
                ChatItem.ToolCallCard(
                    id = "t1",
                    seq = 1L,
                    timestamp = "",
                    toolCallId = "t1",
                    toolName = "bash",
                    status = ToolCallStatus.COMPLETED
                ),
                ChatItem.ToolCallCard(
                    id = "t2",
                    seq = 2L,
                    timestamp = "",
                    toolCallId = "t2",
                    toolName = "gradle",
                    status = ToolCallStatus.FAILED
                )
            ),
            isActive = false
        )
        assertTrue(failing.hasFailure)
    }

    @Test
    fun `TwoTapStopGuard requires second tap within 3 seconds and re-arms after expiry`() {
        val initial = TwoTapStopState()
        val armDecision = TwoTapStopGuard.onTap(initial, nowMs = 1_000L)
        assertTrue(armDecision is TwoTapStopDecision.Armed)
        assertTrue(armDecision.nextState.isArmed(nowMs = 2_500L))
        assertFalse(armDecision.nextState.isArmed(nowMs = 4_000L))

        val expiredDecision = TwoTapStopGuard.onTap(armDecision.nextState, nowMs = 4_001L)
        assertTrue(expiredDecision is TwoTapStopDecision.Armed)
        assertEquals(4_001L, expiredDecision.nextState.armedAtMs)

        val confirmDecision = TwoTapStopGuard.onTap(expiredDecision.nextState, nowMs = 5_500L)
        assertTrue(confirmDecision is TwoTapStopDecision.Confirmed)
        assertNull(confirmDecision.nextState.armedAtMs)
    }

    private class Wave5FakeRepository : AgyRepositoryContract {
        val serversFlow = MutableStateFlow<List<ServerProfile>>(emptyList())
        val projectsByServer = mutableMapOf<String, MutableStateFlow<List<ProjectSummary>>>()
        val sessionsByServer = mutableMapOf<String, MutableStateFlow<List<SessionSummary>>>()
        var lastStageRequest: GitPathsRequest? = null
        var lastUnstageRequest: GitPathsRequest? = null
        var lastCommitRequest: GitCommitRequest? = null
        var currentGitStatus = GitStatusResponse(branch = "dev")
        var stageCalls = 0
        var failCommitWith: Throwable? = null
        var discardUnsupported = false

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
        override suspend fun fetchGitStatus(serverId: String, projectId: String): Result<GitStatusResponse> = Result.success(currentGitStatus)
        override suspend fun fetchGitDiff(serverId: String, projectId: String, path: String?, staged: Boolean): Result<GitDiffResponse> = Result.success(GitDiffResponse())
        override suspend fun fetchGitLog(serverId: String, projectId: String, limit: Int): Result<GitLogResponse> = Result.success(GitLogResponse())

        override suspend fun stageGitFiles(
            serverId: String,
            projectId: String,
            request: GitPathsRequest
        ): Result<BridgeOptionalResult<GitPathsStatusResponse>> {
            stageCalls++
            lastStageRequest = request
            currentGitStatus = GitStatusResponse(
                branch = "dev",
                staged = request.paths.map { GitStatusEntry(path = it, status = "M") }
            )
            return Result.success(BridgeOptionalResult.Success(GitPathsStatusResponse(status = currentGitStatus)))
        }

        override suspend fun unstageGitFiles(
            serverId: String,
            projectId: String,
            request: GitPathsRequest
        ): Result<BridgeOptionalResult<GitPathsStatusResponse>> {
            lastUnstageRequest = request
            currentGitStatus = GitStatusResponse(
                branch = "dev",
                staged = emptyList(),
                unstaged = listOf(GitStatusEntry(path = "a.kt", status = "M"))
            )
            return Result.success(BridgeOptionalResult.Success(GitPathsStatusResponse(status = currentGitStatus)))
        }

        override suspend fun discardGitFiles(
            serverId: String,
            projectId: String,
            request: GitDiscardRequest
        ): Result<BridgeOptionalResult<GitDiscardResponse>> {
            if (discardUnsupported) {
                return Result.success(BridgeOptionalResult.Unsupported(404))
            }
            currentGitStatus = GitStatusResponse(branch = "dev")
            return Result.success(
                BridgeOptionalResult.Success(
                    GitDiscardResponse(discarded = request.paths, status = currentGitStatus)
                )
            )
        }

        override suspend fun commitGitChanges(
            serverId: String,
            projectId: String,
            request: GitCommitRequest
        ): Result<BridgeOptionalResult<GitCommitResponse>> {
            lastCommitRequest = request
            val fail = failCommitWith
            if (fail != null) return Result.failure(fail)
            currentGitStatus = GitStatusResponse(branch = "dev")
            return Result.success(
                BridgeOptionalResult.Success(
                    GitCommitResponse(
                        commit = GitLogEntry(hash = "1234567890", shortHash = "1234567", message = request.message),
                        status = currentGitStatus
                    )
                )
            )
        }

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
