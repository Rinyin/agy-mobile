@file:OptIn(ExperimentalSerializationApi::class)

package com.agymobile.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale
import kotlin.math.round

/**
 * Whitelisted server project summary returned by GET /api/v1/projects.
 */
@Immutable
@Serializable
data class ProjectSummary(
    @SerialName("id")
    val id: String,
    @SerialName("name")
    val name: String,
    @SerialName("path")
    val path: String = "",
    @SerialName("git_branch")
    @JsonNames("gitBranch", "branch")
    val gitBranch: String = "",
    @SerialName("dirty_count")
    @JsonNames("dirtyCount")
    val dirtyCount: Int = 0,
    @SerialName("active_sessions")
    @JsonNames("activeSessions")
    val activeSessions: Int = 0
)

@Serializable
data class ProjectsListResponse(
    @SerialName("projects")
    val projects: List<ProjectSummary> = emptyList()
)

enum class SessionStatus(val wireValue: String) {
    IDLE("idle"),
    RUNNING("running"),
    WAITING_PERMISSION("waiting_permission"),
    ERROR("error");

    val isActiveTask: Boolean
        get() = this == RUNNING || this == WAITING_PERMISSION

    val isActive: Boolean
        get() = isActiveTask

    companion object {
        fun fromWire(value: String?): SessionStatus = when (value?.lowercase()) {
            "running" -> RUNNING
            "waiting_permission", "waiting-permission" -> WAITING_PERMISSION
            "error", "failed" -> ERROR
            else -> IDLE
        }
    }
}

/**
 * Session context window occupancy & token breakdown (synced from ACP `usage_update`
 * and `session/prompt` result `usage`).
 */
