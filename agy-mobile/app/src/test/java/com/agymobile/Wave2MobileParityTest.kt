package com.agymobile

import android.content.SharedPreferences
import android.net.Uri
import com.agymobile.data.local.PromptSnippet
import com.agymobile.data.local.PromptSnippetContext
import com.agymobile.data.local.PromptSnippetHelper
import com.agymobile.data.local.SessionExportFormatter
import com.agymobile.data.local.SharedPrefsPromptSnippetStore
import com.agymobile.data.remote.BridgeRestClient
import com.agymobile.data.repository.AgyRepository
import com.agymobile.data.repository.AgyRepositoryContract
import com.agymobile.model.AddMcpServerRequest
import com.agymobile.model.AgentActivity
import com.agymobile.model.AgentListResponse
import com.agymobile.model.AgyJson
import com.agymobile.model.AttachmentPreviewState
import com.agymobile.model.AttachmentSummary
import com.agymobile.model.AttachmentUploadResult
import com.agymobile.model.BridgeOptionalResult
import com.agymobile.model.BtwResponse
import com.agymobile.model.CancelSessionResponse
import com.agymobile.model.ChatItem
import com.agymobile.model.ConnectionState
import com.agymobile.model.CreateProjectRequest
import com.agymobile.model.CreateProjectResponse
import com.agymobile.model.DeleteProjectResponse
import com.agymobile.model.DiffLine
import com.agymobile.model.DiffLineType
import com.agymobile.model.DrawerSortMode
import com.agymobile.model.FileContentResponse
import com.agymobile.model.FileTreeResponse
import com.agymobile.model.ForkSessionResponse
import com.agymobile.model.GitDiffResponse
import com.agymobile.model.GitLogResponse
import com.agymobile.model.GitStatusResponse
import com.agymobile.model.MarkSessionReadResponse
import com.agymobile.model.McpListResponse
import com.agymobile.model.PairingInfoResponse
import com.agymobile.model.PairingRotateResponse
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
import com.agymobile.model.SessionAttentionState
import com.agymobile.model.SlashCommandItem
import com.agymobile.model.SystemPermissionsStatus
import com.agymobile.model.ThemeMode
import com.agymobile.model.UpdateProxyRequest
import com.agymobile.model.WorktreeInfo
import com.agymobile.model.groupRegularDrawerSessions
import com.agymobile.state.AgyMainViewModel
import com.agymobile.state.AgyUiState
import com.agymobile.state.PROJECT_FILTER_NONE
import com.agymobile.ui.components.ChatTimelineEntry
import com.agymobile.ui.components.FileLinkResolver
import com.agymobile.ui.components.TranscriptFindHelper
import com.agymobile.ui.components.WordDiff
import com.agymobile.ui.screens.resolveComposerSlashPopoverState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class Wave2MobileParityTest {

    // -------------------------------------------------------------------------
    // 1. WordDiff: inline spans, 400-char / 120-token bypass, 256-entry LRU cache
    // -------------------------------------------------------------------------

    @Test
    fun `WordDiff highlights changed tokens on paired lines and pairs diff blocks`() {
        WordDiff.clearCacheForTests()
        val diff = WordDiff.computeWordDiff(
            oldLine = "val status = fetchUser(id)",
            newLine = "val result = fetchAccount(id)"
        )
        assertFalse(diff.degraded)
        assertEquals("val status = fetchUser(id)", diff.left.joinToString("") { it.text })
        assertEquals("val result = fetchAccount(id)", diff.right.joinToString("") { it.text })
        assertTrue(diff.left.any { it.changed && it.text.contains("status") })
        assertTrue(diff.right.any { it.changed && it.text.contains("result") })
        assertTrue(diff.left.any { !it.changed && it.text.contains("val ") })

        val lines = listOf(
            DiffLine(DiffLineType.CONTEXT, 1, 1, "fun main() {"),
            DiffLine(DiffLineType.DELETE, 2, null, "    val oldVal = 1"),
            DiffLine(DiffLineType.ADD, null, 2, "    val newVal = 2"),
            DiffLine(DiffLineType.CONTEXT, 3, 3, "}")
        )
        val blockDiffs = WordDiff.computeLineBlockWordDiffs(lines)
        assertEquals(setOf(1, 2), blockDiffs.keys)
        assertTrue(blockDiffs[1]!!.any { it.changed && it.text.contains("oldVal") })
        assertTrue(blockDiffs[2]!!.any { it.changed && it.text.contains("newVal") })
    }

    @Test
    fun `WordDiff bypasses lines over 400 chars or 120 tokens and bounds LRU cache to 256`() {
        WordDiff.clearCacheForTests()

        val longOld = "a".repeat(401)
        val longNew = "b".repeat(401)
        val charBypass = WordDiff.computeWordDiff(longOld, longNew)
        assertTrue(charBypass.degraded)
        assertTrue(charBypass.left.none { it.changed })
        assertTrue(charBypass.right.none { it.changed })

        // 130 single-char tokens separated by single spaces => 259 chars (<=400) but >120 tokens
        val manyTokOld = (1..70).joinToString(" ") { "a" }
        val manyTokNew = (1..70).joinToString(" ") { "b" }
        assertTrue(manyTokOld.length <= WordDiff.DEFAULT_MAX_CHARS)
        val tokBypass = WordDiff.computeWordDiff(manyTokOld, manyTokNew)
        assertTrue(tokBypass.degraded)

        WordDiff.clearCacheForTests()
        val first = WordDiff.computeWordDiff("alpha one", "alpha two")
        val second = WordDiff.computeWordDiff("alpha one", "alpha two")
        assertSame(first, second)

        for (i in 0 until 300) {
            WordDiff.computeWordDiff("line old $i", "line new $i")
        }
        assertEquals(256, WordDiff.cacheSizeForTests())
    }

    @Test
    fun `WordDiff oversized pairs never populate or evict bounded cached entries`() {
        WordDiff.clearCacheForTests()
        val cached = WordDiff.computeWordDiff("keep old", "keep new")
        repeat(255) { WordDiff.computeWordDiff("old $it", "new $it") }
        assertEquals(256, WordDiff.cacheSizeForTests())

        repeat(300) {
            val huge = "x".repeat(WordDiff.DEFAULT_MAX_CHARS + 1) + it
            val result = WordDiff.computeWordDiff(huge, "$huge changed")
            assertTrue(result.degraded)
            assertTrue(result.left.isEmpty())
            assertTrue(result.right.isEmpty())
        }
        val huge = "x".repeat(WordDiff.DEFAULT_MAX_CHARS + 1)
        assertTrue(WordDiff.computeWordDiff(huge, huge).degraded)
        assertTrue(WordDiff.computeWordDiff("", huge).degraded)
        assertEquals(256, WordDiff.cacheSizeForTests())
        assertSame(cached, WordDiff.computeWordDiff("keep old", "keep new"))
        WordDiff.clearCacheForTests()
    }

    // -------------------------------------------------------------------------
    // 2. SharedPrefsPromptSnippetStore CRUD, trigger search & placeholder expansion
    // -------------------------------------------------------------------------

    @Test
    fun `SharedPrefsPromptSnippetStore persists CRUD and never overrides dynamic ACP commands`() {
        val prefs = InMemoryPrefs()
        val store = SharedPrefsPromptSnippetStore(prefs)

        val initial = store.loadAll()
        assertTrue(initial.isNotEmpty())
        assertTrue(initial.any { it.trigger == "review-diff" })

        val added = PromptSnippetHelper.upsert(
            existing = initial,
            trigger = "/My Custom_Test!",
            title = "自定义检查",
            body = "检查 {{project}} 分支 {{branch}} 目录 {{cwd}} 日期 {{date}}"
        )
        assertTrue(added.any { it.trigger == "my-custom_test" })

        val saved = store.saveAll(added)
        assertTrue(prefs.contains(SharedPrefsPromptSnippetStore.KEY_SNIPPETS))
        val reloaded = store.loadAll()
        assertEquals(saved.map { it.trigger }, reloaded.map { it.trigger })

        // Duplicate trigger & reserved trigger rejected
        assertTrue(runCatching {
            PromptSnippetHelper.upsert(existing = reloaded, trigger = "my-custom_test", title = "重复", body = "x")
        }.isFailure)
        assertTrue(runCatching {
            PromptSnippetHelper.upsert(existing = reloaded, trigger = "logout", title = "保留", body = "x")
        }.isFailure)

        // Edit existing snippet by id
        val target = reloaded.first { it.trigger == "my-custom_test" }
        val edited = PromptSnippetHelper.upsert(
            existing = reloaded,
            id = target.id,
            trigger = "my-check",
            title = "已更新检查",
            body = "新正文 {{project}}"
        )
        assertTrue(edited.any { it.id == target.id && it.trigger == "my-check" })

        // Delete snippet
        val afterDelete = PromptSnippetHelper.delete(edited, target.id)
        assertTrue(afterDelete.none { it.id == target.id })

        // Single-pass placeholder expansion (must not re-expand substituted placeholders)
        val expanded = PromptSnippetHelper.expandSnippet(
            body = "proj={{project}} branch={{branch}} cwd={{cwd}} date={{date}}",
            context = PromptSnippetContext(
                branch = "dev",
                project = "{{branch}}-app",
                cwd = "/repo",
                date = "2026-12-11"
            )
        )
        assertEquals("proj={{branch}}-app branch=dev cwd=/repo date=2026-12-11", expanded)

        // Slash popover integration: dynamic ACP commands take precedence over snippets
        val dynamicCmds = listOf(
            SlashCommandItem(name = "review-diff", description = "server dynamic cmd")
        )
        val popover = resolveComposerSlashPopoverState(
            availableCommands = dynamicCmds,
            draftText = "/review",
            canCompose = true,
            hasSession = true,
            dismissedForText = null,
            snippets = initial + PromptSnippet(
                id = "custom_rev",
                trigger = "review-api",
                title = "API 审查",
                body = "check api"
            )
        )
        assertTrue(popover.isVisible)
        assertEquals(listOf("review-diff"), popover.commands.map { it.bareName })
        assertEquals(listOf("review-api"), popover.snippets.map { it.trigger })
    }

    // -------------------------------------------------------------------------
    // 3. Drawer collapsible grouping, auto-unfold, 待处理 filter & activity/recent sort
    // -------------------------------------------------------------------------

    @Test
    fun `Drawer groups collapse per project, auto-unfold on search or attention, and sort by activity vs recent`() {
        val projects = listOf(
            ProjectSummary(id = "p1", name = "Alpha"),
            ProjectSummary(id = "p2", name = "Beta")
        )
        val projectsById = projects.associateBy { it.id }

        val idleNew = SessionSummary(
            sessionId = "s_idle_new",
            projectId = "p1",
            title = "Idle New",
            status = "idle",
            updatedAt = "2026-12-11T12:00:00Z"
        )
        val unreadOlder = SessionSummary(
            sessionId = "s_unread",
            projectId = "p1",
            title = "Unread Older",
            status = "idle",
            hasUnread = true,
            latestSeq = 12L,
            lastReadSeq = 5L,
            attentionState = "unread_done",
            updatedAt = "2026-12-11T10:00:00Z"
        )
        val errorProjectless = SessionSummary(
            sessionId = "s_err",
            projectId = "",
            title = "Projectless Error",
            status = "error",
            attentionState = "error",
            updatedAt = "2026-12-11T09:00:00Z"
        )
        val runningBeta = SessionSummary(
            sessionId = "s_run",
            projectId = "p2",
            title = "Running Beta",
            status = "running",
            attentionState = "running",
            updatedAt = "2026-12-11T08:00:00Z"
        )

        val allSessions = listOf(idleNew, unreadOlder, errorProjectless, runningBeta)

        // Activity sort prioritizes error > running > unread > idle
        val activityState = AgyUiState(
            projects = projects,
            sessions = allSessions,
            drawerSortMode = DrawerSortMode.ACTIVITY
        )
        assertEquals(
            listOf("s_err", "s_run", "s_unread", "s_idle_new"),
            activityState.filteredSessions.map { it.sessionId }
        )

        // Recent sort prioritizes updatedAt descending regardless of attention state
        val recentState = activityState.copy(drawerSortMode = DrawerSortMode.RECENT)
        assertEquals(
            listOf("s_idle_new", "s_unread", "s_err", "s_run"),
            recentState.filteredSessions.map { it.sessionId }
        )

        // 待处理 filter keeps only permission_pending, error, unread_done
        val attentionState = activityState.copy(drawerAttentionOnly = true)
        assertEquals(
            listOf("s_err", "s_unread"),
            attentionState.filteredSessions.map { it.sessionId }
        )
        assertEquals(2, activityState.attentionCountInScope)
        assertEquals(1, activityState.unreadCountInScope)

        // Collapsible groups + highest-priority attention dot + auto-unfold
        val foldedGroups = groupRegularDrawerSessions(
            regularSessions = activityState.filteredSessions,
            projectsById = projectsById,
            collapsedProjectKeys = setOf("p1", PROJECT_FILTER_NONE),
            autoExpand = false,
            projectlessKey = PROJECT_FILTER_NONE
        )
        val p1Group = foldedGroups.first { it.groupKey == "p1" }
        val noneGroup = foldedGroups.first { it.groupKey == PROJECT_FILTER_NONE }
        assertTrue(p1Group.isCollapsed)
        assertEquals(SessionAttentionState.UNREAD_DONE, p1Group.highestAttention)
        assertEquals("无项目", noneGroup.title)
        assertTrue(noneGroup.isCollapsed)
        assertEquals(SessionAttentionState.ERROR, noneGroup.highestAttention)

        val autoUnfolded = groupRegularDrawerSessions(
            regularSessions = activityState.filteredSessions,
            projectsById = projectsById,
            collapsedProjectKeys = setOf("p1", PROJECT_FILTER_NONE),
            autoExpand = true,
            projectlessKey = PROJECT_FILTER_NONE
        )
        assertTrue(autoUnfolded.none { it.isCollapsed })
    }

    // -------------------------------------------------------------------------
    // 4. TranscriptFindHelper case-insensitive scan & index cycling
    // -------------------------------------------------------------------------

    @Test
    fun `TranscriptFindHelper scans singles and operation groups case-insensitively and wraps index`() {
        val entries = listOf(
            ChatTimelineEntry.Single(ChatItem.UserMessage(id = "u1", seq = 1, timestamp = "", text = "Fix TokenVault bug")),
            ChatTimelineEntry.OperationGroup(
                groupId = "g1",
                items = listOf(
                    ChatItem.ToolCallCard(
                        id = "tc1",
                        seq = 2,
                        timestamp = "",
                        toolCallId = "t1",
                        title = "Read TokenVault.kt",
                        toolName = "read_file",
                        output = "secret key retry"
                    )
                ),
                isActive = false
            ),
            ChatTimelineEntry.Single(ChatItem.AgentMessage(id = "a1", seq = 3, timestamp = "", text = "Patched successfully"))
        )

        val matches = TranscriptFindHelper.findMatchingEntryIndices(entries, "tokenvault")
        assertEquals(listOf(0, 1), matches)
        assertTrue(TranscriptFindHelper.findMatchingEntryIndices(entries, "nonexistent").isEmpty())

        assertEquals(1, TranscriptFindHelper.stepMatchIndex(0, 2, +1))
        assertEquals(0, TranscriptFindHelper.stepMatchIndex(1, 2, +1))
        assertEquals(1, TranscriptFindHelper.stepMatchIndex(0, 2, -1))
        assertEquals(-1, TranscriptFindHelper.stepMatchIndex(0, 0, +1))
    }

    // -------------------------------------------------------------------------
    // 5. ThemeMode & DrawerSortMode persistence mapping
    // -------------------------------------------------------------------------

    @Test
    fun `ThemeMode and DrawerSortMode map storage strings cleanly and ViewModel persists theme`() = runTest {
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromStorage(null))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromStorage("unknown"))
        assertEquals(ThemeMode.LIGHT, ThemeMode.fromStorage("light"))
        assertEquals(ThemeMode.DARK, ThemeMode.fromStorage("DARK"))
        assertEquals(DrawerSortMode.ACTIVITY, DrawerSortMode.fromStorage(null))
        assertEquals(DrawerSortMode.RECENT, DrawerSortMode.fromStorage("recent"))

        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = Wave2FakeRepository()
            val vm = AgyMainViewModel(repo, draftStore = null, draftIoDispatcher = dispatcher)
            advanceUntilIdle()
            vm.setThemeMode(ThemeMode.DARK)
            assertEquals(ThemeMode.DARK, vm.uiState.value.themeMode)
            assertEquals(ThemeMode.DARK, repo.themeModeFlow.value)
        } finally {
            Dispatchers.resetMain()
        }
    }

    // -------------------------------------------------------------------------
    // 6. Read-cursor debounce, deduplication, 404/501 silence & monotonic merge
    // -------------------------------------------------------------------------

    @Test
    fun `Read cursor debounces, deduplicates seq, ignores 404 or 501, and merges monotonically`() = runTest {
        // Monotonic merge (MOB-D03): stale GET /sessions cannot resurrect cleared unread badge
        val cleared = MarkSessionReadResponse(
            sessionId = "s1",
            lastReadSeq = 20L,
            latestSeq = 20L,
            hasUnread = false,
            attentionState = "idle"
        )
        val staleRefresh = MarkSessionReadResponse(
            sessionId = "s1",
            lastReadSeq = 5L,
            latestSeq = 18L,
            hasUnread = true,
            attentionState = "unread_done"
        )
        val mergedStale = AgyRepository.mergeSessionReadCursor(cleared, staleRefresh)
        assertFalse(mergedStale.hasUnread)
        assertEquals(20L, mergedStale.lastReadSeq)
        assertEquals("idle", mergedStale.attentionState)

        // Newer turn arriving after read cursor re-enables unread
        val newerTurn = MarkSessionReadResponse(
            sessionId = "s1",
            lastReadSeq = 20L,
            latestSeq = 25L,
            hasUnread = true,
            attentionState = "unread_done"
        )
        val mergedNewer = AgyRepository.mergeSessionReadCursor(cleared, newerTurn)
        assertTrue(mergedNewer.hasUnread)
        assertEquals(25L, mergedNewer.latestSeq)
        assertEquals("unread_done", mergedNewer.attentionState)

        // Incoming WS session.read clears unread live
        val wsReadClear = AgyRepository.mergeSessionReadCursor(
            mergedNewer,
            MarkSessionReadResponse(
                sessionId = "s1",
                lastReadSeq = 25L,
                latestSeq = 25L,
                hasUnread = false,
                attentionState = "idle"
            )
        )
        assertFalse(wsReadClear.hasUnread)
        assertEquals("idle", wsReadClear.attentionState)

        // ViewModel debounced + deduplicated markSessionRead + silent 404/501 handling
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = Wave2FakeRepository()
            val srv = ServerProfile(id = "srv1", name = "Dev", baseUrl = "http://100.64.0.1:8787", isOnline = true)
            val alreadyReadSession = SessionSummary(
                sessionId = "s0",
                title = "Read",
                status = "idle",
                latestSeq = 5L,
                lastReadSeq = 5L,
                hasUnread = false,
                attentionState = "idle"
            )
            val unreadSession = SessionSummary(
                sessionId = "s1",
                title = "Unread",
                status = "idle",
                latestSeq = 15L,
                lastReadSeq = 4L,
                hasUnread = true,
                attentionState = "unread_done"
            )
            repo.serversFlow.value = listOf(srv)
            repo.sessionsByServer["srv1"] = MutableStateFlow(listOf(alreadyReadSession, unreadSession))

            val vm = AgyMainViewModel(repo, draftStore = null, draftIoDispatcher = dispatcher)
            advanceUntilIdle()
            assertEquals("s0", vm.uiState.value.activeSessionId)
            assertEquals(0, repo.markReadCalls.size)

            vm.selectSession("s1")
            runCurrent()
            // Still inside 400ms debounce window
            advanceTimeBy(200L)
            assertEquals(0, repo.markReadCalls.size)

            advanceTimeBy(250L)
            advanceUntilIdle()
            assertEquals(1, repo.markReadCalls.size)
            assertEquals(Triple("srv1", "s1", 15L), repo.markReadCalls.first())

            // Calling again with same seq is deduplicated
            vm.scheduleMarkSessionReadIfNeeded("srv1", unreadSession)
            advanceUntilIdle()
            assertEquals(1, repo.markReadCalls.size)

            // Unsupported 404/501 caches server so subsequent opens stay silent
            repo.markReadReturnUnsupported = true
            val unread2 = unreadSession.copy(sessionId = "s2", latestSeq = 30L)
            repo.sessionsByServer["srv1"]!!.value = listOf(alreadyReadSession, unreadSession, unread2)
            runCurrent()
            vm.selectSession("s2")
            advanceUntilIdle()
            assertEquals(2, repo.markReadCalls.size)
            assertNull(vm.uiState.value.snackbarMessage)

            val unread3 = unreadSession.copy(sessionId = "s3", latestSeq = 40L)
            repo.sessionsByServer["srv1"]!!.value = listOf(alreadyReadSession, unreadSession, unread2, unread3)
            runCurrent()
            vm.selectSession("s3")
            advanceUntilIdle()
            assertEquals(2, repo.markReadCalls.size)
        } finally {
            Dispatchers.resetMain()
        }
    }

    // -------------------------------------------------------------------------
    // 7. SessionExportFormatter local fallback (Markdown + JSON + .gemini strip)
    // -------------------------------------------------------------------------

    @Test
    fun `epoch reset clears ViewModel read dedup for a reused session ID`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = Wave2FakeRepository()
            repo.serversFlow.value = listOf(ServerProfile(
                id = "srv1", name = "Dev", baseUrl = "http://127.0.0.1:8787", isOnline = true
            ))
            val oldSession = SessionSummary(
                sessionId = "s1", title = "Reused", latestSeq = 500L, lastReadSeq = 0L,
                hasUnread = true, attentionState = "unread_done"
            )
            val sessions = MutableStateFlow(listOf(oldSession))
            repo.sessionsByServer["srv1"] = sessions
            val vm = AgyMainViewModel(repo, draftStore = null, draftIoDispatcher = dispatcher)
            advanceUntilIdle()
            assertEquals(listOf(Triple("srv1", "s1", 500L)), repo.markReadCalls)

            val restored = oldSession.copy(latestSeq = 10L)
            sessions.value = listOf(restored)
            advanceUntilIdle()
            assertEquals(1, repo.markReadCalls.size)

            repo.epochResetFlow.emit("srv1")
            advanceUntilIdle()
            assertEquals(Triple("srv1", "s1", 10L), repo.markReadCalls.last())
            assertEquals(2, repo.markReadCalls.size)
            vm.scheduleMarkSessionReadIfNeeded("srv1", restored)
            advanceUntilIdle()
            assertEquals(2, repo.markReadCalls.size)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `SessionExportFormatter formats Markdown and JSON fallback and strips forbidden gemini cwd`() {
        val session = SessionSummary(
            sessionId = "sess/unsafe..1",
            title = "Debug Session",
            cwd = "/Users/dev/.gemini/secret",
            model = "gemini-2.5-pro",
            mode = "code"
        )
        val items = listOf(
            ChatItem.UserMessage(id = "u1", seq = 1, timestamp = "2026-12-11T10:00:00Z", text = "Hello"),
            ChatItem.AgentMessage(id = "a1", seq = 2, timestamp = "2026-12-11T10:00:05Z", text = "World")
        )

        val md = SessionExportFormatter.formatLocalFallback("sess/unsafe..1", session, items, "markdown")
        assertEquals("markdown", md.format)
        assertTrue(md.filename.endsWith(".md"))
        assertFalse(md.filename.contains('/'))
        assertTrue(md.content.contains("# Debug Session"))
        assertTrue(md.content.contains("## User"))
        assertTrue(md.content.contains("Hello"))
        assertTrue(md.content.contains("## Assistant"))
        assertTrue(md.content.contains("World"))
        assertFalse(md.content.contains(".gemini"))

        val js = SessionExportFormatter.formatLocalFallback("sess/unsafe..1", session, items, "json")
        assertEquals("json", js.format)
        assertTrue(js.filename.endsWith(".json"))
        assertTrue(js.content.contains("\"kind\": \"user\""))
        assertTrue(js.content.contains("\"kind\": \"assistant\""))
        assertFalse(js.content.contains(".gemini"))
    }

    // -------------------------------------------------------------------------
    // 8. Project-add .gemini client validation (ToS Red Line #2)
    // -------------------------------------------------------------------------

    @Test
    fun `FileLinkResolver validateProjectRegistrationPath blocks all gemini path variants`() {
        assertNotNull(FileLinkResolver.validateProjectRegistrationPath(""))
        assertNotNull(FileLinkResolver.validateProjectRegistrationPath("~/.gemini"))
        assertNotNull(FileLinkResolver.validateProjectRegistrationPath("/home/user/.gemini/antigravity"))
        assertNotNull(FileLinkResolver.validateProjectRegistrationPath("""C:\Users\dev\.gemini."""))
        assertNotNull(FileLinkResolver.validateProjectRegistrationPath("C:\\Users\\dev\\.gemini :\$DATA"))
        assertNotNull(FileLinkResolver.validateProjectRegistrationPath("/tmp/%2egemini/sub"))

        assertNull(FileLinkResolver.validateProjectRegistrationPath("/home/dev/agy-mobile"))
        assertNull(FileLinkResolver.validateProjectRegistrationPath("""D:\workspace\my-repo"""))
    }

    // -------------------------------------------------------------------------
    // 9. Pairing / Rotate / Project CRUD DTOs & BridgeRestClient MockWebServer
    // -------------------------------------------------------------------------

    @Test
    fun `PairingInfo PairingRotate and Project CRUD DTOs match bridge projects_pairing go contract`() = runBlocking {
        val infoJson = """
            {
              "server_name": "dev-box",
              "url": "http://100.64.0.10:8787",
              "urls": ["http://100.64.0.10:8787", "http://192.168.1.10:8787"],
              "listen": "100.64.0.10:8787",
              "local_listen": "127.0.0.1:8787",
              "tailscale_ip": "100.64.0.10",
              "private_ip": "192.168.1.10"
            }
        """.trimIndent()
        val parsedInfo = AgyJson.decodeFromString(PairingInfoResponse.serializer(), infoJson)
        assertEquals("dev-box", parsedInfo.serverName)
        assertEquals("http://100.64.0.10:8787", parsedInfo.url)
        assertEquals(2, parsedInfo.urls.size)
        assertEquals("100.64.0.10", parsedInfo.tailscaleIp)

        val rotateJson = """
            {
              "raw_token": "agy_tok_fresh_12345",
              "sha256": "deadbeef",
              "pairing_uri": "agy://pair?url=http%3A%2F%2F100.64.0.10%3A8787&token=agy_tok_fresh_12345&name=dev-box",
              "url": "http://100.64.0.10:8787",
              "urls": ["http://100.64.0.10:8787"],
              "server_name": "dev-box"
            }
        """.trimIndent()
        val parsedRotate = AgyJson.decodeFromString(PairingRotateResponse.serializer(), rotateJson)
        assertEquals("agy_tok_fresh_12345", parsedRotate.rawToken)
        assertTrue(parsedRotate.pairingUri.startsWith("agy://pair?"))
        assertEquals("dev-box", parsedRotate.serverName)

        val createProjJson = """{"project":{"id":"p-new","name":"repo","path":"/home/dev/repo"}}"""
        val parsedCreate = AgyJson.decodeFromString(CreateProjectResponse.serializer(), createProjJson)
        assertEquals("p-new", parsedCreate.project.id)
        val parsedDelete = AgyJson.decodeFromString(DeleteProjectResponse.serializer(), """{"deleted":true,"id":"p-new"}""")
        assertTrue(parsedDelete.deleted)
        assertEquals("p-new", parsedDelete.id)

        val server = MockWebServer()
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val rest = BridgeRestClient()

            server.enqueue(MockResponse().setResponseCode(200).setBody(infoJson))
            val infoRes = rest.getPairingInfo(baseUrl, "tok")
            assertTrue(infoRes is BridgeOptionalResult.Success)
            assertEquals("/api/v1/pairing", server.takeRequest().path)

            server.enqueue(MockResponse().setResponseCode(200).setBody(rotateJson))
            val rotRes = rest.rotatePairingToken(baseUrl, "tok")
            assertTrue(rotRes is BridgeOptionalResult.Success)
            assertEquals("agy_tok_fresh_12345", (rotRes as BridgeOptionalResult.Success).data.rawToken)
            val rotReq = server.takeRequest()
            assertEquals("POST", rotReq.method)
            assertEquals("/api/v1/pairing/rotate", rotReq.path)

            server.enqueue(MockResponse().setResponseCode(201).setBody(createProjJson))
            val created = rest.createProject(
                baseUrl = baseUrl,
                token = "tok",
                request = CreateProjectRequest(path = "/home/dev/repo", name = "repo")
            )
            assertEquals("p-new", created.id)
            val createReq = server.takeRequest()
            assertEquals("POST", createReq.method)
            assertEquals("/api/v1/projects", createReq.path)

            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"deleted":true,"id":"p-new"}"""))
            rest.deleteProject(baseUrl, "tok", projectId = "p-new")
            val delReq = server.takeRequest()
            assertEquals("DELETE", delReq.method)
            assertEquals("/api/v1/projects/p-new", delReq.path)

            server.enqueue(MockResponse().setResponseCode(501).setBody("""{"error":{"code":"NOT_IMPLEMENTED","message":"unsupported"}}"""))
            assertTrue(rest.getPairingInfo(baseUrl, "tok") is BridgeOptionalResult.Unsupported)
        } finally {
            server.shutdown()
        }
    }

    // -------------------------------------------------------------------------
    // 10. ViewModel Worktree session binding & Prompt Queue edit-in-composer
    // -------------------------------------------------------------------------

    @Test
    fun `ViewModel forwards worktreePath on createSession and edits queued prompts back into composer`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = Wave2FakeRepository()
            val srv = ServerProfile(id = "srv1", name = "Dev", baseUrl = "http://100.64.0.1:8787", isOnline = true)
            val sess = SessionSummary(sessionId = "s1", projectId = "p1", title = "Main")
            repo.serversFlow.value = listOf(srv)
            repo.sessionsByServer["srv1"] = MutableStateFlow(listOf(sess))

            val vm = AgyMainViewModel(repo, draftStore = null, draftIoDispatcher = dispatcher)
            advanceUntilIdle()
            vm.selectSession("s1")
            advanceUntilIdle()

            // Edit queued prompt restores text into composerText after remote cancel
            val queued = QueuedPromptItem(queueId = "q-1", text = "Add tests", position = 1)
            vm.editQueuedPrompt(queued, resolvedComposerText = "Existing draft\n\nAdd tests")
            advanceUntilIdle()
            assertEquals(listOf("q-1"), repo.cancelledQueueIds)
            assertEquals("Existing draft\n\nAdd tests", vm.uiState.value.composerText)

            // Secondary worktree forwards worktreePath; main worktree forwards null
            val secWt = WorktreeInfo(path = "/repo/.worktrees/feat-x", branch = "feat-x", isMain = false, slug = "feat-x")
            vm.startNewSessionInWorktree("p1", secWt)
            advanceUntilIdle()
            assertEquals("/repo/.worktrees/feat-x", repo.createdSessionWorktrees.last())

            val mainWt = WorktreeInfo(path = "/repo", branch = "main", isMain = true, slug = "repo")
            vm.startNewSessionInWorktree("p1", mainWt)
            advanceUntilIdle()
            assertNull(repo.createdSessionWorktrees.last())
        } finally {
            Dispatchers.resetMain()
        }
    }

    private class InMemoryPrefs : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            @Suppress("UNCHECKED_CAST") (data[key] as? MutableSet<String> ?: defValues)
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private val removals = linkedSetOf<String>()
            private var clearAll = false
            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) { if (value == null) removals.add(key) else pending[key] = value }
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) { if (values == null) removals.add(key) else pending[key] = LinkedHashSet(values) }
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?): SharedPreferences.Editor = apply { if (key != null) { removals.add(key); pending.remove(key) } }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true; pending.clear(); removals.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                data.putAll(pending)
            }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    private class Wave2FakeRepository : AgyRepositoryContract {
        val serversFlow = MutableStateFlow<List<ServerProfile>>(emptyList())
        val epochResetFlow = MutableSharedFlow<String>(extraBufferCapacity = 16)
        val projectsByServer = mutableMapOf<String, MutableStateFlow<List<ProjectSummary>>>()
        val sessionsByServer = mutableMapOf<String, MutableStateFlow<List<SessionSummary>>>()
        val themeModeFlow = MutableStateFlow(ThemeMode.SYSTEM)
        val markReadCalls = mutableListOf<Triple<String, String, Long?>>()
        var markReadReturnUnsupported = false
        val cancelledQueueIds = mutableListOf<String>()
        val createdSessionWorktrees = mutableListOf<String?>()

        override val servers: Flow<List<ServerProfile>> = serversFlow
        override val epochResetSignals: Flow<String> = epochResetFlow
        override val connectionStates: StateFlow<Map<String, ConnectionState>> = MutableStateFlow(emptyMap())
        override val authBanners: StateFlow<Map<String, String?>> = MutableStateFlow(emptyMap())
        override val allPendingPermissions: StateFlow<List<PendingPermission>> = MutableStateFlow(emptyList())
        override val globalRunningCount: StateFlow<Int> = MutableStateFlow(0)
        override val hideLowRiskOnLockscreen: StateFlow<Boolean> = MutableStateFlow(true)
        override val proxyStatuses: StateFlow<Map<String, ProxyStatus?>> = MutableStateFlow(emptyMap())
        override val serverPlatforms: StateFlow<Map<String, String>> = MutableStateFlow(emptyMap())
        override val lastConnectedServerId: StateFlow<String?> = MutableStateFlow(null)
        override val recentSessionConfigs: StateFlow<Map<String, RecentSessionConfig>> = MutableStateFlow(emptyMap())
        override val themeMode: StateFlow<ThemeMode> = themeModeFlow.asStateFlow()

        override fun setThemeMode(mode: ThemeMode) {
            themeModeFlow.value = mode
        }

        override suspend fun markSessionRead(
            serverId: String,
            sessionId: String,
            seq: Long?
        ): Result<BridgeOptionalResult<MarkSessionReadResponse>> {
            markReadCalls.add(Triple(serverId, sessionId, seq))
            return if (markReadReturnUnsupported) {
                Result.success(BridgeOptionalResult.Unsupported(404))
            } else {
                Result.success(
                    BridgeOptionalResult.Success(
                        MarkSessionReadResponse(
                            sessionId = sessionId,
                            lastReadSeq = seq ?: 0L,
                            latestSeq = seq ?: 0L,
                            hasUnread = false,
                            attentionState = "idle"
                        )
                    )
                )
            }
        }

        override suspend fun createSession(
            serverId: String,
            projectId: String?,
            sandbox: Boolean,
            title: String?,
            worktreePath: String?
        ): Result<SessionSummary> {
            createdSessionWorktrees.add(worktreePath)
            val created = SessionSummary(
                sessionId = "s_wt_${createdSessionWorktrees.size}",
                projectId = projectId.orEmpty(),
                title = title.orEmpty(),
                worktreePath = worktreePath.orEmpty()
            )
            return Result.success(created)
        }

        override suspend fun createSession(
            serverId: String,
            projectId: String?,
            sandbox: Boolean,
            title: String?
        ): Result<SessionSummary> = createSession(serverId, projectId, sandbox, title, null)

        override suspend fun cancelQueuedPrompt(serverId: String, sessionId: String, queueId: String): Result<Unit> {
            cancelledQueueIds.add(queueId)
            return Result.success(Unit)
        }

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
