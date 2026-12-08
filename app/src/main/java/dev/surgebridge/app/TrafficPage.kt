package dev.surgebridge.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.surgebridge.app.runtime.CoreController
import dev.surgebridge.app.runtime.CoreController.ConnectionRecord
import dev.surgebridge.core.RuleHosts
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TrafficPage(state: ScreenState, runtime: CoreController.CoreState, vm: BridgeViewModel) {
    val apps = state.apps
    val records by CoreController.connections.collectAsStateWithLifecycle()
    val labels = remember(apps) { apps.associate { it.packageName to it.label } }
    var logsOpen by rememberSaveable { mutableStateOf(false) }
    if (logsOpen) {
        BackHandler { logsOpen = false }
        val logs by CoreController.logs.collectAsStateWithLifecycle()
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("运行日志", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                TextButton(onClick = { logsOpen = false }) { Text("返回流量") }
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(logs.asReversed()) { Text(clockTime(it.time) + "   " + it.message, style = MaterialTheme.typography.bodySmall) }
            }
        }
        return
    }

    var activeOnly by rememberSaveable { mutableStateOf(false) }
    var byHost by rememberSaveable { mutableStateOf(false) }
    var scope by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var picking by rememberSaveable { mutableStateOf(false) }
    var detail by remember(state.selected?.id) { mutableStateOf<ConnectionRecord?>(null) }
    var editing by remember(state.selected?.id) { mutableStateOf<RuleSubject?>(null) }
    val queryHost = remember(query) { RuleHosts.normalize(query) }
    val queryIsDomain = queryHost != null && (byHost || "://" in query ||
        ('.' in queryHost && queryHost !in labels))
    val editable = state.canEditRules(runtime)

    val recent = remember(records, activeOnly) {
        records.asSequence().filter { !activeOnly || !it.closed }.sortedByDescending { it.createdAt }.toList()
    }
    val buckets = remember(recent, byHost) {
        recent.flatMap { it.keys(byHost) }.groupingBy { it }.eachCount().entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
    }
    val visible = remember(recent, scope, query, labels, byHost) {
        val term = query.trim()
        recent.filter { r ->
            (scope == null || scope in r.keys(byHost)) && (term.isEmpty() ||
                (r.packages + r.appsLabel(labels) + r.host + r.destination + r.rule + r.routePath).any { it.contains(term, true) } ||
                (queryHost != null && (r.host.contains(queryHost, true) || (r.host.any { it.code > 127 } &&
                    RuleHosts.normalize(r.host)?.contains(queryHost, true) == true))))
        }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("流量", Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
            TextButton(onClick = { logsOpen = true }) { Text("运行日志") }
        }
        LazyColumn(Modifier.fillMaxSize()) {
            item { TrafficSummary() }
            item {
                Column {
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        listOf("最近连接", "活跃连接").forEachIndexed { i, title ->
                            SegmentedButton(selected = activeOnly == (i == 1), onClick = { activeOnly = i == 1 },
                                shape = SegmentedButtonDefaults.itemShape(i, 2)) { Text(title) }
                        }
                    }
                    OutlinedTextField(value = query, onValueChange = { query = it }, singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        placeholder = { Text("搜索应用、域名、链接或规则") },
                        trailingIcon = if (query.isBlank()) null else { { TextButton(onClick = { query = "" }) { Text("清除") } } })
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        FilterChip(selected = !byHost, onClick = { byHost = false; scope = null }, label = { Text("按应用") })
                        FilterChip(selected = byHost, onClick = { byHost = true; scope = null }, label = { Text("按主机") })
                        TextButton(onClick = { picking = true }, modifier = Modifier.weight(1f)) {
                            Text((scope?.let { if (byHost) it else labels[it] ?: it } ?: if (byHost) "所有主机" else "所有应用") + " ▾",
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (queryIsDomain && queryHost != null && state.selected != null) {
                        TextButton(enabled = editable, onClick = {
                            val origin = if (byHost) null else apps.firstOrNull { it.packageName == scope }
                            editing = RuleSubject.Domain(queryHost, origin)
                        }) {
                            Text("编辑域名 · $queryHost")
                        }
                    }
                    if (visible.isEmpty()) {
                        val hint = when {
                            scope != null || query.isNotBlank() -> "没有符合筛选条件的连接"
                            activeOnly -> "当前没有活跃连接"
                            else -> "连接 VPN 后，打开任一应用即可查看分流记录"
                        }
                        Text(hint, Modifier.padding(vertical = 24.dp), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            items(visible, key = { it.id }) { record ->
                val host = record.host.ifBlank { record.destination.ifBlank { "未知目的地" } }
                Column(Modifier.fillMaxWidth().clickable { detail = record }.padding(vertical = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(host, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        ConnectionStatus(record)
                    }
                    Text(record.appsLabel(labels) + "  →  " + record.exitLabel(),
                        maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                    Text(clockTime(record.createdAt) + "   " + record.rule.ifBlank { "规则未知" },
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }

    if (picking) ModalBottomSheet(onDismissRequest = { picking = false }) {
        val all = if (byHost) "所有主机" else "所有应用"
        Text(all, Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.titleLarge)
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            item { ListItem(headlineContent = { Text(all) }, modifier = Modifier.clickable { scope = null; picking = false }) }
            items(buckets, key = { it.key }) { (key, count) ->
                ListItem(headlineContent = { Text(if (byHost) key else labels[key] ?: key) },
                    supportingContent = if (!byHost && labels.containsKey(key)) { { Text(key) } } else null,
                    trailingContent = { Text(count.toString()) },
                    modifier = Modifier.clickable { scope = key; picking = false })
            }
        }
    }
    val target = editing
    if (target != null) {
        RuleEditor(target, state, runtime, vm, observed = detail, onChange = { editing = it },
            onDismiss = { editing = null; detail = null })
    } else detail?.let { chosen ->
        val latest = records.firstOrNull { it.id == chosen.id && it.profileId == chosen.profileId } ?: chosen
        val sameProfile = latest.profileId != null && latest.profileId == state.selected?.id
        ModalBottomSheet(onDismissRequest = { detail = null }) {
            TrafficDetail(latest, labels) {
                if (sameProfile) {
                    val host = remember(latest.host) { RuleHosts.normalize(latest.host) }
                    val origins = remember(apps, latest.packages, latest.uid) {
                        apps.filter { it.packageName in latest.packages && (latest.uid == null || latest.uid == it.uid) }.distinctBy { it.uid }
                    }
                    if (host != null) OutlinedButton(enabled = editable,
                        onClick = { editing = RuleSubject.Domain(host, origins.singleOrNull()) }) { Text("改这个域名") }
                    origins.forEach { installed ->
                        OutlinedButton(enabled = editable, onClick = { editing = RuleSubject.App(installed) }) {
                            Text(if (origins.size == 1) "改这个 App" else "改 ${installed.label}")
                        }
                    }
                } else if (latest.profileId != null) {
                    Text("切换到这条连接所属的配置后可修改规则。", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun TrafficSummary() {
    val stats by CoreController.trafficStats.collectAsStateWithLifecycle()
    Surface(modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp), shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(Modifier.fillMaxWidth()) {
                Spacer(Modifier.weight(1.5f))
                Text("下载", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                    textAlign = TextAlign.End, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("上传", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                    textAlign = TextAlign.End, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            UsageRow(if (stats.hasSession && !stats.running) "上次连接" else "本次连接",
                stats.sessionDownload.takeIf { stats.hasSession }, stats.sessionUpload.takeIf { stats.hasSession })
            UsageRow(if (stats.partialBoot) "自启用统计以来" else "本次开机以来", stats.bootDownload, stats.bootUpload)
        }
    }
}

@Composable
private fun UsageRow(label: String, download: Long?, upload: Long?) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1.5f), style = MaterialTheme.typography.bodyMedium)
        for (bytes in listOf(download, upload)) {
            Text(bytes?.let(::formatTrafficBytes) ?: "—", Modifier.weight(1f), textAlign = TextAlign.End,
                style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
        }
    }
}

private fun ConnectionRecord.keys(byHost: Boolean): List<String> =
    if (byHost) listOf(host.ifBlank { destination.ifBlank { "未知目的地" } })
    else packages.ifEmpty { listOf(uid?.let { "UID $it" } ?: "未知应用") }

private fun ConnectionRecord.appsLabel(labels: Map<String, String>) =
    keys(false).joinToString(" / ") { labels[it] ?: it }

internal fun ConnectionRecord.exitLabel() = if (blocked) "REJECT" else routePath.lastOrNull() ?: outbound.ifBlank { "未知出口" }

@Composable
private fun ConnectionStatus(record: ConnectionRecord) {
    val (text, color) = when {
        record.blocked -> "已阻断" to MaterialTheme.colorScheme.error
        record.closed -> "已关闭" to MaterialTheme.colorScheme.onSurfaceVariant
        else -> "活跃" to MaterialTheme.colorScheme.primary
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Surface(shape = CircleShape, color = color, modifier = Modifier.size(6.dp)) {}
        Text(text, color = color, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun TrafficDetail(r: ConnectionRecord, labels: Map<String, String>, actions: @Composable () -> Unit) {
    var now by remember(r.id) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(r.id, r.closed) {
        while (!r.closed) { now = System.currentTimeMillis(); delay(1000) }
    }
    val duration = ((r.closedAt ?: now) - r.createdAt).coerceAtLeast(0)
    val details = listOf(
        "应用" to r.appsLabel(labels), "包名" to r.packages.joinToString(", "),
        "UID" to r.uid?.toString().orEmpty(),
        "主机" to r.host, "目的地" to r.destination,
        "协议 / 端口" to listOfNotNull(r.network.uppercase().ifBlank { null }, r.port?.toString()).joinToString(" / "),
        "命中规则" to r.rule.ifBlank { "未知" },
        "规则来源" to r.ruleLocation?.let { it.source + if (it.line > 0) " · 第 ${it.line} 行" else "" }.orEmpty(),
        "策略" to r.policy, "路由" to r.routePath.joinToString(" → "), "实际出口" to r.exitLabel(),
        "开始时间" to clockTime(r.createdAt), "时长" to String.format(Locale.ROOT, "%.1f s", duration / 1000.0),
        "上传 / 下载" to (formatTrafficBytes(r.upload) + " / " + formatTrafficBytes(r.download))
    )
    LazyColumn(contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 28.dp)) {
        item { Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("连接详情", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            ConnectionStatus(r)
        } }
        item { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) { actions() } }
        items(details.filter { it.second.isNotBlank() }) { (label, value) ->
            Row(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                Text(label, Modifier.width(90.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(value, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

private val clockFormat = ThreadLocal.withInitial { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
internal fun clockTime(time: Long): String = clockFormat.get()!!.format(Date(time))
