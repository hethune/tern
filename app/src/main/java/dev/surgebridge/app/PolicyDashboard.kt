package dev.surgebridge.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.surgebridge.app.runtime.CoreController
import dev.surgebridge.app.runtime.ProbeStatus
import dev.surgebridge.app.runtime.ProxyHealth
import dev.surgebridge.core.Proxy
import dev.surgebridge.core.RoutingMode
import java.util.Locale

internal val RoutingMode.displayName: String get() = when (this) {
    RoutingMode.DIRECT -> "直连"
    RoutingMode.GLOBAL -> "全局代理"
    RoutingMode.RULE_BASED -> "规则分流"
}

internal fun RoutingMode.description(target: String?) = when (this) {
    RoutingMode.DIRECT -> "所有应用流量直接连接目的地。"
    RoutingMode.GLOBAL -> "所有应用流量通过 ${target ?: "所选代理"}。"
    RoutingMode.RULE_BASED -> "App 单独设置 → 自定义域名 → 配置规则 → FINAL"
}

@Composable
internal fun TrackPolicyVisibility() {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        fun update() = CoreController.setPolicyVisible(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, _ -> update() }
        lifecycle.addObserver(observer)
        update()
        onDispose { lifecycle.removeObserver(observer); CoreController.setPolicyVisible(false) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PolicyModeSwitch(state: ScreenState, runtime: CoreController.CoreState, vm: BridgeViewModel) {
    val running = runtime.status == CoreController.Status.RUNNING
    val mode = if (running) runtime.mode else state.selected?.overrides?.mode ?: RoutingMode.RULE_BASED
    val target = if (running) runtime.globalTarget else state.selected?.overrides?.globalTarget
    val enabled = state.compiled != null && !state.busy && runtime.status !in listOf(CoreController.Status.STARTING, CoreController.Status.STOPPING)
    var picking by rememberSaveable(state.selected?.id) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("路由策略", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            listOf(RoutingMode.DIRECT, RoutingMode.GLOBAL, RoutingMode.RULE_BASED).forEachIndexed { index, option ->
                SegmentedButton(selected = mode == option, shape = SegmentedButtonDefaults.itemShape(index, 3),
                    enabled = enabled && (option != RoutingMode.GLOBAL || state.globalTargets.isNotEmpty()),
                    onClick = {
                        if (option == RoutingMode.GLOBAL && target !in state.globalTargets) picking = true
                        else if (option != mode) vm.setRoutingMode(option)
                    }) { Text(option.displayName, maxLines = 1) }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(mode.description(target), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (mode == RoutingMode.GLOBAL) TextButton(enabled = enabled, onClick = { picking = true }) { Text("更换出口") }
        }
        if (running && runtime.reconnectRequired) {
            Text("新模式已生效，部分旧连接可能仍在使用原出口。", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { vm.retryModeReconnect() }, enabled = !state.busy) { Text("重试断开旧连接") }
        }
    }
    if (picking) ModalBottomSheet(onDismissRequest = { picking = false }) {
        Text("全局代理出口", Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.titleLarge)
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            items(state.globalTargets, key = { it }) { node ->
                TextButton(onClick = { picking = false; vm.setRoutingMode(RoutingMode.GLOBAL, node) },
                    modifier = Modifier.fillMaxWidth()) {
                    Text(node, Modifier.weight(1f))
                    if (node == target) Text("已选")
                }
            }
        }
    }
}

@Composable
internal fun ProxyHealthCard(node: Proxy, health: ProxyHealth?, running: Boolean, editable: Boolean, edit: () -> Unit) {
    var details by rememberSaveable(node.name) { mutableStateOf(false) }
    val status = health?.status ?: ProbeStatus.UNTESTED
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val stale = health?.stale == true || !running
    val good = if (MaterialTheme.colorScheme.surface.luminance() > 0.5f) Color(0xFF176B47) else Color(0xFF80DCAF)
    val color = when {
        stale -> muted
        status == ProbeStatus.REACHABLE -> good
        status == ProbeStatus.FAILED || status == ProbeStatus.TIMED_OUT -> MaterialTheme.colorScheme.error
        status == ProbeStatus.TESTING -> MaterialTheme.colorScheme.primary
        else -> muted
    }
    val statusLabel = when (status) {
        ProbeStatus.UNTESTED -> "未测试"
        ProbeStatus.TESTING -> "测试中…"
        ProbeStatus.REACHABLE -> "可达 · ${health?.latencyMs} ms"
        ProbeStatus.TIMED_OUT -> "超时"
        ProbeStatus.FAILED -> "失败"
    }
    val checked = health?.checkedAt?.let(::clockTime)
    Card(onClick = { details = true }, modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            Text(node.protocol.uppercase(Locale.ROOT), style = MaterialTheme.typography.labelSmall, color = muted)
            Text(node.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                Surface(Modifier.size(7.dp), shape = CircleShape, color = color) {}
                Text(statusLabel, style = MaterialTheme.typography.labelLarge, color = color)
            }
            Text(when {
                stale && checked != null -> "已过期 · $checked"
                checked != null -> checked
                else -> "—"
            }, style = MaterialTheme.typography.labelSmall, color = muted)
        }
    }
    if (details) AlertDialog(onDismissRequest = { details = false }, title = { Text(node.name) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(node.protocol.uppercase(Locale.ROOT) + " · " + node.server + ":" + node.port)
            Text(statusLabel, fontWeight = FontWeight.SemiBold, color = color)
            checked?.let { Text("上次检查  $it") }
            health?.endpoint?.takeIf { it.isNotEmpty() }?.let { Text("测试地址  $it") }
            health?.reason?.takeIf { it.isNotEmpty() }?.let { Text(it) }
            if (editable) TextButton(onClick = { details = false; edit() }) { Text("编辑凭据") }
        } }, confirmButton = {
            TextButton(enabled = running && status != ProbeStatus.TESTING, onClick = { CoreController.retestProxy(node.name) }) { Text("重新测试") }
        }, dismissButton = { TextButton(onClick = { details = false }) { Text("关闭") } })
}
