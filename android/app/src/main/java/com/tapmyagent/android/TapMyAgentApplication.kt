package com.tapmyagent.android

import android.app.Application

class TapMyAgentApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        PreviewCrash.install(this)
    }

    val container: AppContainer by lazy(LazyThreadSafetyMode.NONE) { AppContainer(this) }
}

