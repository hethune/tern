package dev.surgebridge.app

import android.Manifest
import android.app.Activity
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.surgebridge.app.runtime.CoreController
import dev.surgebridge.core.*

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) { BridgeApp() }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun BridgeApp(vm: BridgeViewModel = viewModel()) {
    val state by vm.screen.collectAsStateWithLifecycle()
    val runtime by vm.runtime.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var replacement by remember { mutableStateOf(false) }
    var resourceReference by remember { mutableStateOf("") }
    var resourceDialog by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val connected = runtime.status in listOf(CoreController.Status.RUNNING, CoreController.Status.STARTING, CoreController.Status.STOPPING)
    val profilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.importFile(it, replacement) }; replacement = false
    }
    val resourcePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.bindResource(resourceReference, it) }
    }
    val vpnPermission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) vm.connect()
    }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    var askedForNotifications by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(runtime.status) {
        if (Build.VERSION.SDK_INT >= 33 && runtime.status == CoreController.Status.RUNNING && !askedForNotifications) {
            askedForNotifications = true
            if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
    val tabs = listOf("连接", "配置", "策略", "App", "流量")
    val icons = listOf(Icons.Default.Home, Icons.Default.Settings, Icons.Default.Share, Icons.Default.Menu, Icons.Default.Search)
    Scaffold(topBar = { TopAppBar(title = { Text("Surge Bridge") }) }, bottomBar = {
        NavigationBar {
            tabs.forEachIndexed { index, text ->
                NavigationBarItem(selected = tab == index, onClick = { tab = index }, icon = { Icon(icons[index], contentDescription = null) }, label = { Text(text) })
            }
        }
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state.message.isNotEmpty()) {
                Surface(color = MaterialTheme.colorScheme.errorContainer) {
                    Row(Modifier.fillMaxWidth().padding(12.dp)) {
                        Text(state.message, Modifier.weight(1f))
                        TextButton(onClick = vm::dismissMessage) { Text("关闭") }
                    }
                }
            }
            when (tab) {
                0 -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    item {
                        Text(when (runtime.status) {
                            CoreController.Status.STOPPED -> "未连接"
                            CoreController.Status.STARTING -> "正在连接"
                            CoreController.Status.RUNNING -> "已连接"
                            CoreController.Status.STOPPING -> "正在断开"
                            CoreController.Status.ERROR -> "连接失败"
                        }, style = MaterialTheme.typography.headlineLarge)
                        Text(state.selected?.name ?: "导入 Surge 配置开始使用")
                        if (runtime.message.isNotEmpty()) Text(runtime.message, color = MaterialTheme.colorScheme.error)
                    }
                    item {
                        if (state.selected == null && !connected) {
                            Button(enabled = !state.busy, modifier = Modifier.fillMaxWidth(), onClick = {
                                replacement = false
                                profilePicker.launch(arrayOf("*/*"))
                            }) { Text("导入配置") }
                        } else Button(enabled = !state.busy && (connected || state.compiled != null), onClick = {
                            if (connected) vm.disconnect() else {
                                val intent = VpnService.prepare(context)
                                if (intent != null) vpnPermission.launch(intent) else vm.connect()
                            }
                        }, modifier = Modifier.fillMaxWidth()) { Text(if (connected) "断开连接" else "连接") }
                    }
                    item {
                        val mode = if (runtime.status == CoreController.Status.RUNNING) runtime.mode else state.selected?.overrides?.mode ?: RoutingMode.RULE_BASED
                        val target = if (runtime.status == CoreController.Status.RUNNING) runtime.globalTarget else state.selected?.overrides?.globalTarget
                        InfoCard("路由模式 · " + mode.displayName, mode.description(target))
                        if (runtime.reconnectRequired) TextButton(onClick = { vm.retryModeReconnect() }) { Text("重试断开旧连接") }
                    }
                    state.profile?.let { profile ->
                        item { InfoCard("当前配置", "${profile.proxies.size} 个节点 · ${profile.groups.size} 个策略组 · ${profile.rules.size} 条规则") }
                    }
                    if (connected) item {
                        OutlinedButton(onClick = { vm.closeConnections() }) { Text("断开现有连接，重新匹配策略") }
                    }
                    item { Text("配置与 App 规则修改前请先断开。策略组手动选择可以在连接期间切换。", style = MaterialTheme.typography.bodySmall) }
                }
                1 -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    item { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(enabled = !connected && !state.busy, onClick = { replacement = false; profilePicker.launch(arrayOf("*/*")) }) { Text("导入配置") }
                        OutlinedButton(enabled = !connected && !state.busy && state.selected != null, onClick = { replacement = true; profilePicker.launch(arrayOf("*/*")) }) { Text("重新导入") }
                    } }
                    items(state.profiles, key = { it.id }) { saved ->
                        OutlinedButton(enabled = !connected && !state.busy, onClick = { vm.chooseProfile(saved.id) }, modifier = Modifier.fillMaxWidth()) {
                            Text((if (state.selected?.id == saved.id) "✓ " else "") + saved.name)
                        }
                    }
                    if (state.selected != null) {
                        item { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(enabled = !connected && !state.busy, onClick = { vm.refreshResources() }) { Text("刷新引用资源") }
                            OutlinedButton(enabled = !connected && !state.busy, onClick = { resourceDialog = true }) { Text("绑定本地资源") }
                        } }
                        item { Text("兼容报告", style = MaterialTheme.typography.titleLarge) }
                        item { Text(if (state.compiled != null) "配置编译通过，连接时还会检查内核和资源。" else "尚未满足启动条件，请处理下列问题。") }
                    }
                    if (state.candidateDiagnostics.isNotEmpty()) item { Text("未采用的更新：以下错误不会影响已保存配置", color = MaterialTheme.colorScheme.error) }
                    items(state.candidateDiagnostics + state.diagnostics) { issue ->
                        Surface(shape = MaterialTheme.shapes.medium, color = when(issue.severity) {
                            Severity.ERROR -> MaterialTheme.colorScheme.errorContainer
                            Severity.WARNING -> MaterialTheme.colorScheme.secondaryContainer
                            Severity.INFO -> MaterialTheme.colorScheme.surfaceContainer
                        }) {
                            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                                Text("${issue.severity} · ${issue.code}", fontWeight = FontWeight.Bold)
                                Text(issue.message)
                                Text("第 ${issue.location.line} 行", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
                2 -> PolicyPage(state, connected, runtime, vm)
                3 -> AppsPage(state, connected, vm)
                4 -> TrafficPage(state.apps)
            }
        }
    }
    if (resourceDialog) AlertDialog(onDismissRequest = { resourceDialog = false }, title = { Text("绑定资源文件") }, text = {
        Column { Text("输入配置中的原始引用路径，再选择对应文件。")
            OutlinedTextField(value = resourceReference, onValueChange = { resourceReference = it }, label = { Text("例如 rules/proxy.list") }) }
    }, confirmButton = { TextButton(enabled = resourceReference.isNotBlank(), onClick = { resourceDialog = false; resourcePicker.launch(arrayOf("*/*")) }) { Text("选择文件") } }, dismissButton = { TextButton(onClick = { resourceDialog = false }) { Text("取消") } })
}

