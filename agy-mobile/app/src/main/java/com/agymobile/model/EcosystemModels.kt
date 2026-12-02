@file:OptIn(ExperimentalSerializationApi::class)

package com.agymobile.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames

// -----------------------------------------------------------------------------
// MCP Servers (`GET/POST/DELETE /api/v1/ecosystem/mcp`)
// -----------------------------------------------------------------------------

@Immutable
@Serializable
data class McpServerItem(
    @SerialName("name")
    val name: String = "",
    @SerialName("transport")
    val transport: String = "",
    @SerialName("command_or_url")
    @JsonNames("commandOrUrl", "command", "url")
    val commandOrUrl: String = "",
    @SerialName("enabled")
    val enabled: Boolean = true,
    @SerialName("status")
    val status: String = "",
    @SerialName("raw_line")
    @JsonNames("rawLine")
    val rawLine: String = ""
)

@Immutable
@Serializable
data class McpListResponse(
    @SerialName("available")
    val available: Boolean = true,
    @SerialName("servers")
    val servers: List<McpServerItem> = emptyList(),
    @SerialName("raw_output")
    @JsonNames("rawOutput")
    val rawOutput: String = "",
    @SerialName("unavailable_reason")
    @JsonNames("unavailableReason")
    val unavailableReason: String = ""
)

@Serializable
data class AddMcpServerRequest(
    @SerialName("name")
    val name: String,
    @SerialName("transport")
    val transport: String = "stdio",
    @SerialName("command")
    val command: String = "",
    @SerialName("args")
    val args: List<String> = emptyList(),
    @SerialName("url")
    val url: String = "",
    @SerialName("env")
    val env: Map<String, String> = emptyMap(),
    @SerialName("headers")
    val headers: Map<String, String> = emptyMap()
)

// -----------------------------------------------------------------------------
// Plugins (`GET/POST/DELETE /api/v1/ecosystem/plugins`)
// -----------------------------------------------------------------------------

@Immutable
@Serializable
data class PluginItem(
    @SerialName("name")
    val name: String = "",
    @SerialName("version")
    val version: String = "",
    @SerialName("description")
    val description: String = "",
    @SerialName("enabled")
    val enabled: Boolean = true,
    @SerialName("marketplace")
    val marketplace: String = "",
    @SerialName("source")
    val source: String = ""
)

@Immutable
@Serializable
data class PluginListResponse(
    @SerialName("available")
    val available: Boolean = true,
    @SerialName("plugins")
    val plugins: List<PluginItem> = emptyList(),
    @SerialName("unavailable_reason")
    @JsonNames("unavailableReason")
    val unavailableReason: String = ""
)

@Serializable
data class InstallPluginRequest(
    @SerialName("target")
    val target: String
)

// -----------------------------------------------------------------------------
// Agents (`GET /api/v1/ecosystem/agents`)
// -----------------------------------------------------------------------------

@Immutable
@Serializable
data class AgentItem(
    @SerialName("name")
    val name: String = "",
    @SerialName("description")
    val description: String = "",
    @SerialName("source")
    val source: String = ""
)

@Immutable
@Serializable
data class AgentListResponse(
    @SerialName("available")
    val available: Boolean = true,
    @SerialName("agents")
    val agents: List<AgentItem> = emptyList(),
    @SerialName("raw_output")
    @JsonNames("rawOutput")
    val rawOutput: String = "",
    @SerialName("unavailable_reason")
    @JsonNames("unavailableReason")
    val unavailableReason: String = ""
)

// -----------------------------------------------------------------------------
// Slash Commands (`GET /api/v1/sessions/{id}/commands`, `ActivateSessionResponse`, WS)
// -----------------------------------------------------------------------------

@Immutable
@Serializable
data class SlashCommandItem(
    @SerialName("name")
    val name: String = "",
    @SerialName("description")
    val description: String = "",
    @SerialName("input_hint")
    @JsonNames("inputHint")
    val inputHint: String = ""
) {
    /** Canonical name without a leading slash (e.g. `"compact"`). */
    val bareName: String
        get() = name.trim().removePrefix("/")

    /** Display token always prefixed with `/` (e.g. `"/compact"`). */
    val slashName: String
        get() = "/$bareName"

    /** Insertion string applied when the user taps this command (e.g. `"/compact "`). */
    val insertText: String
        get() = "$slashName "
}

@Immutable
@Serializable
data class SessionCommandsResponse(
    @SerialName("commands")
    @JsonNames("available_commands", "availableCommands")
    val commands: List<SlashCommandItem> = emptyList()
)

/**
 * Pure-Kotlin slash command query extraction and prefix filtering for the chat composer.
 */
object SlashCommandMatcher {
    val BUILTIN_COMMANDS: List<SlashCommandItem> = listOf(
        SlashCommandItem(
            name = "btw",
            description = "侧边临时提问，不打断当前任务、不污染主上下文",
            inputHint = "<问题>"
        )
    )

    /**
     * Merges bridge-provided slash commands with built-in client commands (e.g. `/btw`),
     * deduplicating by normalized bare name while preserving server metadata if present.
     */
    fun withBuiltins(commands: List<SlashCommandItem>): List<SlashCommandItem> {
        val seen = HashSet<String>(commands.size + BUILTIN_COMMANDS.size)
        val merged = ArrayList<SlashCommandItem>(commands.size + BUILTIN_COMMANDS.size)
        for (cmd in commands) {
            val key = cmd.bareName.lowercase()
            if (key.isNotEmpty() && seen.add(key)) {
                merged.add(cmd)
            }
        }
        for (builtin in BUILTIN_COMMANDS) {
            val key = builtin.bareName.lowercase()
            if (key.isNotEmpty() && seen.add(key)) {
                merged.add(builtin)
            }
        }
        return merged
    }

    /**
     * Parses a `/btw <question>` invocation.
     * - Returns `null` if [rawText] is NOT a `/btw` command.
     * - Returns `""` if the user submitted `/btw` without a question body.
     * - Returns the trimmed question text otherwise.
     */
    fun parseBtwQuestion(rawText: String): String? {
        val trimmed = rawText.trim()
        if (!trimmed.startsWith("/btw", ignoreCase = true)) return null
        if (trimmed.length == 4) return ""
        val next = trimmed[4]
        if (!next.isWhitespace()) return null
        return trimmed.substring(4).trim()
    }

    /**
     * Returns the lowercase-ready command prefix after `/` ONLY when [composerText] begins with `/`
     * and contains no whitespace (meaning the user is still typing the command token).
     * Returns `null` when slash autocomplete should be hidden.
     */
    fun extractPrefix(composerText: String): String? {
        if (!composerText.startsWith("/")) return null
        if (composerText.any { it.isWhitespace() }) return null
        return composerText.removePrefix("/")
    }

    /**
     * Filters [commands] by prefix match against the active slash token in [composerText].
     * Deduplicates by normalized [SlashCommandItem.bareName] while preserving order.
     */
    fun filter(
        commands: List<SlashCommandItem>,
        composerText: String
    ): List<SlashCommandItem> {
        val prefix = extractPrefix(composerText) ?: return emptyList()
        if (commands.isEmpty()) return emptyList()

        val seen = HashSet<String>()
        val result = ArrayList<SlashCommandItem>(commands.size)
        for (cmd in commands) {
            val bare = cmd.bareName
            if (bare.isEmpty()) continue
            val key = bare.lowercase()
            if (!seen.add(key)) continue
            if (prefix.isEmpty() || bare.startsWith(prefix, ignoreCase = true)) {
                result.add(cmd)
            }
        }
        return result
    }
}
