package com.tapmyagent.android.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tapmyagent.android.data.remote.*
import com.tapmyagent.android.domain.*
import com.tapmyagent.android.ui.screens.home.HomeUiState
import com.tapmyagent.android.ui.screens.home.HomeViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

@Composable
internal fun highlighted(text: String, query: String): AnnotatedString {
    val color = MaterialTheme.colorScheme.tertiaryContainer
    val ink = MaterialTheme.colorScheme.onTertiaryContainer
    return remember(text, query, color, ink) {
        buildAnnotatedString {
            append(text)
            if (query.isNotBlank()) {
                var index = text.indexOf(query, ignoreCase = true)
                while (index >= 0) {
                    addStyle(SpanStyle(color = ink, background = color), index, index + query.length)
                    index = text.indexOf(query, index + query.length, ignoreCase = true)
                }
            }
        }
    }
}

internal data class Hit(val server: ServerProfile, val row: JsonObject)
internal data class SearchRequest(val text: String, val all: Boolean, val body: Boolean, val running: Boolean,
                                 val drafts: Boolean, val project: String?, val generation: Int)

internal class SearchSession {
    var last by mutableStateOf<SearchRequest?>(null)
    val progress = mutableStateMapOf<String, String>()
    val hits = mutableStateListOf<Hit>()
    fun clear() {
        last = null
        progress.clear()
        hits.clear()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SearchTools(state: HomeUiState, vm: HomeViewModel, session: SearchSession, dismiss: () -> Unit) {
    val current = state.activeServer ?: return
    var term by remember { mutableStateOf(state.searchTerm.ifBlank { session.last?.text.orEmpty() }) }
    var all by remember { mutableStateOf(session.last?.all == true) }
    var body by remember { mutableStateOf(session.last?.body == true) }
    var running by remember { mutableStateOf(session.last?.running == true) }
    var drafts by remember { mutableStateOf(session.last?.drafts == true) }
    var project by remember { mutableStateOf(state.recentProjects.find { it.key == session.last?.project }) }
    var projects by remember { mutableStateOf(false) }
    var request by remember { mutableStateOf<SearchRequest?>(null) }
    val progress = session.progress
    val hits = session.hits
    var recent by remember { mutableStateOf(emptyList<String>()) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(current.id) {
        vm.cache.read(current.id, "search")?.let { recent = runCatching { Json.decodeFromString<List<String>>(it) }.getOrDefault(emptyList()) }
    }
    LaunchedEffect(request) {
        val q = request ?: return@LaunchedEffect
        session.last = q
        hits.clear()
        progress.clear()
        busy = true
        if (q.text.isNotBlank()) {
            recent = (listOf(q.text) + recent).distinct().take(6)
            vm.cache.write(current.id, "search", Json.encodeToString(recent))
        }
        kotlinx.coroutines.coroutineScope {
            val targets = if (q.all) state.servers.filter { it.engine.available } else listOf(current)
            targets.forEach { server -> launch {
                val ids = state.drafts.filter { it.key.serverId == server.id }.mapNotNull { (it.key.target as? DraftTarget.Thread)?.id }
                try {
                    var cursor: String? = null
                    progress[server.name] = "正在检索…"
                    do {
                        val page = vm.searchBatch(server.id, buildJsonObject {
                            if (cursor != null) put("cursor", cursor)
                            else {
                                put("query", q.text)
                                put("archived", state.showArchived)
                                put("running", q.running)
                                put("text", q.body)
                                q.project?.let { put("project", it) }
                                if (q.drafts) putJsonArray("ids") { ids.forEach { add(it) } }
                            }
                        })
                        hits.addAll(page.requiredArray("data").map { Hit(server, it.jsonObject) })
                        val skipped = page.requiredLong("skipped")
                        progress[server.name] = page.requiredLong("checked").toString() + "/" + page.requiredLong("total") +
                            if (skipped > 0) " · 跳过 $skipped 条" else ""
                        cursor = page.optionalString("nextCursor")
                    } while (cursor != null)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { progress[server.name] = "检索中断，请重试" }
            } }
        }
        busy = false
    }
    ModalBottomSheet(onDismissRequest = dismiss) {
        Column(Modifier.padding(horizontal = 16.dp).imePadding()) {
            OutlinedTextField(term, { term = it.take(256) }, Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text(if (body) "搜索提问和回复" else "项目、标题或摘要") })
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(all, { all = !all; project = null }, { Text("全部引擎") })
                FilterChip(body, { body = !body }, { Text("搜正文") })
                FilterChip(running, { running = !running }, { Text("运行中") })
                FilterChip(drafts, { drafts = !drafts }, { Text("有草稿") })
                Box {
                    FilterChip(project != null, { projects = true }, { Text(project?.name ?: "项目") }, enabled = !all)
                    DropdownMenu(projects, { projects = false }) {
                        DropdownMenuItem({ Text("所有项目") }, { project = null; projects = false })
                        state.recentProjects.forEach { p ->
                            DropdownMenuItem({ Text(p.name + " · " + p.path) }, { project = p; projects = false })
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth()) {
                if (busy) TextButton({ busy = false; request = null }) { Text("停止") }
                Button({
                    request = SearchRequest(term.trim(), all, body, running, drafts, project?.key, (request?.generation ?: 0) + 1)
                }, enabled = !body || term.isNotBlank()) { Text(if (busy) "重新搜索" else "搜索") }
                if (!busy && progress.isNotEmpty()) Text("  " + hits.size + " 个会话", Modifier.padding(top = 12.dp))
            }
            if (request == null) Row(Modifier.horizontalScroll(rememberScrollState())) {
                recent.forEach { word -> TextButton({ term = word }) { Text(word.take(24)) } }
            }
            progress.forEach { (host, msg) -> Text("$host · $msg", style = MaterialTheme.typography.labelSmall) }
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(hits, key = { it.server.id + ":" + it.row.requiredString("id") }) { hit ->
                    val r = hit.row
                    Column(Modifier.fillMaxWidth().clickable {
                        vm.openHit(hit.server.id, r.requiredString("id"), r.optionalString("turnId"), r.optionalString("itemId"))
                        dismiss()
                    }.padding(vertical = 10.dp)) {
                        Text(hit.server.name + " · " + r.requiredString("project"), style = MaterialTheme.typography.labelSmall)
                        Text(highlighted(r.requiredString("title"), session.last?.text.orEmpty()), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        r.optionalString("snippet")?.let { Text(highlighted(it, session.last?.text.orEmpty()), style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
        }
    }
}
