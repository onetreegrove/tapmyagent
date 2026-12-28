package com.tapmyagent.android

import android.app.Application

class TapMyAgentApplication : Application() {
    val container: AppContainer by lazy(LazyThreadSafetyMode.NONE) { AppContainer(this) }
}