@Immutable
@Serializable
data class ContextUsage(
    @SerialName("used_tokens")
    @JsonNames("usedTokens", "used")
    val usedTokens: Long = 0L,
    @SerialName("context_window_size")
    @JsonNames("contextWindowSize", "size")
    val contextWindowSize: Long = 0L,
    @SerialName("raw_context_window_size")
    @JsonNames("rawContextWindowSize")
    val rawContextWindowSize: Long = 0L,
    @SerialName("usage_percent")
    @JsonNames("usagePercent")
    val usagePercent: Double = 0.0,
    @SerialName("input_tokens")
    @JsonNames("inputTokens")
    val inputTokens: Long = 0L,
    @SerialName("output_tokens")
    @JsonNames("outputTokens")
    val outputTokens: Long = 0L,
    @SerialName("cached_read_tokens")
    @JsonNames("cachedReadTokens")
    val cachedReadTokens: Long = 0L,
    @SerialName("cached_write_tokens")
    @JsonNames("cachedWriteTokens")
    val cachedWriteTokens: Long = 0L,
    @SerialName("thought_tokens")
    @JsonNames("thoughtTokens")
    val thoughtTokens: Long = 0L,
    @SerialName("total_tokens")
    @JsonNames("totalTokens")
    val totalTokens: Long = 0L,
    @SerialName("updated_at")
    @JsonNames("updatedAt")
    val updatedAt: String = ""
) {
    val effectiveContextWindowSize: Long
        get() = if (contextWindowSize > EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS) {
            EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS
        } else {
            contextWindowSize
        }

    val isCappedFromLargerWindow: Boolean
        get() = rawContextWindowSize > EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS ||
            contextWindowSize > EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS

    val hasWindowData: Boolean
        get() = effectiveContextWindowSize > 0L

    val hasBreakdownData: Boolean
        get() = inputTokens > 0L || outputTokens > 0L || cachedReadTokens > 0L ||
            cachedWriteTokens > 0L || thoughtTokens > 0L || totalTokens > 0L

    val effectiveUsedTokens: Long
        get() = when {
            usedTokens > 0L -> usedTokens
            totalTokens > 0L -> totalTokens
            else -> 0L
        }

    val computedPercent: Double
        get() = when {
            effectiveContextWindowSize > 0L -> {
                val raw = (effectiveUsedTokens.toDouble() / effectiveContextWindowSize.toDouble()) * 100.0
                (round(raw * 100.0) / 100.0).coerceIn(0.0, 100.0)
            }
            usagePercent > 0.0 -> usagePercent.coerceIn(0.0, 100.0)
            else -> 0.0
        }

    val fraction: Float
        get() = (computedPercent / 100.0).toFloat().coerceIn(0f, 1f)

    val remainingTokens: Long
        get() = if (effectiveContextWindowSize > 0L) {
            (effectiveContextWindowSize - effectiveUsedTokens).coerceAtLeast(0L)
        } else {
            0L
        }

    /**
     * Normalizes windows larger than [EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS] (512K) down to 512K,
     * preserving the original reported window in [rawContextWindowSize] and recomputing [usagePercent].
     */
    fun normalized(): ContextUsage {
        val resolvedRaw = when {
            rawContextWindowSize > 0L -> rawContextWindowSize
            contextWindowSize > EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS -> contextWindowSize
            else -> 0L
        }
        val cappedWindow = effectiveContextWindowSize
        val recomputedPercent = if (cappedWindow > 0L) {
            val raw = (effectiveUsedTokens.toDouble() / cappedWindow.toDouble()) * 100.0
            (round(raw * 100.0) / 100.0).coerceIn(0.0, 100.0)
        } else {
            usagePercent.coerceIn(0.0, 100.0)
        }
        return if (
            contextWindowSize == cappedWindow &&
            rawContextWindowSize == resolvedRaw &&
            usagePercent == recomputedPercent
        ) {
            this
        } else {
            copy(
                contextWindowSize = cappedWindow,
                rawContextWindowSize = resolvedRaw,
                usagePercent = recomputedPercent
            )
        }
    }

    /**
     * Merges partial updates (`usage_update` window metrics and `turn.completed` token breakdown)
     * without clearing previously populated fields. When `incoming` carries token breakdown data,
     * all 6 breakdown fields are replaced atomically so zero values in a newer turn clear stale
     * values from an earlier turn. Always computes percentage against [effectiveContextWindowSize]
     * (capped at 512K where Antigravity enforces compaction).
     */
    fun mergeWith(incoming: ContextUsage): ContextUsage {
        val candidateWindow = if (incoming.contextWindowSize > 0L) incoming.contextWindowSize else contextWindowSize
        val nextEffectiveWindow = if (candidateWindow > EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS) {
            EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS
        } else {
            candidateWindow
        }
        val rawFromIncoming = when {
            incoming.rawContextWindowSize > 0L -> incoming.rawContextWindowSize
            incoming.contextWindowSize > EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS -> incoming.contextWindowSize
            else -> 0L
        }
        val rawFromCurrent = when {
            rawContextWindowSize > 0L -> rawContextWindowSize
            contextWindowSize > EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS -> contextWindowSize
            else -> 0L
        }
        val nextRawWindow = if (rawFromIncoming > 0L) rawFromIncoming else rawFromCurrent

        val replaceBreakdown = incoming.hasBreakdownData
        val nextInput = if (replaceBreakdown) incoming.inputTokens else inputTokens
        val nextOutput = if (replaceBreakdown) incoming.outputTokens else outputTokens
        val nextCachedRead = if (replaceBreakdown) incoming.cachedReadTokens else cachedReadTokens
        val nextCachedWrite = if (replaceBreakdown) incoming.cachedWriteTokens else cachedWriteTokens
        val nextThought = if (replaceBreakdown) incoming.thoughtTokens else thoughtTokens
        val nextTotal = if (replaceBreakdown) incoming.totalTokens else totalTokens
        val nextUsed = when {
            incoming.usedTokens > 0L -> incoming.usedTokens
            usedTokens > 0L -> usedTokens
            nextTotal > 0L -> nextTotal
            else -> 0L
        }
        val nextPercent = when {
            nextEffectiveWindow > 0L -> {
                val raw = (nextUsed.toDouble() / nextEffectiveWindow.toDouble()) * 100.0
                (round(raw * 100.0) / 100.0).coerceIn(0.0, 100.0)
            }
            incoming.usagePercent > 0.0 -> incoming.usagePercent.coerceIn(0.0, 100.0)
            else -> usagePercent.coerceIn(0.0, 100.0)
        }
        return ContextUsage(
            usedTokens = nextUsed,
            contextWindowSize = nextEffectiveWindow,
            rawContextWindowSize = nextRawWindow,
            usagePercent = nextPercent,
            inputTokens = nextInput,
            outputTokens = nextOutput,
            cachedReadTokens = nextCachedRead,
            cachedWriteTokens = nextCachedWrite,
            thoughtTokens = nextThought,
            totalTokens = nextTotal,
            updatedAt = incoming.updatedAt.ifBlank { updatedAt }
        )
    }

    companion object {
        /**
         * Antigravity models enforce forced context compaction at 512K (524,288) tokens even when
         * `agy` CLI advertises a 1M nominal window.
         */
        const val EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS: Long = 512L * 1024L

        fun formatTokenCount(tokens: Long): String {
            val safe = tokens.coerceAtLeast(0L)
            return when {
                safe >= 1_000_000L -> {
                    val v = safe / 1_000_000.0
                    val num = if (v >= 10.0) {
                        String.format(Locale.US, "%.1f", v)
                    } else {
                        String.format(Locale.US, "%.2f", v)
                    }.trimEnd('0').trimEnd('.')
                    "${num}M"
                }
                safe >= 1_000L -> {
                    val v = safe / 1_000.0
                    val num = if (v >= 100.0) {
                        String.format(Locale.US, "%.0f", v)
                    } else {
                        String.format(Locale.US, "%.1f", v).trimEnd('0').trimEnd('.')
                    }
                    "${num}K"
                }
                else -> safe.toString()
            }
        }

        fun formatExactTokenCount(tokens: Long): String =
            String.format(Locale.US, "%,d", tokens.coerceAtLeast(0L))

        fun formatPercent(percent: Double): String {
            val clamped = percent.coerceIn(0.0, 100.0)
            return when {
                clamped <= 0.0 -> "0%"
                clamped < 10.0 -> String.format(Locale.US, "%.1f%%", clamped)
                else -> String.format(Locale.US, "%.0f%%", clamped)
            }
        }
    }
}

