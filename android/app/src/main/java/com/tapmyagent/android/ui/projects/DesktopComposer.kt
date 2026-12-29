package com.tapmyagent.android.ui.projects

import androidx.compose.ui.text.input.TextFieldValue
import com.tapmyagent.android.domain.EngineCapabilities
import com.tapmyagent.android.ui.screens.chat.activeComposerToken

internal fun desktopToken(value: TextFieldValue, caps: EngineCapabilities) =
    activeComposerToken(value.text, value.selection.start)?.takeIf {
        value.selection.collapsed && it.query.length <= 128 && when (it.trigger) {
            '@' -> caps.pathSuggestions
            '/' -> caps.slashSkills && it.start == 0 && '/' !in it.query
            else -> false
        }
    }
