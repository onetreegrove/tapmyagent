@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.tapmyagent.android.ui.screens.servers

import com.tapmyagent.android.BuildConfig

import com.tapmyagent.android.ui.screens.proxies.SshHostKeyDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tapmyagent.android.R
import com.tapmyagent.android.domain.typeLabel
import com.tapmyagent.android.ui.components.NoticeHostState
import com.tapmyagent.android.ui.components.NoticeScaffold

@Composable
fun ServerEditorScreen(
    viewModel: ServerEditorViewModel,
    noticeState: NoticeHostState,
    onBack: () -> Unit,
    onManageProxies: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    state.pendingHostKey?.let { pending ->
        SshHostKeyDialog(pending, viewModel::dismissHostKey, viewModel::confirmHostKey)
    }
    var showToken by rememberSaveable { mutableStateOf(false) }
    var proxyMenuExpanded by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(viewModel) {
        viewModel.savedEvents.collect { onBack() }
    }
    LaunchedEffect(viewModel) {
        viewModel.testSucceededEvents.collect {
            noticeState.showMessage("服务器连接成功")
        }
    }
    LaunchedEffect(state.errorMessage) {
        state.errorMessage?.let { error ->
            noticeState.showError(error)
            viewModel.clearError()
        }
    }

    NoticeScaffold(
        noticeState = noticeState,
        topBar = {
            TopAppBar(
                title = { Text(if (state.isEditing) "编辑服务器" else "添加服务器") },
                navigationIcon = {
                    IconButton(onClick = onBack, enabled = !state.isBusy) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
    ) { padding ->
        if (state.isLoading) {
            Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text("服务类型")
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    com.tapmyagent.android.domain.Engine.entries.forEach { engine ->
                        androidx.compose.material3.FilterChip(
                            selected = state.engine == engine,
                            enabled = !state.isBusy && !state.isEditing,
                            onClick = { viewModel.selectEngine(engine) },
                            label = { Text(if (!state.isEditing && engine == com.tapmyagent.android.domain.Engine.AGY) "Mac 双引擎" else engine.label) },
                        )
                    }
                }
                if (state.isPairing) {
                    Text("在 Mac 的 SSH 终端运行 tapmyagent pair，粘贴 5 分钟内有效的一次性配对码。配对后可在侧边栏切换 Codex 和 AGY 桌面。只读配对仅添加 AGY。")
                } else if (state.isPaired) {
                    Text("已配对。删除本地入口不会撤销 Mac 端凭证，设备丢失时请在 Mac 上撤销。")
                }
                OutlinedTextField(
                    value = state.name,
                    onValueChange = viewModel::updateName,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("名称") },
                    placeholder = { Text("Office Server") },
                    singleLine = true,
                    enabled = state.isReady && !state.isBusy,
                )
                OutlinedTextField(
                    value = state.endpoint,
                    onValueChange = viewModel::updateEndpoint,
                    readOnly = state.isPaired,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("WebSocket URL") },
                    placeholder = { Text(BuildConfig.MAC_ENDPOINT) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    singleLine = true,
                    enabled = state.isReady && !state.isBusy,
                )
                if (!state.isPairing && !state.isPaired) OutlinedTextField(
                    value = stringResource(R.string.server_auth_capability_token),
                    onValueChange = {},
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("认证方式") },
                    readOnly = true,
                    enabled = state.isReady && !state.isBusy,
                )
                if (!state.isPaired) OutlinedTextField(
                    value = state.token,
                    onValueChange = viewModel::updateToken,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(if (state.isPairing) "一次性配对码" else stringResource(R.string.server_auth_capability_token)) },
                    visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    singleLine = true,
                    enabled = state.isReady && !state.isBusy,
                    trailingIcon = {
                        IconButton(onClick = { showToken = !showToken }) {
                            Icon(
                                if (showToken) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = stringResource(
                                    if (showToken) R.string.server_auth_hide_capability_token
                                    else R.string.server_auth_show_capability_token,
                                ),
                            )
                        }
                    },
                )
                Text(
                    stringResource(R.string.server_auth_capability_token_storage),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!state.isPairing && !state.isPaired) ExposedDropdownMenuBox(
                    expanded = proxyMenuExpanded,
                    onExpandedChange = { if (!state.isBusy) proxyMenuExpanded = it },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    val selectedProxy = state.proxies.singleOrNull { it.id == state.proxyId }
                    OutlinedTextField(
                        value = selectedProxy?.name ?: "直连",
                        onValueChange = {},
                        modifier = Modifier
                            .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                            .fillMaxWidth(),
                        label = { Text("代理") },
                        readOnly = true,
                        enabled = state.isReady && !state.isBusy,
                    )
                    ExposedDropdownMenu(
                        expanded = proxyMenuExpanded,
                        onDismissRequest = { proxyMenuExpanded = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text("直连") },
                            onClick = {
                                viewModel.updateProxy(null)
                                proxyMenuExpanded = false
                            },
                        )
                        state.proxies.forEach { proxy ->
                            DropdownMenuItem(
                                text = { Text("${proxy.name} · ${proxy.configuration.typeLabel()}") },
                                onClick = {
                                    viewModel.updateProxy(proxy.id)
                                    proxyMenuExpanded = false
                                },
                            )
                        }
                    }
                }
                if (!state.isPairing && !state.isPaired) OutlinedButton(
                    onClick = onManageProxies,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !state.isBusy,
                ) {
                    Text("管理代理")
                }
                if (state.endpoint.isBlank() || state.endpoint.trim().endsWith(":8391")) {
                    Text(
                        "接管 Mac 上的会话时，请使用 wss:// 共享地址和对应令牌，并确保桌面端也连接了同一个服务。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (state.endpoint.startsWith("ws://")) {
                    Text(
                        "ws:// 不提供端到端传输加密，仅应连接可信网络；HTTP/SOCKS 代理能够读取通信内容",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (!state.isPairing) OutlinedButton(
                    onClick = viewModel::testConnection,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = state.canTest,
                ) {
                    if (state.isTesting) {
                        Row {
                            CircularProgressIndicator(
                                Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(10.dp))
                            Text("正在测试连接")
                        }
                    } else {
                        Text("测试连接")
                    }
                }
                Button(
                    onClick = viewModel::save,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = state.canSave,
                ) {
                    if (state.isSaving) {
                        Row {
                            CircularProgressIndicator(
                                Modifier.size(20.dp),
                                color = MaterialTheme.colorScheme.onPrimary,
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(10.dp))
                            Text("正在保存")
                        }
                    } else {
                        Text(if (state.isPairing) "配对并保存" else if (state.isEditing) "更新" else "保存")
                    }
                }
            }
        }
    }
}
