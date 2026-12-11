package com.agymobile

import android.content.SharedPreferences
import android.net.Uri
import androidx.compose.ui.graphics.Color
import com.agymobile.data.local.CachedEventEntity
import com.agymobile.data.local.SharedPrefsComposerDraftStore
import com.agymobile.data.remote.BridgeRestClient
import com.agymobile.data.remote.BridgeWebSocketClient
import com.agymobile.data.remote.ExponentialBackoffPolicy
import com.agymobile.data.remote.NetworkStateTracker
import com.agymobile.data.remote.PairingUriParser
import com.agymobile.data.repository.AgyRepository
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
import com.agymobile.model.ConfigOption
import com.agymobile.model.ConfigOptionChoice
import com.agymobile.model.ConnectionState
import com.agymobile.model.CreateSessionRequest
import com.agymobile.model.CreateWorktreeRequest
import com.agymobile.model.FileContentResponse
import com.agymobile.model.FileMentionMatcher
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
import com.agymobile.model.ServerInfo
import com.agymobile.model.ServerProfile
import com.agymobile.model.SessionActivityResponse
import com.agymobile.model.SessionBranchesResponse
import com.agymobile.model.SessionConfigOptions
import com.agymobile.model.SessionSummary
import com.agymobile.model.SlashCommandItem
import com.agymobile.model.SystemPermissionsStatus
import com.agymobile.model.UpdateProxyRequest
import com.agymobile.model.VirtualMentionKind
import com.agymobile.service.NotificationHelper
import com.agymobile.service.PermissionActionReceiver
import com.agymobile.state.AgyMainViewModel
import com.agymobile.ui.components.NO_PROJECT_DISPLAY_LABEL
import com.agymobile.ui.components.SyntaxHighlighter
import com.agymobile.ui.components.resolveComposerModelSummary
import com.agymobile.ui.components.splitStreamingMarkdown
import com.agymobile.ui.theme.AgySemanticColors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class Wave1HardeningAndParityTest {

    // -------------------------------------------------------------------------
    // MOB-A02: Strict IPv6 ULA / link-local matching & public cleartext HTTP warning
    // -------------------------------------------------------------------------

    @Test
    fun `PairingUriParser rejects public fd and fc hostnames while accepting IPv6 ULA and link-local`() {
        assertFalse(PairingUriParser.isPrivateOrMeshHost("fcdn.example.com"))
        assertFalse(PairingUriParser.isPrivateOrMeshHost("fd.evil.com"))
        assertFalse(PairingUriParser.isPrivateOrMeshHost("fc00.evil.com"))
        assertFalse(PairingUriParser.isPrivateOrMeshHost("fe80.evil.com"))
        assertFalse(PairingUriParser.isPrivateOrMeshHost("fd12:evil.com"))
        assertFalse(PairingUriParser.isPrivateOrMeshHost("fd::1"))

        assertTrue(PairingUriParser.isPrivateOrMeshHost("fd12:3456::1"))
        assertTrue(PairingUriParser.isPrivateOrMeshHost("[fe80::1]"))
        assertTrue(PairingUriParser.isPrivateOrMeshHost("fc00::1"))
        assertTrue(PairingUriParser.isPrivateOrMeshHost("fe80::1%wlan0"))
        assertTrue(PairingUriParser.isPrivateOrMeshHost("::1"))
        assertTrue(PairingUriParser.isPrivateOrMeshHost("[FD00:abcd::42]"))

        assertTrue(PairingUriParser.isInsecurePublicHttpUrl("http://fcdn.example.com:8787"))
        assertTrue(PairingUriParser.isInsecurePublicHttpUrl("http://fd.evil.com"))
        assertTrue(PairingUriParser.isInsecurePublicHttpUrl("http://8.8.8.8:8787"))
        assertFalse(PairingUriParser.isInsecurePublicHttpUrl("https://fcdn.example.com:8787"))
        assertFalse(PairingUriParser.isInsecurePublicHttpUrl("http://100.64.0.10:8787"))
        assertFalse(PairingUriParser.isInsecurePublicHttpUrl("http://[fd12:3456::1]:8787"))
        assertFalse(PairingUriParser.isInsecurePublicHttpUrl("http://192.168.1.20:8787"))
    }

    // -------------------------------------------------------------------------
    // MOB-A04: NetworkStateTracker key normalization & spurious startup guard
    // -------------------------------------------------------------------------

    @Test
    fun `NetworkStateTracker suppresses initial avail-to-cap transition and resets cleanly`() {
        val tracker = NetworkStateTracker()

        assertEquals("net:42:vpn,wifi", NetworkStateTracker.normalizeKey(42L, listOf("wifi", "VPN", "wifi")))
        assertFalse(tracker.onAvailable(42L))
        assertEquals("net:42", tracker.currentKey())

        // Immediate capability callback on the same handle enriches key without triggering reconnect.
        assertFalse(tracker.onCapabilitiesChanged(42L, listOf("wifi")))
        assertEquals("net:42:wifi", tracker.currentKey())

        // Re-reporting same handle without diff or same transport set stays silent.
        assertFalse(tracker.onAvailable(42L))
        assertFalse(tracker.onCapabilitiesChanged(42L, listOf("WIFI")))

        // Adding VPN transport on same handle triggers reconnect; sorted order suppresses duplicates.
        assertTrue(tracker.onCapabilitiesChanged(42L, listOf("wifi", "vpn")))
        assertFalse(tracker.onCapabilitiesChanged(42L, listOf("vpn", "wifi")))

        // Switching to a different handle triggers once; its initial cap enrichment does not duplicate.
        assertTrue(tracker.onAvailable(99L))
        assertFalse(tracker.onCapabilitiesChanged(99L, listOf("cell")))

        // Stopping clears stored key so the next startup observation is treated as initial.
        tracker.reset()
        assertNull(tracker.currentKey())
        assertFalse(tracker.onAvailable(99L))
        assertFalse(tracker.onCapabilitiesChanged(99L, listOf("cell")))
    }

    // -------------------------------------------------------------------------
    // MOB-A10: ExponentialBackoffPolicy ±20% jitter bounds & WS close code 4401
    // -------------------------------------------------------------------------

    @Test
    fun `ExponentialBackoffPolicy applies bounded symmetric 20 percent jitter`() {
        val low = ExponentialBackoffPolicy(randomProvider = { 0.0 })
        val mid = ExponentialBackoffPolicy(randomProvider = { 0.5 })
        val high = ExponentialBackoffPolicy(randomProvider = { 1.0 })

        assertEquals(800L, low.nextDelayMs())
        assertEquals(1_600L, low.nextDelayMs())
        assertEquals(3_200L, low.nextDelayMs())
        assertEquals(6_400L, low.nextDelayMs())
        assertEquals(24_000L, low.nextDelayMs())

        assertEquals(1_000L, mid.nextDelayMs())
        assertEquals(2_000L, mid.nextDelayMs())
        assertEquals(4_000L, mid.nextDelayMs())
        assertEquals(8_000L, mid.nextDelayMs())
        assertEquals(30_000L, mid.nextDelayMs())

        assertEquals(1_200L, high.nextDelayMs())
        assertEquals(2_400L, high.nextDelayMs())
        assertEquals(4_800L, high.nextDelayMs())
        assertEquals(9_600L, high.nextDelayMs())
        assertEquals(36_000L, high.nextDelayMs())
    }

    @Test
    fun `BridgeWebSocketClient halts reconnect loop and fires callback on close code 4401`() = runBlocking {
        val server = MockWebServer()
        server.start()
        val rotated = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val httpClient = OkHttpClient.Builder().build()
        try {
            server.enqueue(
                MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.close(BridgeWebSocketClient.CLOSE_CODE_TOKEN_ROTATED, "token rotated")
                    }
                })
            )
            val client = BridgeWebSocketClient(
                serverId = "srv1",
                baseUrl = server.url("/").toString(),
                tokenProvider = { "rotated-token" },
                lastAckedSeqProvider = { 0L },
                scope = scope,
                baseHttpClient = httpClient,
                backoff = ExponentialBackoffPolicy(scheduleMs = listOf(20L), jitterFraction = 0.0),
                onTokenRotated = { rotated.complete(Unit) }
            )
            try {
                client.start()
                withTimeout(5_000L) { rotated.await() }
                assertEquals(ConnectionState.AUTH_ERROR, client.connectionState.value)
                assertEquals(1, server.requestCount)
                assertNotNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
                assertNull(server.takeRequest(150, TimeUnit.MILLISECONDS))
            } finally {
                client.stop()
            }
        } finally {
            httpClient.connectionPool.evictAll()
            httpClient.dispatcher.executorService.shutdown()
            scope.cancel()
            server.shutdown()
        }
    }

    // -------------------------------------------------------------------------
    // MOB-A01 & MOB-A11: db_epoch / seq regression reset & oversized payload guard
    // -------------------------------------------------------------------------

    @Test
    fun `AgyRepository detects db_epoch mismatch and lower remote latestSeq cleanly`() {
        assertTrue(
            AgyRepository.shouldResetSequenceCursor(
                storedEpoch = "epoch-a",
                observedEpoch = "epoch-b",
                localSeq = 10L,
                remoteLatestSeq = 20L
            )
        )
        assertFalse(
            AgyRepository.shouldResetSequenceCursor(
                storedEpoch = "epoch-a",
                observedEpoch = "epoch-a",
                localSeq = 10L,
                remoteLatestSeq = 20L
            )
        )
        assertTrue(
            AgyRepository.shouldResetSequenceCursor(
                storedEpoch = "",
                observedEpoch = "",
                localSeq = 42L,
                remoteLatestSeq = 5L
            )
        )
        assertFalse(
            AgyRepository.shouldResetSequenceCursor(
                storedEpoch = "epoch-a",
                observedEpoch = "epoch-a",
                localSeq = 42L,
                remoteLatestSeq = 0L
            )
        )
        assertFalse(
            AgyRepository.shouldResetSequenceCursor(
                storedEpoch = "epoch-a",
                observedEpoch = "",
                localSeq = 42L,
                remoteLatestSeq = null
            )
        )
    }

    @Test
    fun `CachedEventEntity replaces oversized payload JSON with valid truncated marker`() {
        val huge = buildJsonObject {
            put("text", "x".repeat(CachedEventEntity.MAX_CACHED_PAYLOAD_BYTES + 1024))
        }
        val encoded = CachedEventEntity.safeEncodePayload(huge)
        assertTrue(encoded.toByteArray(Charsets.UTF_8).size < 1024)
        val decoded = AgyJson.decodeFromString(JsonObject.serializer(), encoded)
        assertEquals(true, decoded["truncated"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("payload_exceeded_cache_limit", decoded["reason"]?.jsonPrimitive?.content)
    }

    // -------------------------------------------------------------------------
    // MOB-A05 & MOB-A12: /btw with attachment rejected, stale createSession guard,
    //                    openPermissionById preserves draft via openSession
    // -------------------------------------------------------------------------

    @Test
    fun `sendPrompt rejects slash btw when attachments are staged and restores text`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = Wave1FakeRepository()
            repo.serversFlow.value = listOf(ServerProfile(id = "s1", name = "One", baseUrl = "http://127.0.0.1:8787"))
            repo.sessionsByServer["s1"] = MutableStateFlow(listOf(SessionSummary(sessionId = "sess1", title = "Work")))

            val vm = AgyMainViewModel(repo, draftStore = null, draftIoDispatcher = dispatcher)
            advanceUntilIdle()

            vm.addStagedAttachment("content://img/1.png", "1.png", "image/png", 128L)
            vm.sendPrompt("/btw explain this image")
            advanceUntilIdle()

            assertEquals(0, repo.sendPromptCalls)
            assertEquals(0, repo.btwCalls)
            assertEquals("侧边提问 /btw 暂不支持附件", vm.uiState.value.snackbarMessage)
            assertEquals("/btw explain this image", vm.uiState.value.composerText)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `createSession ignores stale focus switch if activeServerId changed mid-request`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val gate = CompletableDeferred<SessionSummary>()
            val repo = Wave1FakeRepository()
            repo.pendingCreateSession = gate
            repo.serversFlow.value = listOf(
                ServerProfile(id = "srvA", name = "A", baseUrl = "http://10.0.0.1:8787"),
                ServerProfile(id = "srvB", name = "B", baseUrl = "http://10.0.0.2:8787")
            )
            repo.sessionsByServer["srvA"] = MutableStateFlow(listOf(SessionSummary(sessionId = "a1", title = "A1")))
            repo.sessionsByServer["srvB"] = MutableStateFlow(listOf(SessionSummary(sessionId = "b1", title = "B1")))

            val vm = AgyMainViewModel(repo, draftStore = null, draftIoDispatcher = dispatcher)
            advanceUntilIdle()
            assertEquals("srvA", vm.uiState.value.activeServerId)

            vm.createSession(title = "Late A2")
            runCurrent()

            vm.selectServer("srvB")
            advanceUntilIdle()
            assertEquals("srvB", vm.uiState.value.activeServerId)
            assertEquals("b1", vm.uiState.value.activeSessionId)

            gate.complete(SessionSummary(sessionId = "a2", title = "Late A2"))
            advanceUntilIdle()

            assertEquals("srvB", vm.uiState.value.activeServerId)
            assertEquals("b1", vm.uiState.value.activeSessionId)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `openPermissionById fallback navigates via openSession preserving unsent draft`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = Wave1FakeRepository()
            repo.serversFlow.value = listOf(ServerProfile(id = "srv1", name = "Box", baseUrl = "http://10.0.0.1:8787"))
            repo.sessionsByServer["srv1"] = MutableStateFlow(
                listOf(
                    SessionSummary(sessionId = "s1", title = "One"),
                    SessionSummary(sessionId = "s2", title = "Two")
                )
            )
            val vm = AgyMainViewModel(repo, draftStore = null, draftIoDispatcher = dispatcher)
            advanceUntilIdle()
            assertEquals("s1", vm.uiState.value.activeSessionId)

            vm.saveComposerDraft("srv1::s1", "unsent draft on s1")
            vm.openPermissionById(reqId = "expired-req", serverId = "srv1", sessionId = "s2")
            advanceUntilIdle()
            assertEquals("s2", vm.uiState.value.activeSessionId)

            vm.openSession(serverId = "srv1", sessionId = "s1")
            advanceUntilIdle()
            assertEquals("unsent draft on s1", vm.uiState.value.composerText)
        } finally {
            Dispatchers.resetMain()
        }
    }

    // -------------------------------------------------------------------------
    // MOB-B02: Streaming markdown prefix split & pure-JVM syntax highlight LRU
    // -------------------------------------------------------------------------

    @Test
    fun `splitStreamingMarkdown preserves completed prefix and keeps unclosed fence intact`() {
        val step1 = splitStreamingMarkdown("# Heading\n\nFirst paragraph.\n\nSecond ")
        val step2 = splitStreamingMarkdown("# Heading\n\nFirst paragraph.\n\nSecond paragraph streaming")
        assertEquals("# Heading\n\nFirst paragraph.\n\n", step1.stablePrefix)
        assertEquals(step1.stablePrefix, step2.stablePrefix)
        assertEquals("Second paragraph streaming", step2.activeTail)

        val unclosedFence = "Intro\n\n```kotlin\nval a = 1\n\nval b = 2"
        val fenceSplit = splitStreamingMarkdown(unclosedFence)
        assertEquals("Intro\n\n", fenceSplit.stablePrefix)
        assertEquals("```kotlin\nval a = 1\n\nval b = 2", fenceSplit.activeTail)

        val closedFence = "```kotlin\nval a = 1\n```\nAfter"
        val closedSplit = splitStreamingMarkdown(closedFence)
        assertEquals("```kotlin\nval a = 1\n```\n", closedSplit.stablePrefix)
        assertEquals("After", closedSplit.activeTail)
    }

    @Test
    fun `SyntaxHighlighter caches repeated inputs in pure-JVM LRU and skips huge blocks`() {
        SyntaxHighlighter.clearCacheForTest()
        val colors = testSemanticColors()
        val sample = "val answer = 42 // cached"

        val first = SyntaxHighlighter.highlight(sample, "kotlin", colors, Color.White)
        val second = SyntaxHighlighter.highlight(sample, "kotlin", colors, Color.White)
        assertSame(first, second)
        assertEquals(1, SyntaxHighlighter.cacheSizeForTest())
        assertTrue(first.spanStyles.isNotEmpty())

        val huge = "val x = 1\n".repeat(SyntaxHighlighter.MAX_SYNC_HIGHLIGHT_CHARS / 10 + 5)
        val plain = SyntaxHighlighter.highlight(huge, "kotlin", colors, Color.White)
        assertEquals(huge, plain.text)
        assertTrue(plain.spanStyles.isEmpty())
        assertEquals(1, SyntaxHighlighter.cacheSizeForTest())
    }

    // -------------------------------------------------------------------------
    // MOB-C01: SharedPrefsComposerDraftStore LRU persistence
    // -------------------------------------------------------------------------

    @Test
    fun `SharedPrefsComposerDraftStore enforces LRU eviction, reload, and prefix removal`() {
        val prefs = InMemoryPrefs()
        val store = SharedPrefsComposerDraftStore(prefs = prefs, maxEntries = 2)

        store.put("srv1::s1", "first")
        store.put("srv1::s2", "second")
        // Touch s1 so s2 becomes eldest.
        store.put("srv1::s1", "first-updated")
        store.put("srv2::s3", "third")
        store.flush()

        val reloaded = SharedPrefsComposerDraftStore(prefs = prefs, maxEntries = 2)
        assertEquals(
            mapOf("srv1::s1" to "first-updated", "srv2::s3" to "third"),
            reloaded.loadAll()
        )

        reloaded.removeByPrefix("srv1::")
        reloaded.flush()
        assertEquals(mapOf("srv2::s3" to "third"), SharedPrefsComposerDraftStore(prefs, maxEntries = 2).loadAll())

        reloaded.put("srv2::s3", "")
        reloaded.flush()
        assertTrue(SharedPrefsComposerDraftStore(prefs, maxEntries = 2).loadAll().isEmpty())
    }

    // -------------------------------------------------------------------------
    // MOB-C03: Virtual @diff / @staged mentions & .gemini diff filtering
    // -------------------------------------------------------------------------

    @Test
    fun `FileMentionMatcher exposes virtual diff mentions, strips gemini paths, and caps size`() {
        assertEquals(listOf(VirtualMentionKind.DIFF, VirtualMentionKind.STAGED), FileMentionMatcher.filterVirtualMentions(""))
        assertEquals(listOf(VirtualMentionKind.DIFF), FileMentionMatcher.filterVirtualMentions("dif"))
        assertEquals(listOf(VirtualMentionKind.STAGED), FileMentionMatcher.filterVirtualMentions("stg"))
        assertTrue(FileMentionMatcher.filterVirtualMentions("MainActivity").isEmpty())

        val mixedDiff = listOf(
            "diff --git a/src/App.kt b/src/App.kt",
            "--- a/src/App.kt",
            "+++ b/src/App.kt",
            "@@ -1 +1 @@",
            "+val ok = true",
            "diff --git a/.gemini/oauth_creds.json b/.gemini/oauth_creds.json",
            "--- a/.gemini/oauth_creds.json",
            "+++ b/.gemini/oauth_creds.json",
            "+secret-token-1",
            "diff --git a/sub/.GEMINI./config b/sub/.GEMINI./config",
            "+secret-token-2",
            "diff --git a/.gemini:\$DATA/leak b/.gemini:\$DATA/leak",
            "+secret-token-3"
        ).joinToString("\n")

        val filtered = FileMentionMatcher.filterGeminiFromUnifiedDiff(mixedDiff)
        assertEquals(3, filtered.filteredSectionCount)
        assertTrue(filtered.diff.contains("src/App.kt"))
        assertFalse(filtered.diff.contains("secret-token-1"))
        assertFalse(filtered.diff.contains("secret-token-2"))
        assertFalse(filtered.diff.contains("secret-token-3"))

        val longLines = (1..350).joinToString("\n") { "+line-$it" }
        val formatted = FileMentionMatcher.formatDiffContextBlock(VirtualMentionKind.STAGED, longLines)
        assertNotNull(formatted)
        assertTrue(formatted!!.truncated)
        assertEquals(50, formatted.omittedLines)
        assertTrue(formatted.block.startsWith("```diff staged\n"))
        assertTrue(formatted.block.contains("50 more lines"))

        val longSingleLine = "+" + "a".repeat(13_000)
        val charCapped = FileMentionMatcher.formatDiffContextBlock(VirtualMentionKind.DIFF, longSingleLine)
        assertNotNull(charCapped)
        assertTrue(charCapped!!.truncated)
        assertTrue(charCapped.omittedChars >= 1_000)
        assertTrue(charCapped.block.startsWith("```diff working-tree\n"))
    }

    // -------------------------------------------------------------------------
    // Wave 1 additive DTOs, REST client helpers, notifications & copy checks
    // -------------------------------------------------------------------------

    @Test
    fun `BridgeRestClient handles Wave 1 read, export, diagnostics, worktrees, and 503 agy_starting`() = runBlocking {
        val server = MockWebServer()
        server.start()
        val client = BridgeRestClient(OkHttpClient.Builder().build())
        val baseUrl = server.url("/").toString()
        try {
            server.enqueue(MockResponse().setBody("""{"session_id":"s1","last_read_seq":12,"latest_seq":12,"has_unread":false,"pending_permission_count":0,"attention_state":"idle"}"""))
            val readRes = client.markSessionRead(baseUrl, "tok", "s1", 12L) as BridgeOptionalResult.Success
            assertEquals(12L, readRes.data.lastReadSeq)
            assertEquals("/api/v1/sessions/s1/read", server.takeRequest().path)

            server.enqueue(
                MockResponse()
                    .addHeader("Content-Type", "text/markdown; charset=utf-8")
                    .addHeader("Content-Disposition", "attachment; filename=\"s1.md\"")
                    .setBody("# Export")
            )
            val exportRes = client.exportSession(baseUrl, "tok", "s1", "markdown") as BridgeOptionalResult.Success
            assertEquals("# Export", exportRes.data.content)
            assertEquals("s1.md", exportRes.data.filename)
            assertEquals("/api/v1/sessions/s1/export?format=markdown", server.takeRequest().path)

            server.enqueue(MockResponse().setBody("""{"bridge_version":"0.8.0","db_epoch":"ep-1","agy_ready":true,"ws_clients":2,"sqlite":{"session_count":3}}"""))
            val diagRes = client.getDiagnostics(baseUrl, "tok") as BridgeOptionalResult.Success
            assertEquals("ep-1", diagRes.data.dbEpoch)
            assertEquals(3, diagRes.data.sqlite?.sessionCount)
            assertEquals("/api/v1/diagnostics", server.takeRequest().path)

            server.enqueue(MockResponse().setBody("""{"project_id":"p1","worktrees":[{"path":"/repo/.worktrees/wt1","slug":"wt1","branch":"feat/wt1"}]}"""))
            val wtList = client.listWorktrees(baseUrl, "tok", "p1") as BridgeOptionalResult.Success
            assertEquals("wt1", wtList.data.worktrees.single().slug)
            assertEquals("/api/v1/projects/p1/worktrees", server.takeRequest().path)

            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"worktree":{"path":"/repo/.worktrees/wt2","slug":"wt2","branch":"feat/wt2"}}"""))
            val wtCreate = client.createWorktree(baseUrl, "tok", "p1", CreateWorktreeRequest(name = "wt2")) as BridgeOptionalResult.Success
            assertEquals("wt2", wtCreate.data.worktree.slug)
            server.takeRequest()

            server.enqueue(MockResponse().setBody("{}"))
            assertTrue(client.deleteWorktree(baseUrl, "tok", "p1", "/repo/.worktrees/wt2", force = true) is BridgeOptionalResult.Success)
            val delReq = server.takeRequest()
            assertEquals("DELETE", delReq.method)
            assertTrue(delReq.path!!.contains("force=true"))

            server.enqueue(MockResponse().setBody("""{"session_id":"s2"}"""))
            client.createSession(baseUrl, "tok", CreateSessionRequest(projectId = "p1", worktreePath = "/repo/.worktrees/wt1"))
            assertTrue(server.takeRequest().body.readUtf8().contains("/repo/.worktrees/wt1"))

            server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":"agy runtime is still starting; please retry shortly","code":"agy_starting","retryable":true}"""))
            val err = runCatching { client.getInfo(baseUrl, "tok") }.exceptionOrNull() as? BridgeApiException
            assertNotNull(err)
            assertEquals(503, err!!.httpStatus)
            assertEquals(ApiErrorCode.AGY_STARTING, err.errorCode)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `wave 1 DTO defaults, server notification IDs, 404 stale check, and unified labels`() {
        val info = AgyJson.decodeFromString(ServerInfo.serializer(), """{"db_epoch":"abc-123","agy_ready":false}""")
        assertEquals("abc-123", info.dbEpoch)
        assertFalse(info.agyReady)

        val legacyInfo = AgyJson.decodeFromString(ServerInfo.serializer(), """{"server_name":"old"}""")
        assertEquals("", legacyInfo.dbEpoch)

        val proxy = AgyJson.decodeFromString(ProxyStatus.serializer(), """{"mode":"manual","manual_has_credentials":true}""")
        assertTrue(proxy.manualHasCredentials)

        val session = AgyJson.decodeFromString(SessionSummary.serializer(), """{"session_id":"s1","has_unread":true,"attention_state":"unread_done"}""")
        assertTrue(session.hasUnread)
        assertEquals("unread_done", session.attentionState)

        assertNotEquals(
            NotificationHelper.permissionNotificationId("srvA", "req-1"),
            NotificationHelper.permissionNotificationId("srvB", "req-1")
        )
        assertTrue(PermissionActionReceiver.isStalePermissionError(BridgeApiException(404, ApiErrorCode.NOT_FOUND, "gone")))
        assertFalse(PermissionActionReceiver.isStalePermissionError(BridgeApiException(500, ApiErrorCode.INTERNAL_ERROR, "boom")))

        assertEquals("无项目", NO_PROJECT_DISPLAY_LABEL)
        val cfg = SessionConfigOptions(
            configOptions = listOf(
                ConfigOption(
                    id = "thought_level",
                    category = "thought_level",
                    currentValue = "xhigh",
                    options = listOf(ConfigOptionChoice(value = "xhigh", label = "Extra High"))
                )
            )
        )
        assertEquals("Extra High", resolveComposerModelSummary(cfg, null).thinkingLabel)
    }

    private fun testSemanticColors(): AgySemanticColors = AgySemanticColors(
        drawerBackground = Color.Black,
        userBubble = Color.Black,
        composerBackground = Color.Black,
        popoverBackground = Color.Black,
        popoverIconBadge = Color.Black,
        sendButtonBackground = Color.Black,
        sendButtonContent = Color.White,
        link = Color.Blue,
        online = Color.Green,
        offline = Color.Gray,
        running = Color.Blue,
        warning = Color.Yellow,
        warningContainer = Color.Black,
        onWarningContainer = Color.Yellow,
        sandbox = Color.Gray,
        sandboxContainer = Color.Black,
        diffAddBackground = Color.Black,
        diffAddGutter = Color.Black,
        diffAddText = Color.Green,
        diffDeleteBackground = Color.Black,
        diffDeleteGutter = Color.Black,
        diffDeleteText = Color.Red,
        diffHunkBackground = Color.Black,
        diffHunkText = Color.Gray,
        codeBackground = Color.Black,
        codeHeaderBackground = Color.Black,
        codeBorder = Color.Gray,
        markdownCodeBackground = Color.Black,
        markdownCodeHeaderBackground = Color.Black,
        markdownCodeHeaderText = Color.Gray,
        markdownCodeText = Color.White,
        markdownCodeBorder = Color.Gray,
        syntaxKeyword = Color.Red,
        syntaxString = Color.Cyan,
        syntaxComment = Color.Gray,
        syntaxNumber = Color.Blue,
        syntaxType = Color.Magenta,
        syntaxAnnotation = Color.Yellow,
        darkSyntaxKeyword = Color.Red,
        darkSyntaxString = Color.Cyan,
        darkSyntaxComment = Color.Gray,
        darkSyntaxNumber = Color.Blue,
        darkSyntaxType = Color.Magenta,
        darkSyntaxAnnotation = Color.Yellow
    )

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

    private class Wave1FakeRepository : AgyRepositoryContract {
        val serversFlow = MutableStateFlow<List<ServerProfile>>(emptyList())
        val projectsByServer = mutableMapOf<String, MutableStateFlow<List<ProjectSummary>>>()
        val sessionsByServer = mutableMapOf<String, MutableStateFlow<List<SessionSummary>>>()
        var sendPromptCalls = 0
        var btwCalls = 0
        var pendingCreateSession: CompletableDeferred<SessionSummary>? = null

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
        override suspend fun createSession(serverId: String, projectId: String?, sandbox: Boolean, title: String?): Result<SessionSummary> {
            val gate = pendingCreateSession
            return if (gate != null) Result.success(gate.await()) else Result.failure(UnsupportedOperationException())
        }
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
        override suspend fun sendPrompt(serverId: String, sessionId: String, text: String, attachmentIds: List<String>, mode: String, attachments: List<AttachmentSummary>): Result<PromptResponse> {
            sendPromptCalls++
            return Result.success(PromptResponse())
        }
        override suspend fun cancelQueuedPrompt(serverId: String, sessionId: String, queueId: String): Result<Unit> = Result.success(Unit)
        override suspend fun sendQueuedPromptNow(serverId: String, sessionId: String, queueId: String): Result<PromptResponse> = Result.success(PromptResponse())
        override suspend fun cancelTurn(serverId: String, sessionId: String, clearQueue: Boolean?, dispatchQueued: Boolean?): Result<CancelSessionResponse> = Result.success(CancelSessionResponse())
        override suspend fun rewindSession(serverId: String, sessionId: String, targetSeq: Long, editText: String?, attachmentIds: List<String>): Result<RewindSessionResponse> = Result.success(RewindSessionResponse())
        override suspend fun forkSession(serverId: String, sessionId: String, upToSeq: Long?, title: String?, branchLabel: String?, initialPrompt: String?): Result<ForkSessionResponse> = Result.failure(UnsupportedOperationException())
        override suspend fun listSessionBranches(serverId: String, sessionId: String): Result<SessionBranchesResponse> = Result.success(SessionBranchesResponse())
        override suspend fun askSessionBtw(serverId: String, sessionId: String, question: String): Result<BtwResponse> {
            btwCalls++
            return Result.success(BtwResponse())
        }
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
