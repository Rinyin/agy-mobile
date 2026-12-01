@file:OptIn(ExperimentalSerializationApi::class)

package com.agymobile.model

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

/**
 * Whitelisted server project summary returned by GET /api/v1/projects.
 */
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
 * Session summary returned by GET /api/v1/sessions and sync.snapshot.
 */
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
    @SerialName("created_at")
    @JsonNames("createdAt")
    val createdAt: String = "",
    @SerialName("updated_at")
    @JsonNames("updatedAt")
    val updatedAt: String = ""
) {
    val parsedStatus: SessionStatus
        get() = SessionStatus.fromWire(status)

    val isSandbox: Boolean
        get() = pool.equals("sandbox", ignoreCase = true)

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
    val projectId: String,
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
    val currentModeId: String? = null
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
    val currentModeId: String? = null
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
    val attachmentIds: List<String> = emptyList()
)

@Serializable
data class PromptResponse(
    @SerialName("turn_id")
    @JsonNames("turnId")
    val turnId: String = "",
    @SerialName("accepted")
    val accepted: Boolean = true
)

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
