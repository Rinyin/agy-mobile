@file:OptIn(ExperimentalSerializationApi::class)

package com.agymobile.model

import androidx.compose.runtime.Immutable
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Locale
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonObject

/**
 * Unified WebSocket & REST event envelope (DESIGN_SPEC Section 4.3).
 */
@Serializable
data class EventEnvelope(
    @SerialName("seq")
    val seq: Long = 0L,
    @SerialName("ts")
    @JsonNames("created_at", "timestamp")
    val ts: String = "",
    @SerialName("session_id")
    @JsonNames("sessionId")
    val sessionId: String = "",
    @SerialName("type")
    val type: String,
    @SerialName("payload")
    val payload: JsonObject = JsonObject(emptyMap())
)

@Serializable
data class EventsListResponse(
    @SerialName("events")
    val events: List<EventEnvelope> = emptyList(),
    @SerialName("latest_seq")
    @JsonNames("latestSeq")
    val latestSeq: Long = 0L
)

@Immutable
@Serializable
data class SyncTruncatedPayload(
    @SerialName("requested_after_seq")
    @JsonNames("requestedAfterSeq")
    val requestedAfterSeq: Long = 0L,
    @SerialName("replayed_count")
    @JsonNames("replayedCount")
    val replayedCount: Int = 0,
    @SerialName("last_replayed_seq")
    @JsonNames("lastReplayedSeq")
    val lastReplayedSeq: Long = 0L,
    @SerialName("latest_seq")
    @JsonNames("latestSeq")
    val latestSeq: Long = 0L,
    @SerialName("reason")
    val reason: String = "",
    @SerialName("db_epoch")
    @JsonNames("dbEpoch")
    val dbEpoch: String = ""
)

object EventType {
    const val SYNC_SNAPSHOT = "sync.snapshot"
    const val SYNC_TRUNCATED = "sync.truncated"
    const val TURN_STARTED = "turn.started"
    const val TURN_QUEUED = "turn.queued"
    const val TURN_DEQUEUED = "turn.dequeued"
    const val TURN_QUEUE_CANCELLED = "turn.queue_cancelled"
    const val SESSION_UPDATE = "session.update"
    const val SESSION_UPDATED = "session.updated"
    const val SESSION_CREATED = "session.created"
    const val SESSION_DELETED = "session.deleted"
    const val SESSION_READ = "session.read"
    const val PERMISSION_REQUESTED = "permission.requested"
    const val PERMISSION_RESOLVED = "permission.resolved"
    const val TURN_COMPLETED = "turn.completed"
    const val TURN_CHECKPOINT = "turn.checkpoint"
    const val TURN_FAILED = "turn.failed"
    const val SESSION_REWOUND = "session.rewound"
    const val SERVER_STATUS = "server.status"
    const val PROXY_UPDATED = "proxy.updated"
}

object SessionUpdateKind {
    const val USER_MESSAGE_CHUNK = "user_message_chunk"
    const val MESSAGE_CHUNK = "message_chunk"
    const val THOUGHT_CHUNK = "thought_chunk"
    const val TOOL_CALL = "tool_call"
    const val TOOL_CALL_UPDATE = "tool_call_update"
    const val PLAN = "plan"
    const val DIFF = "diff"
    const val CONFIG_UPDATE = "config_update"
    const val USAGE_UPDATE = "usage_update"
    const val AGENT_ACTIVITY_UPDATE = "agent_activity_update"
    const val AVAILABLE_COMMANDS = "available_commands"
    const val SESSION_STATUS = "session_status"
}

@Immutable
@Serializable
data class AttachmentSummary(
    @SerialName("attachment_id")
    @JsonNames("attachmentId", "id")
    val attachmentId: String = "",
    @SerialName("kind")
    val kind: String = "file",
    @SerialName("filename")
    val filename: String = "",
    @SerialName("mime_type")
    @JsonNames("mimeType")
    val mimeType: String = "",
    @SerialName("size")
    @JsonNames("size_bytes", "sizeBytes")
    val size: Long = 0L,
    val localPreviewUri: String? = null
) {
    val isImage: Boolean
        get() = kind.equals("image", ignoreCase = true) || mimeType.startsWith("image/", ignoreCase = true)

    val localUri: String?
        get() = localPreviewUri
}

enum class AttachmentUploadState {
    STAGED,
    UPLOADING,
    UPLOADED,
    FAILED
}

