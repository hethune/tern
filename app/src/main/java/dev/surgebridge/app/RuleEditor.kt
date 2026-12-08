package dev.surgebridge.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.surgebridge.app.runtime.CoreController
import dev.surgebridge.core.RoutingMode
import dev.surgebridge.core.RuleHosts

internal sealed interface RuleSubject {
    data class Domain(val host: String, val app: InstalledApp?) : RuleSubject
    data class App(val app: InstalledApp, val preset: String? = null) : RuleSubject
}

internal fun ScreenState.canEditRules(runtime: CoreController.CoreState): Boolean =
    !busy && profile != null && selected != null &&
        runtime.status != CoreController.Status.STARTING && runtime.status != CoreController.Status.STOPPING

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RuleEditor(
    target: RuleSubject, state: ScreenState, runtime: CoreController.CoreState, vm: BridgeViewModel,
    observed: CoreController.ConnectionRecord? = null, onChange: (RuleSubject) -> Unit, onDismiss: () -> Unit
) {
    val saved = state.selected ?: return
    val profile = state.profile ?: return
    val domain = target as? RuleSubject.Domain
    val app = when (target) {
        is RuleSubject.App -> target.app
        is RuleSubject.Domain -> target.app
    }
    val overrides = saved.overrides
    val appPolicy = overrides.apps.firstOrNull { it.packageName == app?.packageName }?.policy
    var suffix by remember(target) { mutableStateOf<String?>(null) }
    val existing = if (domain == null) appPolicy else overrides.domains.firstOrNull {
        it.host == (suffix ?: domain.host) && it.suffix == (suffix != null)
    }?.policy
    var policy by remember(target, suffix, existing) {
        mutableStateOf((target as? RuleSubject.App)?.preset ?: existing)
    }
    val targets = remember(profile) {
        listOf("DIRECT", "REJECT") + profile.proxies.map { it.name } + profile.groups.map { it.name }
    }
    val enabled = state.canEditRules(runtime)
    val running = runtime.status == CoreController.Status.RUNNING
    val mode = if (running) runtime.mode else overrides.mode
    var submitted by remember(target) { mutableStateOf(false) }

    fun applyPolicy(value: String?) {
        submitted = true
        when (target) {
            is RuleSubject.App -> vm.setAppPolicy(target.app.packageName, value, saved.id, onDismiss)
            is RuleSubject.Domain -> vm.setDomainPolicy(suffix ?: target.host, suffix != null, value, saved.id, onDismiss)
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (domain != null) "域名分流" else "App 分流", style = MaterialTheme.typography.titleLarge)
            Text("当前配置 · ${saved.name}", style = MaterialTheme.typography.bodySmall)
            if (domain != null) {
                Text(domain.host, style = MaterialTheme.typography.titleMedium)
                val scopes = remember(domain.host) { RuleHosts.scopes(domain.host) }
                var choosing by remember(target) { mutableStateOf(false) }
                val exact = "仅当前主机"
                if (scopes.isEmpty()) Text(exact) else Box {
                    OutlinedButton(onClick = { choosing = true }, enabled = enabled) {
                        Text(suffix?.let { "$it 及其子域名" } ?: exact)
                    }
                    DropdownMenu(expanded = choosing, onDismissRequest = { choosing = false }) {
                        DropdownMenuItem(text = { Text(exact) }, onClick = { suffix = null; choosing = false })
                        scopes.forEach { host ->
                            DropdownMenuItem(text = { Text("$host 及其子域名") }, onClick = { suffix = host; choosing = false })
                        }
                    }
                }
                val match = overrides.domains.firstOrNull { RuleHosts.matches(it, domain.host) }
                Text("保存后，这条规则排在其他自定义域名规则之前。App 规则仍优先。", style = MaterialTheme.typography.bodySmall)
                when {
                    appPolicy != null && app != null -> {
                        Text("${app.label} 的 App 规则优先 → $appPolicy")
                        TextButton(enabled = enabled, onClick = { onChange(RuleSubject.App(app)) }) { Text("改这个 App") }
                    }
                    match != null -> Text("当前域名规则 · ${match.host}${if (match.suffix) " 及其子域名" else ""} → ${match.policy}")
                    else -> Text("当前域名跟随配置规则", style = MaterialTheme.typography.bodyMedium)
                }
            } else if (app != null) {
                Text(app.label, style = MaterialTheme.typography.titleMedium)
                Text(app.packageName, style = MaterialTheme.typography.bodySmall)
                val siblings = state.apps.filter { it.uid == app.uid && it.packageName != app.packageName }
                if (siblings.isNotEmpty()) {
                    Text("以下共享 UID 的应用会一起生效", style = MaterialTheme.typography.labelLarge)
                    siblings.forEach { Text("${it.label} · ${it.packageName}", style = MaterialTheme.typography.bodySmall) }
                }
                Text(appPolicy?.let { "当前 App 规则 → $it" } ?: "当前跟随域名和配置规则")
            }
            observed?.takeIf { it.rule.isNotBlank() }?.let {
                Text("此连接建立时 · ${it.rule} → ${it.exitLabel()}", style = MaterialTheme.typography.bodySmall)
            }
            if (mode != RoutingMode.RULE_BASED) {
                Text("当前为${mode.displayName}模式，切回规则分流后使用这条规则。")
            }
            Text("出口", style = MaterialTheme.typography.labelLarge)
            PolicyPicker(policy ?: "选择出口", targets, enabled) { policy = it }
            if (running) Text("应用修改会重载 VPN，已有连接可能短暂中断。", style = MaterialTheme.typography.bodySmall)
            if (submitted && state.message.isNotBlank()) {
                Text(state.message, color = MaterialTheme.colorScheme.error)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (existing != null) TextButton(enabled = enabled, onClick = { applyPolicy(null) }) { Text("移除规则") }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text("取消") }
                Button(enabled = enabled && policy in targets, onClick = { policy?.let { applyPolicy(it) } }) {
                    Text(if (running) "保存并应用" else "保存")
                }
            }
        }
    }
}