/**
 * Session summary returned by GET /api/v1/sessions and sync.snapshot.
 */
@Immutable
@Serializable
data class SessionSummary(
    @SerialName("session_id")
    @JsonNames("id", "sessionId")
    val sessionId: String,
    @SerialName("project_id")
    @JsonNames("projectId")
    val projectId: String = "",
    @SerialName("cwd")
    val cwd: String = "",
    @SerialName("pool")
    val pool: String = "standard",
    @SerialName("title")
    val title: String = "",
    @SerialName("status")
    val status: String = "idle",
    @SerialName("model")
    val model: String = "",
    @SerialName("thinking_level")
    @JsonNames("thinkingLevel")
    val thinkingLevel: String = "",
    @SerialName("mode")
    val mode: String = "",
    @SerialName("context_usage")
    @JsonNames("contextUsage")
    val contextUsage: ContextUsage? = null,
    @SerialName("subagent_count")
    @JsonNames("subagentCount")
    val subagentCount: Int = 0,
    @SerialName("running_subagent_count")
    @JsonNames("runningSubagentCount")
    val runningSubagentCount: Int = 0,
    @SerialName("has_swarm")
    @JsonNames("hasSwarm")
    val hasSwarm: Boolean = false,
    @SerialName("swarm_working_count")
    @JsonNames("swarmWorkingCount")
    val swarmWorkingCount: Int = 0,
    @SerialName("swarm_member_count")
    @JsonNames("swarmMemberCount")
    val swarmMemberCount: Int = 0,
    @SerialName("agent_activity")
    @JsonNames("agentActivity")
    val agentActivity: AgentActivity? = null,
    @SerialName("created_at")
    @JsonNames("createdAt")
    val createdAt: String = "",
    @SerialName("updated_at")
    @JsonNames("updatedAt")
    val updatedAt: String = ""
) {
    val parsedStatus: SessionStatus
        get() = SessionStatus.fromWire(status)

    val isActive: Boolean
        get() = parsedStatus.isActive

    val effectiveRunningSubagentCount: Int
        get() = if (parsedStatus.isActive) runningSubagentCount else 0

    val effectiveSwarmWorkingCount: Int
        get() = if (parsedStatus.isActive) swarmWorkingCount else 0

    val effectiveAgentActivity: AgentActivity?
        get() = agentActivity?.reconciledForSessionStatus(parsedStatus)

    val isSandbox: Boolean
        get() = pool.equals("sandbox", ignoreCase = true)

    val isProjectless: Boolean
        get() = projectId.isBlank()

    val displayTitle: String
        get() = title.ifBlank { "会话 ${sessionId.take(8)}" }

    /** Normalizes Go zero-time ("0001-01-01T00:00:00Z") to empty string for safe sorting/UI display. */
    val safeUpdatedAt: String
        get() = if (updatedAt.startsWith("0001-")) "" else updatedAt
}

