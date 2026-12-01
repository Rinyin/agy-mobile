package com.agymobile

import com.agymobile.data.local.AgyDatabase
import com.agymobile.data.local.SessionEntity
import com.agymobile.data.repository.AgyRepository
import com.agymobile.model.AgentActivity
import com.agymobile.model.AgyJson
import com.agymobile.model.ProjectSummary
import com.agymobile.model.SessionStatus
import com.agymobile.model.SessionSummary
import com.agymobile.model.SubagentInfo
import com.agymobile.model.SwarmBoardMessage
import com.agymobile.model.SwarmMember
import com.agymobile.model.SwarmState
import com.agymobile.model.SwarmThread
import com.agymobile.state.AgyUiState
import com.agymobile.state.PROJECT_FILTER_NONE
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentActivityAndProjectlessTest {

    @Test
    fun `AgyUiState filters projectless CLI sessions and clears activeProject for CLI sessions`() {
        val projects = listOf(
            ProjectSummary(id = "agy-mobile", name = "AgyMobile", path = "/www/rinyi/agy-mobile"),
            ProjectSummary(id = "novel", name = "Novel", path = "/home/rinyi/novel")
        )
        val cliSession = SessionSummary(
            sessionId = "s_cli",
            projectId = "",
            title = "CLI Chat",
            status = "idle",
            updatedAt = "2026-12-02T03:00:00Z"
        )
        val projectSession = SessionSummary(
            sessionId = "s_proj",
            projectId = "agy-mobile",
            title = "Repo Task",
            status = "running",
            updatedAt = "2026-12-02T02:59:00Z"
        )

        val baseState = AgyUiState(
            projects = projects,
            sessions = listOf(cliSession, projectSession),
            activeSessionId = "s_cli",
            selectedProjectId = null
        )

        // All sessions when filter is null
        assertEquals(2, baseState.filteredSessions.size)
        // Active session is projectless -> activeProject MUST be null (never silently fall back to first project)
        assertTrue(cliSession.isProjectless)
        assertNull(baseState.activeProject)

        // Filter strictly to projectless CLI sessions
        val cliOnly = baseState.copy(selectedProjectId = PROJECT_FILTER_NONE)
        assertEquals(listOf("s_cli"), cliOnly.filteredSessions.map { it.sessionId })

        // Filter to specific project and switch active session
        val projOnly = baseState.copy(
            selectedProjectId = "agy-mobile",
            activeSessionId = "s_proj"
        )
        assertEquals(listOf("s_proj"), projOnly.filteredSessions.map { it.sessionId })
        assertEquals("agy-mobile", projOnly.activeProject?.id)
    }

    @Test
    fun `AgentActivity and SwarmState survive JSON and Room v3 SessionEntity round-trip`() {
        val activity = AgentActivity(
            subagents = listOf(
                SubagentInfo(
                    id = "sub_1",
                    toolCallId = "tc_1",
                    role = "verifier",
                    typeName = "auditor",
                    model = "Gemini 4",
                    status = "running",
                    prompt = "Audit changes",
                    lastUpdate = "Running tests",
                    startedAt = "2026-12-02T02:50:00Z",
                    updatedAt = "2026-12-02T02:51:00Z"
                ),
                SubagentInfo(
                    id = "sub_2",
                    role = "probe",
                    status = "completed"
                )
            ),
            swarm = SwarmState(
                active = true,
                title = "AgyMobile Polish",
                goalTitle = "v0.3",
                goalLine = "60fps + Interjection + Swarm UI",
                members = listOf(
                    SwarmMember(name = "android-core", role = "worker", model = "Gemini", state = "working", task = "Data layer", lastPostSeq = 100),
                    SwarmMember(name = "android-ui", role = "worker", model = "Gemini", state = "waiting", task = "Compose UI", lastPostSeq = 99),
                    SwarmMember(name = "old-worker", role = "worker", model = "Gemini", state = "killed")
                ),
                threads = listOf(SwarmThread(id = "th1", title = "Mobile", goal = "Smooth 60fps", tasks = listOf("T1", "T2"))),
                messages = listOf(
                    SwarmBoardMessage(seq = 100, agent = "android-core", text = "@android-ui ready", time = "02:59:21", kind = "post")
                ),
                boardHead = 100,
                updatedAt = "2026-12-02T02:59:21Z"
            ),
            updatedAt = "2026-12-02T02:59:21Z"
        )

        val encoded = AgyJson.encodeToString(AgentActivity.serializer(), activity)
        val decoded = AgyJson.decodeFromString(AgentActivity.serializer(), encoded)
        assertEquals(activity, decoded)
        assertTrue(decoded.hasAnyActivity)
        assertTrue(decoded.hasSwarm)
        assertEquals(1, decoded.runningSubagentCount)
        assertEquals(1, decoded.swarm!!.workingCount)
        assertEquals(2, decoded.swarm!!.activeMemberCount)

        // Room v3 SessionEntity roundtrip preserves agentActivity and summary counts
        val summary = SessionSummary(
            sessionId = "s_swarm",
            projectId = "",
            status = "running",
            agentActivity = activity
        )
        val entity = SessionEntity.fromDomain("srv_1", summary)
        assertTrue(entity.agentActivityJson.contains("AgyMobile Polish"))
        val restored = entity.toDomain()
        assertNotNull(restored.agentActivity)
        assertEquals(activity, restored.agentActivity)
        assertEquals(2, restored.subagentCount)
        assertEquals(1, restored.runningSubagentCount)
        assertTrue(restored.hasSwarm)
        assertEquals(1, restored.swarmWorkingCount)
        // Killed member is excluded from active swarmMemberCount (matching Go agentviz.Summary)
        assertEquals(2, restored.swarmMemberCount)

        // Room preserves summary counters even when full agentActivity is null (e.g. GET /api/v1/sessions)
        val summaryOnly = SessionSummary(
            sessionId = "s_unopened",
            projectId = "agy-mobile",
            status = "running",
            subagentCount = 3,
            runningSubagentCount = 2,
            hasSwarm = true,
            swarmWorkingCount = 1,
            swarmMemberCount = 4,
            agentActivity = null
        )
        val restoredSummaryOnly = SessionEntity.fromDomain("srv_1", summaryOnly).toDomain()
        assertNull(restoredSummaryOnly.agentActivity)
        assertEquals(3, restoredSummaryOnly.subagentCount)
        assertEquals(2, restoredSummaryOnly.runningSubagentCount)
        assertTrue(restoredSummaryOnly.hasSwarm)
        assertEquals(1, restoredSummaryOnly.swarmWorkingCount)
        assertEquals(4, restoredSummaryOnly.swarmMemberCount)

        // Empty activity reports no active swarm or subagents
        val emptyActivity = AgentActivity()
        assertFalse(emptyActivity.hasAnyActivity)
        assertFalse(emptyActivity.hasSwarm)

        // Verify Room migration chain 1 -> 2 -> 3 metadata
        assertEquals(1, AgyDatabase.MIGRATION_1_2.startVersion)
        assertEquals(2, AgyDatabase.MIGRATION_1_2.endVersion)
        assertEquals(2, AgyDatabase.MIGRATION_2_3.startVersion)
        assertEquals(3, AgyDatabase.MIGRATION_2_3.endVersion)
    }

    @Test
    fun `parses flat sync_snapshot queued_prompts array grouped by session_id`() {
        val rawFlatArray = AgyJson.decodeFromString(
            JsonElement.serializer(),
            """
            [
              {"queue_id": "q_2", "session_id": "s_a", "text": "Second", "position": 2},
              {"queue_id": "q_1", "session_id": "s_a", "text": "First", "position": 1},
              {"queue_id": "q_9", "session_id": "s_b", "text": "Other session", "position": 1}
            ]
            """.trimIndent()
        )
        val grouped = AgyRepository.parseSnapshotQueuedPrompts(rawFlatArray, fallbackSessionId = "")
        assertEquals(setOf("s_a", "s_b"), grouped.keys)
        assertEquals(listOf("q_1", "q_2"), grouped["s_a"]?.map { it.queueId })
        assertEquals(listOf("q_9"), grouped["s_b"]?.map { it.queueId })
        assertEquals("s_a", grouped["s_a"]?.first()?.sessionId)
    }

    @Test
    fun `reconciles stale working Swarm and running subagents to idle on non-active sessions`() {
        val staleActivity = AgentActivity(
            subagents = listOf(
                SubagentInfo(id = "sub_run", role = "worker", status = "running"),
                SubagentInfo(id = "sub_fail", role = "probe", status = "failed"),
                SubagentInfo(id = "sub_kill", role = "old", status = "killed")
            ),
            swarm = SwarmState(
                active = true,
                title = "Finished Swarm",
                members = listOf(
                    SwarmMember(name = "android-core", state = "working"),
                    SwarmMember(name = "verifier", state = "stopped"),
                    SwarmMember(name = "retired", state = "killed")
                ),
                boardHead = 42
            )
        )

        // Running session keeps live activity intact
        val runningReconciled = staleActivity.reconciledForSessionStatus(SessionStatus.RUNNING)
        assertEquals(1, runningReconciled.runningSubagentCount)
        assertEquals(1, runningReconciled.swarm!!.workingCount)
        assertTrue(runningReconciled.swarm!!.active)

        // Idle session reconciles working -> waiting, active -> false, running -> completed
        // while preserving failed / stopped / killed states
        val idleReconciled = staleActivity.reconciledForSessionStatus(SessionStatus.IDLE)
        assertEquals(0, idleReconciled.runningSubagentCount)
        assertEquals("completed", idleReconciled.subagents[0].status)
        assertEquals("failed", idleReconciled.subagents[1].status)
        assertEquals("killed", idleReconciled.subagents[2].status)
        assertFalse(idleReconciled.swarm!!.active)
        assertEquals(0, idleReconciled.swarm!!.workingCount)
        assertEquals(2, idleReconciled.swarm!!.activeMemberCount)
        assertEquals("waiting", idleReconciled.swarm!!.members[0].state)
        assertEquals("stopped", idleReconciled.swarm!!.members[1].state)
        assertEquals("killed", idleReconciled.swarm!!.members[2].state)
        assertTrue(idleReconciled.hasSwarm)

        // Idle SessionSummary + Room SessionEntity roundtrip NEVER report stale working/running counts
        val staleIdleSummary = SessionSummary(
            sessionId = "s_idle_swarm",
            status = "idle",
            subagentCount = 3,
            runningSubagentCount = 1,
            hasSwarm = true,
            swarmWorkingCount = 2,
            swarmMemberCount = 2,
            agentActivity = staleActivity
        )
        assertFalse(staleIdleSummary.isActive)
        assertEquals(0, staleIdleSummary.effectiveRunningSubagentCount)
        assertEquals(0, staleIdleSummary.effectiveSwarmWorkingCount)
        assertEquals(0, staleIdleSummary.effectiveAgentActivity!!.swarm!!.workingCount)
        assertFalse(staleIdleSummary.effectiveAgentActivity!!.swarm!!.active)

        val restoredIdle = SessionEntity.fromDomain("srv_1", staleIdleSummary).toDomain()
        assertEquals(0, restoredIdle.runningSubagentCount)
        assertEquals(0, restoredIdle.swarmWorkingCount)
        assertTrue(restoredIdle.hasSwarm)
        assertEquals(2, restoredIdle.swarmMemberCount)
        assertFalse(restoredIdle.agentActivity!!.swarm!!.active)
        assertEquals(0, restoredIdle.agentActivity!!.swarm!!.workingCount)
        assertEquals(0, restoredIdle.agentActivity!!.runningSubagentCount)

        // AgyUiState also reconciles activeAgentActivity against activeSession status
        val uiState = AgyUiState(
            sessions = listOf(staleIdleSummary),
            activeSessionId = "s_idle_swarm",
            activeAgentActivity = staleActivity
        )
        assertFalse(uiState.isActiveSessionRunning)
        assertNotNull(uiState.effectiveActiveAgentActivity)
        assertEquals(0, uiState.effectiveActiveAgentActivity!!.runningSubagentCount)
        assertEquals(0, uiState.effectiveActiveAgentActivity!!.swarm!!.workingCount)
        assertFalse(uiState.effectiveActiveAgentActivity!!.swarm!!.active)
    }
}
