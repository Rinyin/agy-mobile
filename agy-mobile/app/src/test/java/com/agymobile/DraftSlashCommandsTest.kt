package com.agymobile

import android.content.SharedPreferences
import android.net.Uri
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
import com.agymobile.model.PromptMode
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
import com.agymobile.state.AgyMainViewModel
import com.agymobile.ui.screens.buildSlashTriggerDraftText
import com.agymobile.ui.screens.resolveComposerSlashPopoverState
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
class DraftSlashCommandsTest {

    @Test
    fun `ServerInfo parses optional top-level available_commands and stays backward compatible when omitted or null`() {
        val snakeCase = AgyJson.decodeFromString(
            ServerInfo.serializer(),
            """
            {
              "server_name": "ubuntu-dev",
              "available_commands": [
                {"name": "compact", "description": "Compact context"},
                {"name": "/plan", "description": "Create plan", "input_hint": "<goal>"}
              ]
            }
            """.trimIndent()
        )
        assertEquals(2, snakeCase.availableCommands.size)
        assertEquals("compact", snakeCase.availableCommands[0].bareName)
        assertEquals("", snakeCase.availableCommands[0].inputHint)
        assertEquals("plan", snakeCase.availableCommands[1].bareName)
        assertEquals("<goal>", snakeCase.availableCommands[1].inputHint)

        val camelCase = AgyJson.decodeFromString(
            ServerInfo.serializer(),
            """{"server_name":"mac-dev","availableCommands":[{"name":"review","description":"Review diff"}]}"""
        )
        assertEquals(listOf("review"), camelCase.availableCommands.map { it.bareName })

        val omitted = AgyJson.decodeFromString(
            ServerInfo.serializer(),
            """{"server_name":"legacy-bridge"}"""
        )
        assertTrue(omitted.availableCommands.isEmpty())

        val explicitNull = AgyJson.decodeFromString(
            ServerInfo.serializer(),
            """{"server_name":"null-bridge","available_commands":null}"""
        )
        assertTrue(explicitNull.availableCommands.isEmpty())
    }

    @Test
    fun `BridgeRestClient prewarmSessionWithResult parses optional available_commands safely`(): Unit = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val restClient = BridgeRestClient()

            server.enqueue(
                MockResponse().setResponseCode(202).setBody(
                    """{"status":"hit_ready","available_commands":[{"name":"compact","description":"Compact history"},{"name":"plan","description":"Plan task"}]}"""
                )
            )
            val hydrated = restClient.prewarmSessionWithResult(baseUrl, "tok_1", "repo_a", false)
            assertTrue(hydrated.supported)
            assertEquals(listOf("compact", "plan"), hydrated.availableCommands.map { it.bareName })

            server.enqueue(MockResponse().setResponseCode(202).setBody("""{"status":"queued"}"""))
            val withoutField = restClient.prewarmSessionWithResult(baseUrl, "tok_1", "repo_a", false)
            assertTrue(withoutField.supported)
            assertTrue(withoutField.availableCommands.isEmpty())

            server.enqueue(MockResponse().setResponseCode(204).setBody(""))
            val emptyBody = restClient.prewarmSessionWithResult(baseUrl, "tok_1", "repo_a", false)
            assertTrue(emptyBody.supported)
            assertTrue(emptyBody.availableCommands.isEmpty())

