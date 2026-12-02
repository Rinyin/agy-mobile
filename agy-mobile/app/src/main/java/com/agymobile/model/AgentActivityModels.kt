@file:OptIn(ExperimentalSerializationApi::class)

package com.agymobile.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames

object PromptMode {
    const val AUTO = "auto"
    const val STEER = "steer"
    const val QUEUE = "queue"
    const val INTERRUPT = "interrupt"
}

/**
 * Queued mid-run interjection prompt waiting in the per-session FIFO queue.
 */
@Immutable
@Serializable
data class QueuedPromptItem(
    @SerialName("queue_id")
    @JsonNames("queueId", "id")
    val queueId: String,
    @SerialName("session_id")
    @JsonNames("sessionId")
    val sessionId: String = "",
    @SerialName("text")
    val text: String = "",
    @SerialName("attachments")
    val attachments: List<AttachmentSummary> = emptyList(),
    @SerialName("position")
    val position: Int = 1,
    @SerialName("created_at")
    @JsonNames("createdAt")
    val createdAt: String = ""
)

@Immutable
@Serializable
data class SubagentInfo(
    @SerialName("id")
    val id: String = "",
    @SerialName("tool_call_id")
    @JsonNames("toolCallId")
    val toolCallId: String = "",
    @SerialName("role")
    val role: String = "",
    @SerialName("type_name")
    @JsonNames("typeName")
    val typeName: String = "",
    @SerialName("model")
    val model: String = "",
    @SerialName("status")
    val status: String = "running",
    @SerialName("prompt")
    val prompt: String = "",
    @SerialName("last_update")
    @JsonNames("lastUpdate")
    val lastUpdate: String = "",
    @SerialName("started_at")
    @JsonNames("startedAt")
    val startedAt: String = "",
    @SerialName("updated_at")
    @JsonNames("updatedAt")
    val updatedAt: String = ""
) {
    val isRunning: Boolean
        get() = status.equals("running", ignoreCase = true)

    val stableKey: String
        get() = id.ifBlank { toolCallId.ifBlank { "${role}_${startedAt}" } }
}

@Immutable
@Serializable
data class SwarmMember(
    @SerialName("name")
    val name: String = "",
    @SerialName("role")
    val role: String = "",
    @SerialName("model")
    @JsonNames("model_display_name", "modelDisplayName")
    val model: String = "",
    @SerialName("state")
    val state: String = "waiting",
    @SerialName("task")
    val task: String = "",
    @SerialName("last_post_seq")
    @JsonNames("lastPostSeq")
    val lastPostSeq: Int = 0,
    @SerialName("last_post_time")
    @JsonNames("lastPostTime")
    val lastPostTime: String = "",
    @SerialName("conversation_id")
    @JsonNames("conversationId", "session_id", "sessionId")
    val conversationId: String = ""
) {
    val isWorking: Boolean
        get() = state.equals("working", ignoreCase = true)

    val isKilled: Boolean
        get() = state.equals("killed", ignoreCase = true)
}

@Immutable
@Serializable
data class SwarmThread(
    @SerialName("id")
    val id: String = "",
    @SerialName("title")
    val title: String = "",
    @SerialName("goal")
    val goal: String = "",
    @SerialName("tasks")
    val tasks: List<String> = emptyList()
)

@Immutable
@Serializable
data class SwarmBoardMessage(
    @SerialName("seq")
    val seq: Int = 0,
    @SerialName("agent")
    val agent: String = "",
    @SerialName("text")
    val text: String = "",
    @SerialName("time")
    val time: String = "",
    @SerialName("kind")
    val kind: String = "post"
)

@Immutable
@Serializable
data class SwarmState(
    @SerialName("active")
    val active: Boolean = false,
    @SerialName("title")
    val title: String = "",
    @SerialName("goal_title")
    @JsonNames("goalTitle")
    val goalTitle: String = "",
    @SerialName("goal_line")
    @JsonNames("goalLine")
    val goalLine: String = "",
    @SerialName("members")
    val members: List<SwarmMember> = emptyList(),
    @SerialName("threads")
    val threads: List<SwarmThread> = emptyList(),
    @SerialName("messages")
    val messages: List<SwarmBoardMessage> = emptyList(),
    @SerialName("board_head")
    @JsonNames("boardHead")
    val boardHead: Int = 0,
    @SerialName("updated_at")
    @JsonNames("updatedAt")
    val updatedAt: String = ""
) {
    val workingCount: Int
        get() = members.count { it.isWorking }

    val activeMemberCount: Int
        get() = members.count { !it.isKilled }

    /**
     * Reconciles stale `working` / `active` Swarm states when the parent session is no longer running,
     * preserving `stopped` and `killed` member states.
     */
    fun reconciledForIdle(): SwarmState {
        val updatedMembers = members.map { member ->
            if (member.isWorking) member.copy(state = "waiting") else member
        }
        return if (!active && updatedMembers == members) {
            this
        } else {
            copy(active = false, members = updatedMembers)
        }
    }
}

/**
 * Aggregated subagent & Swarm activity extracted from official ACP tool events by `agy-bridge`.
 */
@Immutable
@Serializable
data class AgentActivity(
    @SerialName("subagents")
    val subagents: List<SubagentInfo> = emptyList(),
    @SerialName("swarm")
    val swarm: SwarmState? = null,
    @SerialName("updated_at")
    @JsonNames("updatedAt")
    val updatedAt: String = ""
) {
    val runningSubagentCount: Int
        get() = subagents.count { it.isRunning }

    val hasSwarm: Boolean
        get() = swarm != null && (
            swarm.active ||
                swarm.members.isNotEmpty() ||
                swarm.messages.isNotEmpty() ||
                swarm.title.isNotBlank()
            )

    val hasAnyActivity: Boolean
        get() = subagents.isNotEmpty() || hasSwarm

    /**
     * Reconciles stale `running` subagents -> `completed` and stale `working` Swarm members -> `waiting`
     * (with `swarm.active = false`), while preserving `failed`, `killed`, and `stopped` states.
     */
    fun reconciledForIdle(): AgentActivity {
        val updatedSubagents = subagents.map { sub ->
            if (sub.isRunning) sub.copy(status = "completed") else sub
        }
        val updatedSwarm = swarm?.reconciledForIdle()
        return if (updatedSubagents == subagents && updatedSwarm == swarm) {
            this
        } else {
            copy(subagents = updatedSubagents, swarm = updatedSwarm)
        }
    }

    /**
     * Returns this activity unchanged when [status] is active (`RUNNING` / `WAITING_PERMISSION`),
     * or an idle-reconciled copy when the parent session is `IDLE` / `ERROR`.
     */
    fun reconciledForSessionStatus(status: SessionStatus): AgentActivity =
        if (status.isActive) this else reconciledForIdle()
}

/**
 * Response from GET /api/v1/sessions/{id}/activity.
 */
@Immutable
@Serializable
data class SessionActivityResponse(
    @SerialName("activity")
    val activity: AgentActivity? = null,
    @SerialName("queued_prompts")
    @JsonNames("queuedPrompts")
    val queuedPrompts: List<QueuedPromptItem> = emptyList()
)
