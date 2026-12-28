@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.hebo.codex.ui.agy

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch

private fun AgyValue.label() = when (value) {
    "default" -> "默认审批"
    "plan" -> "规划"
    "auto" -> "自动审批"
    "accept-edits" -> "允许编辑"
    else -> name
}

@Composable
internal fun AgyScreen(back: () -> Unit, vm: AgyViewModel = viewModel()) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val r = ui.remote
    val live = ui.connected && !ui.pending && r?.stopped == false
    var history by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var token by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    fun checkFirst(message: String, action: () -> Unit) { confirm = message to action }
    fun changeSession(action: () -> Unit) {
        if (ui.draft.isNotBlank()) checkFirst("切换会话将丢弃未发送的文字，继续吗？", action) else action()
    }
    val colors = MaterialTheme.colorScheme
    val typ = MaterialTheme.typography
    LaunchedEffect(ui.connected) {
        if (ui.connected) { settings = false; token = "" } else { confirm = null; history = false }
    }
    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Antigravity", style = typ.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(when {
                            ui.connecting -> "连接中…"
                            !ui.connected -> "未连接"
                            r?.stopped == true -> "服务已停止"
                            else -> r?.cwd?.substringAfterLast('/') ?: ""
                        }, style = typ.labelSmall, color = colors.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = back) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回 Codex")
                    }
                },
                actions = {
                    if (r != null && !settings) {
                        IconButton(enabled = live && r.idle, onClick = {
                            history = true
                            vm.request("refresh")
                        }) { Icon(Icons.Rounded.History, "CLI 会话") }
                        IconButton(enabled = live && r.idle, onClick = {
                            changeSession { vm.request("new") }
                        }) { Icon(Icons.Rounded.Add, "新建会话") }
                    }
                    IconButton(onClick = { settings = !settings; token = "" }) {
                        Icon(Icons.Rounded.Settings, "连接设置")
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)) {
            if (ui.connecting || ui.pending || r?.busy == true) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (ui.notice.isNotBlank()) Text(ui.notice, color = colors.error, style = typ.bodySmall,
                modifier = Modifier.padding(vertical = 8.dp))
            if (r == null || settings) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Spacer(Modifier.height(10.dp))
                    Icon(Icons.Rounded.AutoAwesome, null, Modifier.size(32.dp), tint = colors.primary)
                    Text("连接 Mac 上的 AGY", style = typ.headlineSmall)
                    Text("在 Mac 上启动 AGY 桥接，选择可信的项目目录，再复制同一项目的令牌。", style = typ.bodyMedium)
                    Text(AGY_ENDPOINT, style = typ.bodyMedium, color = colors.primary)
                    if (ui.connected && r != null) Text(r.cwd, style = typ.bodySmall)
                    OutlinedTextField(
                        value = token, onValueChange = { token = it.trim() },
                        label = { Text(if (ui.saved) "已保存令牌，留空可继续使用" else "AGY 项目令牌") },
                        singleLine = true, visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = { vm.connect(token) },
                        enabled = !ui.connecting && ((token.isEmpty() && ui.saved) || token.matches(Regex("[a-f0-9]{64}"))),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("连接项目") }
                    if (ui.saved) TextButton(onClick = {
                        checkFirst("移除手机上保存的令牌和当前草稿？Mac 上的任务会继续。") {
                            vm.forget(); token = ""; settings = false
                        }
                    }) { Text("断开并忘记令牌") }
                    if (r != null) TextButton(onClick = { settings = false; token = "" }) { Text("返回会话") }
                    Text("令牌仅用于 AGY 桥接。请勿填写 Google 密码或 Codex 令牌。", style = typ.bodySmall,
                        color = colors.onSurfaceVariant)
                }
            } else {
                if (!ui.connected && !ui.connecting) TextButton(onClick = { vm.connect("") }) { Text("重新连接") }
                if (r.error.isNotBlank()) Text(r.error, color = colors.error, style = typ.bodySmall, maxLines = 4)
                if (r.session.isBlank()) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Spacer(Modifier.height(12.dp))
                        Text(if (ui.connected) "项目已连接" else "项目已离线", style = typ.headlineSmall)
                        Text(r.cwd, style = typ.bodyMedium)
                        Button(enabled = live && r.idle, modifier = Modifier.fillMaxWidth(),
                            onClick = { vm.request("new") }) { Text("新建 AGY 会话") }
                        Text("此项目的 CLI 会话", style = typ.titleSmall)
                        HistoryList(r, live) { vm.request("load", value = it) }
                    }
                } else {
                    key(r.session) {
                        Timeline(r, Modifier.weight(1f).fillMaxWidth())
                        if (r.permissions.isNotEmpty()) {
                            val req = r.permissions.first()
                            Surface(shape = MaterialTheme.shapes.large, color = colors.secondaryContainer) {
                                val scroll = key(req.key) { rememberScrollState() }
                                Column(Modifier.fillMaxWidth().heightIn(max = 260.dp)
                                    .verticalScroll(scroll).padding(12.dp)) {
                                    Text("等待审批 · ${r.permissions.size}", style = typ.labelLarge)
                                    SelectionContainer { Text(req.title, style = typ.titleSmall) }
                                    if (req.detail != "{}") SelectionContainer { Text(req.detail,
                                        style = typ.bodySmall, fontFamily = FontFamily.Monospace) }
                                    req.options.sortedBy { it.kind.endsWith("always") }.forEach { o ->
                                        val label = when (o.kind) {
                                            "allow_once" -> "允许一次"
                                            "reject_once" -> "拒绝一次"
                                            "allow_always" -> "以后允许"
                                            else -> "以后拒绝"
                                        }
                                        OutlinedButton(enabled = live, modifier = Modifier.fillMaxWidth(), onClick = {
                                            val decide = { vm.request("permission", req.key, o.id) }
                                            if (o.kind.endsWith("always")) checkFirst("将影响后续操作。确认「${o.name}」？", decide)
                                            else decide()
                                        }) { Text("$label · ${o.name}") }
                                    }
                                }
                            }
                        }
                        if (r.running) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(if (r.permissions.isEmpty()) "AGY 正在执行…" else "请核对请求后决定",
                                    modifier = Modifier.weight(1f), style = typ.bodyMedium)
                                TextButton(enabled = live, onClick = {
                                    checkFirst("停止本轮执行并取消待处理的审批？") { vm.request("cancel") }
                                }) { Text("停止", color = colors.error) }
                            }
                        } else {
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                r.choices.sortedBy { it.id != "mode" }.forEach { c ->
                                    var expanded by remember(c.id) { mutableStateOf(false) }
                                    Box {
                                        AssistChip(onClick = { expanded = true }, enabled = live && r.idle,
                                            label = { Text(c.values.find { it.value == c.current }?.label() ?: c.current) },
                                            trailingIcon = { Icon(Icons.Rounded.ExpandMore, null, Modifier.size(16.dp)) })
                                        DropdownMenu(expanded, { expanded = false }) {
                                            Text(when (c.id) {
                                                "mode" -> "执行模式"
                                                "thought_level" -> "思考强度"
                                                else -> "模型"
                                            }, style = typ.labelSmall, modifier = Modifier.padding(12.dp))
                                            c.values.forEach { v ->
                                                DropdownMenuItem(text = { Text(v.label()) }, onClick = {
                                                    expanded = false
                                                    val apply = { vm.request("choose", c.id, v.value) }
                                                    when (v.value) {
                                                        "auto" -> checkFirst("自动批准编辑和部分命令，仍可能要求确认。继续吗？", apply)
                                                        "accept-edits" -> checkFirst("允许 AGY 自动修改项目文件？", apply)
                                                        else -> apply()
                                                    }
                                                })
                                            }
                                        }
                                    }
                                }
                            }
                            OutlinedTextField(
                                value = ui.draft, onValueChange = vm::edit, enabled = !ui.pending && !r.busy,
                                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp), maxLines = 5,
                                placeholder = { Text("发送给 Antigravity") },
                                isError = ui.draft.length > 20000,
                                trailingIcon = {
                                    IconButton(enabled = live && r.idle && ui.draft.isNotBlank() && ui.draft.length <= 20000,
                                        onClick = { vm.request("send", value = ui.draft) }) {
                                        Icon(Icons.Rounded.ArrowUpward, "发送", tint = if (live) colors.primary else colors.outline)
                                    }
                                },
                            )
                            if (ui.draft.length > 20000) Text("最多输入 20000 个字符", color = colors.error)
                        }
                    }
                }
            }
        }
    }
    if (history && r != null) ModalBottomSheet(onDismissRequest = { history = false }) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.8f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            Text("项目会话", style = typ.headlineSmall)
            Text(r.cwd, style = typ.bodySmall)
            if (r.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (r.error.isNotBlank()) Text(r.error, color = colors.error)
            HistoryList(r, live) {
                history = false
                changeSession { vm.request("load", value = it) }
            }
        }
    }
    confirm?.let { (message, yes) ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text("请确认") }, text = { Text(message) },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } },
            confirmButton = { TextButton(onClick = { confirm = null; yes() }) { Text("确认") } })
    }
}