            server.enqueue(MockResponse().setResponseCode(404))
            val unsupported = restClient.prewarmSessionWithResult(baseUrl, "tok_1", "repo_a", false)
            assertFalse(unsupported.supported)
            assertTrue(unsupported.availableCommands.isEmpty())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `command template persistence normalizes, guards against empty overwrite, isolates servers, and removes cleanly`() {
        val prefs = InMemorySharedPreferences()
        val rawSrv1 = listOf(
            SlashCommandItem(name = " /compact ", description = " Compact context "),
            SlashCommandItem(name = "COMPACT", description = "Duplicate ignored"),
            SlashCommandItem(name = "   ", description = "Blank ignored"),
            SlashCommandItem(name = "plan", description = "Draft plan", inputHint = " <task> ")
        )
        val rawSrv2 = listOf(
            SlashCommandItem(name = "status", description = "Show status")
        )

        AgyRepository.persistCommandTemplateToPrefs(prefs, "srv_1", rawSrv1)
        AgyRepository.persistCommandTemplateToPrefs(prefs, "srv_2", rawSrv2)

        // Empty list must never wipe previously persisted commands.
        AgyRepository.persistCommandTemplateToPrefs(prefs, "srv_1", emptyList())
        AgyRepository.persistCommandTemplateToPrefs(prefs, "srv_1", listOf(SlashCommandItem(name = " / ")))

        val loaded = AgyRepository.loadCommandTemplatesFromPrefs(prefs)
        assertEquals(
            listOf(
                SlashCommandItem(name = "compact", description = "Compact context", inputHint = ""),
                SlashCommandItem(name = "plan", description = "Draft plan", inputHint = "<task>")
            ),
            loaded["srv_1"]
        )
        assertEquals(rawSrv2, loaded["srv_2"])

        AgyRepository.removeCommandTemplateFromPrefs(prefs, "srv_1")
        val afterRemove = AgyRepository.loadCommandTemplatesFromPrefs(prefs)
        assertNull(afterRemove["srv_1"])
        assertEquals(rawSrv2, afterRemove["srv_2"])
    }

    @Test
    fun `applyServerInfoConfig forwards normalized available_commands and skips empty list`() {
        val recorded = mutableListOf<List<SlashCommandItem>>()
        AgyRepository.applyServerInfoConfig(
            serverId = "srv_1",
            info = ServerInfo(
                availableCommands = listOf(
                    SlashCommandItem(name = "/compact", description = "Compact"),
                    SlashCommandItem(name = "compact", description = "Duplicate"),
                    SlashCommandItem(name = "review", description = "Review")
                )
            ),
            manuallySelectedServers = emptySet(),
            onRecordTemplate = {},
            onSaveRecentConfig = { _, _ -> },
            onRecordCommands = { recorded.add(it) }
        )
        assertEquals(1, recorded.size)
        assertEquals(listOf("compact", "review"), recorded.single().map { it.name })

        AgyRepository.applyServerInfoConfig(
            serverId = "srv_1",
            info = ServerInfo(availableCommands = emptyList()),
            manuallySelectedServers = emptySet(),
            onRecordTemplate = {},
            onSaveRecentConfig = { _, _ -> },
            onRecordCommands = { recorded.add(it) }
        )
        assertEquals(1, recorded.size)
    }

    @Test
    fun `ViewModel hydrates draft commands, falls back cleanly when opening session, and isolates servers`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = SlashTestFakeRepository()
            repo.serversFlow.value = listOf(
                ServerProfile(id = "srv_1", name = "DevBox", baseUrl = "http://10.0.0.1:8787"),
                ServerProfile(id = "srv_2", name = "WorkBox", baseUrl = "http://10.0.0.2:8787"),
                ServerProfile(id = "srv_3", name = "FreshBox", baseUrl = "http://10.0.0.3:8787")
            )
            val initialSrv1 = listOf(SlashCommandItem("compact", "Compact"), SlashCommandItem("plan", "Plan"))
            val refreshedSrv1 = initialSrv1 + SlashCommandItem("review", "Review")
            val sessionAuthoritative = listOf(SlashCommandItem("compact", "Compact"), SlashCommandItem("deploy", "Deploy"))
            val srv2Commands = listOf(SlashCommandItem("help", "Help"))

            repo.setDraftCommands("srv_1", initialSrv1)
            repo.setDraftCommands("srv_2", srv2Commands)

            val vm = AgyMainViewModel(repo)
            advanceUntilIdle()
            assertNull(vm.uiState.value.activeSessionId)
            assertEquals(listOf("compact", "plan"), vm.uiState.value.availableCommands.map { it.bareName })

