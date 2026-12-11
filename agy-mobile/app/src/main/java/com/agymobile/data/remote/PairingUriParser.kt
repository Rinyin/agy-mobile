package com.agymobile.data.remote

import com.agymobile.model.PairingPayload
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Pure-JVM safe parser for AgyBridge pairing URIs:
 * agybridge://v1/pair?name=ubuntu-dev-01&url=http%3A%2F%2F100.64.0.10%3A8787&token=<raw-token>
 */
object PairingUriParser {

    fun parse(rawUri: String): Result<PairingPayload> = runCatching {
        val trimmed = rawUri.trim()
        require(trimmed.isNotEmpty()) { "配对 URI 不能为空" }

        val uri = try {
            URI(trimmed)
        } catch (e: Exception) {
            throw IllegalArgumentException("无效的配对 URI 格式：${e.message}", e)
        }

        require(uri.scheme?.equals("agybridge", ignoreCase = true) == true) {
            "不支持的配对协议：${uri.scheme ?: "无"}（期望 agybridge://）"
        }
        require(uri.host?.equals("v1", ignoreCase = true) == true) {
            "不支持的配对版本：${uri.host ?: "无"}（期望 v1）"
        }
        val normalizedPath = uri.path?.trimEnd('/') ?: ""
        require(normalizedPath == "/pair") {
            "无效的配对路径：${uri.path ?: "无"}（期望 /pair）"
        }

        val params = parseQueryParams(uri.rawQuery.orEmpty())
        val rawUrl = params["url"]?.trim().orEmpty()
        val token = params["token"]?.trim().orEmpty()
        require(rawUrl.isNotEmpty()) { "配对 URI 缺少服务器地址参数 url" }
        require(token.isNotEmpty()) { "配对 URI 缺少认证令牌参数 token" }

        val normalizedUrl = normalizeBaseUrl(rawUrl).getOrThrow()
        val targetHost = URI(normalizedUrl).host ?: normalizedUrl
        val serverName = params["name"]?.trim().orEmpty().ifBlank { targetHost }

        PairingPayload(
            name = serverName,
            baseUrl = normalizedUrl,
            token = token,
            rawUri = trimmed
        )
    }

    fun normalizeBaseUrl(rawUrl: String): Result<String> = runCatching {
        val trimmed = rawUrl.trim()
        require(trimmed.isNotEmpty()) { "服务器地址不能为空" }

        val withScheme = if (trimmed.contains("://")) trimmed else "http://$trimmed"
        val uri = try {
            URI(withScheme)
        } catch (e: Exception) {
            throw IllegalArgumentException("无效的服务器 URL：${e.message}", e)
        }

        val scheme = uri.scheme?.lowercase()
        require(scheme == "http" || scheme == "https") {
            "仅支持 http 或 https 协议，当前为：$scheme"
        }
        require(!uri.host.isNullOrBlank()) {
            "服务器 URL 缺少有效主机名或 IP"
        }
        require(uri.userInfo == null) {
            "服务器 URL 不允许内嵌用户名/密码"
        }
        if (uri.port != -1) {
            require(uri.port in 1..65535) { "无效的端口号：${uri.port}" }
        }

        val cleanPath = uri.rawPath.orEmpty().trimEnd('/')
        val portSuffix = if (uri.port != -1) ":${uri.port}" else ""
        val hostPart = if (uri.host.contains(':') && !uri.host.startsWith('[')) {
            "[${uri.host}]"
        } else {
            uri.host
        }
        "$scheme://$hostPart$portSuffix$cleanPath"
    }

    private val ipv6UlaOrLinkLocalRegex =
        Regex("""^(?:(?:fc|fd)[0-9a-f]{2}|fe[89ab][0-9a-f]):[0-9a-f:.]+$""")

    /**
     * Checks whether the target host belongs to a private mesh / LAN / loopback range
     * (Tailscale 100.64.0.0/10, RFC1918, loopback, .ts.net, or IPv6 ULA/link-local/loopback).
     */
    fun isPrivateOrMeshHost(host: String): Boolean {
        val h = host.trim().lowercase().removeSurrounding("[", "]")
        if (h == "localhost" || h == "::1" || h.endsWith(".ts.net") || h.endsWith(".local")) {
            return true
        }
        if (isPrivateOrLinkLocalIpv6(h)) {
            return true
        }
        val parts = h.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val a = octets[0]
        val b = octets[1]
        return when {
            a == 10 -> true // 10.0.0.0/8
            a == 127 -> true // 127.0.0.0/8
            a == 172 && b in 16..31 -> true // 172.16.0.0/12
            a == 192 && b == 168 -> true // 192.168.0.0/16
            a == 100 && b in 64..127 -> true // 100.64.0.0/10 (Tailscale CGNAT)
            else -> false
        }
    }

    /**
     * Returns true when [rawUrl] normalizes to a cleartext `http://` endpoint targeting a
     * non-private / non-mesh host so UI can warn and require explicit confirmation.
     */
    fun isInsecurePublicHttpUrl(rawUrl: String): Boolean {
        val normalized = normalizeBaseUrl(rawUrl).getOrNull() ?: return false
        val uri = runCatching { URI(normalized) }.getOrNull() ?: return false
        if (!uri.scheme.equals("http", ignoreCase = true)) return false
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return false
        return !isPrivateOrMeshHost(host)
    }

    private fun isPrivateOrLinkLocalIpv6(raw: String): Boolean {
        if (!raw.contains(':')) return false
        val addr = raw.substringBefore('%')
        if (addr == "::1") return true
        if (addr.contains(":::")) return false
        if (addr.indexOf("::") != addr.lastIndexOf("::")) return false
        return ipv6UlaOrLinkLocalRegex.matches(addr)
    }

    private fun parseQueryParams(rawQuery: String): Map<String, String> {
        if (rawQuery.isBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val idx = pair.indexOf('=')
            val rawKey = if (idx >= 0) pair.substring(0, idx) else pair
            val rawVal = if (idx >= 0) pair.substring(idx + 1) else ""
            val key = decodeQueryComponent(rawKey)
            val value = decodeQueryComponent(rawVal)
            if (key.isNotEmpty()) {
                map[key] = value
            }
        }
        return map
    }

    private fun decodeQueryComponent(input: String): String =
        URLDecoder.decode(input, StandardCharsets.UTF_8.name())
}
