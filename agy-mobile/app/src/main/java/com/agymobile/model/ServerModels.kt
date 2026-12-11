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

enum class ThemeMode(
    val storageValue: String,
    val displayLabel: String
) {
    SYSTEM("system", "跟随系统"),
    LIGHT("light", "浅色"),
    DARK("dark", "深色");

    companion object {
        fun fromStorage(raw: String?): ThemeMode = when (raw?.trim()?.lowercase()) {
            "light" -> LIGHT
            "dark" -> DARK
            else -> SYSTEM
        }
    }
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
    val recentConfig: RecentSessionConfig? = null,
    @SerialName("warm_pool")
    @JsonNames("warmPool")
    val warmPool: WarmPoolStatus? = null,
    @SerialName("config_template")
    @JsonNames("configTemplate")
    val configTemplate: SessionConfigTemplate? = null,
    @SerialName("available_commands")
    @JsonNames("availableCommands")
    val availableCommands: List<SlashCommandItem> = emptyList(),
    @SerialName("db_epoch")
    @JsonNames("dbEpoch")
    val dbEpoch: String = ""
)

/**
 * Redacted SQLite storage counters returned inside `GET /api/v1/diagnostics`.
 */
@Immutable
@Serializable
data class DiagnosticsSqliteSummary(
    @SerialName("db_bytes")
    @JsonNames("dbBytes")
    val dbBytes: Long = 0L,
    @SerialName("wal_bytes")
    @JsonNames("walBytes")
    val walBytes: Long = 0L,
    @SerialName("session_count")
    @JsonNames("sessionCount")
    val sessionCount: Int = 0,
    @SerialName("event_count")
    @JsonNames("eventCount")
    val eventCount: Long = 0L,
    @SerialName("pending_permissions")
    @JsonNames("pendingPermissions")
    val pendingPermissions: Int = 0
)

/**
 * Redacted bridge operational telemetry returned by `GET /api/v1/diagnostics`.
 */
@Immutable
@Serializable
data class DiagnosticsSnapshot(
    @SerialName("bridge_version")
    @JsonNames("bridgeVersion")
    val bridgeVersion: String = "",
    @SerialName("db_epoch")
    @JsonNames("dbEpoch")
    val dbEpoch: String = "",
    @SerialName("uptime_sec")
    @JsonNames("uptimeSec")
    val uptimeSec: Long = 0L,
    @SerialName("go_version")
    @JsonNames("goVersion")
    val goVersion: String = "",
    @SerialName("os")
    val os: String = "",
    @SerialName("arch")
    val arch: String = "",
    @SerialName("agy_ready")
    @JsonNames("agyReady")
    val agyReady: Boolean = false,
    @SerialName("warm_pool")
    @JsonNames("warmPool")
    val warmPool: WarmPoolStatus? = null,
    @SerialName("proxy")
    val proxy: ProxyStatus? = null,
    @SerialName("sqlite")
    val sqlite: DiagnosticsSqliteSummary? = null,
    @SerialName("ws_clients")
    @JsonNames("wsClients")
    val wsClients: Int = 0
)

/**
 * Read-only warm session pool slot metadata returned inside `GET /api/v1/info`.
 */
@Immutable
@Serializable
data class WarmPoolSlotStatus(
    @SerialName("pool")
    val pool: String = "standard",
    @SerialName("project_id")
    @JsonNames("projectId")
    val projectId: String = "",
    @SerialName("role")
    val role: String = "",
    @SerialName("state")
    val state: String = "",
    @SerialName("created_at")
    @JsonNames("createdAt")
    val createdAt: String = "",
    @SerialName("last_used_at")
    @JsonNames("lastUsedAt")
    val lastUsedAt: String = ""
)

/**
 * Read-only ACP warm session pool telemetry returned inside `GET /api/v1/info`.
 */