            // Live hydration from GET /api/v1/info updates draft commands immediately.
            repo.queuedInfoByServer["srv_1"] = ServerInfo(availableCommands = refreshedSrv1)
            vm.refreshServerData()
            advanceUntilIdle()
            assertEquals(listOf("compact", "plan", "review"), vm.uiState.value.availableCommands.map { it.bareName })

            // Entering a session before WS available_commands_update arrives retains srv_1 draft fallback.
            repo.sessionsByServer.getOrPut("srv_1") { MutableStateFlow(emptyList()) }.value = listOf(
                SessionSummary(sessionId = "sess_1", title = "Existing")
            )
            vm.selectSession("sess_1")
            advanceUntilIdle()
            assertEquals("sess_1", vm.uiState.value.activeSessionId)
            assertEquals(listOf("compact", "plan", "review"), vm.uiState.value.availableCommands.map { it.bareName })

            // Once the active session emits its own non-empty list, authoritative commands win.
            repo.setSessionCommands("srv_1", "sess_1", sessionAuthoritative)
            advanceUntilIdle()
            assertEquals(listOf("compact", "deploy"), vm.uiState.value.availableCommands.map { it.bareName })

            // Subsequent explicit empty command list from that active session stays authoritative.
            repo.setSessionCommands("srv_1", "sess_1", emptyList())
            advanceUntilIdle()
            assertTrue(vm.uiState.value.availableCommands.isEmpty())

            // Returning to a new draft rebinds srv_1's cached server command template.
            vm.startNewDraft()
            advanceUntilIdle()
            assertNull(vm.uiState.value.activeSessionId)
            assertEquals(listOf("compact", "plan", "review"), vm.uiState.value.availableCommands.map { it.bareName })

            // Switching servers never leaks srv_1's commands.
            vm.selectServer("srv_2")
            advanceUntilIdle()
            assertEquals(listOf("help"), vm.uiState.value.availableCommands.map { it.bareName })

            vm.selectServer("srv_3")
            advanceUntilIdle()
            assertTrue(vm.uiState.value.availableCommands.isEmpty())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `ViewModel restores composerText on rejected draft or empty btw and sends regular draft slash commands verbatim`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = SlashTestFakeRepository()
            repo.serversFlow.value = listOf(
                ServerProfile(id = "srv_1", name = "DevBox", baseUrl = "http://10.0.0.1:8787")
            )

            val vm = AgyMainViewModel(repo)
            advanceUntilIdle()
            assertNull(vm.uiState.value.activeSessionId)

            // Draft `/btw <question>` must NOT create a session and must restore typed input.
            vm.sendPrompt("/btw what is this repo?", mode = PromptMode.AUTO)
            advanceUntilIdle()
            assertNull(vm.uiState.value.activeSessionId)
            assertEquals(0, repo.createdSessionCount)
            assertEquals("/btw what is this repo?", vm.uiState.value.composerText)
            assertNotNull(vm.uiState.value.snackbarMessage)
            assertTrue(vm.uiState.value.snackbarMessage!!.contains("/btw"))

            // Empty `/btw` restores input as well.
            vm.updateComposerText("")
            vm.consumeSnackbar()
            vm.sendPrompt("/btw", mode = PromptMode.AUTO)
            advanceUntilIdle()
            assertEquals(0, repo.createdSessionCount)
            assertEquals("/btw", vm.uiState.value.composerText)
            assertNotNull(vm.uiState.value.snackbarMessage)

            // Direct askSessionBtw in draft mode also restores the command text.
            vm.updateComposerText("")
            vm.consumeSnackbar()
            vm.askSessionBtw("quick check")
            advanceUntilIdle()
            assertEquals("/btw quick check", vm.uiState.value.composerText)
            assertNotNull(vm.uiState.value.snackbarMessage)

