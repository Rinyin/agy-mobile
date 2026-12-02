package com.agymobile

import android.net.Uri
import com.agymobile.data.remote.BridgeRestClient
import com.agymobile.data.repository.AgyRepository
import com.agymobile.data.repository.AgyRepositoryContract
import com.agymobile.data.repository.ChatEventAccumulator
import com.agymobile.model.AddMcpServerRequest
import com.agymobile.model.AgentActivity
import com.agymobile.model.AgentItem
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
import com.agymobile.model.FileTreeResponse
import com.agymobile.model.ForkSessionResponse
import com.agymobile.model.GitDiffResponse
import com.agymobile.model.GitLogResponse
import com.agymobile.model.GitStatusResponse
import com.agymobile.model.InstallPluginRequest
import com.agymobile.model.McpListResponse
import com.agymobile.model.McpServerItem
import com.agymobile.model.PendingAttachment
import com.agymobile.model.PendingPermission
import com.agymobile.model.PluginItem
import com.agymobile.model.PluginListResponse
import com.agymobile.model.ProjectSummary
import com.agymobile.model.PromptResponse
import com.agymobile.model.ProxyMode
import com.agymobile.model.ProxyStatus
import com.agymobile.model.QueuedPromptItem
import com.agymobile.model.QuotaSnapshot
import com.agymobile.model.RecentSessionConfig
import com.agymobile.model.ReloadProxyRequest
import com.agymobile.model.RespondPermissionResponse
import com.agymobile.model.RewindSessionResponse
import com.agymobile.model.ServerInfo
import com.agymobile.model.ServerProfile
import com.agymobile.model.SessionActivityResponse
import com.agymobile.model.SessionBranchesResponse
import com.agymobile.model.SessionConfigOptions
import com.agymobile.model.SessionSummary
import com.agymobile.model.SessionUpdateKind
import com.agymobile.model.SlashCommandItem
import com.agymobile.model.SlashCommandMatcher
import com.agymobile.model.SystemPermissionsStatus
import com.agymobile.model.UpdateProxyRequest
import com.agymobile.state.AgyMainViewModel
import com.agymobile.ui.components.buildEcosystemDrawerSummary
import com.agymobile.ui.components.buildProxyDrawerSummary
import com.agymobile.ui.components.parseMcpArgsInput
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
import kotlinx.serialization.json.JsonObject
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
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class EcosystemProxyAndCommandsTest {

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
    // 1. JSON Deserialization & Backward Compatibility
    // -------------------------------------------------------------------------

    @Test
    fun `ServerInfo deserializes both legacy and upgraded Windows proxy payloads seamlessly`() {
        val legacyJson = """
            {
              "server_name": "ubuntu-legacy",
              "bridge_version": "0.3.4",
              "agy_version": "1.5.3",
              "auth_status": "authenticated",
              "agy_ready": true,
              "latest_seq": 100
            }
        """.trimIndent()
        val legacy = AgyJson.decodeFromString(ServerInfo.serializer(), legacyJson)
        assertEquals("ubuntu-legacy", legacy.name)
        assertEquals("0.3.4", legacy.bridgeVersion)
        assertEquals("", legacy.platform)
        assertEquals("", legacy.localListen)
        assertEquals("", legacy.remoteListen)
        assertNull(legacy.proxy)

        val windowsJson = """
            {
              "server_name": "win-workstation",
              "bridge_version": "0.4.0",
              "agy_version": "1.6.0",
              "auth_status": "authenticated",
              "agy_ready": true,
              "latest_seq": 205,
              "platform": "windows/amd64",
              "local_listen": "127.0.0.1:18787",
              "remote_listen": "100.64.0.10:8787",
              "proxy": {
                "mode": "system",
                "source": "windows_registry",
                "enabled": true,
                "http_proxy": "http://127.0.0.1:7897",
                "https_proxy": "http://127.0.0.1:7897",
                "no_proxy": "localhost,127.0.0.1,::1",
                "reload_pending": true,
                "active_turns": 2
              }
            }
        """.trimIndent()
        val win = AgyJson.decodeFromString(ServerInfo.serializer(), windowsJson)
        assertEquals("win-workstation", win.name)
        assertEquals("windows/amd64", win.platform)
        assertEquals("127.0.0.1:18787", win.localListen)
        assertEquals("100.64.0.10:8787", win.remoteListen)
        assertNotNull(win.proxy)
        assertEquals(ProxyMode.SYSTEM, win.proxy!!.normalizedMode)
        assertEquals("http://127.0.0.1:7897", win.proxy!!.displayProxyUrl)
        assertTrue(win.proxy!!.isUsingProxy)
        assertTrue(win.proxy!!.reloadPending)
        assertEquals(2, win.proxy!!.activeTurns)
    }

    @Test
    fun `ProxyStatus handles nested effective object, wrapped envelope, direct mode, and WS proxy_updated payload`() {
        // Wrapped {"proxy": {...}} payload with nested "effective" snapshot
        val wrappedJson = """
            {
              "reloaded": false,
              "reload_pending": true,
              "proxy": {
                "mode": "system",
                "effective": {
                  "enabled": true,
                  "source": "windows_pac",
                  "https_proxy": "http://127.0.0.1:7890",
                  "no_proxy": "localhost,127.0.0.1,::1",
                  "auto_config_url": "http://127.0.0.1:7890/pac"
                }
              }
            }
        """.trimIndent()
        val wrapped = ProxyStatus.decodeFlexible(wrappedJson)
        assertEquals(ProxyMode.SYSTEM, wrapped.normalizedMode)
        assertEquals("windows_pac", wrapped.effectiveSource)
        assertEquals("http://127.0.0.1:7890", wrapped.displayProxyUrl)
        assertEquals("http://127.0.0.1:7890/pac", wrapped.effectiveAutoConfigUrl)
        assertTrue(wrapped.reloadPending)
        assertTrue(wrapped.isUsingProxy)

        // Direct mode disables proxy usage even if stale URL fields exist
        val direct = ProxyStatus(mode = "direct", enabled = false, httpProxy = "")
        assertEquals(ProxyMode.DIRECT, direct.normalizedMode)
        assertFalse(direct.isUsingProxy)
        assertEquals("直连", buildProxyDrawerSummary(direct))

        // WS proxy.updated payload parsing
        val wsPayload = AgyJson.decodeFromString(
            JsonObject.serializer(),
            """{"mode":"manual","manual_url":"http://10.0.0.2:8080","enabled":true,"reload_pending":false}"""
        )
        val parsedWs = AgyRepository.parseProxyUpdatedPayload(wsPayload)
        assertNotNull(parsedWs)
        assertEquals(ProxyMode.MANUAL, parsedWs!!.normalizedMode)
        assertEquals("http://10.0.0.2:8080", parsedWs.displayProxyUrl)
        assertEquals("手动代理 · 10.0.0.2:8080", buildProxyDrawerSummary(parsedWs))
    }

    @Test
    fun `ChatEventAccumulator extracts available_commands from WS session_update payloads`() {
        val ev = EventEnvelope(
            seq = 12L,
            ts = "2026-12-01T15:00:00Z",
            sessionId = "sess_1",
            type = EventType.SESSION_UPDATE,
            payload = AgyJson.decodeFromString(
                JsonObject.serializer(),
                """
                {
                  "kind": "${SessionUpdateKind.AVAILABLE_COMMANDS}",
                  "commands": [
                    {"name": "compact", "description": "Compact conversation context"},
                    {"name": "/plan", "description": "Create an execution plan", "input_hint": "<goal>"}
                  ]
                }
                """.trimIndent()
            )
        )

        val timeline = ChatEventAccumulator.accumulate(listOf(ev))
        val cmds = timeline.latestAvailableCommands
        assertNotNull(cmds)
        assertEquals(2, cmds!!.size)
        assertEquals("compact", cmds[0].bareName)
        assertEquals("/compact", cmds[0].slashName)
        assertEquals("/compact ", cmds[0].insertText)
        assertEquals("plan", cmds[1].bareName)
        assertEquals("/plan", cmds[1].slashName)
        assertEquals("<goal>", cmds[1].inputHint)
    }

    // -------------------------------------------------------------------------
    // 2. Slash Command Filtering & UI Helper Logic
    // -------------------------------------------------------------------------

    @Test
    fun `SlashCommandMatcher filters by prefix, deduplicates, and closes after whitespace`() {
        val commands = listOf(
            SlashCommandItem(name = "compact", description = "Summarize context"),
            SlashCommandItem(name = "plan", description = "Plan implementation"),
            SlashCommandItem(name = "/plan", description = "Duplicate plan entry"),
            SlashCommandItem(name = "plugins", description = "Manage plugins"),
            SlashCommandItem(name = "swarm", description = "Coordinate swarm workers")
        )

        // Plain text never triggers
        assertNull(SlashCommandMatcher.extractPrefix("hello /plan"))
        assertTrue(SlashCommandMatcher.filter(commands, "hello /plan").isEmpty())

        // Bare "/" shows all deduplicated commands
        val all = SlashCommandMatcher.filter(commands, "/")
        assertEquals(listOf("compact", "plan", "plugins", "swarm"), all.map { it.bareName })

        // Case-insensitive prefix filtering
        val pl = SlashCommandMatcher.filter(commands, "/PL")
        assertEquals(listOf("plan", "plugins"), pl.map { it.bareName })

        // No matches -> empty
        assertTrue(SlashCommandMatcher.filter(commands, "/zzz").isEmpty())

        // Trailing space after insertion closes popover
        assertNull(SlashCommandMatcher.extractPrefix("/plan "))
        assertTrue(SlashCommandMatcher.filter(commands, "/plan ").isEmpty())
        assertTrue(SlashCommandMatcher.filter(commands, "/plan refactor auth").isEmpty())
    }

    @Test
    fun `parseMcpArgsInput and drawer summaries format cleanly`() {
        assertEquals(
            listOf("-y", "@modelcontextprotocol/server-filesystem", "C:\\My Projects\\repo"),
            parseMcpArgsInput("""-y @modelcontextprotocol/server-filesystem "C:\My Projects\repo"""")
        )
        assertTrue(parseMcpArgsInput("   ").isEmpty())

        assertEquals(
            "2 MCP · 1 插件 · 3 代理",
            buildEcosystemDrawerSummary(
                mcpResponse = McpListResponse(
                    available = true,
                    servers = listOf(McpServerItem(name = "a"), McpServerItem(name = "b"))
                ),
                pluginsResponse = PluginListResponse(
                    available = true,
                    plugins = listOf(PluginItem(name = "p1"))
                ),
                agentsResponse = AgentListResponse(
                    available = true,
                    agents = listOf(AgentItem(name = "ag1"), AgentItem(name = "ag2"), AgentItem(name = "ag3"))
                )
            )
        )
        assertNull(buildEcosystemDrawerSummary(null, null, null))
    }

    // -------------------------------------------------------------------------
    // 3. BridgeRestClient MockWebServer Tests
    // -------------------------------------------------------------------------

    @Test
    fun `BridgeRestClient calls proxy get, update, reload endpoints with Bearer auth`(): Unit = runBlocking {
        // 1. GET /api/v1/system/proxy
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"mode":"system","source":"windows_registry","enabled":true,"https_proxy":"http://127.0.0.1:7897","no_proxy":"localhost,127.0.0.1,::1","reload_pending":false}"""
            )
        )
        val status = restClient.getProxyStatus(baseUrl, "proxy-tok")
        val getReq = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("GET", getReq.method)
        assertEquals("/api/v1/system/proxy", getReq.path)
        assertEquals("Bearer proxy-tok", getReq.getHeader("Authorization"))
        assertEquals("http://127.0.0.1:7897", status.displayProxyUrl)

        // 2. PUT /api/v1/system/proxy
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"mode":"manual","source":"manual","enabled":true,"manual_url":"http://127.0.0.1:8888","https_proxy":"http://127.0.0.1:8888","reload_pending":true,"active_turns":1}"""
            )
        )
        val updated = restClient.updateProxy(
            baseUrl = baseUrl,
            token = "proxy-tok",
            request = UpdateProxyRequest(
                mode = ProxyMode.MANUAL,
                manualUrl = "http://127.0.0.1:8888",
                manualNoProxy = "localhost,127.0.0.1",
                applyNow = true
            )
        )
        val putReq = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("PUT", putReq.method)
        assertEquals("/api/v1/system/proxy", putReq.path)
        val putBody = putReq.body.readUtf8()
        assertTrue(putBody.contains("\"mode\":\"manual\""))
        assertTrue(putBody.contains("\"manual_url\":\"http://127.0.0.1:8888\""))
        assertTrue(updated.reloadPending)
        assertEquals(1, updated.activeTurns)

        // 3. POST /api/v1/system/proxy/reload
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"mode":"manual","enabled":true,"https_proxy":"http://127.0.0.1:8888","reload_pending":false,"active_turns":0}"""
            )
        )
        val reloaded = restClient.reloadProxy(baseUrl, "proxy-tok", ReloadProxyRequest(force = true))
        val reloadReq = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("POST", reloadReq.method)
        assertEquals("/api/v1/system/proxy/reload", reloadReq.path)
        assertTrue(reloadReq.body.readUtf8().contains("\"force\":true"))
        assertFalse(reloaded.reloadPending)
    }

    @Test
    fun `BridgeRestClient calls session commands and activates session with available_commands`(): Unit = runBlocking {
        // 1. Activate session returning available_commands
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "session_id": "sess_cmd",
                  "available_commands": [
                    {"name": "compact", "description": "Compact context"},
                    {"name": "goal", "description": "Run autonomous goal loop"}
                  ]
                }
                """.trimIndent()
            )
        )
        val activated = restClient.activateSession(baseUrl, "tok", "sess_cmd")
        assertEquals(2, activated.availableCommands.size)
        assertEquals("compact", activated.availableCommands[0].bareName)

        // 2. GET /api/v1/sessions/{id}/commands (object payload)
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"commands":[{"name":"plan","description":"Plan task"},{"name":"swarm","description":"Launch swarm"}]}"""
            )
        )
        val cmdsResp = restClient.getSessionCommands(baseUrl, "tok", "sess_cmd")
        val req = server.takeRequest(5, TimeUnit.SECONDS)!! // consume activate
        assertEquals("/api/v1/sessions/sess_cmd/activate", req.path)
        val cmdReq = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("GET", cmdReq.method)
        assertEquals("/api/v1/sessions/sess_cmd/commands", cmdReq.path)
        assertEquals(listOf("plan", "swarm"), cmdsResp.commands.map { it.bareName })
    }

    @Test
    fun `BridgeRestClient covers MCP, Plugins, Agents CRUD and older-bridge 404 errors`(): Unit = runBlocking {
        // MCP list
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "available": true,
                  "servers": [
                    {"name": "filesystem", "transport": "stdio", "command_or_url": "npx -y @mcp/fs", "enabled": true, "status": "ready"}
                  ],
                  "raw_output": "filesystem stdio npx -y @mcp/fs"
                }
                """.trimIndent()
            )
        )
        val mcpList = restClient.listMcpServers(baseUrl, "eco-tok")
        val req1 = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("GET", req1.method)
        assertEquals("/api/v1/ecosystem/mcp", req1.path)
        assertEquals("Bearer eco-tok", req1.getHeader("Authorization"))
        assertTrue(mcpList.available)
        assertEquals(1, mcpList.servers.size)
        assertEquals("filesystem", mcpList.servers[0].name)

        // MCP add
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"ok":true}"""))
        restClient.addMcpServer(
            baseUrl = baseUrl,
            token = "eco-tok",
            request = AddMcpServerRequest(
                name = "docs",
                transport = "http",
                url = "https://mcp.example.com"
            )
        )
        val req2 = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("POST", req2.method)
        assertEquals("/api/v1/ecosystem/mcp", req2.path)
        val addBody = req2.body.readUtf8()
        assertTrue(addBody.contains("\"name\":\"docs\""))
        assertTrue(addBody.contains("\"url\":\"https://mcp.example.com\""))

        // MCP disable + remove
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        restClient.setMcpServerEnabled(baseUrl, "eco-tok", "docs", enabled = false)
        val req3 = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("POST", req3.method)
        assertEquals("/api/v1/ecosystem/mcp/docs/disable", req3.path)

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        restClient.removeMcpServer(baseUrl, "eco-tok", "docs")
        val req4 = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("DELETE", req4.method)
        assertEquals("/api/v1/ecosystem/mcp/docs", req4.path)

        // Plugins list + install + enable + uninstall
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "available": true,
                  "plugins": [
                    {"name": "chrome-devtools", "version": "1.2.0", "description": "Browser debug", "enabled": false, "marketplace": "official"}
                  ]
                }
                """.trimIndent()
            )
        )
        val plugins = restClient.listPlugins(baseUrl, "eco-tok")
        val req5 = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("GET", req5.method)
        assertEquals("/api/v1/ecosystem/plugins", req5.path)
        assertEquals(1, plugins.plugins.size)
        assertEquals("1.2.0", plugins.plugins[0].version)

        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"ok":true}"""))
        restClient.installPlugin(baseUrl, "eco-tok", InstallPluginRequest(target = "official/figma"))
        val req6 = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("POST", req6.method)
        assertEquals("/api/v1/ecosystem/plugins/install", req6.path)
        assertTrue(req6.body.readUtf8().contains("\"target\":\"official/figma\""))

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        restClient.setPluginEnabled(baseUrl, "eco-tok", "chrome-devtools", enabled = true)
        val req7 = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("POST", req7.method)
        assertEquals("/api/v1/ecosystem/plugins/chrome-devtools/enable", req7.path)

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        restClient.uninstallPlugin(baseUrl, "eco-tok", "chrome-devtools")
        val req8 = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("DELETE", req8.method)
        assertEquals("/api/v1/ecosystem/plugins/chrome-devtools", req8.path)

        // Agents list
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"available":true,"agents":[{"name":"code-reviewer","description":"Reviews diffs","source":"builtin"}]}"""
            )
        )
        val agents = restClient.listAgents(baseUrl, "eco-tok")
        val req9 = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("GET", req9.method)
        assertEquals("/api/v1/ecosystem/agents", req9.path)
        assertEquals(1, agents.agents.size)
        assertEquals("code-reviewer", agents.agents[0].name)

        // Legacy 404 response
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":{"code":"NOT_FOUND","message":"not found"}}"""))
        try {
            restClient.listAgents(baseUrl, "eco-tok")
            fail("Expected 404 BridgeApiException")
        } catch (e: BridgeApiException) {
            assertEquals(404, e.httpStatus)
            assertEquals(ApiErrorCode.NOT_FOUND, e.errorCode)
        }
    }

    // -------------------------------------------------------------------------
    // 4. AgyMainViewModel StateFlow Integration Tests
    // -------------------------------------------------------------------------

    @Test
    fun `AgyMainViewModel streams slash commands, WS proxy_updated, ecosystem CRUD, and 404 fallbacks`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val fakeRepo = FakeAgyRepository()
            val srvWin = ServerProfile(id = "srv_win", name = "Windows PC", baseUrl = "http://100.64.0.10:8787", isOnline = true)
            val srvLegacy = ServerProfile(id = "srv_old", name = "Old Ubuntu", baseUrl = "http://100.64.0.11:8787", isOnline = true)
            fakeRepo.serversFlow.value = listOf(srvWin, srvLegacy)
            fakeRepo.serverPlatformsFlow.value = mapOf("srv_win" to "windows/amd64", "srv_old" to "linux/amd64")
            fakeRepo.sessionsByServer["srv_win"] = MutableStateFlow(
                listOf(SessionSummary(sessionId = "s_1", title = "Work", status = "idle"))
            )
            fakeRepo.commandsResponseBySession["srv_win::s_1"] = listOf(
                SlashCommandItem(name = "compact", description = "Compact context"),
                SlashCommandItem(name = "plan", description = "Plan steps")
            )

            val vm = AgyMainViewModel(fakeRepo)
            advanceUntilIdle()

            // Active session bound -> slash commands loaded automatically
            assertEquals("srv_win", vm.uiState.value.activeServerId)
            assertEquals("s_1", vm.uiState.value.activeSessionId)
            assertEquals(listOf("compact", "plan"), vm.uiState.value.availableCommands.map { it.bareName })
            assertTrue(vm.uiState.value.showProxyEntryInDrawer)

            // Live WS available_commands update propagates immediately
            fakeRepo.emitSessionCommands(
                "srv_win",
                "s_1",
                listOf(SlashCommandItem(name = "swarm", description = "Run swarm"))
            )
            advanceUntilIdle()
            assertEquals(listOf("swarm"), vm.uiState.value.availableCommands.map { it.bareName })

            // Live WS proxy.updated propagates immediately into UI state
            fakeRepo.proxyStatusesFlow.value = mapOf(
                "srv_win" to ProxyStatus(
                    mode = ProxyMode.SYSTEM,
                    source = "windows_registry",
                    enabled = true,
                    httpsProxy = "http://127.0.0.1:7897",
                    reloadPending = true,
                    activeTurns = 1
                )
            )
            advanceUntilIdle()
            assertNotNull(vm.uiState.value.proxyStatus)
            assertEquals("http://127.0.0.1:7897", vm.uiState.value.proxyStatus!!.displayProxyUrl)
            assertTrue(vm.uiState.value.proxyStatus!!.reloadPending)

            // One-tap reloadProxy clears reloadPending and shows snackbar
            vm.reloadProxy(force = true)
            advanceUntilIdle()
            assertFalse(vm.uiState.value.proxyStatus!!.reloadPending)
            assertFalse(vm.uiState.value.isUpdatingProxy)
            assertTrue(vm.uiState.value.snackbarMessage.orEmpty().contains("已重载"))

            // Mode toggle updateProxy switches to direct
            vm.updateProxy(mode = ProxyMode.DIRECT)
            advanceUntilIdle()
            assertEquals(ProxyMode.DIRECT, vm.uiState.value.proxyStatus!!.normalizedMode)

            // Ecosystem load + add MCP + toggle + remove + install plugin + agents
            vm.loadEcosystemAll()
            advanceUntilIdle()
            assertEquals(1, vm.uiState.value.mcpServers.size)
            assertEquals(1, vm.uiState.value.plugins.size)
            assertEquals(1, vm.uiState.value.agents.size)

            var addDialogClosed = false
            vm.addMcpServer(
                AddMcpServerRequest(name = "github", transport = "stdio", command = "npx", args = listOf("-y", "@mcp/github")),
                onSuccess = { addDialogClosed = true }
            )
            advanceUntilIdle()
            assertTrue(addDialogClosed)
            assertEquals(listOf("filesystem", "github"), vm.uiState.value.mcpServers.map { it.name })

            vm.setMcpServerEnabled("github", enabled = false)
            advanceUntilIdle()
            assertFalse(vm.uiState.value.mcpServers.first { it.name == "github" }.enabled)

            vm.removeMcpServer("github")
            advanceUntilIdle()
            assertEquals(listOf("filesystem"), vm.uiState.value.mcpServers.map { it.name })

            var installDialogClosed = false
            vm.installPlugin("official/figma", onSuccess = { installDialogClosed = true })
            advanceUntilIdle()
            assertTrue(installDialogClosed)
            assertEquals(2, vm.uiState.value.plugins.size)

            vm.uninstallPlugin("official/figma")
            advanceUntilIdle()
            assertEquals(1, vm.uiState.value.plugins.size)

            // Switch to older legacy bridge returning 404 -> gracefully marks unsupported flags
            fakeRepo.simulate404Servers.add("srv_old")
            vm.selectServer("srv_old")
            advanceUntilIdle()
            assertTrue(vm.uiState.value.availableCommands.isEmpty())
            assertNull(vm.uiState.value.proxyStatus)
            assertTrue(vm.uiState.value.mcpServers.isEmpty())

            vm.loadProxyStatus()
            vm.loadEcosystemAll()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.proxyUnsupported)
            assertTrue(vm.uiState.value.mcpUnsupported)
            assertTrue(vm.uiState.value.pluginsUnsupported)
            assertTrue(vm.uiState.value.agentsUnsupported)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `AgyMainViewModel auto-creates session on zero-session sendPrompt defaulting to last project or No Project`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val fakeRepo = FakeAgyRepository()
            val srv = ServerProfile(id = "srv_1", name = "Work PC", baseUrl = "http://127.0.0.1:8787", isOnline = true)
            fakeRepo.serversFlow.value = listOf(srv)
            fakeRepo.projectsByServer["srv_1"] = MutableStateFlow(
                listOf(
                    ProjectSummary(id = "proj_a", name = "Alpha", path = "C:\\dev\\alpha"),
                    ProjectSummary(id = "proj_b", name = "Beta", path = "C:\\dev\\beta")
                )
            )
            fakeRepo.sessionsByServer["srv_1"] = MutableStateFlow(emptyList())

            val vm = AgyMainViewModel(fakeRepo)
            advanceUntilIdle()

            // Zero sessions -> activeSessionId is null, defaults to first project (proj_a)
            assertNull(vm.uiState.value.activeSessionId)
            assertEquals("proj_a", vm.uiState.value.effectiveDraftProjectId)

            // Switch draft target to proj_b and send directly without calling createSession first
            vm.selectDraftProject("proj_b")
            assertEquals("proj_b", vm.uiState.value.effectiveDraftProjectId)

            vm.sendPrompt("Fix login bug")
            advanceUntilIdle()

            assertEquals(listOf("proj_b"), fakeRepo.createdSessionProjects)
            assertEquals(listOf("Fix login bug"), fakeRepo.sentPromptTexts)
            assertNotNull(vm.uiState.value.activeSessionId)
            assertEquals("proj_b", vm.uiState.value.lastProjectByServer["srv_1"])

            // Enter draft mode -> remembers last conversation's project (proj_b)
            vm.startNewDraft()
            advanceUntilIdle()
            assertNull(vm.uiState.value.activeSessionId)
            assertEquals("proj_b", vm.uiState.value.effectiveDraftProjectId)

            // Switch to No Project -> auto-creates session with projectId = null
            vm.selectDraftProject(com.agymobile.state.PROJECT_FILTER_NONE)
            assertEquals(com.agymobile.state.PROJECT_FILTER_NONE, vm.uiState.value.effectiveDraftProjectId)

            vm.sendPrompt("General question")
            advanceUntilIdle()

            assertEquals(listOf("proj_b", null), fakeRepo.createdSessionProjects)
            assertEquals(listOf("Fix login bug", "General question"), fakeRepo.sentPromptTexts)
            assertEquals(com.agymobile.state.PROJECT_FILTER_NONE, vm.uiState.value.lastProjectByServer["srv_1"])
        } finally {
            Dispatchers.resetMain()
        }
    }

    // -------------------------------------------------------------------------
    // Fake Repository for deterministic JVM ViewModel testing
    // -------------------------------------------------------------------------

    private class FakeAgyRepository : AgyRepositoryContract {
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
        val commandsFlows = mutableMapOf<String, MutableStateFlow<List<SlashCommandItem>>>()
        val commandsResponseBySession = mutableMapOf<String, List<SlashCommandItem>>()
        val simulate404Servers = mutableSetOf<String>()
        val createdSessionProjects = mutableListOf<String?>()
        val sentPromptTexts = mutableListOf<String>()
        private var createdCounter = 0

        private val mcpItems = mutableListOf(
            McpServerItem(name = "filesystem", transport = "stdio", commandOrUrl = "npx -y @mcp/fs", enabled = true)
        )
        private val pluginItems = mutableListOf(
            PluginItem(name = "chrome-devtools", version = "1.0.0", description = "Chrome debug", enabled = true, marketplace = "official")
        )
        private val agentItems = mutableListOf(
            AgentItem(name = "code-reviewer", description = "Reviews PRs", source = "builtin")
        )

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

        fun emitSessionCommands(serverId: String, sessionId: String, cmds: List<SlashCommandItem>) {
            commandsFlows.getOrPut("$serverId::$sessionId") { MutableStateFlow(emptyList()) }.value = cmds
        }

        private fun check404(serverId: String) {
            if (serverId in simulate404Servers) {
                throw BridgeApiException(404, ApiErrorCode.NOT_FOUND, "not found")
            }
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
            commandsFlows.getOrPut("$serverId::$sessionId") { MutableStateFlow(emptyList()) }.asStateFlow()

        override fun observeAgentActivity(serverId: String, sessionId: String): Flow<AgentActivity?> = MutableStateFlow(null)
        override fun observeQueuedPrompts(serverId: String, sessionId: String): StateFlow<List<QueuedPromptItem>> =
            MutableStateFlow(emptyList<QueuedPromptItem>()).asStateFlow()

        override suspend fun startMonitoringAllServers() = Unit
        override suspend fun connectServer(serverId: String) = Unit
        override suspend fun reconnectServerNow(serverId: String) = Unit
        override suspend fun refreshServer(serverId: String) = Unit
        override suspend fun markServerConnected(serverId: String, connectedAt: Long) {
            lastConnectedServerIdFlow.value = serverId
        }
        override fun saveRecentSessionConfig(serverId: String, model: String?, thinkingLevel: String?) = Unit

        override suspend fun pairServerFromUri(rawUri: String): Result<ServerProfile> = Result.failure(UnsupportedOperationException())
        override suspend fun pairServerManual(name: String, baseUrl: String, token: String): Result<ServerProfile> =
            Result.failure(UnsupportedOperationException())

        override suspend fun removeServer(serverId: String) = Unit

        override suspend fun createSession(
            serverId: String,
            projectId: String?,
            sandbox: Boolean,
            title: String?
        ): Result<SessionSummary> {
            createdSessionProjects.add(projectId)
            createdCounter += 1
            val sess = SessionSummary(
                sessionId = "sess_created_$createdCounter",
                projectId = projectId.orEmpty(),
                title = title ?: "Created $createdCounter",
                status = "idle"
            )
            val flow = sessionsByServer.getOrPut(serverId) { MutableStateFlow(emptyList()) }
            flow.value = listOf(sess) + flow.value
            return Result.success(sess)
        }

        override suspend fun activateSession(serverId: String, sessionId: String): Result<SessionConfigOptions> =
            Result.success(SessionConfigOptions())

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
            sentPromptTexts.add(text)
            return Result.success(PromptResponse())
        }

        override suspend fun cancelQueuedPrompt(serverId: String, sessionId: String, queueId: String): Result<Unit> = Result.success(Unit)
        override suspend fun sendQueuedPromptNow(serverId: String, sessionId: String, queueId: String): Result<PromptResponse> =
            Result.success(PromptResponse())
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
        ): Result<RewindSessionResponse> = Result.success(RewindSessionResponse(rewoundToSeq = targetSeq))
        override suspend fun forkSession(
            serverId: String,
            sessionId: String,
            upToSeq: Long?,
            title: String?,
            branchLabel: String?,
            initialPrompt: String?
        ): Result<ForkSessionResponse> = Result.failure(UnsupportedOperationException())
        override suspend fun listSessionBranches(serverId: String, sessionId: String): Result<SessionBranchesResponse> =
            Result.success(SessionBranchesResponse(rootSessionId = sessionId, currentSessionId = sessionId))
        override suspend fun askSessionBtw(serverId: String, sessionId: String, question: String): Result<BtwResponse> =
            Result.success(BtwResponse(question = question, answer = "ok"))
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

        override suspend fun getProxyStatus(serverId: String): Result<ProxyStatus> = runCatching {
            check404(serverId)
            proxyStatusesFlow.value[serverId] ?: ProxyStatus(mode = ProxyMode.SYSTEM, enabled = true, httpsProxy = "http://127.0.0.1:7897")
        }

        override suspend fun updateProxy(serverId: String, request: UpdateProxyRequest): Result<ProxyStatus> = runCatching {
            check404(serverId)
            val next = ProxyStatus(
                mode = request.mode,
                source = request.mode,
                enabled = request.mode != ProxyMode.DIRECT,
                manualUrl = request.manualUrl.orEmpty(),
                httpsProxy = if (request.mode == ProxyMode.MANUAL) request.manualUrl.orEmpty() else "",
                reloadPending = false
            )
            proxyStatusesFlow.value = proxyStatusesFlow.value + (serverId to next)
            next
        }

        override suspend fun reloadProxy(serverId: String, force: Boolean): Result<ProxyStatus> = runCatching {
            check404(serverId)
            val current = proxyStatusesFlow.value[serverId] ?: ProxyStatus(mode = ProxyMode.SYSTEM)
            val reloaded = current.copy(reloadPending = false, activeTurns = 0)
            proxyStatusesFlow.value = proxyStatusesFlow.value + (serverId to reloaded)
            reloaded
        }

        override suspend fun getSystemPermissions(serverId: String): Result<SystemPermissionsStatus> = runCatching {
            check404(serverId)
            SystemPermissionsStatus(autoApproveAll = false)
        }

        override suspend fun updateSystemPermissions(
            serverId: String,
            autoApproveAll: Boolean
        ): Result<SystemPermissionsStatus> = runCatching {
            check404(serverId)
            SystemPermissionsStatus(autoApproveAll = autoApproveAll)
        }

        override suspend fun getSessionCommands(serverId: String, sessionId: String): Result<List<SlashCommandItem>> = runCatching {
            check404(serverId)
            val list = commandsResponseBySession["$serverId::$sessionId"].orEmpty()
            emitSessionCommands(serverId, sessionId, list)
            list
        }

        override suspend fun listMcpServers(serverId: String): Result<McpListResponse> = runCatching {
            check404(serverId)
            McpListResponse(available = true, servers = mcpItems.toList())
        }

        override suspend fun addMcpServer(serverId: String, request: AddMcpServerRequest): Result<Unit> = runCatching {
            check404(serverId)
            mcpItems.add(
                McpServerItem(
                    name = request.name,
                    transport = request.transport,
                    commandOrUrl = request.url.ifBlank { (listOf(request.command) + request.args).joinToString(" ").trim() },
                    enabled = true
                )
            )
        }

        override suspend fun setMcpServerEnabled(serverId: String, name: String, enabled: Boolean): Result<Unit> = runCatching {
            check404(serverId)
            val idx = mcpItems.indexOfFirst { it.name == name }
            if (idx >= 0) mcpItems[idx] = mcpItems[idx].copy(enabled = enabled)
        }

        override suspend fun removeMcpServer(serverId: String, name: String): Result<Unit> = runCatching {
            check404(serverId)
            mcpItems.removeAll { it.name == name }
        }

        override suspend fun listPlugins(serverId: String): Result<PluginListResponse> = runCatching {
            check404(serverId)
            PluginListResponse(available = true, plugins = pluginItems.toList())
        }

        override suspend fun installPlugin(serverId: String, target: String): Result<Unit> = runCatching {
            check404(serverId)
            pluginItems.add(PluginItem(name = target, version = "1.0.0", enabled = true))
        }

        override suspend fun setPluginEnabled(serverId: String, name: String, enabled: Boolean): Result<Unit> = runCatching {
            check404(serverId)
            val idx = pluginItems.indexOfFirst { it.name == name }
            if (idx >= 0) pluginItems[idx] = pluginItems[idx].copy(enabled = enabled)
        }

        override suspend fun uninstallPlugin(serverId: String, name: String): Result<Unit> = runCatching {
            check404(serverId)
            pluginItems.removeAll { it.name == name }
        }

        override suspend fun listAgents(serverId: String): Result<AgentListResponse> = runCatching {
            check404(serverId)
            AgentListResponse(available = true, agents = agentItems.toList())
        }

        override fun setHideLowRiskOnLockscreen(hide: Boolean) {
            hideLowRiskFlow.value = hide
        }
    }
}