@Composable private fun InfoCard(title: String, body: String) {
    ElevatedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium); Text(body)
    } }
}

@Composable private fun PolicyPage(state: ScreenState, connected: Boolean, runtime: CoreController.CoreState, vm: BridgeViewModel) {
    val status = runtime.status
    val profile = state.profile
    var credential by remember { mutableStateOf<Proxy?>(null) }
    var input by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    val health by CoreController.proxyHealth.collectAsStateWithLifecycle()
    TrackPolicyVisibility()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val columns = (maxWidth / 164.dp).toInt().coerceIn(1, 6)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item { PolicyModeSwitch(state, runtime, vm) }
            if (profile == null) item { Text("请先导入配置") }
            if (!profile?.proxies.isNullOrEmpty()) {
                item {
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text("代理节点", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        TextButton(enabled = status == CoreController.Status.RUNNING, onClick = { CoreController.retestProxy() }) { Text("测试全部") }
                    }
                    if (status != CoreController.Status.RUNNING) Text("连接 VPN 后可测试节点", style = MaterialTheme.typography.bodySmall)
                }
                items(profile!!.proxies.chunked(columns)) { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { node ->
                            key(node.name) {
                                Box(Modifier.weight(1f)) {
                                    ProxyHealthCard(node, health[node.name], status == CoreController.Status.RUNNING, !connected && !state.busy) {
                                        credential = node; input = ""; username = ""
                                    }
                                }
                            }
                        }
                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
            if (!profile?.groups.isNullOrEmpty()) item { Text("策略组", style = MaterialTheme.typography.titleLarge) }
            items(profile?.groups.orEmpty()) { group ->
                ElevatedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp)) {
                    Text(group.name, style = MaterialTheme.typography.titleMedium)
                    Text(group.type, style = MaterialTheme.typography.labelMedium)
                    if (group.type == "select") PolicyPicker(
                        state.selected?.overrides?.selections?.get(group.name) ?: group.members.firstOrNull().orEmpty(), group.members,
                        !state.busy && status !in listOf(CoreController.Status.STARTING, CoreController.Status.STOPPING)
                    ) { vm.selectGroup(group.name, it) }
                    else Text("自动选择 · ${group.members.joinToString(" / ")}")
                } }
            }
        }
    }
    credential?.let { proxy ->
        val pairAuth = proxy.protocol in listOf("http", "https", "socks5")
        AlertDialog(onDismissRequest = { credential = null }, title = { Text("${proxy.name} · ${if (proxy.protocol == "vmess") "UUID" else "密码"}") }, text = {
            Column {
                if (pairAuth) OutlinedTextField(username, onValueChange = { username = it }, label = { Text("用户名") }, singleLine = true)
                OutlinedTextField(value = input, onValueChange = { input = it }, singleLine = true, visualTransformation = PasswordVisualTransformation(), label = { Text("仅保存在本机") })
                TextButton(onClick = { vm.setCredentials(proxy.name, null); input = ""; username = ""; credential = null }) { Text("恢复使用配置中的凭据") }
            }
        }, confirmButton = { TextButton(enabled = input.isNotBlank(), onClick = {
            val fields = if (pairAuth) mapOf("username" to username, "password" to input) else mapOf((if (proxy.protocol == "vmess") "username" else "password") to input)
            vm.setCredentials(proxy.name, fields); input = ""; username = ""; credential = null
        }) { Text("保存") } }, dismissButton = { TextButton(onClick = { input = ""; credential = null }) { Text("取消") } })
    }
}