            // Regular ACP slash command lazily creates a session and forwards verbatim text.
            vm.updateComposerText("")
            vm.sendPrompt("/plan outline next release", mode = PromptMode.AUTO)
            advanceUntilIdle()
            assertEquals(1, repo.createdSessionCount)
            assertEquals(listOf("/plan outline next release"), repo.sentPrompts)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `resolveComposerSlashPopoverState enforces canCompose, excludes btw in draft, and handles bare slash empty hint`() {
        val serverCommands = listOf(
            SlashCommandItem("compact", "Compact history"),
            SlashCommandItem("plan", "Plan mode"),
            SlashCommandItem("btw", "Side question")
        )

        // Disconnected without server or session -> hidden even on bare `/`.
        val noServer = resolveComposerSlashPopoverState(
            availableCommands = serverCommands,
            draftText = "/",
            canCompose = false,
            hasSession = false,
            dismissedForText = null
        )
        assertFalse(noServer.isVisible)

        // Draft mode with server connected -> shows dynamic server commands and excludes session-only `/btw`.
        val draftBare = resolveComposerSlashPopoverState(
            availableCommands = serverCommands,
            draftText = "/",
            canCompose = true,
            hasSession = false,
            dismissedForText = null
        )
        assertTrue(draftBare.isVisible)
        assertFalse(draftBare.showColdDraftEmptyHint)
        assertEquals(listOf("compact", "plan"), draftBare.commands.map { it.bareName })

        // Draft prefix filter matches dynamic command cleanly.
        val draftFiltered = resolveComposerSlashPopoverState(
            availableCommands = serverCommands,
            draftText = "/co",
            canCompose = true,
            hasSession = false,
            dismissedForText = null
        )
        assertTrue(draftFiltered.isVisible)
        assertEquals(listOf("compact"), draftFiltered.commands.map { it.bareName })

        // Cold draft with zero dynamic commands (or only `/btw`) shows non-blocking empty hint on bare `/`.
        val coldDraftBare = resolveComposerSlashPopoverState(
            availableCommands = listOf(SlashCommandItem("btw", "Side question")),
            draftText = "/",
            canCompose = true,
            hasSession = false,
            dismissedForText = null
        )
        assertTrue(coldDraftBare.isVisible)
        assertTrue(coldDraftBare.commands.isEmpty())
        assertTrue(coldDraftBare.showColdDraftEmptyHint)

        // Unmatched non-empty prefix stays hidden even in cold draft.
        val coldDraftUnmatched = resolveComposerSlashPopoverState(
            availableCommands = emptyList(),
            draftText = "/nonexistent",
            canCompose = true,
            hasSession = false,
            dismissedForText = null
        )
        assertFalse(coldDraftUnmatched.isVisible)

        // Explicit dismissal suppresses popover for the same draft text.
        val dismissed = resolveComposerSlashPopoverState(
            availableCommands = serverCommands,
            draftText = "/",
            canCompose = true,
            hasSession = false,
            dismissedForText = "/"
        )
        assertFalse(dismissed.isVisible)

        // Active session merges built-in `/btw` and never shows the cold-draft empty hint.
        val activeSession = resolveComposerSlashPopoverState(
            availableCommands = listOf(SlashCommandItem("compact", "Compact history")),
            draftText = "/",
            canCompose = true,
            hasSession = true,
            dismissedForText = null
        )
        assertTrue(activeSession.isVisible)
        assertFalse(activeSession.showColdDraftEmptyHint)
        assertEquals(listOf("compact", "btw"), activeSession.commands.map { it.bareName })

        // Helper for `+` menu slash-command entry.
        assertEquals("/", buildSlashTriggerDraftText(""))
        assertEquals("/", buildSlashTriggerDraftText("   "))
        assertEquals("/", buildSlashTriggerDraftText("/"))
        assertEquals("/co", buildSlashTriggerDraftText("/co"))
        assertEquals("/comp", buildSlashTriggerDraftText("comp"))
        assertEquals("/hello world", buildSlashTriggerDraftText("hello world"))
    }

