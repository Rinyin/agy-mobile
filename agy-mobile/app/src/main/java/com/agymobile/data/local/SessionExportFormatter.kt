@file:OptIn(ExperimentalSerializationApi::class)

package com.agymobile.data.local

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.agymobile.model.ChatItem
import com.agymobile.model.SessionExportResponse
import com.agymobile.model.SessionSummary
import com.agymobile.ui.components.FileLinkResolver
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Instant

@Serializable
private data class LocalExportSessionMeta(
    @SerialName("session_id")
    val sessionId: String,
    @SerialName("project_id")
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
    val thinkingLevel: String = "",
    @SerialName("mode")
    val mode: String = "",
    @SerialName("created_at")
    val createdAt: String = "",
    @SerialName("updated_at")
    val updatedAt: String = ""
)

@Serializable
private data class LocalExportEntry(
    @SerialName("seq")
    val seq: Long = 0L,
    @SerialName("ts")
    val ts: String = "",
    @SerialName("kind")
    val kind: String,
    @SerialName("text")
    val text: String = "",
    @SerialName("tool_call_id")
    val toolCallId: String = "",
    @SerialName("tool_name")
    val toolName: String = "",
    @SerialName("title")
    val title: String = "",
    @SerialName("status")
    val status: String = "",
    @SerialName("error")
    val error: String = ""
)

@Serializable
private data class LocalExportDocument(
    @SerialName("exported_at")
    val exportedAt: String,
    @SerialName("source")
    val source: String = "local_cache_fallback",
    @SerialName("session")
    val session: LocalExportSessionMeta,
    @SerialName("entries")
    val entries: List<LocalExportEntry>
)

/**
 * Local session transcript export formatter (used when an older `v0.7.x` bridge returns 404/405/501
 * on `GET /api/v1/sessions/{id}/export`) and native Android share sheet dispatcher via FileProvider.
 */
object SessionExportFormatter {
    private const val EXPORT_CACHE_DIR = "session_exports"
    private const val MAX_FALLBACK_EXTRA_TEXT_CHARS = 100_000
    private const val MAX_CACHED_EXPORT_FILES = 10

    private val urlCredentials = Regex("""([A-Za-z][A-Za-z0-9+.-]*://)[^\s"'<>`]+@""", RegexOption.IGNORE_CASE)
    private val bearerToken = Regex("""\b(Bearer[ \t]+)[^\s"'`<>,;]+""", RegexOption.IGNORE_CASE)
    private val quotedGeminiPath = Regex(
        """(["'`])(?:[^"'`\r\n]*[\\/])?\.gemini[. ]*(?:[\\/][^"'`\r\n]*)?\1""",
        RegexOption.IGNORE_CASE
    )
    private val geminiPath = Regex(
        """(?<![A-Za-z0-9_.])(?:[^\s"'`<>|]*[\\/])?\.gemini[. ]*(?:[\\/][^\s"'`<>|,;)]*)?(?![A-Za-z0-9_])""",
        RegexOption.IGNORE_CASE
    )

    /** Text-only sanitization of complete export fields; never resolves or probes paths. */
    internal fun redactText(text: String): String {
        val safeUrls = urlCredentials.replace(text) { "${it.groupValues[1]}[REDACTED]@" }
        val safeTokens = bearerToken.replace(safeUrls) { "${it.groupValues[1]}[REDACTED]" }
        val safeQuotedPaths = quotedGeminiPath.replace(safeTokens) { "${it.groupValues[1]}[REDACTED_PATH]${it.groupValues[1]}" }
        return geminiPath.replace(safeQuotedPaths, "[REDACTED_PATH]")
    }

    private fun LocalExportEntry.redacted(): LocalExportEntry = copy(
        ts = redactText(ts),
        kind = redactText(kind),
        text = redactText(text),
        toolCallId = redactText(toolCallId),
        toolName = redactText(toolName),
        title = redactText(title),
        status = redactText(status),
        error = redactText(error)
    )

    private val prettyJson = Json {
        prettyPrint = true
        encodeDefaults = false
        explicitNulls = false
    }

    fun sanitizeFilename(rawSessionId: String, format: String): String {
        val ext = if (format.trim().equals("json", ignoreCase = true)) "json" else "md"
        val cleaned = buildString {
            for (ch in rawSessionId.trim()) {
                if (length >= 80) break
                val safe = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '.' || ch == '_' || ch == '-'
                append(if (safe) ch else '_')
            }
        }.trimStart('.', '_')
        val base = cleaned.ifBlank { "session" }
        return "$base.$ext"
    }

