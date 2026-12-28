package com.tapmyagent.android.ui

import androidx.compose.runtime.staticCompositionLocalOf
import com.tapmyagent.android.domain.Engine

internal val LocalEngine = staticCompositionLocalOf { Engine.CODEX.capabilities }
