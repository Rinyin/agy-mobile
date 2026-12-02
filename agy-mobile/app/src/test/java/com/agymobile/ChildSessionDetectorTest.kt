package com.agymobile

import com.agymobile.model.AgentActivity
import com.agymobile.model.SessionSummary
import com.agymobile.model.SubagentInfo
import com.agymobile.model.SwarmMember
import com.agymobile.model.SwarmState
import com.agymobile.state.AgyUiState
import com.agymobile.state.ChildSessionDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChildSessionDetectorTest {

    private val coordinator = SessionSummary(
        sessionId = "parent",
        title = "Coordinator",
        status = "running",
        agentActivity = AgentActivity(
            subagents = listOf(SubagentInfo(id = "sub-1", role = "researcher", status = "running")),
            swarm = SwarmState(
                active = true,
                members = listOf(
                    SwarmMember(name = "desktop-rust", conversationId = "member-1", state = "working"),
                    SwarmMember(name = "no-id", conversationId = "  ", state = "waiting")
                )
            )
        )
    )
    private val member = SessionSummary(sessionId = "member-1", title = "@desktop-rust")
    private val subagent = SessionSummary(sessionId = "sub-1", title = "researcher")
    private val registered = SessionSummary(sessionId = "old-child", title = "old worker")
    private val unrelated = SessionSummary(sessionId = "other", title = "Other chat")
    private val sessions = listOf(coordinator, member, subagent, registered, unrelated)

    @Test
    fun `detects union of activity ids and persisted registry`() {
        val ids = ChildSessionDetector.detectChildSessionIds(
            sessions = sessions,
            extraActivities = listOf(AgentActivity(subagents = listOf(SubagentInfo(id = "live-sub")))),
            registry = mapOf("old-child" to "parent")
        )
        assertEquals(setOf("sub-1", "member-1", "live-sub", "old-child"), ids)
    }

    @Test
    fun `a session is never treated as its own child`() {
        val selfReferencing = SessionSummary(
            sessionId = "self",
            agentActivity = AgentActivity(subagents = listOf(SubagentInfo(id = "self")))
        )
        val ids = ChildSessionDetector.detectChildSessionIds(
            sessions = listOf(selfReferencing),
            registry = mapOf("loop" to "loop")
        )
        assertTrue(ids.isEmpty())
    }

    @Test
    fun `hides children from the top-level list but keeps the active session`() {
        val childIds = setOf("member-1", "sub-1", "old-child")

        val hidden = ChildSessionDetector.visibleTopLevelSessions(sessions, childIds, activeSessionId = "parent")
        assertEquals(listOf("parent", "other"), hidden.map { it.sessionId })

        val activeChild = ChildSessionDetector.visibleTopLevelSessions(sessions, childIds, activeSessionId = "member-1")
        assertEquals(listOf("parent", "member-1", "other"), activeChild.map { it.sessionId })
    }

    @Test
    fun `drawer filteredSessions excludes child sessions`() {
        val state = AgyUiState(
            sessions = sessions,
            activeSessionId = "parent",
            childSessionRegistry = mapOf("old-child" to "parent")
        )
        assertEquals(setOf("parent", "other"), state.filteredSessions.map { it.sessionId }.toSet())
    }

    @Test
    fun `child running state uses session status or parent activity`() {
        val activity = coordinator.agentActivity
        assertTrue(ChildSessionDetector.isChildRunning("member-1", sessions, activity))
        assertTrue(ChildSessionDetector.isChildRunning("sub-1", sessions, activity))
        assertFalse(ChildSessionDetector.isChildRunning("old-child", sessions, activity))
        assertTrue(
            ChildSessionDetector.isChildRunning(
                "old-child",
                listOf(registered.copy(status = "running")),
                null
            )
        )
    }
}
