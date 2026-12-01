package com.agymobile

import com.agymobile.data.remote.BridgeRestClient
import com.agymobile.data.remote.BridgeWebSocketClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Proxy

class LanDirectConnectTest {

    @Test
    fun `defaultHttpClient and BridgeRestClient enforce Proxy_NO_PROXY for LAN direct connect`() {
        val defaultClient = BridgeRestClient.defaultHttpClient()
        assertEquals(Proxy.NO_PROXY, defaultClient.proxy)

        // Even if someone passes a client pointing to a dead HTTP proxy, BridgeRestClient must override to Proxy.NO_PROXY.
        val proxiedBase = OkHttpClient.Builder()
            .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 1)))
            .build()
        val restClient = BridgeRestClient(baseClient = proxiedBase)

        assertEquals(Proxy.NO_PROXY, restClient.directBaseClient.proxy)
        assertEquals(Proxy.NO_PROXY, restClient.client.proxy)
        assertEquals(Proxy.NO_PROXY, restClient.uploadClient.proxy)
        assertEquals(Proxy.NO_PROXY, restClient.ecosystemClient.proxy)
    }

    @Test
    fun `BridgeWebSocketClient enforces Proxy_NO_PROXY even with proxied base client`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val proxiedBase = OkHttpClient.Builder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 1)))
                .build()
            val wsClient = BridgeWebSocketClient(
                serverId = "lan-win-pc",
                baseUrl = "http://192.168.1.50:8787",
                tokenProvider = { "agyb_tok" },
                lastAckedSeqProvider = { 0L },
                scope = scope,
                baseHttpClient = proxiedBase
            )
            assertEquals(Proxy.NO_PROXY, wsClient.wsClient.proxy)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `BridgeRestClient bypasses broken HTTP proxy and reaches local server directly`() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"server_name":"win-lan","bridge_version":"1.0.0","agy_version":"1.5.21","auth_status":"authenticated","agy_ready":true,"latest_seq":1,"active_task_count":0,"pending_permission_count":0}""")
            )
            val proxiedBase = OkHttpClient.Builder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 1)))
                .build()
            val restClient = BridgeRestClient(baseClient = proxiedBase)
            val info = restClient.getInfo(server.url("/").toString(), "agyb_direct_test")
            assertEquals("win-lan", info.name)
        } finally {
            server.shutdown()
        }
    }
}
