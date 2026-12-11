package com.agymobile.data.remote

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thread-safe, pure-JVM tracker normalizing `onAvailable` and `onCapabilitiesChanged`
 * observations so Android's initial `onAvailable(handle)` -> `onCapabilitiesChanged(handle, caps)`
 * callback pair does not trigger a spurious startup WebSocket reconnect.
 */
internal class NetworkStateTracker {
    private var lastHandle: Long? = null
    private var lastTransports: Set<String>? = null
    private var lastNetworkKey: String? = null

    @Synchronized
    fun onAvailable(networkHandle: Long): Boolean {
        if (lastHandle == networkHandle) {
            // Same active network re-reported without transport diff; keep richer key intact.
            return false
        }
        val isInitial = lastNetworkKey == null
        lastHandle = networkHandle
        lastTransports = null
        lastNetworkKey = normalizeKey(networkHandle, null)
        return !isInitial
    }

    @Synchronized
    fun onCapabilitiesChanged(networkHandle: Long, transports: Collection<String>): Boolean {
        val normalizedTransports = transports.asSequence()
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSortedSet()
        val newKey = normalizeKey(networkHandle, normalizedTransports)

        if (lastHandle == networkHandle && lastTransports == null) {
            // Enrich the immediately preceding onAvailable(networkHandle) without reconnecting again.
            lastTransports = normalizedTransports
            lastNetworkKey = newKey
            return false
        }

        val isInitial = lastNetworkKey == null
        val changed = newKey != lastNetworkKey
        lastHandle = networkHandle
        lastTransports = normalizedTransports
        lastNetworkKey = newKey
        return !isInitial && changed
    }

    @Synchronized
    fun onLost(networkHandle: Long): Boolean {
        val newKey = "lost:$networkHandle"
        val isInitial = lastNetworkKey == null
        val changed = newKey != lastNetworkKey
        lastHandle = null
        lastTransports = null
        lastNetworkKey = newKey
        return !isInitial && changed
    }

    @Synchronized
    fun currentKey(): String? = lastNetworkKey

    @Synchronized
    fun reset() {
        lastHandle = null
        lastTransports = null
        lastNetworkKey = null
    }

    companion object {
        fun normalizeKey(networkHandle: Long, transports: Collection<String>?): String {
            if (transports == null) return "net:$networkHandle"
            val suffix = transports.asSequence()
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .distinct()
                .sorted()
                .joinToString(",")
            return if (suffix.isEmpty()) "net:$networkHandle" else "net:$networkHandle:$suffix"
        }
    }
}

/**
 * Monitors Wi-Fi <-> 5G handoffs and Tailscale/WireGuard VPN interface transitions
 * using ConnectivityManager.NetworkCallback, triggering immediate WebSocket reconnects
 * bypassing exponential backoff (DESIGN_SPEC Section 7.3).
 */
class NetworkMonitor(
    context: Context,
    private val scope: CoroutineScope,
    private val onNetworkChanged: () -> Unit
) {
    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val registered = AtomicBoolean(false)
    private val stateLock = Any()
    private val tracker = NetworkStateTracker()
    private var debounceJob: Job? = null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (tracker.onAvailable(network.networkHandle)) {
                scheduleReconnect()
            }
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val transports = buildList {
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("vpn")
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("wifi")
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("cell")
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("eth")
            }
            if (tracker.onCapabilitiesChanged(network.networkHandle, transports)) {
                scheduleReconnect()
            }
        }

        override fun onLost(network: Network) {
            // When Wi-Fi drops and cellular takes over, trigger quick check after brief settle
            if (tracker.onLost(network.networkHandle)) {
                scheduleReconnect()
            }
        }
    }

    fun start() {
        if (!registered.compareAndSet(false, true)) return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        runCatching {
            connectivityManager.registerNetworkCallback(request, networkCallback)
        }.onFailure {
            synchronized(stateLock) {
                tracker.reset()
            }
            registered.set(false)
        }
    }

    fun stop() {
        if (!registered.compareAndSet(true, false)) return
        synchronized(stateLock) {
            debounceJob?.cancel()
            debounceJob = null
            tracker.reset()
        }
        runCatching {
            connectivityManager.unregisterNetworkCallback(networkCallback)
        }
    }

    private fun scheduleReconnect() {
        synchronized(stateLock) {
            if (!registered.get()) return
            debounceJob?.cancel()
            debounceJob = scope.launch {
                // Brief 250ms coalesce avoids storming sockets when Wi-Fi + VPN both flip simultaneously
                delay(250L)
                if (registered.get()) {
                    onNetworkChanged()
                }
            }
        }
    }
}
