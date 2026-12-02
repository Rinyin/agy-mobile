@file:OptIn(ExperimentalSerializationApi::class)

package com.agymobile.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNames

/**
 * Shared JSON serializer configured for resilient decoding of Bridge REST & WebSocket payloads.
 */
val AgyJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    coerceInputValues = true
    encodeDefaults = true
    explicitNulls = false
}

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    AUTH_ERROR,
    UNREACHABLE
}

/**
 * Persisted non-secret server profile. Bearer tokens are NEVER stored here;
 * they live exclusively in Android Keystore via TokenVault.
 */
@Immutable
data class ServerProfile(
    val id: String,
    val name: String,
    val baseUrl: String,
    val isOnline: Boolean = false,
    val lastSeenAt: Long = 0L,
    val lastAckedSeq: Long = 0L,
    val agyVersion: String = "",
    val bridgeVersion: String = "",
    val authStatus: String = "unknown",
    val agyReady: Boolean = false,
    val activeTaskCount: Int = 0,
    val pendingPermissionCount: Int = 0,
    val createdAt: Long = 0L,
    val lastConnectedAt: Long = 0L
)

/**
 * Most recently used model and thinking intensity persisted locally per server
 * and optionally mirrored from `GET /api/v1/info` (`recent_config`).
 */
@Immutable
@Serializable
data class RecentSessionConfig(
    @SerialName("model")
    val model: String = "",
    @SerialName("thinking_level")
    @JsonNames("thinkingLevel")
    val thinkingLevel: String = ""
) {
    val normalizedModel: String?
        get() = model.trim().ifBlank { null }

    val normalizedThinkingLevel: String?
        get() = thinkingLevel.trim().ifBlank { null }

    val hasAny: Boolean
        get() = normalizedModel != null || normalizedThinkingLevel != null
}

/**
 * Response from GET /api/v1/info.
 */
@Immutable
@Serializable
data class ServerInfo(
    @SerialName("server_name")
    @JsonNames("name", "serverName")
    val name: String = "",
    @SerialName("bridge_version")
    @JsonNames("bridgeVersion", "version")
    val bridgeVersion: String = "",
    @SerialName("agy_version")
    @JsonNames("agyVersion")
    val agyVersion: String = "",
    @SerialName("auth_status")
    @JsonNames("authStatus")
    val authStatus: String = "unknown",
    @SerialName("agy_ready")
    @JsonNames("agyReady")
    val agyReady: Boolean = false,
    @SerialName("latest_seq")
    @JsonNames("latestSeq")
    val latestSeq: Long = 0L,
    @SerialName("active_task_count")
    @JsonNames("activeTaskCount")
    val activeTaskCount: Int = 0,
    @SerialName("pending_permission_count")
    @JsonNames("pendingPermissionCount")
    val pendingPermissionCount: Int = 0,
    @SerialName("platform")
    val platform: String = "",
    @SerialName("local_listen")
    @JsonNames("localListen")
    val localListen: String = "",
    @SerialName("remote_listen")
    @JsonNames("remoteListen")
    val remoteListen: String = "",
    @SerialName("proxy")
    val proxy: ProxyStatus? = null,
    @SerialName("recent_config")
    @JsonNames("recentConfig")
    val recentConfig: RecentSessionConfig? = null
)

/**
 * Parsed result of a pairing QR URI:
 * agybridge://v1/pair?name=ubuntu-dev-01&url=http%3A%2F%2F100.64.0.10%3A8787&token=<raw-token>
 */
@Immutable
data class PairingPayload(
    val name: String,
    val baseUrl: String,
    val token: String,
    val rawUri: String = ""
)

@Serializable
data class ApiErrorEnvelope(
    @SerialName("error")
    val error: ApiErrorBody? = null
)

@Serializable
data class ApiErrorBody(
    @SerialName("code")
    val code: String = "UNKNOWN",
    @SerialName("message")
    val message: String = ""
)

object ApiErrorCode {
    const val PATH_OUT_OF_BOUNDS = "PATH_OUT_OF_BOUNDS"
    const val UNAUTHORIZED = "UNAUTHORIZED"
    const val AGY_AUTH_REQUIRED = "AGY_AUTH_REQUIRED"
    const val SESSION_BUSY = "SESSION_BUSY"
    const val NOT_FOUND = "NOT_FOUND"
    const val BAD_REQUEST = "BAD_REQUEST"
    const val INTERNAL_ERROR = "INTERNAL_ERROR"
}

class BridgeApiException(
    val httpStatus: Int,
    val errorCode: String,
    override val message: String
) : Exception(message)
