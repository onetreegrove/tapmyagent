package com.tapmyagent.mobile

import androidx.annotation.Keep
import app.tauri.plugin.Channel
import app.tauri.plugin.Invoke

// Kotlin resolves the Class overload without making Tauri's private Jackson
// TypeReference overload a Java compile-time dependency of the app.
@Keep
class PickArgs {
    @JvmField var stream: Channel? = null
    @JvmField var slots: Int = 0
    @JvmField var budget: Int = 0

    companion object {
        @JvmStatic fun read(invoke: Invoke): PickArgs = invoke.parseArgs(PickArgs::class.java)
    }
}
