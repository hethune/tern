package dev.surgebridge.app

import android.app.Application
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonParser
import dev.surgebridge.app.data.*
import dev.surgebridge.app.runtime.CoreController
import dev.surgebridge.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

data class InstalledApp(val label: String, val packageName: String, val uid: Int, val system: Boolean)
data class ScreenState(
    val profiles: List<SavedProfile> = emptyList(),
    val selected: SavedProfile? = null,
    val profile: Profile? = null,
    val diagnostics: List<Diagnostic> = emptyList(),
    val candidateDiagnostics: List<Diagnostic> = emptyList(),
    val compiled: String? = null,
    val ruleAttributions: Map<Int, RuleAttribution> = emptyMap(),
    val globalTargets: List<String> = emptyList(),
    val apps: List<InstalledApp> = emptyList(),
    val busy: Boolean = false,
    val message: String = ""
)

class BridgeViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val store = ProfileStore(app)
    private val mutex = Mutex()
    private val mutable = MutableStateFlow(ScreenState())
    val screen = mutable.asStateFlow()
    val runtime = CoreController.state
    val logs = CoreController.logs
    private fun work(block: suspend () -> Unit) = viewModelScope.launch {
        mutex.withLock {
            mutable.value = mutable.value.copy(busy = true, message = "")
            try { withContext(Dispatchers.IO) { block() } }
            catch (e: Exception) {
                val message = when {
                    e is java.io.FileNotFoundException -> "缺少文件或 GeoIP 资源。请绑定引用文件，或使用包含 GeoIP 数据的构建。"
                    e.message?.startsWith("Native proxy engine") == true -> "未安装代理内核，请先运行 build-libbox.sh 后重新构建 APK。"
                    e.message?.contains("Native engine lacks") == true -> "代理内核缺少本应用需要的扩展，请重新构建 libbox。"
                    else -> "操作失败：${e.javaClass.simpleName}。请检查兼容报告与运行状态。"
                }
                mutable.value = mutable.value.copy(message = message)
            }
            finally { mutable.value = mutable.value.copy(busy = false) }
        }
    }
    init {
        ResourceUpdateWorker.schedule(app)
        work {
            CoreController.initializeTrafficAccounting(app)
            val all = store.list()
            val pm = app.packageManager
            val installed = pm.getInstalledApplications(0).filter { it.packageName != app.packageName }.map {
                InstalledApp(pm.getApplicationLabel(it).toString(), it.packageName, it.uid,
                    it.flags and ApplicationInfo.FLAG_SYSTEM != 0)
            }.sortedBy { it.label.lowercase() }
            mutable.value = mutable.value.copy(profiles = all, apps = installed)
            (all.firstOrNull { it.id == CoreController.activeProfileId } ?: all.firstOrNull())?.let { load(it) }
        }
    }

    fun importFile(uri: Uri, replace: Boolean = false) = work {
        checkEditable()
        val name = app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else "Imported.conf"
        } ?: "Imported.conf"
        val raw = app.contentResolver.openInputStream(uri)?.use { it.readBytesLimited(8 * 1024 * 1024).toString(Charsets.UTF_8) }
            ?: error("无法读取文件")
        // Never retain irrelevant CA private material. Line count stays unchanged for diagnostics.
        val text = raw.lineSequence().map { line ->
            if (Regex("^\\s*ca-(p12|passphrase)\\s*=", RegexOption.IGNORE_CASE).containsMatchIn(line)) "# CA material omitted" else line
        }.joinToString("\n")
        val old = if (replace) mutable.value.selected else null
        val candidate = if (old != null) old.copy(text = text, updatedAt = System.currentTimeMillis()) else SavedProfile(name = name, text = text)
        val parsed = ProfileParser().parse(text, name)
        if (parsed.hasErrors) {
            mutable.value = mutable.value.copy(message = "导入有语法错误，未保存；请修正后重新导入。", candidateDiagnostics = parsed.diagnostics)
            return@work
        }
        load(candidate, persist = true, rejectErrors = old != null)
    }

    fun chooseProfile(id: String) = work { checkEditable(); load(store.read(id)) }
    fun refreshResources() = work {
        checkEditable()
        mutable.value.selected?.let { load(it, refresh = true, persist = true) }
    }
    fun bindResource(reference: String, uri: Uri) = work {
        checkEditable()
        require(reference.isNotBlank())
        val current = mutable.value.selected ?: return@work
        val text = app.contentResolver.openInputStream(uri)?.use { it.readBytesLimited(8 * 1024 * 1024).toString(Charsets.UTF_8) } ?: error("无法读取资源")
        load(current.copy(resources = current.resources + (reference to CachedResource(text, System.currentTimeMillis()))),
            persist = true, rejectErrors = reference in current.resources && mutable.value.compiled != null)
    }
    fun setAppPolicy(packageName: String, policy: String?) = work {
        checkEditable()
        val current = mutable.value.selected ?: return@work
        val target = mutable.value.apps.first { it.packageName == packageName }
        val siblings = mutable.value.apps.filter { it.uid == target.uid }.map { it.packageName }.toSet()
        val remaining = current.overrides.apps.filter { it.packageName !in siblings }
        val updated = if (policy == null) remaining else remaining + siblings.map { AppOverride(it, policy) }
        load(current.copy(overrides = current.overrides.copy(apps = updated)), persist = true)
    }
    fun setCredentials(node: String, fields: Map<String, String>?) = work {
        checkEditable()
        val current = mutable.value.selected ?: return@work
        val credentials = if (fields == null) current.overrides.credentials - node else current.overrides.credentials + (node to fields)
        load(current.copy(overrides = current.overrides.copy(credentials = credentials)), persist = true)
    }
    fun selectGroup(group: String, member: String) = work {
        check(runtime.value.status !in listOf(CoreController.Status.STARTING, CoreController.Status.STOPPING))
        val current = mutable.value.selected ?: return@work
        if (runtime.value.status == CoreController.Status.RUNNING) {
            CoreController.select(app, group, member).getOrThrow()
        }
        load(current.copy(overrides = current.overrides.copy(selections = current.overrides.selections + (group to member))), persist = true)
    }
    fun setRoutingMode(mode: RoutingMode, target: String? = null) = work {
        val state = mutable.value
        val record = state.selected ?: return@work
        val status = runtime.value.status
        check(status != CoreController.Status.STARTING && status != CoreController.Status.STOPPING)
        val selectedTarget = target ?: record.overrides.globalTarget
        if (mode == RoutingMode.GLOBAL && selectedTarget !in state.globalTargets) {
            mutable.value = state.copy(message = "请选择可用的代理节点或仅含代理的策略组。")
            return@work
        }
        if (status == CoreController.Status.RUNNING) {
            check(CoreController.activeProfileId == record.id)
            CoreController.changeMode(mode, selectedTarget)
        }
        // Preserve newer resource snapshots written by the background updater.
        val saved = store.saveRouting(record.id, mode, selectedTarget)
        if (status == CoreController.Status.RUNNING) {
            // A running VPN keeps its imported revision until reconnect.
            mutable.value = state.copy(selected = record.copy(overrides = saved.overrides), profiles = store.list())
        } else load(saved)
    }
    fun retryModeReconnect() = work {
        if (runtime.value.reconnectRequired) CoreController.closeConnections().getOrThrow()
    }
    fun connect() = work {
        // Include successfully validated background resource updates on the next connection.
        mutable.value.selected?.let { load(store.read(it.id)) }
        val s = mutable.value
        val text = s.compiled ?: error("配置尚未通过兼容检查")
        val selected = requireNotNull(s.selected)
        val config = prepareGeoip(text, selected.id)
        CoreController.checkConfig(app, config).onFailure { error ->
            mutable.value = mutable.value.copy(message = "内核配置检查失败：" + error.message.orEmpty())
            return@work
        }
        CoreController.start(app, config, selected.name, s.profile, mode = selected.overrides.mode,
            globalTarget = selected.overrides.globalTarget, ruleAttributions = s.ruleAttributions, profileId = selected.id)
    }
    fun disconnect() { CoreController.stop(app) }
    fun closeConnections() = work { CoreController.closeConnections().getOrThrow() }
    fun dismissMessage() { mutable.value = mutable.value.copy(message = "") }

    private fun checkEditable() {
        check(runtime.value.status !in listOf(CoreController.Status.STARTING, CoreController.Status.RUNNING, CoreController.Status.STOPPING)) { "请先断开 VPN 后修改配置或 App 规则" }
    }
    private fun load(record: SavedProfile, refresh: Boolean = false, persist: Boolean = false, rejectErrors: Boolean = false) {
        val resources = ResourceRepository(record.resources, refresh)
        val parsed = ProfileExpander().expand(ProfileParser().parse(record.text, record.name), resources)
        val targets = parsed.profile.globalProxyTargets()
        val overrides = if (parsed.hasErrors) record.overrides else record.overrides.withAvailableTargets(targets)
        val corrected = overrides != record.overrides
        val compiled = if (!parsed.hasErrors) ProfileCompiler().compile(parsed.profile, overrides) else CompileResult(null, emptyList())
        val diagnostic = (parsed.diagnostics + compiled.diagnostics).distinct()
        // A failed resource refresh must not replace the last complete resource snapshot.
        if ((refresh || rejectErrors) && (diagnostic.any { it.severity == Severity.ERROR } || resources.failures.isNotEmpty())) {
            mutable.value = mutable.value.copy(message = "更新未通过检查，保留旧配置和缓存。", candidateDiagnostics = diagnostic)
            return
        }
        val saved = record.copy(resources = resources.cache.toMap(), overrides = overrides,
            updatedAt = if (persist) System.currentTimeMillis() else record.updatedAt)
        if (persist || corrected) store.save(saved)
        mutable.value = mutable.value.copy(
            profiles = if (persist || corrected) store.list() else mutable.value.profiles,
            selected = saved, profile = parsed.profile, diagnostics = diagnostic, candidateDiagnostics = emptyList(),
            ruleAttributions = compiled.ruleAttributions,
            compiled = if (diagnostic.none { it.severity == Severity.ERROR }) compiled.json else null,
            globalTargets = targets,
            message = (resources.failures + listOfNotNull(if (corrected) "原全局代理已从配置移除，已恢复规则模式。" else null)).distinct().joinToString("；")
        )
    }
    private fun prepareGeoip(config: String, profileId: String): String {
        val root = JsonParser.parseString(config).asJsonObject
        root.getAsJsonObject("experimental").getAsJsonObject("cache_file").addProperty("cache_id", "surgebridge-profile/$profileId")
        root.getAsJsonObject("route")?.getAsJsonArray("rule_set")?.forEach { entry ->
            val obj = entry.asJsonObject
            if (obj.get("type")?.asString == "local") {
                val name = File(obj.get("path").asString).name
                require(name.matches(Regex("geoip-[a-z]{2}\\.srs")))
                val target = File(app.noBackupFilesDir, name)
                app.assets.open("geoip/$name").use { input -> target.outputStream().use { input.copyTo(it) } }
                obj.addProperty("path", target.absolutePath)
            }
        }
        return root.toString()
    }
}
