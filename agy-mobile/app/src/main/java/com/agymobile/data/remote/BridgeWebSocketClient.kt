package com.agymobile.data.remote

import com.agymobile.model.AgyJson
import com.agymobile.model.ConnectionState
import com.agymobile.model.EventEnvelope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Exponential backoff policy strictly following DESIGN_SPEC Section 7.3:
 * 1s -> 2s -> 4s -> 8s -> 30s (capped at 30s).
 */
class ExponentialBackoffPolicy(
    private val scheduleMs: List<Long> = DEFAULT_SCHEDULE_MS
) {
    private val attemptCounter = AtomicInteger(0)

    fun nextDelayMs(): Long {
        val idx = attemptCounter.getAndIncrement()
        return scheduleMs[idx.coerceAtMost(scheduleMs.lastIndex)]
    }

    fun peekDelayMs(attemptIndex: Int): Long {
        val safeIdx = attemptIndex.coerceAtLeast(0).coerceAtMost(scheduleMs.lastIndex)
        return scheduleMs[safeIdx]
    }

    fun reset() {
        attemptCounter.set(0)
    }

    fun currentAttempt(): Int = attemptCounter.get()

    companion object {
        val DEFAULT_SCHEDULE_MS = listOf(1_000L, 2_000L, 4_000L, 8_000L, 30_000L)
    }
}

/**
 * Persistent OkHttp WebSocket client for `/api/v1/ws?after_seq=<last_acked_seq>` with:
 * - Ping/Pong heartbeat (20s interval)
 * - Exponential backoff reconnect (1s -> 2s -> 4s -> 8s -> 30s)
 * - Immediate reconnect hook (`reconnectNow()`) bypassing backoff (used by NetworkMonitor)
 */
class BridgeWebSocketClient(
    private val serverId: String,
    private val baseUrl: String,
    private val tokenProvider: () -> String?,
    private val lastAckedSeqProvider: suspend () -> Long,
    private val scope: CoroutineScope,
    baseHttpClient: OkHttpClient = BridgeRestClient.defaultHttpClient(),
    private val backoff: ExponentialBackoffPolicy = ExponentialBackoffPolicy(),
    pingIntervalSeconds: Long = 20L
) {
    internal val wsClient: OkHttpClient = baseHttpClient.newBuilder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // Required for long-lived WebSocket streams
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(pingIntervalSeconds, TimeUnit.SECONDS)
        .build()

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _events = MutableSharedFlow<EventEnvelope>(extraBufferCapacity = 256)
    val events: SharedFlow<EventEnvelope> = _events.asSharedFlow()

    private val started = AtomicBoolean(false)
    private val generation = AtomicInteger(0)

    @Volatile
    private var activeSocket: WebSocket? = null

    @Volatile
    private var reconnectJob: Job? = null

    fun start() {
        if (started.compareAndSet(false, true)) {
            connectInternal(immediate = true)
        }
    }

    /**
     * Immediately bypasses backoff waiting and establishes a fresh WebSocket connection
     * carrying the latest durable `after_seq`. Called on Wi-Fi <-> 5G / Tailscale VPN changes.
     */
    fun reconnectNow() {
        started.set(true)
        backoff.reset()
        reconnectJob?.cancel()
        reconnectJob = null
        closeSocketQuietly()
        connectInternal(immediate = true)
    }

    fun stop() {
        started.set(false)
        generation.incrementAndGet()
        reconnectJob?.cancel()
        reconnectJob = null
        closeSocketQuietly()
        _connectionState.value = ConnectionState.DISCONNECTED
    }

    private fun connectInternal(immediate: Boolean) {
        if (!started.get()) return
        val currentGen = generation.incrementAndGet()
        reconnectJob?.cancel()

        reconnectJob = scope.launch {
            if (!immediate) {
                val delayMs = backoff.nextDelayMs()
                _connectionState.value = ConnectionState.RECONNECTING
                delay(delayMs)
            }
            if (!isActive || !started.get() || generation.get() != currentGen) return@launch

            val token = tokenProvider()
            if (token.isNullOrBlank()) {
                _connectionState.value = ConnectionState.AUTH_ERROR
                return@launch
            }

            val afterSeq = runCatching { lastAckedSeqProvider() }.getOrDefault(0L)
            val request = buildWebSocketRequest(baseUrl = baseUrl, token = token, afterSeq = afterSeq)

            _connectionState.value = if (backoff.currentAttempt() == 0) {
                ConnectionState.CONNECTING
            } else {
                ConnectionState.RECONNECTING
            }

            closeSocketQuietly()
            activeSocket = wsClient.newWebSocket(request, createListener(currentGen))
        }
    }

    private fun createListener(socketGen: Int): WebSocketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (generation.get() != socketGen) {
                webSocket.close(1000, "superseded")
                return
            }
            backoff.reset()
            _connectionState.value = ConnectionState.CONNECTED
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (generation.get() != socketGen) return
            val envelope = runCatching {
                AgyJson.decodeFromString(EventEnvelope.serializer(), text)
            }.getOrNull() ?: return
            _events.tryEmit(envelope)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (generation.get() != socketGen) return
            if (started.get()) {
                connectInternal(immediate = false)
            } else {
                _connectionState.value = ConnectionState.DISCONNECTED
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (generation.get() != socketGen) return
            val statusCode = response?.code
            if (statusCode == 401 || statusCode == 403) {
                _connectionState.value = ConnectionState.AUTH_ERROR
                return
            }
            if (started.get()) {
                connectInternal(immediate = false)
            } else {
                _connectionState.value = ConnectionState.UNREACHABLE
            }
        }
    }

    private fun closeSocketQuietly() {
        val socket = activeSocket
        activeSocket = null
        runCatching { socket?.close(1000, "reconnect") }
    }

    companion object {
        /**
         * Builds the WebSocket upgrade request pointing at `/api/v1/ws?after_seq=<afterSeq>`
         * with Bearer authorization header.
         */
        fun buildWebSocketRequest(baseUrl: String, token: String, afterSeq: Long): Request {
            val httpUrl = baseUrl.trimEnd('/').toHttpUrl().newBuilder()
                .addPathSegment("api")
                .addPathSegment("v1")
                .addPathSegment("ws")
                .addQueryParameter("after_seq", afterSeq.coerceAtLeast(0L).toString())
                .build()
            return Request.Builder()
                .url(httpUrl)
                .header("Authorization", "Bearer $token")
                .build()
        }
    }
}