@Composable
private fun HistoryList(r: AgySnapshot, live: Boolean, open: (String) -> Unit) {
    if (r.sessions.isEmpty() && !r.busy) Text("暂无会话", style = MaterialTheme.typography.bodySmall)
    for (thread in r.sessions) {
        Surface(onClick = { open(thread.id) }, enabled = live && r.idle && thread.id != r.session,
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(vertical = 12.dp)) {
                Text(thread.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text((if (r.session == thread.id) "当前会话  " else "") + thread.updated.replace('T',' '),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        HorizontalDivider()
    }
}

@Composable
private fun Timeline(r: AgySnapshot, modifier: Modifier) {
    val list = rememberLazyListState()
    val last = r.items.lastOrNull()
    val scope = rememberCoroutineScope()
    Box(modifier) {
        if (last == null) Text("已就绪，开始一项新任务", modifier = Modifier.align(Alignment.Center),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(Modifier.fillMaxSize(), state = list, reverseLayout = true,
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.Bottom),
            contentPadding = PaddingValues(vertical = 12.dp)) {
            items(r.items.asReversed(), key = { it.id }) { item ->
                val user = item.role == "user"
                val tool = item.role == "tool"
                var expanded by remember(item.id) { mutableStateOf(false) }
                Column(Modifier.fillMaxWidth(), horizontalAlignment = if (user) Alignment.End else Alignment.Start) {
                    if (r.truncated && item.id == r.items.first().id) Text("仅显示最近的内容", style = MaterialTheme.typography.labelSmall)
                    if (tool) {
                        TextButton(onClick = { expanded = !expanded }) {
                            Text(item.text.substringBefore("\n"), maxLines = 2, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    if (!tool || expanded) {
                        Surface(shape = MaterialTheme.shapes.large, color = when {
                            user -> MaterialTheme.colorScheme.primaryContainer
                            tool -> MaterialTheme.colorScheme.surfaceContainer
                            else -> MaterialTheme.colorScheme.surface
                        }) {
                            SelectionContainer {
                                Text(item.text, Modifier.padding(if (user || tool) 12.dp else 2.dp),
                                    style = if (tool) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyLarge)
                            }
                        }
                    }
                }
            }
        }
        if (list.canScrollBackward) SmallFloatingActionButton(
            onClick = { scope.launch { list.scrollToItem(0) } },
            modifier = Modifier.align(Alignment.BottomEnd),
        ) { Icon(Icons.Rounded.KeyboardArrowDown, "回到最新输出") }
    }
}