@Immutable
data class PendingAttachment(
    val localId: String,
    val uriString: String,
    val filename: String,
    val mimeType: String,
    val sizeBytes: Long,
    val kind: String = if (mimeType.startsWith("image/", ignoreCase = true)) "image" else "file",
    val uploadState: AttachmentUploadState = AttachmentUploadState.STAGED,
    val uploadedResult: AttachmentUploadResult? = null,
    val errorMessage: String? = null
) {
    val isImage: Boolean
        get() = kind.equals("image", ignoreCase = true) || mimeType.startsWith("image/", ignoreCase = true)

    val localUri: String
        get() = uriString
}

/**
 * UI-ready state for inspecting a sent or pending chat attachment.
 */
@Immutable
sealed interface AttachmentPreviewState {
    val filename: String

    @Immutable
    data class Loading(
        override val filename: String,
        val kind: String,
        val mimeType: String,
        val sizeBytes: Long
    ) : AttachmentPreviewState

    @Immutable
    data class ImageReady(
        override val filename: String,
        val mimeType: String,
        val sizeBytes: Long,
        val filePath: String,
        val localUri: String? = null
    ) : AttachmentPreviewState

    @Immutable
    data class TextReady(
        override val filename: String,
        val mimeType: String,
        val sizeBytes: Long,
        val content: String,
        val truncated: Boolean,
        val filePath: String? = null
    ) : AttachmentPreviewState

    @Immutable
    data class BinaryReady(
        override val filename: String,
        val mimeType: String,
        val sizeBytes: Long,
        val filePath: String
    ) : AttachmentPreviewState

    @Immutable
    data class Error(
        override val filename: String,
        val message: String
    ) : AttachmentPreviewState
}

@Immutable
@Serializable
data class PlanStep(
    @SerialName("id")
    val id: String = "",
    @SerialName("title")
    @JsonNames("content", "description", "step")
    val title: String = "",
    @SerialName("status")
    val status: String = "pending"
)

/**
 * Canonical status normalization for ACP `tool_call` / `tool_call_update` cards.
 */
object ToolCallStatus {
    const val RUNNING = "running"
    const val COMPLETED = "completed"
    const val FAILED = "failed"
    const val CANCELLED = "cancelled"

    fun normalize(raw: String?): String = when (raw?.trim()?.lowercase().orEmpty()) {
        "completed", "complete", "done", "success", "succeeded", "ok", "finished" -> COMPLETED
        "failed", "failure", "error", "errored", "aborted", "denied", "rejected" -> FAILED
        "cancelled", "canceled" -> CANCELLED
        "running", "in_progress", "in-progress", "pending", "queued", "started", "working" -> RUNNING
        else -> raw?.trim()?.lowercase().orEmpty()
    }

    fun isTerminal(raw: String?): Boolean = when (normalize(raw)) {
        COMPLETED, FAILED, CANCELLED -> true
        else -> false
    }

    fun isCompleted(raw: String?): Boolean = normalize(raw) == COMPLETED

    fun isFailed(raw: String?): Boolean = when (normalize(raw)) {
        FAILED, CANCELLED -> true
        else -> false
    }
}

/**
 * UI-ready chat timeline items produced by merging streaming EventEnvelopes.
 */
@Immutable
sealed interface ChatItem {
    val id: String
    val seq: Long
    val timestamp: String

    @Immutable
    data class UserMessage(
        override val id: String,
        override val seq: Long,
        override val timestamp: String,
        val turnId: String = "",
        val text: String,
        val attachments: List<AttachmentSummary> = emptyList()
    ) : ChatItem

    @Immutable
    data class AgentMessage(
        override val id: String,
        override val seq: Long,
        override val timestamp: String,
        val text: String,
        val isStreaming: Boolean = false,
        val turnMetrics: TurnMetrics? = null,
        val activeStreamMs: Long = 0L,
        val lastChunkAtMs: Long? = null
    ) : ChatItem

    @Immutable
    data class ThoughtBlock(
        override val id: String,
        override val seq: Long,
        override val timestamp: String,
        val text: String,
        val isStreaming: Boolean = false
    ) : ChatItem

    @Immutable
    data class PlanCard(
        override val id: String,
        override val seq: Long,
        override val timestamp: String,
        val steps: List<PlanStep>
    ) : ChatItem