@Immutable
@Serializable
data class WarmPoolStatus(
    @SerialName("enabled")
    val enabled: Boolean = false,
    @SerialName("initial_idle")
    @JsonNames("initialIdle")
    val initialIdle: Int = 0,
    @SerialName("min_idle")
    @JsonNames("minIdle")
    val minIdle: Int = 0,
    @SerialName("max_overflow")
    @JsonNames("maxOverflow")
    val maxOverflow: Int = 0,
    @SerialName("hard_cap")
    @JsonNames("hardCap")
    val hardCap: Int = 0,
    @SerialName("ready_count")
    @JsonNames("readyCount")
    val readyCount: Int = 0,
    @SerialName("warming_count")
    @JsonNames("warmingCount")
    val warmingCount: Int = 0,
    @SerialName("paused_reason")
    @JsonNames("pausedReason")
    val pausedReason: String = "",
    @SerialName("hits")
    val hits: Long = 0L,
    @SerialName("inflight_hits")
    @JsonNames("inflightHits")
    val inflightHits: Long = 0L,
    @SerialName("misses")
    val misses: Long = 0L,
    @SerialName("evictions")
    val evictions: Long = 0L,
    @SerialName("slots")
    val slots: List<WarmPoolSlotStatus> = emptyList()
)

sealed interface BridgeOptionalResult<out T> {
    data class Success<T>(val data: T) : BridgeOptionalResult<T>
    data class Unsupported(val httpStatus: Int) : BridgeOptionalResult<Nothing>
}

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
    const val AGY_STARTING = "agy_starting"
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

@Immutable
@Serializable
data class PairingInfoResponse(
    @SerialName("server_name")
    @JsonNames("serverName")
    val serverName: String = "",
    @SerialName("url")
    val url: String = "",
    @SerialName("urls")
    val urls: List<String> = emptyList(),
    @SerialName("listen")
    val listen: String = "",
    @SerialName("local_listen")
    @JsonNames("localListen")
    val localListen: String = "",
    @SerialName("tailscale_ip")
    @JsonNames("tailscaleIp")
    val tailscaleIp: String = "",
    @SerialName("private_ip")
    @JsonNames("privateIp")
    val privateIp: String = ""
)

@Immutable
@Serializable
data class PairingRotateResponse(
    @SerialName("raw_token")
    @JsonNames("rawToken")
    val rawToken: String = "",
    @SerialName("sha256")
    val sha256: String = "",
    @SerialName("pairing_uri")
    @JsonNames("pairingUri")
    val pairingUri: String = "",
    @SerialName("url")
    val url: String = "",
    @SerialName("urls")
    val urls: List<String> = emptyList(),
    @SerialName("server_name")
    @JsonNames("serverName")
    val serverName: String = ""
)

@Serializable
data class CreateProjectRequest(
    @SerialName("path")
    val path: String,
    @SerialName("name")
    val name: String = "",
    @SerialName("id")
    val id: String = ""
)

@Immutable
@Serializable
data class CreateProjectResponse(
    @SerialName("project")
    val project: ProjectSummary
)

@Immutable
@Serializable
data class DeleteProjectResponse(
    @SerialName("deleted")
    val deleted: Boolean = true,
    @SerialName("id")
    val id: String = ""
)

/**
 * Classifies HTTP 404/405/501 responses caused by an older `agy-bridge` lacking a Wave 2/3 endpoint,
 * without masking genuine resource-not-found errors (`commit not found`, `project "..." not found`, etc.).
 */
fun BridgeApiException.isUnsupportedEndpoint(): Boolean {
    if (httpStatus == 405 || httpStatus == 501) return true
    if (httpStatus != 404) return false
    val msg = message.trim().lowercase()
    return !(
        msg.contains("commit not found") ||
            msg.contains("checkpoint not found") ||
            msg.contains("worktree not found") ||
            msg.contains("session not found") ||
            msg.contains("project not found") ||
            (msg.contains("project ") && msg.contains(" not found")) ||
            (msg.contains("session ") && msg.contains(" not found"))
        )
}