    private fun sanitizeCwd(rawCwd: String): String {
        val trimmed = rawCwd.trim()
        if (trimmed.isEmpty()) return ""
        val slashPath = trimmed.replace('\\', '/')
        if (slashPath.split('/').any { it.isNotEmpty() && FileLinkResolver.isForbiddenGeminiSegment(it) }) {
            return ""
        }
        return trimmed
    }

    fun formatLocalFallback(
        sessionId: String,
        session: SessionSummary?,
        items: List<ChatItem>,
        format: String,
        exportedAt: String = Instant.now().toString()
    ): SessionExportResponse {
        val normalizedFormat = if (format.trim().equals("json", ignoreCase = true)) "json" else "markdown"
        val safeCwd = sanitizeCwd(session?.cwd.orEmpty())
        val resolvedId = redactText(session?.sessionId?.ifBlank { sessionId } ?: sessionId)
        val title = session?.displayTitle?.ifBlank { resolvedId } ?: resolvedId
        val filename = sanitizeFilename(resolvedId, normalizedFormat)

        if (normalizedFormat == "json") {
            val entries = items.mapNotNull { item ->
                when (item) {
                    is ChatItem.UserMessage -> LocalExportEntry(
                        seq = item.seq,
                        ts = item.timestamp,
                        kind = "user",
                        text = item.text
                    )
                    is ChatItem.AgentMessage -> LocalExportEntry(
                        seq = item.seq,
                        ts = item.timestamp,
                        kind = "assistant",
                        text = item.text
                    )
                    is ChatItem.ThoughtBlock -> LocalExportEntry(
                        seq = item.seq,
                        ts = item.timestamp,
                        kind = "thought",
                        text = item.text
                    )
                    is ChatItem.ToolCallCard -> LocalExportEntry(
                        seq = item.seq,
                        ts = item.timestamp,
                        kind = "tool_call",
                        toolCallId = item.toolCallId,
                        toolName = item.toolName,
                        title = item.title,
                        status = item.normalizedStatus
                    )
                    is ChatItem.ErrorNotice -> LocalExportEntry(
                        seq = item.seq,
                        ts = item.timestamp,
                        kind = "turn_failed",
                        error = item.message
                    )
                    is ChatItem.PlanCard -> LocalExportEntry(
                        seq = item.seq,
                        ts = item.timestamp,
                        kind = "plan",
                        text = item.steps.joinToString("\n") { "[${it.status}] ${it.title}" }
                    )
                    is ChatItem.DiffSnippet -> LocalExportEntry(
                        seq = item.seq,
                        ts = item.timestamp,
                        kind = "diff",
                        title = item.path,
                        text = item.unifiedDiff
                    )
                    is ChatItem.SystemNotice -> LocalExportEntry(
                        seq = item.seq,
                        ts = item.timestamp,
                        kind = "system",
                        text = item.message
                    )
                }
            }.map { it.redacted() }
            val doc = LocalExportDocument(
                exportedAt = redactText(exportedAt),
                session = LocalExportSessionMeta(
                    sessionId = resolvedId,
                    projectId = redactText(session?.projectId.orEmpty()),
                    cwd = redactText(safeCwd),
                    pool = redactText(session?.pool.orEmpty().ifBlank { "standard" }),
                    title = redactText(session?.title.orEmpty()),
                    status = redactText(session?.status.orEmpty().ifBlank { "idle" }),
                    model = redactText(session?.model.orEmpty()),
                    thinkingLevel = redactText(session?.thinkingLevel.orEmpty()),
                    mode = redactText(session?.mode.orEmpty()),
                    createdAt = redactText(session?.createdAt.orEmpty()),
                    updatedAt = redactText(session?.safeUpdatedAt.orEmpty())
                ),
                entries = entries
            )
            return SessionExportResponse(
                sessionId = resolvedId,
                format = "json",
                content = prettyJson.encodeToString(LocalExportDocument.serializer(), doc),
                contentType = "application/json; charset=utf-8",
                filename = filename
            )
        }

        val md = buildString {
            append("# ").append(title).append("\n\n")
            append("- **Session ID**: `").append(resolvedId).append("`\n")
            if (!session?.projectId.isNullOrBlank()) {
                append("- **Project ID**: `").append(session!!.projectId).append("`\n")
            }
            if (safeCwd.isNotEmpty()) {
                append("- **Workspace**: `").append(safeCwd).append("`\n")
            }
            if (!session?.model.isNullOrBlank()) {
                append("- **Model**: `").append(session!!.model).append("`\n")
            }
            if (!session?.thinkingLevel.isNullOrBlank()) {
                append("- **Thinking Level**: `").append(session!!.thinkingLevel).append("`\n")
            }
            if (!session?.mode.isNullOrBlank()) {
                append("- **Mode**: `").append(session!!.mode).append("`\n")
            }
            append("- **Status**: `").append(session?.status.orEmpty().ifBlank { "idle" }).append("`\n")
            append("- **Exported At**: ").append(exportedAt).append("\n\n---\n\n")

            for (item in items) {
                when (item) {
                    is ChatItem.UserMessage -> {
                        append("## User\n\n").append(item.text.trim()).append("\n\n")
                    }
                    is ChatItem.AgentMessage -> {
                        append("## Assistant\n\n").append(item.text.trim()).append("\n\n")
                    }
                    is ChatItem.ThoughtBlock -> {
                        append("<details>\n<summary>Thought</summary>\n\n")
                            .append(item.text.trim())
                            .append("\n\n</details>\n\n")
                    }
                    is ChatItem.ToolCallCard -> {
                        val label = item.title.ifBlank { item.toolName.ifBlank { item.toolCallId } }
                        append("- Tool: `").append(label).append("` (").append(item.normalizedStatus).append(")\n")
                    }
                    is ChatItem.PlanCard -> {
                        append("### Plan\n\n")
                        item.steps.forEach { step ->
                            append("- [").append(step.status).append("] ").append(step.title).append("\n")
                        }
                        append("\n")
                    }
                    is ChatItem.DiffSnippet -> {
                        append("```diff\n").append(item.unifiedDiff.trimEnd()).append("\n```\n\n")
                    }
                    is ChatItem.ErrorNotice -> {
                        append("\n> **Turn failed**: ").append(item.message.trim()).append("\n\n---\n\n")
                    }
                    is ChatItem.SystemNotice -> {
                        append("*").append(item.message.trim()).append("*\n\n")
                    }
                }
            }
        }
        return SessionExportResponse(
            sessionId = resolvedId,
            format = "markdown",
            content = redactText(md),
            contentType = "text/markdown; charset=utf-8",
            filename = filename
        )
    }