@Serializable
data class SessionsListResponse(
    @SerialName("sessions")
    val sessions: List<SessionSummary> = emptyList()
)

@Immutable
@Serializable
data class ConfigOptionChoice(
    @SerialName("value")
    @JsonNames("id")
    val value: String,
    @SerialName("label")
    @JsonNames("name")
    val label: String = value,
    @SerialName("description")
    val description: String = ""
)

/**
 * Dynamic ACP session configuration option (model, thinking_level, etc.).
 * Values are driven dynamically from session/new or session/activate rather than hardcoded enums.
 */
@Immutable
@Serializable
data class ConfigOption(
    @SerialName("id")
    @JsonNames("config_id", "configId")
    val id: String,
    @SerialName("name")
    @JsonNames("label")
    val name: String = id,
    @SerialName("category")
    val category: String = "",
    @SerialName("current_value")
    @JsonNames("currentValue", "value")
    val currentValue: String = "",
    @SerialName("options")
    @JsonNames("values", "choices")
    val options: List<ConfigOptionChoice> = emptyList()
)

@Immutable
@Serializable
data class ModeOption(
    @SerialName("id")
    @JsonNames("mode_id", "modeId")
    val id: String,
    @SerialName("name")
    @JsonNames("label")
    val name: String = id,
    @SerialName("description")
    val description: String = ""
)

@Immutable
@Serializable
data class SessionConfigOptions(
    @SerialName("config_options")
    @JsonNames("configOptions")
    val configOptions: List<ConfigOption> = emptyList(),
    @SerialName("modes")
    @JsonNames("availableModes", "available_modes")
    val modes: List<ModeOption> = emptyList(),
    @SerialName("current_mode_id")
    @JsonNames("currentModeId", "current_mode")
    val currentModeId: String? = null
) {
    fun findOptionByCategoryOrId(vararg keys: String): ConfigOption? {
        val lowered = keys.map { it.lowercase() }.toSet()
        return configOptions.firstOrNull { opt ->
            opt.category.lowercase() in lowered || opt.id.lowercase() in lowered
        }
    }

    val modelOption: ConfigOption?
        get() = findOptionByCategoryOrId("model")

    val thinkingOption: ConfigOption?
        get() = findOptionByCategoryOrId("thought_level", "thinking_level", "thinking", "reasoning_effort")

    val modeOption: ConfigOption?
        get() = findOptionByCategoryOrId("mode")

    val resolvedModes: List<ModeOption>
        get() = modes.ifEmpty {
            modeOption?.options?.map { choice ->
                ModeOption(id = choice.value, name = choice.label, description = choice.description)
            }.orEmpty()
        }

    val resolvedCurrentModeId: String?
        get() = currentModeId?.ifBlank { null } ?: modeOption?.currentValue?.ifBlank { null }
}

internal fun parseModesElement(
    modesElement: JsonElement?,
    explicitCurrentModeId: String?,
    configOptions: List<ConfigOption>
): Pair<List<ModeOption>, String?> {
    var parsedModes: List<ModeOption> = emptyList()
    var parsedCurrentModeId: String? = explicitCurrentModeId?.ifBlank { null }

    when (modesElement) {
        is JsonArray -> {
            parsedModes = runCatching {
                AgyJson.decodeFromJsonElement<List<ModeOption>>(modesElement)
            }.getOrDefault(emptyList())
        }
        is JsonObject -> {
            val avail = modesElement["availableModes"] ?: modesElement["available_modes"] ?: modesElement["modes"]
            if (avail is JsonArray) {
                parsedModes = runCatching {
                    AgyJson.decodeFromJsonElement<List<ModeOption>>(avail)
                }.getOrDefault(emptyList())
            }
            if (parsedCurrentModeId == null) {
                parsedCurrentModeId = (modesElement["currentModeId"] ?: modesElement["current_mode_id"])
                    ?.jsonPrimitive?.contentOrNull?.ifBlank { null }
            }
        }
        else -> Unit
    }

    val modeCfg = configOptions.firstOrNull {
        it.category.equals("mode", ignoreCase = true) || it.id.equals("mode", ignoreCase = true)
    }
    if (parsedModes.isEmpty() && modeCfg != null) {
        parsedModes = modeCfg.options.map { choice ->
            ModeOption(id = choice.value, name = choice.label, description = choice.description)
        }
    }
    if (parsedCurrentModeId == null) {
        parsedCurrentModeId = modeCfg?.currentValue?.ifBlank { null }
    }
    return parsedModes to parsedCurrentModeId
}

