package com.agymobile

import android.app.Application
import com.agymobile.data.remote.BridgeRestClient
import com.agymobile.data.repository.AgyRepository
import com.agymobile.data.repository.AgyRepositoryContract
import com.agymobile.service.NotificationHelper
import okhttp3.OkHttpClient
import java.net.Proxy

/**
 * Application entry point holding the lightweight manual DI graph.
 */
class AgyMobileApplication : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.ensureChannels(this)
        container = AppContainer(this)
    }
}

/**
 * Manual DI container wired to a direct-connect (Proxy.NO_PROXY) OkHttpClient so
 * Android Wi-Fi / system HTTP proxies never intercept LAN or Tailscale remote control.
 */
class AppContainer(application: Application) {
    val directHttpClient: OkHttpClient = BridgeRestClient.defaultHttpClient()
        .newBuilder()
        .proxy(Proxy.NO_PROXY)
        .build()

    val repository: AgyRepositoryContract = AgyRepository.create(
        application = application,
        baseHttpClient = directHttpClient
    )
}
