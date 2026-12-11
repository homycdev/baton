package com.homycdev.baton

import android.app.Application
import com.homycdev.baton.system.SystemIntegration

// CONTRACT STUB (owner: data). Keep `container`; build DefaultAppContainer and call SystemIntegration.start.
class BatonApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = DefaultAppContainer(this)
        SystemIntegration.start(this, container)
    }
}