    @Immutable
    data class ToolCallCard(
        override val id: String,
        override val seq: Long,
        override val timestamp: String,
        val toolCallId: String,
        val toolName: String,
        val title: String = "",
        val status: String = ToolCallStatus.RUNNING,
        val inputSummary: String = "",
        val output: String = "",
        val diffPreview: String? = null,
        val startedAtMs: Long? = null,
        val completedAtMs: Long? = null
    ) : ChatItem {
        val normalizedStatus: String
            get() = ToolCallStatus.normalize(status).ifBlank { ToolCallStatus.RUNNING }

        val isTerminal: Boolean
            get() = ToolCallStatus.isTerminal(status)

        val isCompleted: Boolean
            get() = ToolCallStatus.isCompleted(status)

        val isFailed: Boolean
            get() = ToolCallStatus.isFailed(status)

        val formattedDuration: String?
            get() = ToolDurationFormatter.formatDuration(startedAtMs, completedAtMs)
    }

    @Immutable
    data class DiffSnippet(
        override val id: String,
        override val seq: Long,
        override val timestamp: String,
        val path: String,
        val unifiedDiff: String
    ) : ChatItem

    @Immutable
    data class ErrorNotice(
        override val id: String,
        override val seq: Long,
        override val timestamp: String,
        val errorCode: String = "",
        val message: String
    ) : ChatItem

    @Immutable
    data class SystemNotice(
        override val id: String,
        override val seq: Long,
        override val timestamp: String,
        val message: String
    ) : ChatItem
}

/**
 * Pure RFC3339 timestamp parser and concise duration formatter for [ChatItem.ToolCallCard].
 */
object ToolDurationFormatter {
    fun parseEpochMillis(timestamp: String?): Long? {
        val trimmed = timestamp?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return runCatching { OffsetDateTime.parse(trimmed).toInstant().toEpochMilli() }.getOrNull()
            ?: runCatching { Instant.parse(trimmed).toEpochMilli() }.getOrNull()
    }

    fun formatDuration(startedAtMs: Long?, completedAtMs: Long?): String? {
        if (startedAtMs == null || completedAtMs == null) return null
        val elapsedMs = completedAtMs - startedAtMs
        if (elapsedMs < 0L) return null
        return formatMillis(elapsedMs)
    }

    fun formatMillis(elapsedMs: Long): String = when {
        elapsedMs < 0L -> "0ms"
        elapsedMs < 1_000L -> "${elapsedMs}ms"
        elapsedMs < 60_000L -> String.format(Locale.US, "%.1fs", elapsedMs / 1000.0)
        elapsedMs < 3_600_000L -> {
            val totalSeconds = elapsedMs / 1_000L
            val mins = totalSeconds / 60L
            val secs = totalSeconds % 60L
            if (secs == 0L) "${mins}m" else "${mins}m ${secs}s"
        }
        else -> {
            val totalMinutes = elapsedMs / 60_000L
            val hours = totalMinutes / 60L
            val mins = totalMinutes % 60L
            if (mins == 0L) "${hours}h" else "${hours}h ${mins}m"
        }
    }
}

/**
 * Pure 3-second two-tap confirmation guard for active-turn Stop on mobile touchscreens.
 */
@Immutable
data class TwoTapStopState(
    val armedAtMs: Long? = null
) {
    fun isArmed(nowMs: Long, windowMs: Long = TwoTapStopGuard.WINDOW_MS): Boolean =
        armedAtMs != null && nowMs >= armedAtMs && (nowMs - armedAtMs) < windowMs
}

sealed interface TwoTapStopDecision {
    val nextState: TwoTapStopState

    data class Armed(override val nextState: TwoTapStopState) : TwoTapStopDecision
    data class Confirmed(override val nextState: TwoTapStopState) : TwoTapStopDecision
}

object TwoTapStopGuard {
    const val WINDOW_MS = 3_000L

    fun onTap(
        current: TwoTapStopState,
        nowMs: Long,
        windowMs: Long = WINDOW_MS
    ): TwoTapStopDecision {
        return if (current.isArmed(nowMs, windowMs)) {
            TwoTapStopDecision.Confirmed(TwoTapStopState(armedAtMs = null))
        } else {
            TwoTapStopDecision.Armed(TwoTapStopState(armedAtMs = nowMs))
        }
    }
}
