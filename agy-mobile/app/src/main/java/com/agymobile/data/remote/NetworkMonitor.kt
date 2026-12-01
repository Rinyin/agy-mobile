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
    private var debounceJob: Job? = null
    private var lastNetworkKey: String? = null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            triggerReconnectIfChanged("avail:${network.networkHandle}")
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val hasVpn = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            val hasWifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            val hasCell = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            val key = "cap:${network.networkHandle}:vpn=$hasVpn:wifi=$hasWifi:cell=$hasCell"
            triggerReconnectIfChanged(key)
        }

        override fun onLost(network: Network) {
            // When Wi-Fi drops and cellular takes over, trigger quick check after brief settle
            triggerReconnectIfChanged("lost:${network.networkHandle}")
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
            registered.set(false)
        }
    }

    fun stop() {
        if (!registered.compareAndSet(true, false)) return
        debounceJob?.cancel()
        debounceJob = null
        runCatching {
            connectivityManager.unregisterNetworkCallback(networkCallback)
        }
    }

    private fun triggerReconnectIfChanged(newKey: String) {
        if (newKey == lastNetworkKey) return
        val isInitialObservation = lastNetworkKey == null
        lastNetworkKey = newKey
        if (isInitialObservation) return

        debounceJob?.cancel()
        debounceJob = scope.launch {
            // Brief 250ms coalesce avoids storming sockets when Wi-Fi + VPN both flip simultaneously
            delay(250L)
            onNetworkChanged()
        }
    }
}
