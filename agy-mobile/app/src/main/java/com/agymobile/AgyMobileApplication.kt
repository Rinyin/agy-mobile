package com.agymobile

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.agymobile.data.local.ComposerDraftStore
import com.agymobile.data.local.PromptSnippetStore
import com.agymobile.data.local.SharedPrefsComposerDraftStore
import com.agymobile.data.local.SharedPrefsPromptSnippetStore
import com.agymobile.data.remote.BridgeRestClient
import com.agymobile.data.repository.AgyRepository
import com.agymobile.data.repository.AgyRepositoryContract
import com.agymobile.service.NotificationHelper
import okhttp3.OkHttpClient
import java.net.Proxy

/**
 * Application entry point holding the lightweight manual DI graph.
 */
class AgyMobileApplication : Application(), ImageLoaderFactory {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.ensureChannels(this)
        container = AppContainer(this)
    }

    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .okHttpClient { container.directHttpClient }
        .build()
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

    val composerDraftStore: ComposerDraftStore = SharedPrefsComposerDraftStore.create(application)

    val promptSnippetStore: PromptSnippetStore = SharedPrefsPromptSnippetStore.create(application)
}
