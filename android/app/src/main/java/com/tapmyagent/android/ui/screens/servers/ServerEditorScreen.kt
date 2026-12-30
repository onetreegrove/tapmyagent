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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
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
import com.tapmyagent.android.ui.components.ClientVersion
import com.tapmyagent.android.ui.components.ClientVersionLabel
import com.tapmyagent.android.ui.components.NoticeHostState
import com.tapmyagent.android.ui.components.NoticeScaffold

@Composable
fun ServerEditorScreen(
    viewModel: ServerEditorViewModel,
    noticeState: NoticeHostState,
    onBack: () -> Unit,
    onSaved: () -> Unit,
    onManageProxies: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    state.pendingCertificate?.let { pin ->
        AlertDialog(
            onDismissRequest = viewModel::dismissCertificate,
            title = { Text("核对 Mac 网关证书") },
            text = {
                Text("${state.endpoint} 使用自签名证书。请逐组核对 Mac 上显示的 SHA-256 指纹。\n\n" +
                    pin.split(":").chunked(8).joinToString("\n") { it.joinToString(":") } +
                    "\n\n仅在完全一致时确认。配对后将固定此证书，证书变化会阻止连接。", modifier = Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = { TextButton(onClick = viewModel::confirmCertificate) { Text("指纹一致，继续") } },
            dismissButton = { TextButton(onClick = viewModel::dismissCertificate) { Text("取消") } },
        )
    }
    state.pendingHostKey?.let { pending ->
        SshHostKeyDialog(pending, viewModel::dismissHostKey, viewModel::confirmHostKey)
    }
    var showCode by rememberSaveable { mutableStateOf(false) }
    var proxyMenuExpanded by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(viewModel) {
        viewModel.savedEvents.collect { onSaved() }
    }
    LaunchedEffect(viewModel) {
        viewModel.testSucceededEvents.collect {
            noticeState.showMessage("服务器连接成功")
        }
    }
    LaunchedEffect(state.errorMessage) {
        state.errorMessage?.let { error ->
            val details = listOfNotNull(
                error.technicalDetails?.takeIf { it.isNotBlank() },
                "Android 客户端 $ClientVersion（${BuildConfig.VERSION_CODE}）",
            ).joinToString("\n\n")
            noticeState.showError(error.copy(technicalDetails = details))
            viewModel.clearError()
        }
    }

    NoticeScaffold(
        noticeState = noticeState,
        topBar = {
            TopAppBar(
                title = { Text(if (state.isEditing) "编辑服务器" else "添加服务器") },
                actions = { ClientVersionLabel(Modifier.padding(end = 12.dp)) },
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
                Text(
                    if (state.isEditing) "服务器地址与设备凭证绑定。更换地址请重新配对。"
                    else "在服务器上运行 tapmyagent pair 获取一次性配对码。配对后自动获取此设备有权使用的引擎。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = state.name,
                    onValueChange = viewModel::updateName,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("名称") },
                    placeholder = { Text("我的服务器") },
                    singleLine = true,
                    enabled = state.isReady && !state.isBusy,
                )
                OutlinedTextField(
                    value = state.endpoint,
                    onValueChange = viewModel::updateEndpoint,
                    readOnly = state.isEditing,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("服务器地址") },
                    placeholder = { Text(BuildConfig.GATEWAY_ENDPOINT.ifBlank { "wss://gateway.example:8393" }) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    singleLine = true,
                    enabled = state.isReady && !state.isBusy,
                )
                if (!state.isEditing) OutlinedTextField(
                    value = state.pairingCode,
                    onValueChange = viewModel::updateCode,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("一次性配对码") },
                    visualTransformation = if (showCode) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    singleLine = true,
                    enabled = state.isReady && !state.isBusy,
                    trailingIcon = {
                        IconButton(onClick = { showCode = !showCode }) {
                            Icon(
                                if (showCode) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = stringResource(
                                    if (showCode) R.string.hide_pairing_code
                                    else R.string.show_pairing_code,
                                ),
                            )
                        }
                    },
                )
                Text(
                    if (state.isEditing) "删除本机记录不会撤销服务器上的设备授权。" else "配对码 5 分钟内有效，测试连接不会消耗配对码。设备凭证将加密保存在本机。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ExposedDropdownMenuBox(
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
                OutlinedButton(
                    onClick = onManageProxies,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !state.isBusy,
                ) {
                    Text("管理代理")
                }
                OutlinedButton(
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
                        Text(if (state.isEditing) "保存" else "配对并连接")
                    }
                }
            }
        }
    }
}
