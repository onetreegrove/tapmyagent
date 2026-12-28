package com.tapmyagent.android.ui

import androidx.compose.runtime.staticCompositionLocalOf
import com.tapmyagent.android.domain.EngineCapabilities

internal val LocalEngine = staticCompositionLocalOf { EngineCapabilities() }
