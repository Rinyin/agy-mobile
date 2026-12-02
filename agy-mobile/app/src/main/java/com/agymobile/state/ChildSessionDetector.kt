package com.agymobile.state

import com.agymobile.model.AgentActivity
import com.agymobile.model.SessionSummary

/**
 * Pure, client-side helpers for recognising Subagent / Swarm worker ("child") sessions so they can be
 * inspected inside the Swarm panel instead of surfacing as independent top-level conversations.
 *
 * A session is considered a child when its id is referenced by:
 * - any known session's agent activity (Swarm member `conversation_id`s and subagent `id`s), or
 * - the locally persisted child → parent registry written whenever a child is inspected.
 */
object ChildSessionDetector {

    /** Child session ids referenced by a single [AgentActivity] (Swarm members + subagents). */
    fun activityChildIds(activity: AgentActivity?): Set<String> {
        if (activity == null) return emptySet()
        val ids = LinkedHashSet<String>()
        activity.swarm?.members?.forEach { member ->
            val id = member.conversationId.trim()
            if (id.isNotEmpty()) ids.add(id)
        }
        activity.subagents.forEach { sub ->
            val id = sub.id.trim()
            if (id.isNotEmpty()) ids.add(id)
        }
        return ids
    }

    /**
     * Union of child ids from every session's agent activity, any [extraActivities] (e.g. the live
     * activity of the active session), and the persisted [registry] (childId → parentId).
     * A session never counts as its own child.
     */
    fun detectChildSessionIds(
        sessions: List<SessionSummary>,
        extraActivities: List<AgentActivity?> = emptyList(),
        registry: Map<String, String> = emptyMap()
    ): Set<String> {
        val ids = LinkedHashSet<String>()
        sessions.forEach { session ->
            val ownId = session.sessionId.trim()
            activityChildIds(session.agentActivity).forEach { childId ->
                if (childId != ownId) ids.add(childId)
            }
        }
        extraActivities.forEach { ids.addAll(activityChildIds(it)) }
        registry.forEach { (childId, parentId) ->
            val cleanChild = childId.trim()
            if (cleanChild.isNotEmpty() && cleanChild != parentId.trim()) ids.add(cleanChild)
        }
        return ids
    }

    /**
     * Filters child sessions out of a session list. The currently active session is always kept,
     * even if it is a child, so the user is never left without the conversation they are viewing.
     */
    fun visibleTopLevelSessions(
        sessions: List<SessionSummary>,
        childIds: Set<String>,
        activeSessionId: String?
    ): List<SessionSummary> {
        if (childIds.isEmpty()) return sessions
        val active = activeSessionId?.trim().orEmpty()
        return sessions.filter { session ->
            val id = session.sessionId.trim()
            id !in childIds || (active.isNotEmpty() && id == active)
        }
    }

    /**
     * Best-effort "is this child still working" signal: the child's own session status when known,
     * or the parent activity's view of that member / subagent.
     */
    fun isChildRunning(
        childSessionId: String,
        sessions: List<SessionSummary>,
        parentActivity: AgentActivity?
    ): Boolean {
        val id = childSessionId.trim()
        if (id.isEmpty()) return false
        if (sessions.firstOrNull { it.sessionId == id }?.parsedStatus?.isActive == true) return true
        val activity = parentActivity ?: return false
        if (activity.swarm?.members?.any { it.conversationId.trim() == id && it.isWorking } == true) return true
        return activity.subagents.any { it.id.trim() == id && it.isRunning }
    }
}
