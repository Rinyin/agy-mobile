package com.agymobile

import android.content.SharedPreferences
import android.net.Uri
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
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
import com.agymobile.model.FileContentResponse
import com.agymobile.model.FileTreeResponse
import com.agymobile.model.ForkSessionResponse
import com.agymobile.model.GitDiffResponse
import com.agymobile.model.GitLogResponse
import com.agymobile.model.GitStatusResponse
import com.agymobile.model.McpListResponse
import com.agymobile.model.ModeOption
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
import com.agymobile.model.SessionConfigTemplate
import com.agymobile.model.SessionSummary
import com.agymobile.model.SlashCommandItem
import com.agymobile.model.SystemPermissionsStatus
import com.agymobile.model.UpdateProxyRequest
import com.agymobile.state.AgyMainViewModel
import com.agymobile.ui.components.COLD_DRAFT_EMPTY_HINT
import com.agymobile.ui.components.ComposerPlusMenuPage
import com.agymobile.ui.components.computeComposerPopupOffset
import com.agymobile.ui.components.resolveComposerModeSummary
import com.agymobile.ui.components.resolveComposerModelSummary
import com.agymobile.ui.components.resolveSubPageEmptyHint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DraftConfigPickerTest {

    @Test
    fun `ServerInfo parses optional config_template and stays backward compatible when omitted or null`() {
        val withTemplate = AgyJson.decodeFromString(
            ServerInfo.serializer(),
            """
            {
              "server_name": "ubuntu-dev",
              "bridge_version": "0.8.0",
              "recent_config": {
                "model": "claude-sonnet-4",
                "thinking_level": "high"
              },
              "config_template": {
                "config_options": [
                  {
                    "id": "model",
                    "name": "Model",
                    "category": "model",
                    "current_value": "gemini-default",
                    "options": [
                      {"value": "gemini-default", "label": "Gemini Default"},
                      {"value": "claude-sonnet-4", "label": "Claude Sonnet 4"}
                    ]
                  },
                  {
                    "id": "thinking_budget",
                    "name": "Thinking Budget",
                    "category": "thinking_budget",
                    "current_value": "medium",
                    "options": [
                      {"value": "low", "label": "Low"},
                      {"value": "medium", "label": "Medium"},
                      {"value": "high", "label": "High"}
                    ]
                  }
                ],
                "modes": [
                  {"id": "code", "name": "Code", "description": "Default coding mode"},
                  {"id": "plan", "name": "Plan", "description": "Read-only planning"}
                ],
                "current_mode_id": "code"
              }
            }
            """.trimIndent()
        )
        val template = withTemplate.configTemplate
        assertNotNull(template)
        assertTrue(template!!.hasAnyOptions)
        val cfg = template.toSessionConfigOptions()
        assertEquals("gemini-default", cfg.modelOption?.currentValue)
        assertEquals(2, cfg.modelOption?.options?.size)
        assertEquals("medium", RecentSessionConfigHelper.resolveThinkingOption(cfg)?.currentValue)
        assertEquals(listOf("code", "plan"), cfg.resolvedModes.map { it.id })
        assertEquals("code", cfg.resolvedCurrentModeId)

        // Legacy bridge omitting config_template
        val legacy = AgyJson.decodeFromString(
            ServerInfo.serializer(),
            """{"server_name": "legacy-box", "bridge_version": "0.5.0"}"""
        )
        assertNull(legacy.configTemplate)

        // Null / empty template fields decode gracefully without throwing
        val nullFields = AgyJson.decodeFromString(
            ServerInfo.serializer(),
            """
            {
              "server_name": "cold-box",
              "config_template": {
                "config_options": null,
                "modes": null,
                "current_mode_id": null
              }
            }
            """.trimIndent()
        )
        assertNotNull(nullFields.configTemplate)
        assertFalse(nullFields.configTemplate!!.hasAnyOptions)
    }

    @Test
    fun `SharedPrefs persists config templates safely across cold init and ignores malformed entries`() {
        val prefs = InMemorySharedPreferences()
        val template = SessionConfigOptions(
            configOptions = listOf(
                ConfigOption(
                    id = "model",
                    name = "Model",
                    category = "model",
                    currentValue = "gemini-default",
                    options = listOf(
                        ConfigOptionChoice("gemini-default", "Gemini Default"),
                        ConfigOptionChoice("claude-sonnet-4", "Claude Sonnet 4")
                    )
                ),
                ConfigOption(
                    id = "thinking_budget",
                    name = "Thinking",
                    category = "thinking_budget",
                    currentValue = "medium",
                    options = listOf(
                        ConfigOptionChoice("low", "Low"),
                        ConfigOptionChoice("high", "High")
                    )
                )
            ),
            modes = listOf(
                ModeOption("code", "Code", "Coding"),
                ModeOption("plan", "Plan", "Planning")
            ),
            currentModeId = "code"
        )

        AgyRepository.persistConfigTemplateToPrefs(prefs, "srv_1", template)
        // Corrupt & non-string & empty entries alongside valid entry
        prefs.edit()
            .putString("config_template_v1_corrupt", "{bad json!!")
            .putInt("config_template_v1_wrong_type", 42)
            .putString("config_template_v1_empty", """{"config_options":[],"modes":[]}""")
            .apply()

        // Ensure zero secret tokens or sensitive keys are stored in prefs
        assertTrue(prefs.all.keys.none { it.contains("token", ignoreCase = true) || it.contains("secret", ignoreCase = true) })

        val loaded = AgyRepository.loadConfigTemplatesFromPrefs(prefs)
        assertEquals(setOf("srv_1"), loaded.keys)
        val restored = loaded["srv_1"]!!
        assertEquals(2, restored.modelOption?.options?.size)
        assertEquals("code", restored.resolvedCurrentModeId)
        assertEquals(2, restored.resolvedModes.size)

        // Overlaying valid preference succeeds; deprecated/missing model falls back to template default
        val withValidPref = RecentSessionConfigHelper.buildDraftConfig(
            template = restored,
            preference = RecentSessionConfig(model = "claude-sonnet-4", thinkingLevel = "high")
        )
        assertEquals("claude-sonnet-4", withValidPref.modelOption?.currentValue)
        assertEquals("high", RecentSessionConfigHelper.resolveThinkingOption(withValidPref)?.currentValue)

        val withUnavailablePref = RecentSessionConfigHelper.buildDraftConfig(
            template = restored,
            preference = RecentSessionConfig(model = "removed-model-x", thinkingLevel = "medium")
        )
        assertEquals("gemini-default", withUnavailablePref.modelOption?.currentValue)

        // Removing server prunes persisted template
        AgyRepository.removeConfigTemplateFromPrefs(prefs, "srv_1")
        assertTrue(AgyRepository.loadConfigTemplatesFromPrefs(prefs).isEmpty())
    }

    @Test
    fun `draftModelManuallySelected blocks refreshServer recent_config overwrite while preserving template hydration`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            // Pure repository-level helper check
            val infoFromServer = ServerInfo(
                name = "DevBox",
                recentConfig = RecentSessionConfig(model = "gemini-default", thinkingLevel = "low"),
                configTemplate = SessionConfigTemplate(
                    configOptions = listOf(
                        ConfigOption(
                            id = "model",
                            category = "model",
                            currentValue = "gemini-default",
                            options = listOf(
                                ConfigOptionChoice("gemini-default", "Gemini Default"),
                                ConfigOptionChoice("claude-sonnet-4", "Claude Sonnet 4"),
                                ConfigOptionChoice("gemini-pro", "Gemini Pro")
                            )
                        )
                    ),
                    modes = listOf(ModeOption("code", "Code"), ModeOption("plan", "Plan")),
                    currentModeId = "code"
                )
            )
            var recordedTemplate: SessionConfigOptions? = null
            var savedRecent: Pair<String?, String?>? = null
            AgyRepository.applyServerInfoConfig(
                serverId = "srv_1",
                info = infoFromServer,
                manuallySelectedServers = setOf("srv_1"),
                onRecordTemplate = { recordedTemplate = it },
                onSaveRecentConfig = { m, t -> savedRecent = m to t }
            )
            assertNotNull(recordedTemplate)
            assertEquals(3, recordedTemplate?.modelOption?.options?.size)
            assertNull(savedRecent)

            // End-to-end ViewModel check
            val repo = DraftTestFakeRepository()
            repo.serversFlow.value = listOf(
                ServerProfile(id = "srv_1", name = "DevBox", baseUrl = "http://10.0.0.1:8787"),
                ServerProfile(id = "srv_2", name = "OtherBox", baseUrl = "http://10.0.0.2:8787")
            )
            repo.setServerTemplate("srv_1", infoFromServer.configTemplate!!.toSessionConfigOptions())

            val vm = AgyMainViewModel(repo)
            advanceUntilIdle()
            assertNull(vm.uiState.value.activeSessionId)
            assertFalse(vm.uiState.value.draftModelManuallySelected)

            // User explicitly selects model in empty draft state
            vm.updateSessionConfig(model = "claude-sonnet-4")
            advanceUntilIdle()
            assertTrue(vm.uiState.value.draftModelManuallySelected)
            assertTrue("srv_1" in repo.manuallySelectedDraftServers)
            assertEquals("claude-sonnet-4", vm.uiState.value.activeSessionConfig.modelOption?.currentValue)

            // Background refreshServer returns stale recent_config -> MUST NOT overwrite user's manual choice,
            // while updated config_template choices ARE refreshed
            repo.queuedInfoByServer["srv_1"] = infoFromServer.copy(
                configTemplate = SessionConfigTemplate(
                    configOptions = listOf(
                        ConfigOption(
                            id = "model",
                            category = "model",
                            currentValue = "gemini-default",
                            options = listOf(
                                ConfigOptionChoice("gemini-default", "Gemini Default"),
                                ConfigOptionChoice("claude-sonnet-4", "Claude Sonnet 4"),
                                ConfigOptionChoice("gemini-pro", "Gemini Pro"),
                                ConfigOptionChoice("o3-mini", "O3 Mini")
                            )
                        )
                    ),
                    modes = listOf(ModeOption("code", "Code"), ModeOption("plan", "Plan")),
                    currentModeId = "code"
                )
            )
            vm.refreshServerData()
            advanceUntilIdle()
            assertEquals("claude-sonnet-4", vm.uiState.value.activeSessionConfig.modelOption?.currentValue)
            assertEquals(4, vm.uiState.value.activeSessionConfig.modelOption?.options?.size)
            assertTrue(vm.uiState.value.draftModelManuallySelected)

            // Server change resets draftModelManuallySelected cleanly
            vm.selectServer("srv_2")
            advanceUntilIdle()
            assertFalse(vm.uiState.value.draftModelManuallySelected)
            assertFalse("srv_1" in repo.manuallySelectedDraftServers)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `draftMode and draftAutoApproveAll are retained in draft, rendered accurately, and applied post-create on send`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = DraftTestFakeRepository()
            repo.serversFlow.value = listOf(
                ServerProfile(id = "srv_1", name = "DevBox", baseUrl = "http://10.0.0.1:8787")
            )
            val template = SessionConfigOptions(
                configOptions = listOf(
                    ConfigOption(
                        id = "model",
                        category = "model",
                        currentValue = "gemini-default",
                        options = listOf(
                            ConfigOptionChoice("gemini-default", "Gemini Default"),
                            ConfigOptionChoice("claude-sonnet-4", "Claude Sonnet 4")
                        )
                    )
                ),
                modes = listOf(
                    ModeOption("code", "Code"),
                    ModeOption("plan", "Plan")
                ),
                currentModeId = "code"
            )
            repo.setServerTemplate("srv_1", template)

            val vm = AgyMainViewModel(repo)
            advanceUntilIdle()
            assertNull(vm.uiState.value.activeSessionId)

            // 1. Selecting non-bypass mode in draft updates draftMode & UI summary without PATCH
            vm.updateSessionConfig(mode = "plan")
            advanceUntilIdle()
            assertEquals("plan", vm.uiState.value.draftMode)
            assertFalse(vm.uiState.value.draftAutoApproveAll)
            assertEquals(0, repo.patchCalls.size)

            val planModeSummary = resolveComposerModeSummary(
                hasSession = false,
                sessionConfig = vm.uiState.value.activeSessionConfig,
                activeSession = null,
                draftMode = vm.uiState.value.draftMode,
                draftAutoApproveAll = vm.uiState.value.draftAutoApproveAll
            )
            assertEquals("plan", planModeSummary.modeId)
            assertEquals("Plan", planModeSummary.modeLabel)
            assertFalse(planModeSummary.isAutoApproveAll)

            // 2. Selecting bypass sets draftAutoApproveAll = true and renders "全部允许"
            vm.updateSessionConfig(mode = "bypass")
            advanceUntilIdle()
            assertTrue(vm.uiState.value.draftAutoApproveAll)
            val bypassSummary = resolveComposerModeSummary(
                hasSession = false,
                sessionConfig = vm.uiState.value.activeSessionConfig,
                activeSession = null,
                draftMode = vm.uiState.value.draftMode,
                draftAutoApproveAll = vm.uiState.value.draftAutoApproveAll
            )
            assertEquals("bypass", bypassSummary.modeId)
            assertEquals("全部允许", bypassSummary.modeLabel)
            assertTrue(bypassSummary.isAutoApproveAll)

            // 3. Sending first prompt creates session, applies bypass post-create BEFORE sendPrompt, and resets draft state
            vm.sendPrompt("Ship draft mode")
            advanceUntilIdle()

            assertNotNull(vm.uiState.value.activeSessionId)
            assertNull(vm.uiState.value.draftMode)
            assertFalse(vm.uiState.value.draftAutoApproveAll)
            assertFalse(vm.uiState.value.draftModelManuallySelected)
            assertEquals(listOf("patch:bypass:true", "send:Ship draft mode"), repo.actionTimeline)

            // 4. Non-bypass draftMode ("plan") is applied post-create on a fresh draft send
            vm.startNewDraft()
            advanceUntilIdle()
            assertNull(vm.uiState.value.activeSessionId)
            repo.actionTimeline.clear()
            vm.updateSessionConfig(mode = "plan")
            advanceUntilIdle()
            vm.sendPrompt("Plan this refactor")
            advanceUntilIdle()
            assertEquals(listOf("patch:plan:false", "send:Plan this refactor"), repo.actionTimeline)

            // 5. Unavailable saved mode in created session is skipped gracefully without dropping the user's message
            vm.startNewDraft()
            advanceUntilIdle()
            repo.actionTimeline.clear()
            repo.createSessionConfigOverride = SessionConfigOptions(
                modes = listOf(ModeOption("code", "Code")),
                currentModeId = "code"
            )
            vm.updateSessionConfig(mode = "obsolete-mode")
            advanceUntilIdle()
            vm.sendPrompt("Still send my message")
            advanceUntilIdle()
            assertEquals(listOf("send:Still send my message"), repo.actionTimeline)

            // 6. Post-create PATCH failure is absorbed gracefully without dropping the user's message
            vm.startNewDraft()
            advanceUntilIdle()
            repo.actionTimeline.clear()
            repo.createSessionConfigOverride = template
            repo.failNextPatch = true
            vm.updateSessionConfig(mode = "plan")
            advanceUntilIdle()
            vm.sendPrompt("Resilient prompt")
            advanceUntilIdle()
            assertEquals(listOf("send:Resilient prompt"), repo.actionTimeline)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `resolveThinkingOption handles thinking_budget and popup helpers compute non-overlapping placement`() {
        val budgetConfig = SessionConfigOptions(
            configOptions = listOf(
                ConfigOption(
                    id = "model",
                    category = "model",
                    currentValue = "claude-sonnet-4",
                    options = listOf(ConfigOptionChoice("claude-sonnet-4", "Claude Sonnet 4"))
                ),
                ConfigOption(
                    id = "thinking_budget",
                    name = "Thinking Budget",
                    category = "thinking_budget",
                    currentValue = "high",
                    options = listOf(
                        ConfigOptionChoice("low", "Low"),
                        ConfigOptionChoice("high", "High (Extended)")
                    )
                )
            )
        )

        val thinkingOpt = RecentSessionConfigHelper.resolveThinkingOption(budgetConfig)
        assertNotNull(thinkingOpt)
        assertEquals("thinking_budget", thinkingOpt?.id)

        val summary = resolveComposerModelSummary(budgetConfig, activeSession = null)
        assertEquals("Claude Sonnet 4", summary.modelLabel)
        assertEquals("high", summary.thinkingValue)
        assertEquals("High (Extended)", summary.thinkingLabel)

        // Cold draft empty hint avoids old session-blocking text
        val coldModelHint = resolveSubPageEmptyHint(
            page = ComposerPlusMenuPage.MODEL,
            hasSession = false,
            hasAnyTemplateData = false
        )
        assertEquals(COLD_DRAFT_EMPTY_HINT, coldModelHint)
        assertFalse(coldModelHint.contains("请先新建或选择一个会话"))

        // Popup placement sits cleanly above the full composer container (even with multi-line input)
        val gapPx = 24
        val popupSize = IntSize(width = 800, height = 700)
        val windowSize = IntSize(width = 1080, height = 2400)
        val singleLineCard = IntRect(left = 42, top = 2050, right = 1038, bottom = 2320)
        val singleLinePos = computeComposerPopupOffset(
            anchorBounds = singleLineCard,
            windowSize = windowSize,
            layoutDirection = LayoutDirection.Ltr,
            popupContentSize = popupSize,
            gapPx = gapPx
        )
        assertEquals(42, singleLinePos.x)
        assertTrue(singleLinePos.y + popupSize.height <= singleLineCard.top - gapPx)

        val multiLineCard = IntRect(left = 42, top = 1650, right = 1038, bottom = 2320)
        val multiLinePos = computeComposerPopupOffset(
            anchorBounds = multiLineCard,
            windowSize = windowSize,
            layoutDirection = LayoutDirection.Ltr,
            popupContentSize = popupSize,
            gapPx = gapPx
        )
        assertTrue(multiLinePos.y + popupSize.height <= multiLineCard.top - gapPx)
    }

    // -------------------------------------------------------------------------
    // Pure JVM SharedPreferences & Fake Repository Test Doubles
    // -------------------------------------------------------------------------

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

    private class DraftTestFakeRepository : AgyRepositoryContract {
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

        val manuallySelectedDraftServers = mutableSetOf<String>()
        val queuedInfoByServer = mutableMapOf<String, ServerInfo>()
        val patchCalls = mutableListOf<String>()
        val actionTimeline = mutableListOf<String>()
        var createSessionConfigOverride: SessionConfigOptions? = null
        var failNextPatch = false
        private var sessionCounter = 0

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

        override suspend fun refreshServer(serverId: String) {
            val info = queuedInfoByServer[serverId] ?: return
            AgyRepository.applyServerInfoConfig(
                serverId = serverId,
                info = info,
                manuallySelectedServers = manuallySelectedDraftServers,
                onRecordTemplate = { setServerTemplate(serverId, it) },
                onSaveRecentConfig = { model, thinking ->
                    saveRecentSessionConfig(serverId, model, thinking)
                }
            )
        }

        override suspend fun markServerConnected(serverId: String, connectedAt: Long) {
            lastConnectedServerIdFlow.value = serverId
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

        override fun markDraftConfigManuallySelected(serverId: String, selected: Boolean) {
            if (selected) {
                manuallySelectedDraftServers.add(serverId)
            } else {
                manuallySelectedDraftServers.remove(serverId)
            }
        }

        override suspend fun pairServerFromUri(rawUri: String): Result<ServerProfile> =
            Result.failure(UnsupportedOperationException())

        override suspend fun pairServerManual(name: String, baseUrl: String, token: String): Result<ServerProfile> =
            Result.failure(UnsupportedOperationException())

        override suspend fun removeServer(serverId: String) {
            serversFlow.update { list -> list.filterNot { it.id == serverId } }
        }

        override suspend fun createSession(
            serverId: String,
            projectId: String?,
            sandbox: Boolean,
            title: String?
        ): Result<SessionSummary> {
            sessionCounter++
            val sid = "sess_$sessionCounter"
            val cfg = createSessionConfigOverride ?: serverTemplates[serverId] ?: SessionConfigOptions()
            sessionConfigs["$serverId::$sid"] = MutableStateFlow(cfg)
            val sess = SessionSummary(sessionId = sid, projectId = projectId.orEmpty(), title = title.orEmpty())
            val flow = sessionsByServer.getOrPut(serverId) { MutableStateFlow(emptyList()) }
            flow.value = listOf(sess) + flow.value
            return Result.success(sess)
        }

        override suspend fun activateSession(serverId: String, sessionId: String): Result<SessionConfigOptions> =
            Result.success(sessionConfigs["$serverId::$sessionId"]?.value ?: SessionConfigOptions())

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
            if (failNextPatch) {
                failNextPatch = false
                return Result.failure(RuntimeException("patch failed"))
            }
            val callDesc = "patch:${mode.orEmpty()}:$autoApproveAll"
            patchCalls.add(callDesc)
            actionTimeline.add(callDesc)
            val flow = sessionConfigs.getOrPut("$serverId::$sessionId") {
                MutableStateFlow(serverTemplates[serverId] ?: SessionConfigOptions())
            }
            val updated = flow.value.copy(currentModeId = mode ?: flow.value.currentModeId)
            flow.value = updated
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
        ): Result<PromptResponse> {
            actionTimeline.add("send:$text")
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
