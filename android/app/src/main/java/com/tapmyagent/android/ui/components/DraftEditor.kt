package com.tapmyagent.android.ui.components

import android.net.Uri
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.tapmyagent.android.TapMyAgentApplication
import com.tapmyagent.android.data.local.TaskPreferences
import com.tapmyagent.android.domain.*
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal class DraftEditor(initial: TextFieldValue) {
    var value by mutableStateOf(initial)
        private set
    private val before = mutableStateListOf<TextFieldValue>()
    private val after = mutableStateListOf<TextFieldValue>()
    val canUndo get() = before.isNotEmpty()
    val canRedo get() = after.isNotEmpty()

    fun edit(next: TextFieldValue) {
        if (value.text != next.text) {
            before.add(value.copy(composition = null))
            while (before.size > 40 || before.size > 1 && before.sumOf { it.text.length } > 512_000) before.removeAt(0)
            after.clear()
        }
        value = next
    }

    fun reset(next: TextFieldValue) {
        before.clear()
        after.clear()
        value = next
    }

    fun move(back: Boolean) {
        val from = if (back) before else after
        val to = if (back) after else before
        if (from.isEmpty()) return
        to.add(value.copy(composition = null))
        value = from.removeAt(from.lastIndex)
    }

    fun insert(text: String) {
        val selection = value.selection
        edit(TextFieldValue(value.text.replaceRange(selection.min, selection.max, text), TextRange(selection.min + text.length)))
    }
}

@Composable
internal fun rememberDraftEditor(key: DraftKey, message: String): DraftEditor {
    val context = LocalContext.current
    val prefs = remember(context) { TaskPreferences(context) }
    val id = key.target.toString()
    fun initial() = TextFieldValue(message, TextRange(prefs.cursor(key.serverId, id, message.length).coerceIn(0, message.length)))
    val editor = remember(key) { DraftEditor(initial()) }
    LaunchedEffect(key, message) {
        if (message != editor.value.text) editor.reset(initial())
    }
    DisposableEffect(key, editor) {
        onDispose { prefs.saveCursor(key.serverId, id, editor.value.selection.end) }
    }
    return editor
}

@Composable
internal fun DraftTools(key: DraftKey, project: String, editor: DraftEditor, enabled: Boolean,
                        change: (String) -> Unit, pasteImage: ((Uri) -> Unit)? = null) = key(key) {
    val context = LocalContext.current
    val container = (context.applicationContext as? TapMyAgentApplication)?.container
    val drafts = container?.draftRepository
    val cache = container?.repository?.cache
    val scope = rememberCoroutineScope()
    var full by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var showPhrases by remember { mutableStateOf(false) }
    var phrases by remember(project) { mutableStateOf(emptyList<String>()) }
    val store = "phrases:" + project.ifBlank { key.target.toString() }
    val text = editor.value.text
    val saving by remember(drafts, key) { drafts?.saving ?: kotlinx.coroutines.flow.flowOf(emptySet()) }.collectAsState(initial = null)
    var error by remember(text) { mutableStateOf(false) }
    LaunchedEffect(drafts, key, text) { drafts?.failures?.collect { if (it.key == key) error = true } }
    LaunchedEffect(store, showPhrases) {
        if (showPhrases) cache?.read(key.serverId, store)?.let {
            phrases = runCatching { Json.decodeFromString<List<String>>(it) }.getOrDefault(emptyList())
        }
    }
    fun save(next: List<String>) {
        scope.launch {
            if (cache?.write(key.serverId, store, Json.encodeToString(next)) == true) phrases = next
            else android.widget.Toast.makeText(context, "短语未保存", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    fun move(back: Boolean) {
        editor.move(back)
        change(editor.value.text)
    }
    @Composable fun Controls() {
        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            if (full && (editor.canUndo || editor.canRedo)) {
                IconButton({ move(true) }, Modifier.size(38.dp), enabled && editor.canUndo) { Icon(Icons.AutoMirrored.Rounded.Undo, "撤销") }
                IconButton({ move(false) }, Modifier.size(38.dp), enabled && editor.canRedo) { Icon(Icons.AutoMirrored.Rounded.Redo, "重做") }
            }
            if (!full) IconButton({ full = true }, Modifier.size(38.dp), enabled) { Icon(Icons.Rounded.OpenInFull, "全屏编辑", Modifier.size(18.dp)) }
            Box {
                IconButton({ menu = true }, Modifier.size(38.dp), enabled) { Icon(Icons.Rounded.MoreHoriz, "编辑操作") }
                DropdownMenu(menu, { menu = false }) {
                    if (!full) {
                        DropdownMenuItem({ Text("撤销") }, { move(true); menu = false }, enabled = editor.canUndo)
                        DropdownMenuItem({ Text("重做") }, { move(false); menu = false }, enabled = editor.canRedo)
                    }
                    DropdownMenuItem({ Text("项目常用语") }, { menu = false; showPhrases = true })
                    if (pasteImage != null) DropdownMenuItem({ Text("粘贴图片") }, {
                        menu = false
                        val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                        val uri = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
                        if (uri?.scheme == "content" && runCatching { context.contentResolver.getType(uri)?.startsWith("image/") }.getOrNull() == true)
                            pasteImage(uri)
                        else android.widget.Toast.makeText(context, "剪贴板中没有可读取的图片", android.widget.Toast.LENGTH_SHORT).show()
                    })
                }
            }
            if (text.isNotBlank() && saving != null && drafts != null) Text(when {
                error -> "保存失败"
                key in saving.orEmpty() -> "保存中…"
                else -> "草稿已保存"
            }, style = MaterialTheme.typography.labelSmall, color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (full && enabled) Dialog({ full = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding().padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { Controls() }
                    TextButton({ full = false }) { Text("完成") }
                }
                OutlinedTextField(editor.value, { editor.edit(it); change(it.text) }, Modifier.fillMaxSize(), placeholder = { Text("输入消息") })
            }
        }
    } else Controls()
    if (showPhrases) AlertDialog(
        onDismissRequest = { showPhrases = false }, title = { Text("项目常用语") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                TextButton({ save((listOf(text) + phrases).distinct().take(30)) }, enabled = text.isNotBlank() && text !in phrases && text.length <= 4096) {
                    Text("将当前输入保存为常用语")
                }
                phrases.forEach { phrase ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton({ editor.insert(phrase); change(editor.value.text); showPhrases = false }, Modifier.weight(1f)) { Text(phrase, maxLines = 3) }
                        TextButton({ save(phrases - phrase) }) { Text("删除") }
                    }
                }
            }
        },
        confirmButton = { TextButton({ showPhrases = false }) { Text("关闭") } },
    )
}
