package com.agymobile

import android.app.Application
import com.agymobile.data.repository.AgyRepositoryContract
import com.agymobile.service.NotificationHelper

/**
 * Application entry point holding the lightweight manual DI graph.
 * Full Room/Keystore/REST/WS repository wiring is completed in Stage B.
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
 * Placeholder AppContainer contract wired to the real AgyRepository in Stage B.
 */
class AppContainer(application: Application) {
    val repository: AgyRepositoryContract = com.agymobile.data.repository.AgyRepository.create(application)
}
