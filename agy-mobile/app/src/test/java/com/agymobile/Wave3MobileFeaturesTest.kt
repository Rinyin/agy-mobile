package com.agymobile

import android.database.CharArrayBuffer
import android.database.ContentObserver
import android.database.Cursor
import android.database.DataSetObserver
import android.net.Uri
import android.os.Bundle
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteQuery
import com.agymobile.data.local.AgyDatabase
import com.agymobile.data.local.SessionEntity
import com.agymobile.data.remote.BridgeRestClient
import com.agymobile.data.remote.ProjectFilesFetchResult
import com.agymobile.data.repository.AgyRepository
import com.agymobile.data.repository.AgyRepositoryContract
import com.agymobile.data.repository.SyncTruncatedSignal
import com.agymobile.model.AddMcpServerRequest
import com.agymobile.model.AgentActivity
import com.agymobile.model.AgentListResponse
import com.agymobile.model.AgyJson
import com.agymobile.model.ApiErrorCode
import com.agymobile.model.AttachmentPreviewState
import com.agymobile.model.AttachmentSummary
import com.agymobile.model.AttachmentUploadResult
import com.agymobile.model.BridgeApiException
import com.agymobile.model.BtwResponse
import com.agymobile.model.CancelSessionResponse
import com.agymobile.model.ChatItem
import com.agymobile.model.ConnectionState
import com.agymobile.model.EventEnvelope
import com.agymobile.model.EventType
import com.agymobile.model.FileContentResponse
import com.agymobile.model.FileMentionMatcher
import com.agymobile.model.FileTreeResponse
import com.agymobile.model.ForkSessionResponse
import com.agymobile.model.FuzzyBand
import com.agymobile.model.GitDiffResponse
import com.agymobile.model.GitLogResponse
import com.agymobile.model.GitStatusResponse
import com.agymobile.model.IndexedFile
import com.agymobile.model.McpListResponse
import com.agymobile.model.PatchSessionMetaRequest
import com.agymobile.model.PendingAttachment
import com.agymobile.model.PendingPermission
import com.agymobile.model.PluginListResponse
import com.agymobile.model.ProjectFileSearchResult
import com.agymobile.model.ProjectFilesResponse
import com.agymobile.model.ProjectSummary
import com.agymobile.model.PromptResponse
import com.agymobile.model.ProxyMode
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
import com.agymobile.model.SyncTruncatedPayload
import com.agymobile.model.SystemPermissionsStatus
import com.agymobile.model.UpdateProxyRequest
import com.agymobile.state.AgyMainViewModel
import com.agymobile.state.AgyUiState
import com.agymobile.state.MentionSearchStatus
import com.agymobile.ui.components.formatProxyModeLabel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class Wave3MobileFeaturesTest {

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

    // -------------------------------------------------------------------------
    // 1. Room v5 -> v6 Additive Migration & Entity Mapping
    // -------------------------------------------------------------------------

    @Test
    fun `AgyDatabase ALL_MIGRATIONS chains versions 1 through 6 continuously`() {
        val migrations = AgyDatabase.ALL_MIGRATIONS.toList()
        assertEquals(5, migrations.size)
        for (idx in migrations.indices) {
            assertEquals(idx + 1, migrations[idx].startVersion)
            assertEquals(idx + 2, migrations[idx].endVersion)
        }
    }

    @Test
    fun `MIGRATION_5_6 adds missing columns and skips pre-existing columns via PRAGMA table_info`() {
        // Case 1: Fresh v5 table without pinned/archived columns
        val v5Db = RecordingSqliteDb(
            existingSessionColumns = listOf("server_id", "session_id", "title", "status", "updated_at")
        )
        AgyDatabase.MIGRATION_5_6.migrate(v5Db)
        assertTrue("PRAGMA table_info(sessions)" in v5Db.queriedSql)
        assertEquals(
            listOf(
                "ALTER TABLE sessions ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0",
                "ALTER TABLE sessions ADD COLUMN pinned_at TEXT NOT NULL DEFAULT ''",
                "ALTER TABLE sessions ADD COLUMN archived INTEGER NOT NULL DEFAULT 0",
                "ALTER TABLE sessions ADD COLUMN archived_at TEXT NOT NULL DEFAULT ''"
            ),
            v5Db.executedSql
        )

        // Case 2: Partially pre-altered table (pinned and archived already exist)
        val partialDb = RecordingSqliteDb(
            existingSessionColumns = listOf("server_id", "session_id", "PINNED", "archived")
        )
        AgyDatabase.MIGRATION_5_6.migrate(partialDb)
        assertEquals(
            listOf(
                "ALTER TABLE sessions ADD COLUMN pinned_at TEXT NOT NULL DEFAULT ''",
                "ALTER TABLE sessions ADD COLUMN archived_at TEXT NOT NULL DEFAULT ''"
            ),
            partialDb.executedSql
        )

        // Case 3: Fully migrated table -> zero ALTER statements
        val alreadyV6Db = RecordingSqliteDb(
            existingSessionColumns = listOf("pinned", "pinned_at", "archived", "archived_at")
        )
        AgyDatabase.MIGRATION_5_6.migrate(alreadyV6Db)
        assertTrue(alreadyV6Db.executedSql.isEmpty())
    }

    @Test
    fun `SessionEntity round-trips pinned and archived metadata cleanly`() {
        val domain = SessionSummary(
            sessionId = "s_meta_1",
            projectId = "proj_1",
            title = "Pinned Thread",
            status = "idle",
            pinned = true,
            pinnedAt = "2026-12-11T05:00:00Z",
            archived = true,
            archivedAt = "2026-12-11T06:00:00Z",
            updatedAt = "2026-12-11T06:00:00Z"
        )
        val entity = SessionEntity.fromDomain("srv_1", domain)
        assertTrue(entity.pinned)
        assertEquals("2026-12-11T05:00:00Z", entity.pinnedAt)
        assertTrue(entity.archived)
        assertEquals("2026-12-11T06:00:00Z", entity.archivedAt)

        val roundTripped = entity.toDomain()
        assertEquals(domain.pinned, roundTripped.pinned)
        assertEquals(domain.pinnedAt, roundTripped.pinnedAt)
        assertEquals(domain.archived, roundTripped.archived)
        assertEquals(domain.archivedAt, roundTripped.archivedAt)
    }

    // -------------------------------------------------------------------------
    // 2. DTO Deserialization & ProxyMode.ENV
    // -------------------------------------------------------------------------

    @Test
    fun `SessionSummary, ProjectFilesResponse, SyncTruncatedPayload, and ProxyMode ENV decode cleanly`() {
        // Legacy SessionSummary without pinned/archived fields defaults safely
        val legacySession = AgyJson.decodeFromString(
            SessionSummary.serializer(),
            """{"session_id":"s_old","title":"Legacy","status":"idle"}"""
        )
        assertFalse(legacySession.pinned)
        assertEquals("", legacySession.pinnedAt)
        assertFalse(legacySession.archived)
        assertEquals("", legacySession.archivedAt)

        // New SessionSummary with pinned/archived fields
        val newSession = AgyJson.decodeFromString(
            SessionSummary.serializer(),
            """{"session_id":"s_new","title":"New","pinned":true,"pinned_at":"2026-12-11T01:00:00Z","archived":false}"""
        )
        assertTrue(newSession.pinned)
        assertEquals("2026-12-11T01:00:00Z", newSession.pinnedAt)
        assertFalse(newSession.archived)

        // ProjectFilesResponse
        val filesResp = AgyJson.decodeFromString(
            ProjectFilesResponse.serializer(),
            """
            {
              "project_id": "proj_1",
              "path": "",
              "files": [
                {"path": "README.md", "name": "README.md", "dir": ""},
                {"path": "src/App.tsx", "name": "App.tsx", "dir": "src"}
              ],
              "total": 142,
              "truncated": true
            }
            """.trimIndent()
        )
        assertEquals("proj_1", filesResp.projectId)
        assertEquals(2, filesResp.files.size)
        assertEquals("", filesResp.files[0].effectiveDir)
        assertEquals("src", filesResp.files[1].effectiveDir)
        assertEquals(142, filesResp.total)
        assertTrue(filesResp.truncated)

        // SyncTruncatedPayload + shouldAdvanceAckedSeq guard
        val truncatedEnv = AgyJson.decodeFromString(
            EventEnvelope.serializer(),
            """
            {
              "seq": 0,
              "ts": "2026-12-11T02:00:00Z",
              "session_id": "",
              "type": "sync.truncated",
              "payload": {
                "requested_after_seq": 100,
                "replayed_count": 2000,
                "last_replayed_seq": 2100,
                "latest_seq": 5400,
                "reason": "replay_limit_exceeded"
              }
            }
            """.trimIndent()
        )
        assertEquals(EventType.SYNC_TRUNCATED, truncatedEnv.type)
        assertFalse(AgyRepository.shouldAdvanceAckedSeq(truncatedEnv))
        assertFalse(AgyRepository.shouldAdvanceAckedSeq(truncatedEnv.copy(seq = 999L)))
        val payload = AgyJson.decodeFromString(SyncTruncatedPayload.serializer(), truncatedEnv.payload.toString())
        assertEquals(100L, payload.requestedAfterSeq)
        assertEquals(2000, payload.replayedCount)
        assertEquals(2100L, payload.lastReplayedSeq)
        assertEquals(5400L, payload.latestSeq)
        assertEquals("replay_limit_exceeded", payload.reason)

        // ProxyMode.ENV distinct from SYSTEM
        val envProxy = ProxyStatus(mode = "env", source = "env", enabled = true, httpsProxy = "http://127.0.0.1:7890")
        assertEquals(ProxyMode.ENV, envProxy.normalizedMode)
        assertEquals("环境变量", formatProxyModeLabel(envProxy.normalizedMode))
        assertTrue(envProxy.isUsingProxy)
    }

    // -------------------------------------------------------------------------
    // 3. Fuzzy Matcher & `@` Mention Trigger / Formatting
    // -------------------------------------------------------------------------

    @Test
    fun `FileMentionMatcher detects triggers cleanly and ignores emails`() {
        val bare = FileMentionMatcher.detectMentionTrigger("@")
        assertNotNull(bare)
        assertEquals(0, bare!!.startIndex)
        assertEquals(1, bare.endIndex)
        assertEquals("", bare.query)

        val mid = FileMentionMatcher.detectMentionTrigger("inspect @src/Main and explain", 17)
        assertNotNull(mid)
        assertEquals(8, mid!!.startIndex)
        assertEquals(17, mid.endIndex)
        assertEquals("src/Main", mid.query)

        assertNull(FileMentionMatcher.detectMentionTrigger("mail user@example.com"))
        assertNull(FileMentionMatcher.detectMentionTrigger("@src/Main.kt "))

        val paren = FileMentionMatcher.detectMentionTrigger("see (@Foo", 9)
        assertNotNull(paren)
        assertEquals("Foo", paren!!.query)
    }

    @Test
    fun `FileMentionMatcher formats paths, quotes whitespace, and avoids double spaces`() {
        val simple = IndexedFile(path = "src/App.tsx", name = "App.tsx", dir = "src")
        val trigger1 = FileMentionMatcher.detectMentionTrigger("check @app")!!
        val (text1, cursor1) = FileMentionMatcher.applyMentionSelection("check @app", trigger1, simple)
        assertEquals("check @src/App.tsx ", text1)
        assertEquals(text1.length, cursor1)

        val spaced = IndexedFile(path = "docs/my guide.md", name = "my guide.md", dir = "docs")
        val trigger2 = FileMentionMatcher.detectMentionTrigger("open @gui")!!
        val (text2, _) = FileMentionMatcher.applyMentionSelection("open @gui", trigger2, spaced)
        assertEquals("open @\"docs/my guide.md\" ", text2)

        // Mid-sentence replacement before existing space avoids adding duplicate space
        val trigger3 = FileMentionMatcher.detectMentionTrigger("check @app please", 10)!!
        val (text3, cursor3) = FileMentionMatcher.applyMentionSelection("check @app please", trigger3, simple)
        assertEquals("check @src/App.tsx please", text3)
        assertEquals("check @src/App.tsx ".length, cursor3)
    }

    @Test
    fun `FileMentionMatcher ranks basename exact, prefix, camelCase boundary above scattered path matches`() {
        val files = listOf(
            IndexedFile(path = "domain/internal/agent/metrics/view_util.kt", name = "view_util.kt", dir = "domain/internal/agent/metrics"),
            IndexedFile(path = "app/src/main/java/com/agymobile/state/AgyMainViewModel.kt", name = "AgyMainViewModel.kt", dir = "app/src/main/java/com/agymobile/state"),
            IndexedFile(path = "app/src/main/java/com/agymobile/MainActivity.kt", name = "MainActivity.kt", dir = "app/src/main/java/com/agymobile"),
            IndexedFile(path = "README.md", name = "README.md", dir = "")
        )

        val camelRanked = FileMentionMatcher.rankFiles(files, "amvm")
        assertTrue(camelRanked.isNotEmpty())
        assertEquals("app/src/main/java/com/agymobile/state/AgyMainViewModel.kt", camelRanked.first().file.path)
        assertTrue(camelRanked.first().matchedBasename)
        assertEquals(FuzzyBand.FUZZY, camelRanked.first().band)

        val mainRanked = FileMentionMatcher.rankFiles(files, "MainActivity.kt")
        assertEquals("app/src/main/java/com/agymobile/MainActivity.kt", mainRanked.first().file.path)
        assertEquals(FuzzyBand.EXACT, mainRanked.first().band)

        val pathRanked = FileMentionMatcher.rankFiles(files, "state/AgyMain")
        assertEquals("app/src/main/java/com/agymobile/state/AgyMainViewModel.kt", pathRanked.first().file.path)
    }

    // -------------------------------------------------------------------------
    // 4. BridgeRestClient Files Fallback & Session Metadata PATCH
    // -------------------------------------------------------------------------

    @Test
    fun `BridgeRestClient listProjectFiles handles 200, 404 or 405 Unsupported, and throws on 500`(): Unit = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"project_id":"proj_1","path":"","files":[{"path":"src/Main.kt","name":"Main.kt","dir":"src"}],"total":1,"truncated":false}"""
            )
        )
        val ok = restClient.listProjectFiles(baseUrl, "tok_1", "proj_1", path = "", query = "Main", limit = 200)
        assertTrue(ok is ProjectFilesFetchResult.Success)
        assertEquals(1, (ok as ProjectFilesFetchResult.Success).response.files.size)
        val req1 = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("GET", req1.method)
        assertEquals("/api/v1/projects/proj_1/files?path=&q=Main&limit=200", req1.path)

        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":{"code":"NOT_FOUND","message":"not found"}}"""))
        val notFound = restClient.listProjectFiles(baseUrl, "tok_1", "proj_1")
        assertEquals(ProjectFilesFetchResult.Unsupported(404), notFound)

        server.enqueue(MockResponse().setResponseCode(405).setBody("""{"error":{"code":"METHOD_NOT_ALLOWED","message":"method not allowed"}}"""))
        val methodNotAllowed = restClient.listProjectFiles(baseUrl, "tok_1", "proj_1")
        assertEquals(ProjectFilesFetchResult.Unsupported(405), methodNotAllowed)

        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":{"code":"INTERNAL_ERROR","message":"boom"}}"""))
        try {
            restClient.listProjectFiles(baseUrl, "tok_1", "proj_1")
            fail("Expected 500 BridgeApiException")
        } catch (e: BridgeApiException) {
            assertEquals(500, e.httpStatus)
        }
    }

    @Test
    fun `BridgeRestClient patchSessionMeta sends partial JSON and decodes updated session`(): Unit = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"session":{"session_id":"sess_1","title":"Fix Auth","pinned":true,"pinned_at":"2026-12-11T05:00:00Z","archived":false}}"""
            )
        )
        val updated = restClient.patchSessionMeta(
            baseUrl = baseUrl,
            token = "tok_1",
            sessionId = "sess_1",
            request = PatchSessionMetaRequest(title = "Fix Auth", pinned = true)
        )
        val req = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("PATCH", req.method)
        assertEquals("/api/v1/sessions/sess_1", req.path)
        val body = req.body.readUtf8()
        assertTrue(body.contains("\"title\":\"Fix Auth\""))
        assertTrue(body.contains("\"pinned\":true"))
        assertFalse(body.contains("archived"))
        assertEquals("Fix Auth", updated.title)
        assertTrue(updated.pinned)
    }

    // -------------------------------------------------------------------------
    // 5. AgyUiState Drawer Search, Archive Filter & Activity Priority Sorting
    // -------------------------------------------------------------------------

    @Test
    fun `AgyUiState filteredSessions groups priority, filters by title project branch, and hides archived by default`() {
        val projects = listOf(
            ProjectSummary(id = "p_api", name = "BridgeGo", path = "/srv/bridge", gitBranch = "feat/auth"),
            ProjectSummary(id = "p_ui", name = "MobileApp", path = "/srv/mobile", gitBranch = "dev")
        )
        val sessions = listOf(
            SessionSummary(sessionId = "s_idle_old", projectId = "p_api", title = "Old chat", status = "idle", updatedAt = "2026-12-10T01:00:00Z"),
            SessionSummary(sessionId = "s_pinned", projectId = "p_ui", title = "Pinned thread", status = "idle", pinned = true, pinnedAt = "2026-12-10T02:00:00Z", updatedAt = "2026-12-10T02:00:00Z"),
            SessionSummary(sessionId = "s_run", projectId = "p_ui", title = "Running build", status = "running", updatedAt = "2026-12-10T03:00:00Z"),
            SessionSummary(sessionId = "s_err", projectId = "p_api", title = "Failed test", status = "error", updatedAt = "2026-12-10T03:30:00Z"),
            SessionSummary(sessionId = "s_perm", projectId = "p_api", title = "Needs approval", status = "waiting_permission", updatedAt = "2026-12-10T04:00:00Z"),
            SessionSummary(sessionId = "s_arch", projectId = "p_ui", title = "Archived work", status = "idle", archived = true, archivedAt = "2026-12-10T05:00:00Z", updatedAt = "2026-12-10T05:00:00Z")
        )

        val base = AgyUiState(projects = projects, sessions = sessions, showArchivedSessions = false)
        assertEquals(1, base.archivedCountInScope)
        // approval > failed > running > pinned > unpinned idle (archived hidden)
        assertEquals(
            listOf("s_perm", "s_err", "s_run", "s_pinned", "s_idle_old"),
            base.filteredSessions.map { it.sessionId }
        )

        // Show archived brings archived session at the bottom
        val withArchived = base.copy(showArchivedSessions = true)
        assertEquals(
            listOf("s_perm", "s_err", "s_run", "s_pinned", "s_idle_old", "s_arch"),
            withArchived.filteredSessions.map { it.sessionId }
        )

        // Search by git branch matches p_api sessions
        val branchFiltered = base.copy(drawerSearchQuery = "feat/auth")
        assertEquals(
            listOf("s_perm", "s_err", "s_idle_old"),
            branchFiltered.filteredSessions.map { it.sessionId }
        )

        // Search by project name matches p_ui sessions
        val projectFiltered = base.copy(drawerSearchQuery = "MobileApp")
        assertEquals(
            listOf("s_run", "s_pinned"),
            projectFiltered.filteredSessions.map { it.sessionId }
        )
    }

    // -------------------------------------------------------------------------
    // 6. ViewModel: Debounced Mention Search, Stale Guard, Sync Truncated, Draft Isolation
    // -------------------------------------------------------------------------

    @Test
    fun `AgyMainViewModel debounces mention search, holds prior rows while loading, and clears stale on settle`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = Wave3FakeRepository()
            repo.serversFlow.value = listOf(ServerProfile(id = "srv_1", name = "Box", baseUrl = "http://127.0.0.1:8787"))
            repo.projectsByServer["srv_1"] = MutableStateFlow(listOf(ProjectSummary(id = "p1", name = "App")))
            repo.sessionsByServer["srv_1"] = MutableStateFlow(listOf(SessionSummary(sessionId = "s1", projectId = "p1", title = "Work")))

            val vm = AgyMainViewModel(repo)
            advanceUntilIdle()

            // Rapid typing within 150ms coalesces to a single repository search
            vm.updateFileMentionQuery("p1", "m")
            runCurrent()
            assertTrue(vm.uiState.value.fileMentionState.isOpen)
            assertEquals(MentionSearchStatus.DEBOUNCING, vm.uiState.value.fileMentionState.status)
            assertTrue(vm.uiState.value.fileMentionState.isStale)

            advanceTimeBy(100L)
            vm.updateFileMentionQuery("p1", "main")
            runCurrent()
            assertEquals(0, repo.fileSearchQueries.size)

            val secondFetchGate = CompletableDeferred<ProjectFileSearchResult>()
            repo.nextFileSearchResult = CompletableDeferred<ProjectFileSearchResult>().apply {
                complete(
                    ProjectFileSearchResult(
                        files = listOf(
                            IndexedFile(path = "src/Main.kt", name = "Main.kt", dir = "src"),
                            IndexedFile(path = "src/MainHelper.kt", name = "MainHelper.kt", dir = "src")
                        )
                    )
                )
            }
            advanceTimeBy(AgyMainViewModel.FILE_MENTION_DEBOUNCE_MS)
            runCurrent()

            assertEquals(listOf("main"), repo.fileSearchQueries)
            val settled = vm.uiState.value.fileMentionState
            assertEquals(MentionSearchStatus.SETTLED, settled.status)
            assertFalse(settled.isStale)
            assertEquals("main", settled.settledQuery)
            assertEquals(2, settled.items.size)

            // Typing further query holds prior 2 rows while debouncing & loading, and marks isStale = true
            repo.nextFileSearchResult = secondFetchGate
            vm.updateFileMentionQuery("p1", "mainh")
            runCurrent()
            val debouncingNext = vm.uiState.value.fileMentionState
            assertEquals(MentionSearchStatus.DEBOUNCING, debouncingNext.status)
            assertTrue(debouncingNext.isStale)
            assertEquals(2, debouncingNext.items.size) // prior rows retained!

            advanceTimeBy(AgyMainViewModel.FILE_MENTION_DEBOUNCE_MS)
            runCurrent()
            val loadingNext = vm.uiState.value.fileMentionState
            assertEquals(MentionSearchStatus.LOADING, loadingNext.status)
            assertTrue(loadingNext.isStale)
            assertEquals(2, loadingNext.items.size) // prior rows still retained!

            secondFetchGate.complete(
                ProjectFileSearchResult(
                    files = listOf(IndexedFile(path = "src/MainHelper.kt", name = "MainHelper.kt", dir = "src"))
                )
            )
            advanceUntilIdle()
            val finalState = vm.uiState.value.fileMentionState
            assertEquals(MentionSearchStatus.SETTLED, finalState.status)
            assertFalse(finalState.isStale)
            assertEquals(listOf("src/MainHelper.kt"), finalState.items.map { it.file.path })
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `AgyMainViewModel handles sync_truncated, session metadata PATCH, and prevents cross-session draft bleed`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = Wave3FakeRepository()
            repo.serversFlow.value = listOf(ServerProfile(id = "srv_1", name = "Box", baseUrl = "http://127.0.0.1:8787"))
            repo.sessionsByServer["srv_1"] = MutableStateFlow(
                listOf(
                    SessionSummary(sessionId = "s1", title = "First"),
                    SessionSummary(sessionId = "s2", title = "Second")
                )
            )

            val vm = AgyMainViewModel(repo)
            advanceUntilIdle()
            assertEquals("s1", vm.uiState.value.activeSessionId)

            // 1. sync.truncated signal triggers authoritative session event & activity refresh
            val beforeSyncCalls = repo.syncEventsCalls.size
            repo.syncTruncatedFlow.emit(SyncTruncatedSignal(serverId = "srv_1", latestSeq = 5400L))
            advanceUntilIdle()
            assertTrue(repo.syncEventsCalls.size > beforeSyncCalls)
            assertTrue(repo.syncEventsCalls.contains("srv_1::s1"))
            assertTrue(repo.refreshActivityCalls.contains("srv_1::s1"))

            // 2. Rename, pin, archive call patchSessionMeta cleanly
            vm.renameSession("s1", "Renamed First")
            vm.setSessionPinned("s1", true)
            vm.setSessionArchived("s2", true)
            advanceUntilIdle()
            val s1 = repo.sessionsByServer["srv_1"]!!.value.first { it.sessionId == "s1" }
            val s2 = repo.sessionsByServer["srv_1"]!!.value.first { it.sessionId == "s2" }
            assertEquals("Renamed First", s1.title)
            assertTrue(s1.pinned)
            assertTrue(s2.archived)

            // 3. Per-session draft & attachment isolation (no bleed across sessions!)
            vm.addStagedAttachment("content://img/a.png", "a.png", "image/png", 100L)
            vm.saveComposerDraft("srv_1::s1", "Draft for s1")
            assertEquals(1, vm.uiState.value.stagedAttachments.size)

            // Switch to s2 -> s2 starts clean (no s1 draft text or attachments!)
            vm.selectSession("s2")
            advanceUntilIdle()
            assertEquals("", vm.uiState.value.composerText)
            assertTrue(vm.uiState.value.stagedAttachments.isEmpty())

            // Launch sendPrompt in s2 that fails AFTER switching back to s1 -> must NOT overwrite s1!
            val failSend = CompletableDeferred<Result<PromptResponse>>()
            repo.nextPromptResult = failSend
            vm.sendPrompt("In-flight s2 prompt")
            runCurrent()

            vm.selectSession("s1")
            runCurrent()
            // s1 restores its own draft & attachment cleanly
            assertEquals("Draft for s1", vm.uiState.value.composerText)
            assertEquals(listOf("a.png"), vm.uiState.value.stagedAttachments.map { it.filename })

            failSend.complete(Result.failure(RuntimeException("network drop")))
            advanceUntilIdle()
            // s1 MUST STILL have its own draft, NOT s2's failed prompt!
            assertEquals("Draft for s1", vm.uiState.value.composerText)
            assertEquals(listOf("a.png"), vm.uiState.value.stagedAttachments.map { it.filename })

            // Switching back to s2 recovers s2's failed prompt safely
            vm.selectSession("s2")
            advanceUntilIdle()
            assertEquals("In-flight s2 prompt", vm.uiState.value.composerText)
            assertTrue(vm.uiState.value.stagedAttachments.isEmpty())
        } finally {
            Dispatchers.resetMain()
        }
    }

    // -------------------------------------------------------------------------
    // Recording SupportSQLiteDatabase + Cursor for pure-JVM migration unit tests
    // -------------------------------------------------------------------------

    private class RecordingSqliteDb private constructor(
        private val state: ProxyState
    ) : SupportSQLiteDatabase by state.proxy {
        val executedSql: List<String> get() = state.executedSql
        val queriedSql: List<String> get() = state.queriedSql

        constructor(existingSessionColumns: List<String>) : this(ProxyState(existingSessionColumns))

        private class ProxyState(existingSessionColumns: List<String>) {
            val executedSql = mutableListOf<String>()
            val queriedSql = mutableListOf<String>()
            val proxy: SupportSQLiteDatabase = Proxy.newProxyInstance(
                SupportSQLiteDatabase::class.java.classLoader,
                arrayOf(SupportSQLiteDatabase::class.java)
            ) { _, method, args ->
                when (method.name) {
                    "execSQL" -> {
                        val sql = args?.firstOrNull() as? String
                        if (sql != null) executedSql.add(sql)
                        Unit
                    }
                    "query" -> {
                        val sql = when (val first = args?.firstOrNull()) {
                            is String -> first
                            is SupportSQLiteQuery -> first.sql
                            else -> ""
                        }
                        if (sql.isNotEmpty()) queriedSql.add(sql)
                        PragmaTableInfoCursor(existingSessionColumns)
                    }
                    "isOpen", "isDatabaseIntegrityOk" -> true
                    "inTransaction", "isReadOnly", "isDbLockedByCurrentThread", "isWriteAheadLoggingEnabled" -> false
                    "getVersion" -> 5
                    "getPageSize" -> 4096L
                    "getMaximumSize" -> 0L
                    "getPath" -> ":memory:"
                    else -> when (method.returnType) {
                        java.lang.Boolean.TYPE -> false
                        java.lang.Integer.TYPE -> 0
                        java.lang.Long.TYPE -> 0L
                        else -> Unit
                    }
                }
            } as SupportSQLiteDatabase
        }
    }

    private class PragmaTableInfoCursor(private val columnNames: List<String>) : Cursor {
        private var pos = -1
        private var closed = false
        private val cols = arrayOf("cid", "name", "type", "notnull", "dflt_value", "pk")

        override fun getCount(): Int = columnNames.size
        override fun getPosition(): Int = pos
        override fun move(offset: Int): Boolean = moveToPosition(pos + offset)
        override fun moveToPosition(position: Int): Boolean {
            if (position < -1 || position > columnNames.size) return false
            pos = position
            return pos in columnNames.indices
        }
        override fun moveToFirst(): Boolean = moveToPosition(0)
        override fun moveToLast(): Boolean = moveToPosition(columnNames.lastIndex)
        override fun moveToNext(): Boolean = moveToPosition(pos + 1)
        override fun moveToPrevious(): Boolean = moveToPosition(pos - 1)
        override fun isFirst(): Boolean = pos == 0 && columnNames.isNotEmpty()
        override fun isLast(): Boolean = pos == columnNames.lastIndex && columnNames.isNotEmpty()
        override fun isBeforeFirst(): Boolean = pos < 0
        override fun isAfterLast(): Boolean = pos >= columnNames.size
        override fun getColumnIndex(columnName: String?): Int = cols.indexOf(columnName)
        override fun getColumnIndexOrThrow(columnName: String?): Int =
            getColumnIndex(columnName).also { if (it < 0) throw IllegalArgumentException(columnName) }
        override fun getColumnName(columnIndex: Int): String = cols[columnIndex]
        override fun getColumnNames(): Array<String> = cols
        override fun getColumnCount(): Int = cols.size
        override fun getBlob(columnIndex: Int): ByteArray = ByteArray(0)
        override fun getString(columnIndex: Int): String = if (columnIndex == 1) columnNames[pos] else ""
        override fun copyStringToBuffer(columnIndex: Int, buffer: CharArrayBuffer?) = Unit
        override fun getShort(columnIndex: Int): Short = 0
        override fun getInt(columnIndex: Int): Int = if (columnIndex == 0) pos else 0
        override fun getLong(columnIndex: Int): Long = pos.toLong()
        override fun getFloat(columnIndex: Int): Float = 0f
        override fun getDouble(columnIndex: Int): Double = 0.0
        override fun getType(columnIndex: Int): Int = Cursor.FIELD_TYPE_STRING
        override fun isNull(columnIndex: Int): Boolean = false
        @Deprecated("Deprecated in Java")
        override fun deactivate() = Unit
        @Deprecated("Deprecated in Java")
        override fun requery(): Boolean = true
        override fun isClosed(): Boolean = closed
        override fun close() { closed = true }
        override fun registerContentObserver(observer: ContentObserver?) = Unit
        override fun unregisterContentObserver(observer: ContentObserver?) = Unit
        override fun registerDataSetObserver(observer: DataSetObserver?) = Unit
        override fun unregisterDataSetObserver(observer: DataSetObserver?) = Unit
        override fun setNotificationUri(cr: android.content.ContentResolver?, uri: Uri?) = Unit
        override fun getNotificationUri(): Uri? = null
        override fun getWantsAllOnMoveCalls(): Boolean = false
        override fun setExtras(extras: Bundle?) = Unit
        override fun getExtras(): Bundle = Bundle.EMPTY
        override fun respond(extras: Bundle?): Bundle = Bundle.EMPTY
    }

    // -------------------------------------------------------------------------
    // Fake Repository for Wave 3 ViewModel Tests
    // -------------------------------------------------------------------------

    private class Wave3FakeRepository : AgyRepositoryContract {
        val serversFlow = MutableStateFlow<List<ServerProfile>>(emptyList())
        val projectsByServer = mutableMapOf<String, MutableStateFlow<List<ProjectSummary>>>()
        val sessionsByServer = mutableMapOf<String, MutableStateFlow<List<SessionSummary>>>()
        val syncTruncatedFlow = MutableSharedFlow<SyncTruncatedSignal>(extraBufferCapacity = 8)

        val fileSearchQueries = mutableListOf<String>()
        var nextFileSearchResult: CompletableDeferred<ProjectFileSearchResult>? = null
        var nextPromptResult: CompletableDeferred<Result<PromptResponse>>? = null
        val syncEventsCalls = mutableListOf<String>()
        val refreshActivityCalls = mutableListOf<String>()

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
        override val syncTruncatedSignals: Flow<SyncTruncatedSignal> = syncTruncatedFlow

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
        override suspend fun pairServerFromUri(rawUri: String): Result<ServerProfile> = Result.failure(UnsupportedOperationException())
        override suspend fun pairServerManual(name: String, baseUrl: String, token: String): Result<ServerProfile> = Result.failure(UnsupportedOperationException())
        override suspend fun removeServer(serverId: String) = Unit
        override suspend fun createSession(serverId: String, projectId: String?, sandbox: Boolean, title: String?): Result<SessionSummary> =
            Result.failure(UnsupportedOperationException())
        override suspend fun activateSession(serverId: String, sessionId: String): Result<SessionConfigOptions> =
            Result.success(SessionConfigOptions())
        override suspend fun openSubagentSession(serverId: String, parentSessionId: String, childSessionId: String, displayName: String, role: String): Result<SessionSummary> =
            Result.failure(UnsupportedOperationException())
        override suspend fun syncSessionEvents(serverId: String, sessionId: String): Result<Unit> {
            syncEventsCalls.add("$serverId::$sessionId")
            return Result.success(Unit)
        }
        override suspend fun refreshSessionActivity(serverId: String, sessionId: String): Result<SessionActivityResponse> {
            refreshActivityCalls.add("$serverId::$sessionId")
            return Result.success(SessionActivityResponse())
        }
        override suspend fun deleteSession(serverId: String, sessionId: String): Result<Unit> = Result.success(Unit)
        override suspend fun patchSessionMeta(serverId: String, sessionId: String, title: String?, pinned: Boolean?, archived: Boolean?): Result<SessionSummary> {
            val flow = sessionsByServer.getOrPut(serverId) { MutableStateFlow(emptyList()) }
            val existing = flow.value.firstOrNull { it.sessionId == sessionId } ?: SessionSummary(sessionId = sessionId)
            val updated = existing.copy(
                title = title ?: existing.title,
                pinned = pinned ?: existing.pinned,
                pinnedAt = if (pinned == true) "2026-12-11T05:00:00Z" else if (pinned == false) "" else existing.pinnedAt,
                archived = archived ?: existing.archived,
                archivedAt = if (archived == true) "2026-12-11T05:00:00Z" else if (archived == false) "" else existing.archivedAt
            )
            flow.value = flow.value.map { if (it.sessionId == sessionId) updated else it }
            return Result.success(updated)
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
        override suspend fun sendPrompt(serverId: String, sessionId: String, text: String, attachmentIds: List<String>, mode: String, attachments: List<AttachmentSummary>): Result<PromptResponse> {
            val deferred = nextPromptResult
            if (deferred != null) {
                nextPromptResult = null
                return deferred.await()
            }
            return Result.success(PromptResponse())
        }
        override suspend fun cancelQueuedPrompt(serverId: String, sessionId: String, queueId: String): Result<Unit> = Result.success(Unit)
        override suspend fun sendQueuedPromptNow(serverId: String, sessionId: String, queueId: String): Result<PromptResponse> = Result.success(PromptResponse())
        override suspend fun cancelTurn(serverId: String, sessionId: String, clearQueue: Boolean?, dispatchQueued: Boolean?): Result<CancelSessionResponse> = Result.success(CancelSessionResponse())
        override suspend fun rewindSession(serverId: String, sessionId: String, targetSeq: Long, editText: String?, attachmentIds: List<String>): Result<RewindSessionResponse> = Result.success(RewindSessionResponse())
        override suspend fun forkSession(serverId: String, sessionId: String, upToSeq: Long?, title: String?, branchLabel: String?, initialPrompt: String?): Result<ForkSessionResponse> = Result.failure(UnsupportedOperationException())
        override suspend fun listSessionBranches(serverId: String, sessionId: String): Result<SessionBranchesResponse> = Result.success(SessionBranchesResponse())
        override suspend fun askSessionBtw(serverId: String, sessionId: String, question: String): Result<BtwResponse> = Result.success(BtwResponse())
        override suspend fun respondPermission(serverId: String, reqId: String, optionId: String, source: String): Result<RespondPermissionResponse> = Result.success(RespondPermissionResponse(reqId = reqId))
        override suspend fun fetchProjectTree(serverId: String, projectId: String, path: String): Result<FileTreeResponse> = Result.success(FileTreeResponse())
        override suspend fun searchProjectFiles(serverId: String, projectId: String, query: String, limit: Int): Result<ProjectFileSearchResult> {
            fileSearchQueries.add(query)
            val deferred = nextFileSearchResult
            if (deferred != null) {
                nextFileSearchResult = null
                return Result.success(deferred.await())
            }
            return Result.success(ProjectFileSearchResult(emptyList()))
        }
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
