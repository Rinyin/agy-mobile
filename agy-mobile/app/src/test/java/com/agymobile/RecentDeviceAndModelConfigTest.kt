package com.agymobile

import android.net.Uri
import com.agymobile.data.local.AgyDatabase
import com.agymobile.data.local.ServerEntity
import com.agymobile.data.remote.BridgeRestClient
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
import com.agymobile.model.FileContentResponse
import com.agymobile.model.FileTreeResponse
import com.agymobile.model.ForkSessionResponse
import com.agymobile.model.GitDiffResponse
import com.agymobile.model.GitLogResponse
import com.agymobile.model.GitStatusResponse
import com.agymobile.model.McpListResponse
import com.agymobile.model.PatchSessionConfigRequest
import com.agymobile.model.PendingAttachment
import com.agymobile.model.PendingPermission
import com.agymobile.model.PermissionOption
import com.agymobile.model.PluginListResponse
import com.agymobile.model.ProjectSummary
import com.agymobile.model.PromptResponse
import com.agymobile.model.ProxyStatus
import com.agymobile.model.QueuedPromptItem
import com.agymobile.model.QuotaSnapshot
import com.agymobile.model.RecentSessionConfig
import com.agymobile.model.RespondPermissionResponse
import com.agymobile.model.RewindSessionResponse
import com.agymobile.model.RiskLevel
import com.agymobile.model.ServerInfo
import com.agymobile.model.ServerProfile
import com.agymobile.model.SessionActivityResponse
import com.agymobile.model.SessionBranchesResponse
import com.agymobile.model.SessionConfigOptions
import com.agymobile.model.SessionSummary
import com.agymobile.model.SlashCommandItem
import com.agymobile.model.SystemPermissionsStatus
import com.agymobile.model.UpdateProxyRequest
import com.agymobile.state.AgyMainViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RecentDeviceAndModelConfigTest {

    // -------------------------------------------------------------------------
    // Requirement A: Recent Connected Device Selection, Persistence & Guardrails
    // -------------------------------------------------------------------------

    @Test
    fun `resolveInitialServerId prioritizes persisted ID, then max lastConnectedAt, then first server`() {
        val srv1 = ServerProfile(id = "srv_1", name = "One", baseUrl = "http://10.0.0.1:8787", lastConnectedAt = 100L)
        val srv2 = ServerProfile(id = "srv_2", name = "Two", baseUrl = "http://10.0.0.2:8787", lastConnectedAt = 500L)
        val srv3 = ServerProfile(id = "srv_3", name = "Three", baseUrl = "http://10.0.0.3:8787", lastConnectedAt = 300L)

        // 1. Persisted ID wins when present
        assertEquals(
            "srv_3",
            RecentSessionConfigHelper.resolveInitialServerId(listOf(srv1, srv2, srv3), preferredServerId = "srv_3")
        )

        // 2. Deleted/missing persisted ID falls back to server with highest lastConnectedAt
        assertEquals(
            "srv_2",
            RecentSessionConfigHelper.resolveInitialServerId(listOf(srv1, srv2, srv3), preferredServerId = "srv_deleted")
        )
        assertEquals(
            "srv_2",
            RecentSessionConfigHelper.resolveInitialServerId(listOf(srv1, srv2, srv3), preferredServerId = null)
        )

        // 3. Upgrade case: no persisted ID and all lastConnectedAt == 0 -> falls back to servers.first().id
        val upgraded = listOf(
            srv1.copy(lastConnectedAt = 0L),
            srv2.copy(lastConnectedAt = 0L)
        )
        assertEquals(
            "srv_1",
            RecentSessionConfigHelper.resolveInitialServerId(upgraded, preferredServerId = null)
        )

        // 4. Empty list -> null
        assertNull(RecentSessionConfigHelper.resolveInitialServerId(emptyList(), preferredServerId = "srv_1"))
    }

    @Test
    fun `ServerEntity Room v5 mapping preserves lastConnectedAt and MIGRATION_4_5 targets v4 to v5`() {
        assertEquals(4, AgyDatabase.MIGRATION_4_5.startVersion)
        assertEquals(5, AgyDatabase.MIGRATION_4_5.endVersion)

        val profile = ServerProfile(
            id = "srv_recent",
            name = "Workstation",
            baseUrl = "http://100.64.0.22:8787",
            isOnline = true,
            lastSeenAt = 1_700_000_100L,
            lastConnectedAt = 1_700_000_500L,
            createdAt = 1_700_000_000L
        )
        val entity = ServerEntity.fromDomain(profile)
        assertEquals(1_700_000_500L, entity.lastConnectedAt)
        assertEquals(profile, entity.toDomain())
    }

    @Test
    fun `AgyMainViewModel opens persisted recent server on startup and resists background reconnect hijack`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = RecentTestFakeRepository()
            val srvA = ServerProfile(id = "srv_a", name = "Alpha", baseUrl = "http://10.0.0.1:8787", lastConnectedAt = 100L)
            val srvB = ServerProfile(id = "srv_b", name = "Beta", baseUrl = "http://10.0.0.2:8787", lastConnectedAt = 400L)
            val srvC = ServerProfile(id = "srv_c", name = "Gamma", baseUrl = "http://10.0.0.3:8787", lastConnectedAt = 200L)
            repo.lastConnectedServerIdFlow.value = "srv_b"
            repo.serversFlow.value = listOf(srvA, srvB, srvC)

            val vm = AgyMainViewModel(repo)
            advanceUntilIdle()

            // Opens persisted recent server instead of servers.first() ("srv_a")
            assertEquals("srv_b", vm.uiState.value.activeServerId)
            assertTrue(repo.markedConnectedCalls.isEmpty())

            // Simulate startMonitoringAllServers() connecting srv_a and srv_c in parallel in the background
            repo.connectionStatesFlow.value = mapOf(
                "srv_a" to ConnectionState.CONNECTED,
                "srv_b" to ConnectionState.RECONNECTING,
                "srv_c" to ConnectionState.CONNECTED
            )
            advanceUntilIdle()

            // Background reconnects MUST NOT hijack activeServerId or overwrite lastConnectedServerId
            assertEquals("srv_b", vm.uiState.value.activeServerId)
            assertEquals("srv_b", repo.lastConnectedServerIdFlow.value)
            assertTrue(repo.markedConnectedCalls.isEmpty())

            // When the currently active server ("srv_b") transitions to CONNECTED, it IS recorded
            repo.connectionStatesFlow.value = mapOf(
                "srv_a" to ConnectionState.CONNECTED,
                "srv_b" to ConnectionState.CONNECTED,
                "srv_c" to ConnectionState.CONNECTED
            )
            advanceUntilIdle()

            assertEquals(listOf("srv_b"), repo.markedConnectedCalls)
            assertEquals("srv_b", repo.lastConnectedServerIdFlow.value)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `AgyMainViewModel updates recent device on selectServer, pairing, openSession, and openPermissionById`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = RecentTestFakeRepository()
            val srvA = ServerProfile(id = "srv_a", name = "Alpha", baseUrl = "http://10.0.0.1:8787")
            val srvB = ServerProfile(id = "srv_b", name = "Beta", baseUrl = "http://10.0.0.2:8787")
            repo.serversFlow.value = listOf(srvA, srvB)

            val vm = AgyMainViewModel(repo)
            advanceUntilIdle()
            assertEquals("srv_a", vm.uiState.value.activeServerId)

            // 1. User explicitly selects srv_b
            vm.selectServer("srv_b")
            advanceUntilIdle()
            assertEquals("srv_b", vm.uiState.value.activeServerId)
            assertEquals("srv_b", repo.lastConnectedServerIdFlow.value)
            assertEquals("srv_b", repo.markedConnectedCalls.last())

            // 2. User pairs a new server manually
            vm.pairManual(name = "Gamma", baseUrl = "http://10.0.0.3:8787", token = "tok_g")
            advanceUntilIdle()
            val pairedId = vm.uiState.value.activeServerId
            assertNotNull(pairedId)
            assertEquals(pairedId, repo.lastConnectedServerIdFlow.value)
            assertEquals(pairedId, repo.markedConnectedCalls.last())

            // 3. Notification / deep-link opens a session on srv_a
            vm.openSession(serverId = "srv_a", sessionId = "sess_from_notif")
            advanceUntilIdle()
            assertEquals("srv_a", vm.uiState.value.activeServerId)
            assertEquals("srv_a", repo.lastConnectedServerIdFlow.value)
            assertEquals("srv_a", repo.markedConnectedCalls.last())

            // 4. Notification / deep-link opens a permission on srv_b
            repo.pendingPermissionsFlow.value = listOf(
                PendingPermission(
                    reqId = "perm_1",
                    sessionId = "sess_b",
                    serverId = "srv_b",
                    toolName = "run_command",
                    title = "Run tests",
                    summary = "go test",
                    commandOrPath = "go test",
                    diffPreview = null,
                    riskLevel = RiskLevel.HIGH,
                    options = listOf(PermissionOption("allow_once", "Allow once", "allow_once"))
                )
            )
            advanceUntilIdle()
            vm.openPermissionById(reqId = "perm_1", serverId = "srv_b", sessionId = "sess_b")
            advanceUntilIdle()
            assertEquals("srv_b", vm.uiState.value.activeServerId)
            assertEquals("srv_b", repo.lastConnectedServerIdFlow.value)
            assertEquals("srv_b", repo.markedConnectedCalls.last())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `AgyMainViewModel falls back to next most recently connected server when persisted recent server is deleted`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = RecentTestFakeRepository()
            val srvA = ServerProfile(id = "srv_a", name = "Alpha", baseUrl = "http://10.0.0.1:8787", lastConnectedAt = 100L)
            val srvB = ServerProfile(id = "srv_b", name = "Beta", baseUrl = "http://10.0.0.2:8787", lastConnectedAt = 500L)
            val srvC = ServerProfile(id = "srv_c", name = "Gamma", baseUrl = "http://10.0.0.3:8787", lastConnectedAt = 300L)
            repo.lastConnectedServerIdFlow.value = "srv_b"
            repo.serversFlow.value = listOf(srvA, srvB, srvC)

            val vm = AgyMainViewModel(repo)
            advanceUntilIdle()
            assertEquals("srv_b", vm.uiState.value.activeServerId)

            // Deleting srv_b falls back to srv_c (lastConnectedAt=300 > srv_a's 100)
            vm.removeServer("srv_b")
            advanceUntilIdle()
            assertEquals("srv_c", vm.uiState.value.activeServerId)

            // Deleting srv_c falls back to srv_a
            vm.removeServer("srv_c")
            advanceUntilIdle()
            assertEquals("srv_a", vm.uiState.value.activeServerId)
        } finally {
            Dispatchers.resetMain()
        }
    }

    // -------------------------------------------------------------------------
    // Requirement B: Recent Model & Thinking Intensity Defaults
    // -------------------------------------------------------------------------

    @Test
    fun `ServerInfo decodes optional recent_config and stays backwards-compatible when omitted`() {
        val withRecent = AgyJson.decodeFromString(
            ServerInfo.serializer(),
            """
            {
              "server_name": "dev-box",
              "bridge_version": "0.6.0",
              "recent_config": {
                "model": "claude-sonnet-4",
                "thinking_level": "high"
              }
            }
            """.trimIndent()
        )
        assertNotNull(withRecent.recentConfig)
        assertEquals("claude-sonnet-4", withRecent.recentConfig?.normalizedModel)
        assertEquals("high", withRecent.recentConfig?.normalizedThinkingLevel)
        assertTrue(withRecent.recentConfig?.hasAny == true)

        val legacy = AgyJson.decodeFromString(
            ServerInfo.serializer(),
            """{"server_name": "legacy-box", "bridge_version": "0.4.0"}"""
        )
        assertNull(legacy.recentConfig)
    }

    @Test
    fun `applyRecentConfigToNewSession applies model first then thinking against refreshed options on older bridge`(): Unit = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val restClient = BridgeRestClient()

            val initialConfig = SessionConfigOptions(
                configOptions = listOf(
                    ConfigOption(
                        id = "model",
                        name = "Model",
                        category = "model",
                        currentValue = "gemini-default",
                        options = listOf(
                            ConfigOptionChoice("gemini-default", "Gemini Default"),
                            ConfigOptionChoice("claude-sonnet", "Claude Sonnet")
                        )
                    ),
                    ConfigOption(
                        id = "thought_level",
                        name = "Thinking Level",
                        category = "thought_level",
                        currentValue = "medium",
                        options = listOf(
                            ConfigOptionChoice("low", "Low"),
                            ConfigOptionChoice("medium", "Medium")
                        )
                    )
                )
            )
            val initialSummary = SessionSummary(
                sessionId = "sess_new",
                model = "gemini-default",
                thinkingLevel = "medium"
            )

            // 1st PATCH (model): switching to claude-sonnet unlocks "high" thinking level
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "session_id": "sess_new",
                          "config_options": [
                            {
                              "id": "model",
                              "name": "Model",
                              "category": "model",
                              "current_value": "claude-sonnet",
                              "options": [
                                {"value": "gemini-default", "label": "Gemini Default"},
                                {"value": "claude-sonnet", "label": "Claude Sonnet"}
                              ]
                            },
                            {
                              "id": "thought_level",
                              "name": "Thinking Level",
                              "category": "thought_level",
                              "current_value": "medium",
                              "options": [
                                {"value": "low", "label": "Low"},
                                {"value": "medium", "label": "Medium"},
                                {"value": "high", "label": "High"}
                              ]
                            }
                          ]
                        }
                        """.trimIndent()
                    )
            )
            // 2nd PATCH (thinking_level): sets thought_level -> "high"
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "session_id": "sess_new",
                          "config_options": [
                            {
                              "id": "model",
                              "name": "Model",
                              "category": "model",
                              "current_value": "claude-sonnet",
                              "options": [
                                {"value": "gemini-default", "label": "Gemini Default"},
                                {"value": "claude-sonnet", "label": "Claude Sonnet"}
                              ]
                            },
                            {
                              "id": "thought_level",
                              "name": "Thinking Level",
                              "category": "thought_level",
                              "current_value": "high",
                              "options": [
                                {"value": "low", "label": "Low"},
                                {"value": "medium", "label": "Medium"},
                                {"value": "high", "label": "High"}
                              ]
                            }
                          ]
                        }
                        """.trimIndent()
                    )
            )

            val applied = RecentSessionConfigHelper.applyRecentConfigToNewSession(
                initialConfig = initialConfig,
                initialSummary = initialSummary,
                preference = RecentSessionConfig(model = "claude-sonnet", thinkingLevel = "high"),
                applyPatch = { m, t ->
                    runCatching {
                        val resp = restClient.patchSessionConfig(
                            baseUrl = baseUrl,
                            token = "tok_test",
                            sessionId = "sess_new",
                            request = PatchSessionConfigRequest(model = m, thinkingLevel = t)
                        )
                        resp.toSessionConfigOptions() to resp.session
                    }
                }
            )

            assertEquals(2, server.requestCount)
            val req1 = server.takeRequest()
            val req2 = server.takeRequest()
            assertEquals("PATCH", req1.method)
            assertEquals("/api/v1/sessions/sess_new/config", req1.path)
            val body1 = req1.body.readUtf8()
            assertTrue(body1.contains(""""model":"claude-sonnet""""))
            assertFalse(body1.contains("thinking_level"))

            assertEquals("PATCH", req2.method)
            assertEquals("/api/v1/sessions/sess_new/config", req2.path)
            val body2 = req2.body.readUtf8()
            assertTrue(body2.contains(""""thinking_level":"high""""))
            assertFalse(body2.contains(""""model":"""))

            assertEquals("claude-sonnet", applied.config.modelOption?.currentValue)
            assertEquals("high", RecentSessionConfigHelper.resolveThinkingOption(applied.config)?.currentValue)
            assertEquals("claude-sonnet", applied.summary?.model)
            assertEquals("high", applied.summary?.thinkingLevel)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `applyRecentConfigToNewSession is a no-op when bridge already applied config or option is unsupported`() = runTest {
        val alreadyAppliedConfig = SessionConfigOptions(
            configOptions = listOf(
                ConfigOption(
                    id = "model",
                    category = "model",
                    currentValue = "claude-sonnet",
                    options = listOf(
                        ConfigOptionChoice("gemini-default", "Gemini"),
                        ConfigOptionChoice("claude-sonnet", "Claude")
                    )
                ),
                ConfigOption(
                    id = "thinking_budget",
                    category = "thinking_budget",
                    currentValue = "high",
                    options = listOf(
                        ConfigOptionChoice("low", "Low"),
                        ConfigOptionChoice("high", "High")
                    )
                )
            )
        )

        var patchCalls = 0
        val noOpResult = RecentSessionConfigHelper.applyRecentConfigToNewSession(
            initialConfig = alreadyAppliedConfig,
            initialSummary = SessionSummary(sessionId = "s1", model = "claude-sonnet", thinkingLevel = "high"),
            preference = RecentSessionConfig(model = "claude-sonnet", thinkingLevel = "high"),
            applyPatch = { _, _ ->
                patchCalls++
                Result.success(alreadyAppliedConfig to null)
            }
        )
        assertEquals(0, patchCalls)
        assertEquals("claude-sonnet", noOpResult.config.modelOption?.currentValue)
        assertEquals("high", RecentSessionConfigHelper.resolveThinkingOption(noOpResult.config)?.currentValue)

        // Unsupported/deprecated model & thinking values are skipped cleanly (0 PATCH calls)
        val unsupportedResult = RecentSessionConfigHelper.applyRecentConfigToNewSession(
            initialConfig = alreadyAppliedConfig,
            initialSummary = SessionSummary(sessionId = "s2", model = "claude-sonnet", thinkingLevel = "high"),
            preference = RecentSessionConfig(model = "deprecated-model-v0", thinkingLevel = "ultra-max"),
            applyPatch = { _, _ ->
                patchCalls++
                Result.success(alreadyAppliedConfig to null)
            }
        )
        assertEquals(0, patchCalls)
        assertEquals("claude-sonnet", unsupportedResult.config.modelOption?.currentValue)
        assertEquals("high", RecentSessionConfigHelper.resolveThinkingOption(unsupportedResult.config)?.currentValue)

        // PATCH failure is absorbed gracefully and never breaks session creation
        val failingResult = RecentSessionConfigHelper.applyRecentConfigToNewSession(
            initialConfig = alreadyAppliedConfig,
            initialSummary = SessionSummary(sessionId = "s3", model = "claude-sonnet", thinkingLevel = "high"),
            preference = RecentSessionConfig(model = "gemini-default", thinkingLevel = "low"),
            applyPatch = { _, _ ->
                patchCalls++
                Result.failure(RuntimeException("network blip"))
            }
        )
        assertEquals(2, patchCalls)
        assertEquals("claude-sonnet", failingResult.summary?.model)
        assertEquals("high", failingResult.summary?.thinkingLevel)
    }

    @Test
    fun `buildDraftConfig overlays persisted recent model and thinking onto template and empty config`() {
        val template = SessionConfigOptions(
            configOptions = listOf(
                ConfigOption(
                    id = "model",
                    name = "Model",
                    category = "model",
                    currentValue = "gemini-default",
                    options = listOf(
                        ConfigOptionChoice("gemini-default", "Gemini Default"),
                        ConfigOptionChoice("claude-sonnet", "Claude Sonnet")
                    )
                ),
                ConfigOption(
                    id = "thought_level",
                    name = "Thinking",
                    category = "thought_level",
                    currentValue = "low",
                    options = listOf(
                        ConfigOptionChoice("low", "Low"),
                        ConfigOptionChoice("high", "High")
                    )
                )
            )
        )

        val overlaid = RecentSessionConfigHelper.buildDraftConfig(
            template = template,
            preference = RecentSessionConfig(model = "claude-sonnet", thinkingLevel = "high")
        )
        assertEquals("claude-sonnet", overlaid.modelOption?.currentValue)
        assertEquals(2, overlaid.modelOption?.options?.size)
        assertEquals("high", overlaid.thinkingOption?.currentValue)
        assertEquals(2, overlaid.thinkingOption?.options?.size)

        // Cold start with empty template synthesizes model & thinking currentValues for draft UI
        val synthesized = RecentSessionConfigHelper.buildDraftConfig(
            template = SessionConfigOptions(),
            preference = RecentSessionConfig(model = "claude-sonnet", thinkingLevel = "high")
        )
        assertEquals("claude-sonnet", synthesized.modelOption?.currentValue)
        assertEquals("high", synthesized.thinkingOption?.currentValue)
    }

    @Test
    fun `AgyMainViewModel persists recent model and thinking, ignores mode-only updates, and reflects defaults in draft mode`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = RecentTestFakeRepository()
            val srv1 = ServerProfile(id = "srv_1", name = "DevBox", baseUrl = "http://10.0.0.1:8787")
            val srv2 = ServerProfile(id = "srv_2", name = "BackupBox", baseUrl = "http://10.0.0.2:8787")
            repo.serversFlow.value = listOf(srv1, srv2)
            repo.sessionsByServer["srv_1"] = MutableStateFlow(
                listOf(SessionSummary(sessionId = "sess_1", title = "Existing Chat"))
            )
            repo.setServerTemplate(
                "srv_1",
                SessionConfigOptions(
                    configOptions = listOf(
                        ConfigOption(
                            id = "model",
                            category = "model",
                            currentValue = "gemini-default",
                            options = listOf(
                                ConfigOptionChoice("gemini-default", "Gemini Default"),
                                ConfigOptionChoice("claude-sonnet", "Claude Sonnet"),
                                ConfigOptionChoice("gemini-pro", "Gemini Pro")
                            )
                        ),
                        ConfigOption(
                            id = "thought_level",
                            category = "thought_level",
                            currentValue = "low",
                            options = listOf(
                                ConfigOptionChoice("low", "Low"),
                                ConfigOptionChoice("high", "High")
                            )
                        )
                    )
                )
            )

            val vm = AgyMainViewModel(repo)
            advanceUntilIdle()
            assertEquals("srv_1", vm.uiState.value.activeServerId)
            assertEquals("sess_1", vm.uiState.value.activeSessionId)

            // User updates model and thinking intensity -> persisted per server
            vm.updateSessionConfig(model = "claude-sonnet")
            advanceUntilIdle()
            vm.updateSessionConfig(thinkingLevel = "high")
            advanceUntilIdle()

            assertEquals("claude-sonnet", vm.uiState.value.recentSessionConfig?.normalizedModel)
            assertEquals("high", vm.uiState.value.recentSessionConfig?.normalizedThinkingLevel)

            // Mode-only update MUST NOT overwrite recent model or thinking
            vm.updateSessionConfig(mode = "bypass")
            advanceUntilIdle()
            assertEquals("claude-sonnet", vm.uiState.value.recentSessionConfig?.normalizedModel)
            assertEquals("high", vm.uiState.value.recentSessionConfig?.normalizedThinkingLevel)

            // Entering zero-session draft mode surfaces accurate draft config overlaid with recent model & thinking
            vm.startNewDraft()
            advanceUntilIdle()
            assertNull(vm.uiState.value.activeSessionId)
            assertEquals("claude-sonnet", vm.uiState.value.activeSessionConfig.modelOption?.currentValue)
            assertEquals("high", vm.uiState.value.activeSessionConfig.thinkingOption?.currentValue)

            // Updating model in draft mode persists preference and refreshes draft config without session PATCH
            val patchCountBeforeDraftEdit = repo.patchCallCount
            vm.updateSessionConfig(model = "gemini-pro")
            advanceUntilIdle()
            assertEquals(patchCountBeforeDraftEdit, repo.patchCallCount)
            assertEquals("gemini-pro", vm.uiState.value.activeSessionConfig.modelOption?.currentValue)
            assertEquals("high", vm.uiState.value.activeSessionConfig.thinkingOption?.currentValue)

            // Switching to srv_2 clears stale srv_1 config cleanly
            vm.selectServer("srv_2")
            advanceUntilIdle()
            assertEquals("srv_2", vm.uiState.value.activeServerId)
            assertNull(vm.uiState.value.recentSessionConfig)
            assertNull(vm.uiState.value.activeSessionConfig.modelOption)
        } finally {
            Dispatchers.resetMain()
        }
    }

    // -------------------------------------------------------------------------
    // Deterministic Fake Repository for Recent Device & Config Tests
    // -------------------------------------------------------------------------

    private class RecentTestFakeRepository : AgyRepositoryContract {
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
        private val sessionConfigs = mutableMapOf<String, MutableStateFlow<SessionConfigOptions>>()
        private val serverTemplates = mutableMapOf<String, SessionConfigOptions>()
        private val serverDraftConfigs = mutableMapOf<String, MutableStateFlow<SessionConfigOptions>>()

        val markedConnectedCalls = mutableListOf<String>()
        var patchCallCount = 0
        private var pairCounter = 0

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

        fun setServerTemplate(serverId: String, template: SessionConfigOptions) {
            serverTemplates[serverId] = template
            refreshDraft(serverId)
        }

        private fun refreshDraft(serverId: String) {
            val flow = serverDraftConfigs.getOrPut(serverId) { MutableStateFlow(SessionConfigOptions()) }
            flow.value = RecentSessionConfigHelper.buildDraftConfig(
                template = serverTemplates[serverId] ?: SessionConfigOptions(),
                preference = recentSessionConfigsFlow.value[serverId]
            )
        }

        override fun observeProjects(serverId: String): Flow<List<ProjectSummary>> =
            projectsByServer.getOrPut(serverId) { MutableStateFlow(emptyList()) }

        override fun observeSessions(serverId: String): Flow<List<SessionSummary>> =
            sessionsByServer.getOrPut(serverId) { MutableStateFlow(emptyList()) }

        override fun observeChatItems(serverId: String, sessionId: String): Flow<List<ChatItem>> =
            MutableStateFlow(emptyList())

        override fun observeSessionConfig(serverId: String, sessionId: String): StateFlow<SessionConfigOptions> =
            sessionConfigs.getOrPut("$serverId::$sessionId") {
                MutableStateFlow(serverTemplates[serverId] ?: SessionConfigOptions())
            }.asStateFlow()

        override fun observeServerDraftConfig(serverId: String): StateFlow<SessionConfigOptions> =
            serverDraftConfigs.getOrPut(serverId) {
                MutableStateFlow(
                    RecentSessionConfigHelper.buildDraftConfig(
                        template = serverTemplates[serverId] ?: SessionConfigOptions(),
                        preference = recentSessionConfigsFlow.value[serverId]
                    )
                )
            }.asStateFlow()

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

        override suspend fun markServerConnected(serverId: String, connectedAt: Long) {
            markedConnectedCalls.add(serverId)
            lastConnectedServerIdFlow.value = serverId
            serversFlow.update { list ->
                list.map { if (it.id == serverId) it.copy(lastConnectedAt = connectedAt) else it }
            }
        }

        override fun saveRecentSessionConfig(serverId: String, model: String?, thinkingLevel: String?) {
            val merged = RecentSessionConfigHelper.mergePreference(
                existing = recentSessionConfigsFlow.value[serverId],
                model = model,
                thinkingLevel = thinkingLevel
            )
            if (merged.hasAny) {
                recentSessionConfigsFlow.update { it + (serverId to merged) }
                refreshDraft(serverId)
            }
        }

        override suspend fun pairServerFromUri(rawUri: String): Result<ServerProfile> =
            pairServerManual(name = "URI Server", baseUrl = "http://10.0.0.99:8787", token = "tok")

        override suspend fun pairServerManual(
            name: String,
            baseUrl: String,
            token: String
        ): Result<ServerProfile> {
            pairCounter++
            val profile = ServerProfile(
                id = "srv_paired_$pairCounter",
                name = name,
                baseUrl = baseUrl,
                isOnline = true,
                lastConnectedAt = System.currentTimeMillis()
            )
            serversFlow.update { it + profile }
            lastConnectedServerIdFlow.value = profile.id
            return Result.success(profile)
        }

        override suspend fun removeServer(serverId: String) {
            if (lastConnectedServerIdFlow.value == serverId) {
                lastConnectedServerIdFlow.value = null
            }
            recentSessionConfigsFlow.update { it - serverId }
            serverTemplates.remove(serverId)
            serverDraftConfigs.remove(serverId)
            serversFlow.update { list -> list.filterNot { it.id == serverId } }
        }

        override suspend fun createSession(
            serverId: String,
            projectId: String?,
            sandbox: Boolean,
            title: String?
        ): Result<SessionSummary> {
            val sess = SessionSummary(sessionId = "sess_new", projectId = projectId.orEmpty(), title = title.orEmpty())
            val flow = sessionsByServer.getOrPut(serverId) { MutableStateFlow(emptyList()) }
            flow.value = listOf(sess) + flow.value
            return Result.success(sess)
        }

        override suspend fun activateSession(serverId: String, sessionId: String): Result<SessionConfigOptions> =
            Result.success(serverTemplates[serverId] ?: SessionConfigOptions())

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
        ): Result<SessionConfigOptions> {
            patchCallCount++
            val flow = sessionConfigs.getOrPut("$serverId::$sessionId") {
                MutableStateFlow(serverTemplates[serverId] ?: SessionConfigOptions())
            }
            val updated = RecentSessionConfigHelper.buildDraftConfig(
                template = flow.value,
                preference = RecentSessionConfig(
                    model = model.orEmpty(),
                    thinkingLevel = thinkingLevel.orEmpty()
                )
            ).copy(currentModeId = mode ?: flow.value.currentModeId)
            flow.value = updated
            if (!model.isNullOrBlank() || !thinkingLevel.isNullOrBlank()) {
                saveRecentSessionConfig(serverId, model = model, thinkingLevel = thinkingLevel)
            }
            return Result.success(updated)
        }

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
        ): Result<PromptResponse> = Result.success(PromptResponse())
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
