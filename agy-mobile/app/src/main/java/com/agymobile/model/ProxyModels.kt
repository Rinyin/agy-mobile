@file:OptIn(ExperimentalSerializationApi::class)

package com.agymobile.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

/**
 * Supported proxy modes on `agy-bridge`.
 */
object ProxyMode {
    const val SYSTEM = "system"
    const val ENV = "env"
    const val MANUAL = "manual"
    const val DIRECT = "direct"
}

/**
 * Optional nested effective proxy breakdown if returned under `"effective"` by bridge.
 */
@Immutable
@Serializable
data class ProxyEffectiveSnapshot(
    @SerialName("enabled")
    @JsonNames("active")
    val enabled: Boolean = false,
    @SerialName("source")
    val source: String = "",
    @SerialName("http_proxy")
    @JsonNames("httpProxy", "resolved_http")
    val httpProxy: String = "",
    @SerialName("https_proxy")
    @JsonNames("httpsProxy", "resolved_https")
    val httpsProxy: String = "",
    @SerialName("all_proxy")
    @JsonNames("allProxy")
    val allProxy: String = "",
    @SerialName("no_proxy")
    @JsonNames("noProxy", "resolved_no_proxy")
    val noProxy: String = "",
    @SerialName("auto_config_url")
    @JsonNames("autoConfigUrl", "pac_url")
    val autoConfigUrl: String = ""
)

/**
 * Remote `agy-bridge` proxy configuration & effective runtime status returned by:
 * - `GET /api/v1/info` (`proxy` field)
 * - `GET /api/v1/system/proxy`
 * - `PUT /api/v1/system/proxy`
 * - `POST /api/v1/system/proxy/reload`
 * - WebSocket `proxy.updated` event
 */
@Immutable
@Serializable
data class ProxyStatus(
    @SerialName("mode")
    val mode: String = "",
    @SerialName("source")
    val source: String = "",
    @SerialName("enabled")
    @JsonNames("active", "proxy_enabled")
    val enabled: Boolean = false,
    @SerialName("effective_url")
    @JsonNames("effectiveUrl", "proxy_url", "proxyUrl", "server")
    val effectiveUrl: String = "",
    @SerialName("http_proxy")
    @JsonNames("httpProxy", "effective_http_proxy", "resolved_http")
    val httpProxy: String = "",
    @SerialName("https_proxy")
    @JsonNames("httpsProxy", "effective_https_proxy", "resolved_https")
    val httpsProxy: String = "",
    @SerialName("all_proxy")
    @JsonNames("allProxy", "effective_all_proxy")
    val allProxy: String = "",
    @SerialName("no_proxy")
    @JsonNames("noProxy", "effective_no_proxy", "resolved_no_proxy")
    val noProxy: String = "",
    @SerialName("manual_url")
    @JsonNames("manualUrl")
    val manualUrl: String = "",
    @SerialName("manual_no_proxy")
    @JsonNames("manualNoProxy")
    val manualNoProxy: String = "",
    @SerialName("auto_config_url")
    @JsonNames("autoConfigUrl", "pac_url")
    val autoConfigUrl: String = "",
    @SerialName("reload_pending")
    @JsonNames("reloadPending", "pending_reload")
    val reloadPending: Boolean = false,
    @SerialName("active_turns")
    @JsonNames("activeTurns")
    val activeTurns: Int = 0,
    @SerialName("error")
    @JsonNames("last_error", "lastError")
    val error: String = "",
    @SerialName("updated_at")
    @JsonNames("updatedAt")
    val updatedAt: String = "",
    @SerialName("effective")
    val effective: ProxyEffectiveSnapshot? = null,
    @SerialName("manual_has_credentials")
    @JsonNames("manualHasCredentials")
    val manualHasCredentials: Boolean = false
) {
    val normalizedMode: String
        get() = when (mode.trim().lowercase()) {
            ProxyMode.SYSTEM, "auto" -> ProxyMode.SYSTEM
            ProxyMode.ENV, "environment" -> ProxyMode.ENV
            ProxyMode.MANUAL -> ProxyMode.MANUAL
            ProxyMode.DIRECT, "none", "off" -> ProxyMode.DIRECT
            else -> mode.trim().lowercase().ifBlank { ProxyMode.SYSTEM }
        }

    val effectiveSource: String
        get() = source.ifBlank { effective?.source.orEmpty() }

    val effectiveNoProxy: String
        get() = noProxy.ifBlank {
            effective?.noProxy.orEmpty().ifBlank {
                if (normalizedMode == ProxyMode.MANUAL) manualNoProxy else ""
            }
        }

    val effectiveAutoConfigUrl: String
        get() = autoConfigUrl.ifBlank { effective?.autoConfigUrl.orEmpty() }

    val displayProxyUrl: String
        get() = effectiveUrl.ifBlank {
            httpsProxy.ifBlank {
                httpProxy.ifBlank {
                    allProxy.ifBlank {
                        effective?.httpsProxy.orEmpty().ifBlank {
                            effective?.httpProxy.orEmpty().ifBlank {
                                effective?.allProxy.orEmpty().ifBlank {
                                    if (normalizedMode == ProxyMode.MANUAL) manualUrl else ""
                                }
                            }
                        }
                    }
                }
            }
        }

    val isUsingProxy: Boolean
        get() = normalizedMode != ProxyMode.DIRECT &&
            (enabled || effective?.enabled == true || displayProxyUrl.isNotBlank())

    companion object {
        /**
         * Decodes [ProxyStatus] from either a flat object or an envelope wrapping `"proxy"` / `"status"`.
         */
        fun decodeFlexible(rawJson: String): ProxyStatus {
            val trimmed = rawJson.trim()
            if (trimmed.isEmpty()) return ProxyStatus()
            val elem = AgyJson.decodeFromString(JsonObject.serializer(), trimmed)
            return decodeFromJsonObject(elem) ?: ProxyStatus()
        }

        fun decodeFromJsonObject(obj: JsonObject): ProxyStatus? {
            val nested = (obj["proxy"] as? JsonObject) ?: (obj["status"] as? JsonObject)
            val primary = nested ?: obj
            return runCatching {
                val parsed = AgyJson.decodeFromJsonElement<ProxyStatus>(primary)
                if (nested != null) {
                    val outerFallback = runCatching {
                        AgyJson.decodeFromJsonElement<ProxyStatus>(obj)
                    }.getOrNull()
                    parsed.copy(
                        reloadPending = parsed.reloadPending || (outerFallback?.reloadPending == true),
                        activeTurns = if (parsed.activeTurns > 0) parsed.activeTurns else (outerFallback?.activeTurns ?: 0),
                        error = parsed.error.ifBlank { outerFallback?.error.orEmpty() }
                    )
                } else {
                    parsed
                }
            }.getOrNull()
        }
    }
}

@Serializable
data class UpdateProxyRequest(
    @SerialName("mode")
    val mode: String,
    @SerialName("manual_url")
    val manualUrl: String? = null,
    @SerialName("manual_no_proxy")
    val manualNoProxy: String? = null,
    @SerialName("apply_now")
    val applyNow: Boolean = true
)

@Serializable
data class ReloadProxyRequest(
    @SerialName("force")
    val force: Boolean = false
)
