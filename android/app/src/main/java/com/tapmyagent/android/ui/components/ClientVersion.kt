package com.tapmyagent.android.ui.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.tapmyagent.android.BuildConfig

internal const val ClientVersion = "v${BuildConfig.VERSION_NAME}"

@Composable
internal fun ClientVersionLabel(modifier: Modifier = Modifier) {
    Text(
        text = ClientVersion,
        modifier = modifier,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