@Serializable
data class CreateSessionRequest(
    @SerialName("project_id")
    val projectId: String = "",
    @SerialName("sandbox")
    val sandbox: Boolean = false,
    @SerialName("title")
    val title: String? = null
)

@Serializable
data class CreateSessionResponse(
    @SerialName("session")
    val session: SessionSummary? = null,
    @SerialName("session_id")
    @JsonNames("sessionId", "id")
    val sessionId: String = "",
    @SerialName("config_options")
    @JsonNames("configOptions")
    val configOptions: List<ConfigOption> = emptyList(),
    @SerialName("modes")
    @JsonNames("availableModes", "available_modes")
    val modesRaw: JsonElement? = null,
    @SerialName("current_mode_id")
    @JsonNames("currentModeId")
    val currentModeId: String? = null,
    @SerialName("available_commands")
    @JsonNames("availableCommands", "commands")
    val availableCommands: List<SlashCommandItem> = emptyList()
) {
    fun resolvedSessionId(): String = session?.sessionId ?: sessionId

    fun toSessionConfigOptions(): SessionConfigOptions {
        val (modes, currentMode) = parseModesElement(
            modesElement = modesRaw,
            explicitCurrentModeId = currentModeId ?: session?.mode?.ifBlank { null },
            configOptions = configOptions
        )
        return SessionConfigOptions(
            configOptions = configOptions,
            modes = modes,
            currentModeId = currentMode
        )
    }
}

@Serializable
data class ActivateSessionRequest(
    @SerialName("parent_session_id")
    val parentSessionId: String? = null,
    @SerialName("title")
    val title: String? = null,
    @SerialName("role")
    val role: String? = null
)

@Serializable
data class ActivateSessionResponse(
    @SerialName("session")
    val session: SessionSummary? = null,
    @SerialName("session_id")
    @JsonNames("sessionId")
    val sessionId: String = "",
    @SerialName("config_options")
    @JsonNames("configOptions")
    val configOptions: List<ConfigOption> = emptyList(),
    @SerialName("modes")
    @JsonNames("availableModes", "available_modes")
    val modesRaw: JsonElement? = null,
    @SerialName("current_mode_id")
    @JsonNames("currentModeId")
    val currentModeId: String? = null,
    @SerialName("available_commands")
    @JsonNames("availableCommands", "commands")
    val availableCommands: List<SlashCommandItem> = emptyList()
) {
    fun toSessionConfigOptions(): SessionConfigOptions {
        val (modes, currentMode) = parseModesElement(
            modesElement = modesRaw,
            explicitCurrentModeId = currentModeId ?: session?.mode?.ifBlank { null },
            configOptions = configOptions
        )
        return SessionConfigOptions(
            configOptions = configOptions,
            modes = modes,
            currentModeId = currentMode
        )
    }
}

@Serializable
data class PromptRequest(
    @SerialName("text")
    val text: String,
    @SerialName("attachment_ids")
    val attachmentIds: List<String> = emptyList(),
    @SerialName("mode")
    val mode: String = PromptMode.AUTO
)

@Immutable
@Serializable
data class PromptResponse(
    @SerialName("turn_id")
    @JsonNames("turnId")
    val turnId: String = "",
    @SerialName("queue_id")
    @JsonNames("queueId")
    val queueId: String = "",
    @SerialName("accepted")
    val accepted: Boolean = true,
    @SerialName("queued")
    val queued: Boolean = false,
    @SerialName("position")
    val position: Int = 0
)

typealias PromptAcceptedResponse = PromptResponse

@Serializable
data class PatchSessionConfigRequest(
    @SerialName("model")
    val model: String? = null,
    @SerialName("thinking_level")
    val thinkingLevel: String? = null,
    @SerialName("mode")
    val mode: String? = null
)

@Serializable
data class AttachmentUploadResult(
    @SerialName("attachment_id")
    @JsonNames("attachmentId", "id")
    val attachmentId: String,
    @SerialName("kind")
    val kind: String = "file",
    @SerialName("filename")
    val filename: String = "",
    @SerialName("mime_type")
    @JsonNames("mimeType")
    val mimeType: String = "application/octet-stream",
    @SerialName("size")
    @JsonNames("size_bytes", "sizeBytes")
    val size: Long = 0L
)
