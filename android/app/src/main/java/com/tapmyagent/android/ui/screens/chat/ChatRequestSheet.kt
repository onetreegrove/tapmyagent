@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.tapmyagent.android.ui.screens.chat

import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import com.tapmyagent.android.domain.ConversationState
import com.tapmyagent.android.domain.PendingServerRequest

@Composable
internal fun ChatRequestSheet(
    conversation: ConversationState,
    request: PendingServerRequest,
    viewModel: ChatViewModel,
    onSelect: (String?) -> Unit,
    onOpenRemoteFile: (RemoteFileTarget) -> Unit,
    showLinkError: (String) -> Unit,
) {
    val pendingRequests = conversation.pendingRequests
    val requestIndex = pendingRequests.indexOfFirst { it.requestKey == request.requestKey }.coerceAtLeast(0)
    ModalBottomSheet(
        onDismissRequest = { onSelect(null) },
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.9f)
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "待处理 ${requestIndex + 1}/${pendingRequests.size}",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                )
                IconButton(
                    onClick = { onSelect(pendingRequests[requestIndex - 1].requestKey) },
                    enabled = requestIndex > 0,
                ) {
                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, contentDescription = "上一项")
                }
                IconButton(
                    onClick = { onSelect(pendingRequests[requestIndex + 1].requestKey) },
                    enabled = requestIndex < pendingRequests.lastIndex,
                ) {
                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = "下一项")
                }
            }
            Box(
                Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
            ) {
                Column {
                    PendingRequestCard(
                        request = request,
                        cwd = conversation.cwd,
                        onOpenRemoteFile = onOpenRemoteFile,
                        onLinkError = showLinkError,
                        onApproval = viewModel::respondToApproval,
                        onQuestions = viewModel::respondToQuestions,
                        onMcp = viewModel::respondToMcpElicitation,
                        onPermissions = viewModel::respondToPermissions,
                    )
                    Spacer(Modifier.height(16.dp))
                }
            }
        }
    }
}