    /**
     * Shares [export] via Android's native `Intent.ACTION_SEND` chooser backed by a temp file
     * under `cacheDir/session_exports` (`FileProvider`), falling back to capped `text/plain`
     * `EXTRA_TEXT` if URI creation fails.
     */
    fun prepareShareIntent(context: Context, export: SessionExportResponse): Result<Intent> = runCatching {
        val isJson = export.format.trim().equals("json", ignoreCase = true)
        val mimeType = if (isJson) "application/json" else "text/markdown"
        val filename = export.filename.trim().ifBlank {
            sanitizeFilename(export.sessionId, export.format)
        }

        val shareUri = runCatching {
            val dir = File(context.cacheDir, EXPORT_CACHE_DIR).apply { mkdirs() }
            pruneOldExportFiles(dir)
            val safeFile = File(dir, sanitizeFilename(filename.substringBeforeLast('.'), export.format))
            safeFile.writeText(export.content, Charsets.UTF_8)
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", safeFile)
        }.getOrNull()

        val sendIntent = if (shareUri != null) {
            Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_SUBJECT, filename)
                putExtra(Intent.EXTRA_STREAM, shareUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            val capped = if (export.content.length > MAX_FALLBACK_EXTRA_TEXT_CHARS) {
                export.content.take(MAX_FALLBACK_EXTRA_TEXT_CHARS) + "\n\n…（内容过长，已截断）"
            } else {
                export.content
            }
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, filename)
                putExtra(Intent.EXTRA_TEXT, capped)
            }
        }
        Intent.createChooser(sendIntent, "导出会话记录").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun pruneOldExportFiles(dir: File) {
        val files = dir.listFiles()?.sortedByDescending { it.lastModified() } ?: return
        if (files.size <= MAX_CACHED_EXPORT_FILES) return
        files.drop(MAX_CACHED_EXPORT_FILES).forEach { runCatching { it.delete() } }
    }
}