@Composable private fun AppsPage(state: ScreenState, connected: Boolean, vm: BridgeViewModel) {
    var query by remember { mutableStateOf("") }
    var showSystem by remember { mutableStateOf(false) }
    var processToBind by remember { mutableStateOf<Rule?>(null) }
    val profile = state.profile
    val targets = listOf("DIRECT", "REJECT") + profile?.proxies.orEmpty().map { it.name } + profile?.groups.orEmpty().map { it.name }
    val processes = profile?.rules.orEmpty().filter { it.condition.type == "PROCESS-NAME" }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Text("App 分流", style = MaterialTheme.typography.titleLarge) }
        item { Text("规则分流模式下，App 设置优先于配置规则。共享 UID 的应用会一起设置。") }
        if (connected) item { Text("断开 VPN 后可修改 App 规则。") }
        if (processes.isNotEmpty()) item {
            var expanded by remember { mutableStateOf(false) }
            Box {
                OutlinedButton(onClick = { expanded = true }) { Text(processToBind?.condition?.value?.substringAfterLast('/') ?: "选择 Mac 进程进行绑定") }
                DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                    DropdownMenuItem(text = { Text("取消绑定模式") }, onClick = { processToBind = null; expanded = false })
                    processes.forEach { rule -> DropdownMenuItem(text = { Text("${rule.condition.value.substringAfterLast('/')} → ${rule.policy}") }, onClick = { processToBind = rule; expanded = false }) }
                }
            }
        }
        item { OutlinedTextField(query, onValueChange = { query = it }, label = { Text("搜索应用或包名") }, modifier = Modifier.fillMaxWidth()) }
        item { Row { Checkbox(showSystem, onCheckedChange = { showSystem = it }); Text("显示系统应用", modifier = Modifier.padding(top = 12.dp)) } }
        items(state.apps.filter { (showSystem || !it.system) && (it.label.contains(query, true) || it.packageName.contains(query, true)) }, key = { it.packageName }) { installed ->
            ElevatedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) {
                Text(installed.label, fontWeight = FontWeight.Bold)
                Text(installed.packageName, style = MaterialTheme.typography.bodySmall)
                val policy = state.selected?.overrides?.apps?.firstOrNull { it.packageName == installed.packageName }?.policy
                AppPolicyPicker(policy, targets, profile != null && !connected && !state.busy) { vm.setAppPolicy(installed.packageName, it) }
                processToBind?.let { rule -> TextButton(enabled = !connected && !state.busy, onClick = { vm.setAppPolicy(installed.packageName, rule.policy); processToBind = null }) { Text("绑定到 ${rule.policy}") } }
            } }
        }
    }
}

@Composable private fun PolicyPicker(selected: String, choices: List<String>, enabled: Boolean, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(enabled = enabled, onClick = { expanded = true }) { Text(selected) }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            choices.forEach { choice -> DropdownMenuItem(text = { Text(choice) }, onClick = { expanded = false; onSelect(choice) }) }
        }
    }
}

@Composable private fun AppPolicyPicker(selected: String?, choices: List<String>, enabled: Boolean, onSelect: (String?) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(enabled = enabled, onClick = { expanded = true }) { Text(selected?.let { "出口：$it" } ?: "跟随配置") }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text("跟随配置（无 App 覆盖）") }, onClick = { expanded = false; onSelect(null) })
            choices.forEach { choice -> DropdownMenuItem(text = { Text("出口：$choice") }, onClick = { expanded = false; onSelect(choice) }) }
        }
    }
}