    private class InMemorySharedPreferences : SharedPreferences {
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
                if (key != null) {
                    if (value == null) removals.add(key) else pending[key] = value
                }
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) {
                    if (values == null) removals.add(key) else pending[key] = LinkedHashSet(values)
                }
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.add(key)
                    pending.remove(key)
                }
            }

            override fun clear(): SharedPreferences.Editor = apply {
                clearAll = true
                pending.clear()
                removals.clear()
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                data.putAll(pending)
            }
        }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    private class SlashTestFakeRepository : AgyRepositoryContract {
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
        private val draftCommandsByServer = mutableMapOf<String, MutableStateFlow<List<SlashCommandItem>>>()
        private val sessionCommandsByKey = mutableMapOf<String, MutableStateFlow<List<SlashCommandItem>>>()

        val queuedInfoByServer = mutableMapOf<String, ServerInfo>()
        val sentPrompts = mutableListOf<String>()
        var createdSessionCount = 0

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

        fun setDraftCommands(serverId: String, commands: List<SlashCommandItem>) {
            val normalized = AgyRepository.normalizeCommandTemplate(commands)
            if (normalized.isEmpty()) return
            draftCommandsByServer.getOrPut(serverId) { MutableStateFlow(emptyList()) }.value = normalized
        }

        fun setSessionCommands(serverId: String, sessionId: String, commands: List<SlashCommandItem>) {
            sessionCommandsByKey.getOrPut("$serverId::$sessionId") { MutableStateFlow(emptyList()) }.value = commands
        }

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

        override fun observeServerDraftCommands(serverId: String): StateFlow<List<SlashCommandItem>> =
            draftCommandsByServer.getOrPut(serverId) { MutableStateFlow(emptyList()) }.asStateFlow()

        override fun observeSessionCommands(serverId: String, sessionId: String): StateFlow<List<SlashCommandItem>> =
            sessionCommandsByKey.getOrPut("$serverId::$sessionId") { MutableStateFlow(emptyList()) }.asStateFlow()

        override fun observeAgentActivity(serverId: String, sessionId: String): Flow<AgentActivity?> =
            MutableStateFlow(null)

        override fun observeQueuedPrompts(serverId: String, sessionId: String): StateFlow<List<QueuedPromptItem>> =
            MutableStateFlow(emptyList<QueuedPromptItem>()).asStateFlow()

        override suspend fun startMonitoringAllServers() = Unit
        override suspend fun connectServer(serverId: String) = Unit
        override suspend fun reconnectServerNow(serverId: String) = Unit

        override suspend fun refreshServer(serverId: String) {
            val info = queuedInfoByServer[serverId] ?: return
            AgyRepository.applyServerInfoConfig(
                serverId = serverId,
                info = info,
                manuallySelectedServers = emptySet(),
                onRecordTemplate = {},
                onSaveRecentConfig = { _, _ -> },
                onRecordCommands = { setDraftCommands(serverId, it) }
            )
        }

        override suspend fun markServerConnected(serverId: String, connectedAt: Long) {
            lastConnectedServerIdFlow.value = serverId
        }

        override fun saveRecentSessionConfig(serverId: String, model: String?, thinkingLevel: String?) = Unit

        override suspend fun pairServerFromUri(rawUri: String): Result<ServerProfile> =
            Result.failure(UnsupportedOperationException())

        override suspend fun pairServerManual(name: String, baseUrl: String, token: String): Result<ServerProfile> =
            Result.failure(UnsupportedOperationException())

        override suspend fun removeServer(serverId: String) {
            draftCommandsByServer.remove(serverId)?.value = emptyList()
            serversFlow.update { list -> list.filterNot { it.id == serverId } }
        }

        override suspend fun createSession(
            serverId: String,
            projectId: String?,
            sandbox: Boolean,
            title: String?
        ): Result<SessionSummary> {
            createdSessionCount++
            val sid = "sess_$createdSessionCount"
            val sess = SessionSummary(sessionId = sid, projectId = projectId.orEmpty(), title = title.orEmpty())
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
