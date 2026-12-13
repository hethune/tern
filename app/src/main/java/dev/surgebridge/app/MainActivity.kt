package dev.surgebridge.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.ReportDrawnWhen
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.surgebridge.app.runtime.CoreController
import dev.surgebridge.core.*

private enum class Page { Home, Traffic, Apps, Profiles }

class MainActivity : ComponentActivity() {
    companion object {
        const val ACTION_SHOW_HOME = "dev.surgebridge.app.SHOW_HOME"
    }

    private var page by mutableStateOf(Page.Home)
    private var homeVisit by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        page = Page.entries.firstOrNull { it.name == savedInstanceState?.getString("page") } ?: Page.Home
        if (savedInstanceState == null) handleNavigation(intent)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                BridgeApp(page, homeVisit, onNavigate = { page = it })
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleNavigation(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("page", page.name)
        super.onSaveInstanceState(outState)
    }

    private fun handleNavigation(intent: Intent) {
        if (intent.action == ACTION_SHOW_HOME) {
            page = Page.Home
            homeVisit++
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun BridgeApp(page: Page, homeVisit: Int, onNavigate: (Page) -> Unit, vm: BridgeViewModel = viewModel()) {
    val state by vm.screen.collectAsStateWithLifecycle()
    val runtime by vm.runtime.collectAsStateWithLifecycle()
    ReportDrawnWhen { !state.busy }
    LaunchedEffect(page) {
        when (page) {
            Page.Apps, Page.Traffic -> vm.loadApps()
            Page.Profiles -> vm.loadProfiles()
            Page.Home -> Unit
        }
    }
    BackHandler(enabled = page != Page.Home) { onNavigate(Page.Home) }
    var replacement by rememberSaveable { mutableStateOf(false) }
    var resourceReference by rememberSaveable { mutableStateOf("") }
    var resourceDialog by rememberSaveable(page) { mutableStateOf(false) }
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
    val tabs = listOf(Page.Home to "首页", Page.Traffic to "流量", Page.Apps to "App")
    val icons = listOf(Icons.Default.Home, Icons.Default.Search, Icons.Default.Menu)
    Scaffold(topBar = {
        TopAppBar(title = { Text(if (page == Page.Profiles) "配置管理" else stringResource(R.string.app_name)) },
            navigationIcon = {
                if (page == Page.Profiles) IconButton(onClick = { onNavigate(Page.Home) }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回首页")
                }
            })
    }, bottomBar = {
        NavigationBar {
            tabs.forEachIndexed { index, (target, label) ->
                NavigationBarItem(selected = page == target || (page == Page.Profiles && target == Page.Home),
                    onClick = { onNavigate(target) }, icon = { Icon(icons[index], contentDescription = null) },
                    label = { Text(label) })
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
            when (page) {
                Page.Home -> key(homeVisit) {
                    HomePage(state, connected, runtime, vm,
                        onProfiles = { onNavigate(Page.Profiles) },
                        onImport = { replacement = false; profilePicker.launch(arrayOf("*/*")) },
                        onToggleVpn = {
                            if (connected) vm.disconnect() else {
                                val intent = VpnService.prepare(context)
                                if (intent != null) vpnPermission.launch(intent) else vm.connect()
                            }
                        })
                }
                Page.Profiles -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    item { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(enabled = !connected && !state.busy, onClick = { replacement = false; profilePicker.launch(arrayOf("*/*")) }) { Text("导入配置") }
                        OutlinedButton(enabled = !connected && !state.busy && state.selected != null, onClick = { replacement = true; profilePicker.launch(arrayOf("*/*")) }) { Text("重新导入") }
                    } }
                    items(state.profiles, key = { it.id }) { saved ->
                        OutlinedButton(enabled = !connected && !state.busy, onClick = { vm.chooseProfile(saved.id) }, modifier = Modifier.fillMaxWidth()) {
                            Text((if (state.selected?.id == saved.id) "✓ " else "") + saved.name)
                        }
                    }
                    val selected = state.selected
                    if (selected != null) {
                        state.profile?.let { profile ->
                            item(key = "ipv6-" + selected.id) {
                                val fromProfile = profile.effectiveIpv6Mode(selected.overrides.copy(ipv6Mode = null))
                                Ipv6Setting(selected.overrides.ipv6Mode, fromProfile, !state.busy &&
                                    runtime.status !in listOf(CoreController.Status.STARTING, CoreController.Status.STOPPING)) {
                                    vm.setIpv6Mode(selected.id, it)
                                }
                            }
                        }
                        if (connected) item { Text("断开 VPN 后可更换配置或刷新资源。", style = MaterialTheme.typography.bodySmall) }
                        state.profile?.let { profile ->
                            item { Text("${profile.proxies.size} 个节点 · ${profile.groups.size} 个策略组 · ${profile.rules.size} 条规则",
                                style = MaterialTheme.typography.bodyMedium) }
                        }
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
                Page.Apps -> AppsPage(state, runtime, vm)
                Page.Traffic -> TrafficPage(state, runtime, vm)
            }
        }
    }
    if (resourceDialog) AlertDialog(onDismissRequest = { resourceDialog = false }, title = { Text("绑定资源文件") }, text = {
        Column { Text("输入配置中的原始引用路径，再选择对应文件。")
            OutlinedTextField(value = resourceReference, onValueChange = { resourceReference = it }, label = { Text("例如 rules/proxy.list") }) }
    }, confirmButton = { TextButton(enabled = resourceReference.isNotBlank(), onClick = { resourceDialog = false; resourcePicker.launch(arrayOf("*/*")) }) { Text("选择文件") } }, dismissButton = { TextButton(onClick = { resourceDialog = false }) { Text("取消") } })
}

private val Ipv6Mode.label: String get() = when (this) {
    Ipv6Mode.AUTO -> "自动"
    Ipv6Mode.IPV4_ONLY -> "仅 IPv4"
    Ipv6Mode.DUAL_STACK -> "强制双栈"
}

@Composable private fun Ipv6Setting(selected: Ipv6Mode?, fromProfile: Ipv6Mode, enabled: Boolean, onSelect: (Ipv6Mode?) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("IPv6 模式", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        Box {
            OutlinedButton(onClick = { expanded = true }, enabled = enabled) {
                Text(selected?.label ?: "跟随配置 · ${fromProfile.label}")
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                (listOf(null) + Ipv6Mode.entries).forEach { option ->
                    DropdownMenuItem(text = { Text(option?.label ?: "跟随配置 · ${fromProfile.label}") }, onClick = {
                        expanded = false
                        if (option != selected) onSelect(option)
                    })
                }
            }
        }
    }
}

@Composable private fun ActiveFamilySummary() {
    val family by CoreController.familyStatus.collectAsStateWithLifecycle()
    val actual = family.dualStack ?: return
    Text("IPv6 模式 · ${family.mode.label}　隧道 · ${if (actual) "双栈" else "仅 IPv4"}",
        style = MaterialTheme.typography.bodyMedium)
    if (family.reason.isNotBlank()) Text(family.reason, style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable private fun HomePage(
    state: ScreenState, connected: Boolean, runtime: CoreController.CoreState, vm: BridgeViewModel,
    onProfiles: () -> Unit, onImport: () -> Unit, onToggleVpn: () -> Unit
) {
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
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(when (status) {
                        CoreController.Status.STOPPED -> "未连接"
                        CoreController.Status.STARTING -> "正在连接"
                        CoreController.Status.RUNNING -> "已连接"
                        CoreController.Status.STOPPING -> "正在断开"
                        CoreController.Status.ERROR -> "连接失败"
                    }, modifier = Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.SemiBold)
                    if (state.selected != null || connected) {
                        val enabled = !state.busy && (connected || state.compiled != null) && status != CoreController.Status.STOPPING
                        if (connected) OutlinedButton(enabled = enabled, onClick = onToggleVpn) { Text("断开连接") }
                        else Button(enabled = enabled, onClick = onToggleVpn) { Text("连接") }
                    }
                }
                state.selected?.let { saved ->
                    TextButton(onClick = onProfiles, contentPadding = PaddingValues(horizontal = 0.dp)) {
                        Text(saved.name, modifier = Modifier.weight(1f, fill = false), maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "配置管理")
                    }
                } ?: Button(enabled = !state.busy, onClick = onImport) { Text("导入配置") }
                if (state.selected == null && state.candidateDiagnostics.isNotEmpty()) {
                    TextButton(onClick = onProfiles) { Text("查看兼容报告") }
                }
                if (status == CoreController.Status.RUNNING) ActiveFamilySummary()
                if (runtime.message.isNotEmpty()) Text(runtime.message, color = MaterialTheme.colorScheme.error)
            }
            if (profile != null) item { PolicyModeSwitch(state, runtime, vm) }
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
            if (connected) item {
                TextButton(enabled = status == CoreController.Status.RUNNING, onClick = { vm.closeConnections() }) {
                    Text("断开现有连接，重新匹配策略")
                }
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

@Composable private fun AppsPage(state: ScreenState, runtime: CoreController.CoreState, vm: BridgeViewModel) {
    var query by rememberSaveable { mutableStateOf("") }
    var showSystem by rememberSaveable { mutableStateOf(false) }
    var processToBind by remember(state.selected?.id) { mutableStateOf<Rule?>(null) }
    var editing by remember(state.selected?.id) { mutableStateOf<RuleSubject?>(null) }
    val profile = state.profile
    val editable = state.canEditRules(runtime)
    val processes = remember(profile) { profile?.rules.orEmpty().filter { it.condition.type == "PROCESS-NAME" } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Text("App 分流", style = MaterialTheme.typography.titleLarge) }
        item { Text("规则分流模式下，App 规则优先于域名规则。") }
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
        if (state.appsLoading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        items(state.apps.filter { (showSystem || !it.system) && (it.label.contains(query, true) || it.packageName.contains(query, true)) }, key = { it.packageName }) { installed ->
            ElevatedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) {
                Text(installed.label, fontWeight = FontWeight.Bold)
                Text(installed.packageName, style = MaterialTheme.typography.bodySmall)
                val policy = state.selected?.overrides?.apps?.firstOrNull { it.packageName == installed.packageName }?.policy
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(policy ?: "跟随规则", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(enabled = editable, onClick = {
                        editing = RuleSubject.App(installed)
                    }) { Text("改分流") }
                }
                processToBind?.let { rule -> TextButton(enabled = editable, onClick = { editing = RuleSubject.App(installed, rule.policy); processToBind = null }) { Text("绑定到 ${rule.policy}") } }
            } }
        }
    }
    editing?.let { target ->
        RuleEditor(target, state, runtime, vm, onChange = { editing = it }, onDismiss = { editing = null })
    }
}

@Composable internal fun PolicyPicker(selected: String, choices: List<String>, enabled: Boolean, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(enabled = enabled, onClick = { expanded = true }) { Text(selected) }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            choices.forEach { choice -> DropdownMenuItem(text = { Text(choice) }, onClick = { expanded = false; onSelect(choice) }) }
        }
    }
}
