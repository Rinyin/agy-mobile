package com.agymobile

import android.net.Uri
import com.agymobile.data.remote.BridgeRestClient
import com.agymobile.data.repository.AgyRepositoryContract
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
import com.agymobile.model.CancelSessionResponse
import com.agymobile.model.ChatItem
import com.agymobile.model.CheckpointDiffResponse
import com.agymobile.model.CheckpointInfo
import com.agymobile.model.CheckpointListResponse
import com.agymobile.model.CheckpointRestoreResponse
import com.agymobile.model.ConnectionState
import com.agymobile.model.FileContentResponse
import com.agymobile.model.FileTreeResponse
import com.agymobile.model.ForkSessionResponse
import com.agymobile.model.GitBranchInfo
import com.agymobile.model.GitBranchesResponse
import com.agymobile.model.GitCheckoutRequest
import com.agymobile.model.GitCheckoutResponse
import com.agymobile.model.GitDiffResponse
import com.agymobile.model.GitLogResponse
import com.agymobile.model.GitShowResponse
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
import com.agymobile.model.ServerInfo
import com.agymobile.model.ServerProfile
import com.agymobile.model.SessionActivityResponse
import com.agymobile.model.SessionBranchesResponse
import com.agymobile.model.SessionConfigOptions
import com.agymobile.model.SessionSummary
import com.agymobile.model.SlashCommandItem
import com.agymobile.model.SystemPermissionsStatus
import com.agymobile.model.UpdateProxyRequest
import com.agymobile.model.WarmPoolStatus
import com.agymobile.model.WorktreePathHelper
import com.agymobile.model.isUnsupportedEndpoint
import com.agymobile.state.AgyMainViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class Wave3ParityTest {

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
    fun `parses git show, branches, checkpoints, and warm_pool DTOs cleanly`() {
        val gitShowJson = """
            {
              "hash": "abc1234567890",
              "short_hash": "abc1234",
              "author": "Rinyin",
              "email": "rinyin@example.com",
              "date": "2026-12-11T06:00:00Z",
              "subject": "feat(mobile): add parity",
              "message": "feat(mobile): add parity",
              "body": "Detailed commit notes",
              "stat": " 1 file changed, 2 insertions(+)",
              "diff": "diff --git a/src/App.kt b/src/App.kt\n--- a/src/App.kt\n+++ b/src/App.kt\n@@ -1,1 +1,2 @@\n line1\n+line2\n",
              "truncated": true
            }
        """.trimIndent()
        val gitShow = AgyJson.decodeFromString(GitShowResponse.serializer(), gitShowJson)
        assertEquals("abc1234", gitShow.effectiveShortHash)
        assertEquals("feat(mobile): add parity", gitShow.effectiveMessage)
        assertTrue(gitShow.truncated)
        assertEquals(1, gitShow.parsedFiles().size)

        val branchesJson = """
            {
              "current": "tern/fix-auth",
              "detached": false,
              "branches": [
                {"name": "main", "short_hash": "1112223", "upstream": "origin/main", "current": false},
                {"name": "tern/fix-auth", "short_hash": "abc1234", "upstream": "", "current": true}
              ]
            }
        """.trimIndent()
        val branches = AgyJson.decodeFromString(GitBranchesResponse.serializer(), branchesJson)
        assertEquals("tern/fix-auth", branches.current)
        assertEquals(2, branches.branches.size)
        assertTrue(branches.branches[1].current)

        val checkpointsJson = """
            {
              "session_id": "sess-1",
              "checkpoints": [
                {
                  "turn_id": "turn_2",
                  "ref": "refs/tern/checkpoints/sess-1/turn_2",
                  "commit": "deadbeef1234",
                  "base_commit": "000011112222",
                  "files_changed": 3,
                  "additions": 42,
                  "deletions": 11,
                  "created_at": "2026-12-11T06:10:00Z",
                  "phase": "post"
                }
              ]
            }
        """.trimIndent()
        val cpList = AgyJson.decodeFromString(CheckpointListResponse.serializer(), checkpointsJson)
        assertEquals(1, cpList.checkpoints.size)
        assertEquals(3, cpList.checkpoints[0].filesChanged)
        assertEquals(42, cpList.checkpoints[0].additions)
        assertEquals(11, cpList.checkpoints[0].deletions)
        assertEquals("deadbee", cpList.checkpoints[0].effectiveShortCommit)

        val infoJson = """
            {
              "server_name": "dev-box",
              "bridge_version": "0.9.0",
              "agy_ready": true,
              "warm_pool": {
                "enabled": true,
                "initial_idle": 1,
                "min_idle": 1,
                "max_overflow": 2,
                "hard_cap": 3,
                "ready_count": 2,
                "warming_count": 1,
                "paused_reason": "",
                "hits": 7,
                "inflight_hits": 1,
                "misses": 2,
                "evictions": 0,
                "slots": [
                  {
                    "pool": "standard",
                    "project_id": "p1",
                    "role": "most_active",
                    "state": "ready",
                    "created_at": "2026-12-11T05:00:00Z",
                    "last_used_at": "2026-12-11T05:10:00Z"
                  }
                ]
              }
            }
        """.trimIndent()
        val info = AgyJson.decodeFromString(ServerInfo.serializer(), infoJson)
        val warmPool = info.warmPool
        assertNotNull(warmPool)
        assertTrue(warmPool!!.enabled)
        assertEquals(2, warmPool.readyCount)
        assertEquals(3, warmPool.hardCap)
        assertEquals(7L, warmPool.hits)
        assertEquals(1, warmPool.slots.size)
    }

    @Test
    fun `unsupported endpoint classification distinguishes missing routes from resource 404 and 5xx`() {
        assertTrue(BridgeApiException(405, ApiErrorCode.INTERNAL_ERROR, "Method Not Allowed").isUnsupportedEndpoint())
        assertTrue(BridgeApiException(404, ApiErrorCode.NOT_FOUND, "404 page not found").isUnsupportedEndpoint())
        assertTrue(BridgeApiException(404, ApiErrorCode.NOT_FOUND, "HTTP 404 (NOT_FOUND)").isUnsupportedEndpoint())

        assertFalse(BridgeApiException(404, ApiErrorCode.NOT_FOUND, "git commit not found").isUnsupportedEndpoint())
        assertFalse(BridgeApiException(404, ApiErrorCode.NOT_FOUND, "checkpoint not found").isUnsupportedEndpoint())
        assertFalse(BridgeApiException(404, ApiErrorCode.NOT_FOUND, "project \"demo\" not found").isUnsupportedEndpoint())
        assertFalse(BridgeApiException(404, ApiErrorCode.NOT_FOUND, "session \"s1\" not found").isUnsupportedEndpoint())
        assertFalse(BridgeApiException(500, ApiErrorCode.INTERNAL_ERROR, "git failed").isUnsupportedEndpoint())
        assertFalse(BridgeApiException(409, ApiErrorCode.SESSION_BUSY, "dirty working tree").isUnsupportedEndpoint())
    }

    @Test
    fun `worktree slug derivation handles Windows backslashes, trailing slashes, and case-insensitivity`() {
        val winSession = SessionSummary(
            sessionId = "s-win",
            projectId = "p1",
            cwd = """c:\Users\Rinyi\Repo\.WORKTREES\Fix-Auth\"""
        )
        val resolvedWin = WorktreePathHelper.deriveSessionWorktreePath(
            session = winSession,
            projectPath = """C:\users\rinyi\repo"""
        )
        assertEquals("""c:\Users\Rinyi\Repo\.WORKTREES\Fix-Auth\""", resolvedWin)
        assertEquals("Fix-Auth", WorktreePathHelper.deriveWorktreeSlug(winSession, """C:\users\rinyi\repo"""))

        val linuxSession = SessionSummary(
            sessionId = "s-lin",
            projectId = "p1",
            cwd = "/srv/work/tern/.worktrees/mobile-parity/"
        )
        assertEquals("mobile-parity", WorktreePathHelper.deriveWorktreeSlug(linuxSession, "/srv/work/tern/"))

        val mainSession = SessionSummary(
            sessionId = "s-main",
            projectId = "p1",
            cwd = """C:\Users\Rinyi\Repo"""
        )
        assertNull(WorktreePathHelper.deriveSessionWorktreePath(mainSession, """C:\users\rinyi\repo"""))
        assertNull(WorktreePathHelper.deriveWorktreeSlug(mainSession, """C:\users\rinyi\repo"""))

        val explicitWorktreeSession = SessionSummary(
            sessionId = "s-exp",
            projectId = "p1",
            cwd = """C:\Users\Rinyi\Repo""",
            worktreePath = """D:\external-wt\feat-branch"""
        )
        assertEquals("""D:\external-wt\feat-branch""", WorktreePathHelper.deriveSessionWorktreePath(explicitWorktreeSession, """C:\Users\Rinyi\Repo"""))
        assertEquals("feat-branch", WorktreePathHelper.deriveWorktreeSlug(explicitWorktreeSession, """C:\Users\Rinyi\Repo"""))
    }

    @Test
    fun `BridgeRestClient forwards worktree_path and handles 404 unsupported vs real 404 and 409`() = runBlocking {
        // 1. git/show 200 with worktree_path
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"hash":"abc12345","short_hash":"abc1234","subject":"hi","message":"hi","diff":""}"""
            )
        )
        val showRes = restClient.getGitShow(baseUrl, "tok", "proj1", "abc12345", """/repo/.worktrees/wt1""")
        assertTrue(showRes is BridgeOptionalResult.Success)
        val showReq = server.takeRequest()
        assertEquals("/api/v1/projects/proj1/git/show", showReq.requestUrl?.encodedPath)
        assertEquals("abc12345", showReq.requestUrl?.queryParameter("hash"))
        assertEquals("/repo/.worktrees/wt1", showReq.requestUrl?.queryParameter("worktree_path"))

        // 2. git/show 404 missing commit must NOT become Unsupported
        server.enqueue(
            MockResponse().setResponseCode(404).setBody("""{"error":{"code":"NOT_FOUND","message":"git commit not found"}}""")
        )
        try {
            restClient.getGitShow(baseUrl, "tok", "proj1", "deadbeef")
            fail("Expected BridgeApiException for missing commit")
        } catch (e: BridgeApiException) {
            assertEquals(404, e.httpStatus)
            assertFalse(e.isUnsupportedEndpoint())
        }
        server.takeRequest()

        // 3. git/branches 405 -> Unsupported
        server.enqueue(MockResponse().setResponseCode(405).setBody("Method Not Allowed"))
        val branchRes = restClient.listGitBranches(baseUrl, "tok", "proj1")
        assertTrue(branchRes is BridgeOptionalResult.Unsupported)
        server.takeRequest()

        // 4. git/checkout 409 dirty tree must surface conflict error
        server.enqueue(
            MockResponse().setResponseCode(409).setBody("""{"error":{"code":"CONFLICT","message":"local modifications would be overwritten"}}""")
        )
        try {
            restClient.checkoutGitBranch(baseUrl, "tok", "proj1", GitCheckoutRequest(branch = "main", create = false))
            fail("Expected BridgeApiException on 409 conflict")
        } catch (e: BridgeApiException) {
            assertEquals(409, e.httpStatus)
        }
        server.takeRequest()

        // 5. checkpoints 404 plain route missing -> Unsupported
        server.enqueue(MockResponse().setResponseCode(404).setBody("404 page not found\n"))
        val cpRes = restClient.listCheckpoints(baseUrl, "tok", "sess-1")
        assertTrue(cpRes is BridgeOptionalResult.Unsupported)
        server.takeRequest()

        // 6. checkpoints/restore 200 -> Success
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"restored_turn_id":"turn_1","undo_turn_id":"pre_restore_999","commit":"beef"}""")
        )
        val restoreRes = restClient.restoreCheckpoint(baseUrl, "tok", "sess-1", "turn_1")
        assertTrue(restoreRes is BridgeOptionalResult.Success)
        assertEquals("pre_restore_999", (restoreRes as BridgeOptionalResult.Success).data.undoTurnId)
        server.takeRequest()
        Unit
    }

    @Test
    fun `AgyMainViewModel inspects commits, switches branches, guards checkpoint restore, and tracks warm pool`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = ParityFakeRepository()
            repo.serversFlow.value = listOf(ServerProfile(id = "srv-1", name = "Dev", baseUrl = "http://127.0.0.1:8787", isOnline = true))
            repo.warmPoolStatusesFlow.value = mapOf("srv-1" to WarmPoolStatus(enabled = true, readyCount = 2, hardCap = 3, hits = 5))
            repo.projectsByServer["srv-1"] = MutableStateFlow(
                listOf(ProjectSummary(id = "p1", name = "Tern", path = """C:\Users\Rinyi\Repo""", gitBranch = "main"))
            )
            repo.sessionsByServer["srv-1"] = MutableStateFlow(
                listOf(
                    SessionSummary(
                        sessionId = "s1",
                        projectId = "p1",
                        cwd = """C:\Users\Rinyi\Repo\.worktrees\feat-ui""",
                        status = "idle",
                        updatedAt = "2026-12-11T06:00:00Z"
                    )
                )
            )
            repo.gitBranchesResult = BridgeOptionalResult.Success(
                GitBranchesResponse(
                    current = "tern/feat-ui",
                    branches = listOf(
                        GitBranchInfo(name = "main", shortHash = "1111111", current = false),
                        GitBranchInfo(name = "tern/feat-ui", shortHash = "2222222", current = true)
                    )
                )
            )
            repo.checkpointsResult = BridgeOptionalResult.Success(
                CheckpointListResponse(
                    sessionId = "s1",
                    checkpoints = listOf(
                        CheckpointInfo(turnId = "turn_1", commit = "abcdef12", filesChanged = 2, additions = 10, deletions = 3)
                    )
                )
            )
            repo.checkpointDiffResult = BridgeOptionalResult.Success(
                CheckpointDiffResponse(turnId = "turn_1", diff = "diff --git a/a.kt b/a.kt\n+hello\n")
            )
            repo.gitShowResult = BridgeOptionalResult.Success(
                GitShowResponse(hash = "abc12345", shortHash = "abc1234", message = "fix", diff = "diff --git a/a.kt b/a.kt\n+fix\n")
            )

            val vm = AgyMainViewModel(repo)
            advanceUntilIdle()

            // Verify warm_pool, worktree slug, branch name, and checkpoints auto-loaded
            assertEquals(2, vm.uiState.value.warmPoolStatus?.readyCount)
            assertEquals("feat-ui", vm.uiState.value.activeSessionWorktreeSlug)
            assertEquals("tern/feat-ui", vm.uiState.value.activeBranchName)
            assertEquals(1, vm.uiState.value.checkpoints.size)

            // Inspect commit diff
            vm.inspectGitCommit("abc12345", "abc1234")
            advanceUntilIdle()
            assertEquals("abc1234", vm.uiState.value.commitDiffSheet?.data?.effectiveShortHash)
            assertEquals("""C:\Users\Rinyi\Repo\.worktrees\feat-ui""", repo.lastWorktreePathSeen)
            vm.dismissCommitDiff()
            assertNull(vm.uiState.value.commitDiffSheet)

            // Inspect checkpoint diff & verify running guard blocks restore
            vm.inspectCheckpointDiff("turn_1")
            advanceUntilIdle()
            assertEquals("turn_1", vm.uiState.value.checkpointDiff?.turnId)

            repo.sessionsByServer["srv-1"]!!.value = listOf(
                repo.sessionsByServer["srv-1"]!!.value.first().copy(status = "running")
            )
            advanceUntilIdle()
            vm.restoreCheckpoint("turn_1")
            assertEquals(0, repo.restoreCalls)
            assertNotNull(vm.uiState.value.checkpointsError)

            // Idle session allows restore and shows undo turn id snackbar
            repo.sessionsByServer["srv-1"]!!.value = listOf(
                repo.sessionsByServer["srv-1"]!!.value.first().copy(status = "idle")
            )
            advanceUntilIdle()
            vm.restoreCheckpoint("turn_1")
            advanceUntilIdle()
            assertEquals(1, repo.restoreCalls)
            assertTrue(vm.uiState.value.snackbarMessage?.contains("pre_restore_1") == true)

            // Branch checkout forwards worktree_path and clears on 404/405 unsupported
            vm.checkoutGitBranch("tern/new-branch", create = true)
            advanceUntilIdle()
            assertEquals("tern/new-branch", repo.lastCheckoutRequest?.branch)
            assertEquals(true, repo.lastCheckoutRequest?.create)
            assertEquals("""C:\Users\Rinyi\Repo\.worktrees\feat-ui""", repo.lastCheckoutRequest?.worktreePath)

            repo.gitBranchesResult = BridgeOptionalResult.Unsupported(404)
            vm.loadGitBranches()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.gitBranchesUnsupported)
        } finally {
            Dispatchers.resetMain()
        }
    }

    private class ParityFakeRepository : AgyRepositoryContract {
        val serversFlow = MutableStateFlow<List<ServerProfile>>(emptyList())
        val warmPoolStatusesFlow = MutableStateFlow<Map<String, WarmPoolStatus?>>(emptyMap())
        val turnCheckpointFlow = MutableSharedFlow<String>(extraBufferCapacity = 8)
        val projectsByServer = mutableMapOf<String, MutableStateFlow<List<ProjectSummary>>>()
        val sessionsByServer = mutableMapOf<String, MutableStateFlow<List<SessionSummary>>>()

        var gitShowResult: BridgeOptionalResult<GitShowResponse> = BridgeOptionalResult.Unsupported(404)
        var gitBranchesResult: BridgeOptionalResult<GitBranchesResponse> = BridgeOptionalResult.Unsupported(404)
        var checkpointsResult: BridgeOptionalResult<CheckpointListResponse> = BridgeOptionalResult.Unsupported(404)
        var checkpointDiffResult: BridgeOptionalResult<CheckpointDiffResponse> = BridgeOptionalResult.Unsupported(404)
        var lastWorktreePathSeen: String? = null
        var lastCheckoutRequest: GitCheckoutRequest? = null
        var restoreCalls = 0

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
        override val warmPoolStatuses: StateFlow<Map<String, WarmPoolStatus?>> = warmPoolStatusesFlow.asStateFlow()
        override val turnCheckpointSignals: Flow<String> = turnCheckpointFlow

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
        override suspend fun fetchGitStatus(serverId: String, projectId: String): Result<GitStatusResponse> = Result.success(GitStatusResponse())
        override suspend fun fetchGitDiff(serverId: String, projectId: String, path: String?, staged: Boolean): Result<GitDiffResponse> = Result.success(GitDiffResponse())
        override suspend fun fetchGitLog(serverId: String, projectId: String, limit: Int): Result<GitLogResponse> = Result.success(GitLogResponse())

        override suspend fun fetchGitShow(serverId: String, projectId: String, hash: String, worktreePath: String?): Result<BridgeOptionalResult<GitShowResponse>> {
            lastWorktreePathSeen = worktreePath
            return Result.success(gitShowResult)
        }
        override suspend fun listGitBranches(serverId: String, projectId: String, worktreePath: String?): Result<BridgeOptionalResult<GitBranchesResponse>> {
            lastWorktreePathSeen = worktreePath
            return Result.success(gitBranchesResult)
        }
        override suspend fun checkoutGitBranch(serverId: String, projectId: String, request: GitCheckoutRequest): Result<BridgeOptionalResult<GitCheckoutResponse>> {
            lastCheckoutRequest = request
            return Result.success(BridgeOptionalResult.Success(GitCheckoutResponse(branch = request.branch)))
        }
        override suspend fun listCheckpoints(serverId: String, sessionId: String): Result<BridgeOptionalResult<CheckpointListResponse>> =
            Result.success(checkpointsResult)
        override suspend fun fetchCheckpointDiff(serverId: String, sessionId: String, turnId: String, path: String?): Result<BridgeOptionalResult<CheckpointDiffResponse>> =
            Result.success(checkpointDiffResult)
        override suspend fun restoreCheckpoint(serverId: String, sessionId: String, turnId: String): Result<BridgeOptionalResult<CheckpointRestoreResponse>> {
            restoreCalls++
            return Result.success(BridgeOptionalResult.Success(CheckpointRestoreResponse(restoredTurnId = turnId, undoTurnId = "pre_restore_1", commit = "deadbeef")))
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
