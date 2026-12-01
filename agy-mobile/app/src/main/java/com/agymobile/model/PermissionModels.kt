@file:OptIn(ExperimentalSerializationApi::class)

package com.agymobile.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames

/**
 * Graded permission risk levels (DESIGN_SPEC Section 5.1).
 * Fail-closed: any unrecognized or missing risk level MUST default to HIGH.
 */
enum class RiskLevel(val wireValue: String) {
    LOW("low"),
    HIGH("high");

    companion object {
        fun fromWire(raw: String?): RiskLevel =
            if (raw != null && raw.equals("low", ignoreCase = true)) LOW else HIGH
    }
}

@Immutable
@Serializable
data class PermissionOption(
    @SerialName("option_id")
    @JsonNames("optionId", "id")
    val optionId: String,
    @SerialName("label")
    @JsonNames("name", "title")
    val label: String,
    @SerialName("kind")
    val kind: String = ""
)

@Serializable
data class PendingPermissionWire(
    @SerialName("req_id")
    @JsonNames("reqId", "id")
    val reqId: String,
    @SerialName("session_id")
    @JsonNames("sessionId")
    val sessionId: String = "",
    @SerialName("tool_name")
    @JsonNames("toolName")
    val toolName: String = "",
    @SerialName("title")
    val title: String = "",
    @SerialName("summary")
    val summary: String = "",
    @SerialName("command_or_path")
    @JsonNames("commandOrPath", "command", "path")
    val commandOrPath: String = "",
    @SerialName("diff_preview")
    @JsonNames("diffPreview")
    val diffPreview: String? = null,
    @SerialName("risk_level")
    @JsonNames("riskLevel")
    val riskLevel: String = "high",
    @SerialName("options")
    val options: List<PermissionOption> = emptyList(),
    @SerialName("created_at")
    @JsonNames("createdAt")
    val createdAt: String = ""
) {
    fun toDomain(serverId: String, fallbackSessionId: String = ""): PendingPermission =
        PendingPermission(
            reqId = reqId,
            sessionId = sessionId.ifBlank { fallbackSessionId },
            serverId = serverId,
            toolName = toolName,
            title = title.ifBlank { toolName.ifBlank { "权限审批请求" } },
            summary = summary,
            commandOrPath = commandOrPath,
            diffPreview = diffPreview?.ifBlank { null },
            riskLevel = RiskLevel.fromWire(riskLevel),
            options = options.ifEmpty {
                listOf(
                    PermissionOption(optionId = "allow_once", label = "允许一次", kind = "allow_once"),
                    PermissionOption(optionId = "reject_once", label = "拒绝", kind = "reject_once")
                )
            },
            createdAt = createdAt
        )
}

@Serializable
data class PendingPermissionsResponse(
    @SerialName("permissions")
    @JsonNames("pending_permissions", "pendingPermissions", "items")
    val permissions: List<PendingPermissionWire> = emptyList()
)

/**
 * UI & Service domain model for a pending permission approval request.
 */
@Immutable
data class PendingPermission(
    val reqId: String,
    val sessionId: String,
    val serverId: String,
    val toolName: String,
    val title: String,
    val summary: String,
    val commandOrPath: String,
    val diffPreview: String?,
    val riskLevel: RiskLevel,
    val options: List<PermissionOption>,
    val createdAt: String = ""
) {
    val isHighRisk: Boolean
        get() = riskLevel == RiskLevel.HIGH

    fun findAllowOnceOption(): PermissionOption? =
        options.firstOrNull {
            it.kind.equals("allow_once", ignoreCase = true) ||
                it.optionId.equals("allow_once", ignoreCase = true) ||
                it.optionId.contains("allow", ignoreCase = true)
        }

    fun findRejectOption(): PermissionOption? =
        options.firstOrNull {
            it.kind.equals("reject_once", ignoreCase = true) ||
                it.kind.equals("reject", ignoreCase = true) ||
                it.optionId.equals("reject_once", ignoreCase = true) ||
                it.optionId.equals("reject", ignoreCase = true) ||
                it.optionId.contains("deny", ignoreCase = true) ||
                it.optionId.contains("reject", ignoreCase = true)
        }
}

@Serializable
data class RespondPermissionRequest(
    @SerialName("option_id")
    val optionId: String,
    @SerialName("source")
    val source: String = "app"
)

@Serializable
data class RespondPermissionResponse(
    @SerialName("req_id")
    @JsonNames("reqId")
    val reqId: String = "",
    @SerialName("status")
    val status: String = "resolved",
    @SerialName("decision_option_id")
    @JsonNames("decisionOptionId", "decision")
    val decisionOptionId: String = "",
    @SerialName("resolved_by")
    @JsonNames("resolvedBy")
    val resolvedBy: String = ""
)
