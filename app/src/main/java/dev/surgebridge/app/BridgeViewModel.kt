package dev.surgebridge.app

import android.app.Application
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Trace
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonParser
import dev.surgebridge.app.data.*
import dev.surgebridge.app.runtime.CoreController
import dev.surgebridge.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private inline fun <T> measured(section: String, block: () -> T): T {
    Trace.beginSection(section)
    return try { block() } finally { Trace.endSection() }
}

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
    val appsLoading: Boolean = true,
    val busy: Boolean = false,
    val message: String = ""
)

class BridgeViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val store = ProfileStore(app)
    private val mutex = Mutex()
    private val mutable = MutableStateFlow(ScreenState(busy = true))
    private val geoip = GeoipAssets(app)
    private var compiledFrom: SavedProfile? = null
    private var appScan: Job? = null
    val screen = mutable.asStateFlow()
    val runtime = CoreController.state
    val logs = CoreController.logs
    private fun work(block: suspend () -> Unit) = viewModelScope.launch {
        mutex.withLock {
            mutable.value = mutable.value.copy(busy = true, message = "")
            try { withContext(Dispatchers.IO) { block() } }
            catch (e: Exception) {
                val message = when {
                    e is RuleEditError -> e.message.orEmpty()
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
        val home = work {
            CoreController.initializeTrafficAccounting(app)
            val selected = measured("Tern.readSelectedProfile") { store.initial(CoreController.activeProfileId) }
            selected?.let { load(it) }
        }
        viewModelScope.launch(Dispatchers.IO) {
            home.join()
            ResourceUpdateWorker.schedule(app)
        }
    }

    fun loadApps() {
        if (appScan?.isActive == true || mutable.value.apps.isNotEmpty()) return
        appScan = viewModelScope.launch {
            val installed = withContext(Dispatchers.IO) {
                measured("Tern.installedApps") {
                    val pm = app.packageManager
                    try {
                        pm.getInstalledApplications(0).filter { it.packageName != app.packageName }.map {
                            InstalledApp(pm.getApplicationLabel(it).toString(), it.packageName, it.uid,
                                it.flags and ApplicationInfo.FLAG_SYSTEM != 0)
                        }.sortedBy { it.label.lowercase() }
                    } catch (_: Exception) { null }
                }
            }
            mutex.withLock {
                val state = mutable.value
                mutable.value = state.copy(apps = installed.orEmpty(), appsLoading = false,
                    message = if (installed == null) "无法读取应用列表，请重新打开 App 页。" else state.message)
            }
        }
    }

    fun loadProfiles() = work {
        mutable.value = mutable.value.copy(profiles = store.list())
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
    fun setAppPolicy(packageName: String, policy: String?, expectedProfileId: String? = screen.value.selected?.id,
                     onApplied: () -> Unit = {}) = editOverrides(expectedProfileId, onApplied) { overrides ->
        // Recheck UID membership at commit time, even if the app list is still loading.
        val pm = app.packageManager
        val uid = try { pm.getApplicationInfo(packageName, 0).uid }
            catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                throw RuleEditError("找不到此应用，请重新搜索。")
            }
        val siblings = pm.getPackagesForUid(uid).orEmpty().filterNot { it == app.packageName }.toSet()
        if (packageName !in siblings) throw RuleEditError("应用已更改，请重新搜索。")
        val remaining = overrides.apps.filter { it.packageName !in siblings }
        overrides.copy(apps = if (policy == null) remaining else remaining + siblings.map { AppOverride(it, policy) })
    }

    fun setDomainPolicy(host: String, suffix: Boolean, policy: String?, expectedProfileId: String,
                        onApplied: () -> Unit = {}) = editOverrides(expectedProfileId, onApplied) { overrides ->
        overrides.withDomainPolicy(host, suffix, policy)
    }

    private class RuleEditError(message: String) : Exception(message)

    fun setIpv6Mode(expectedId: String, mode: Ipv6Mode?) =
        editOverrides(expectedId, familyOnly = true) { it.copy(ipv6Mode = mode) }

    private fun editOverrides(expectedId: String?, onApplied: () -> Unit = {}, familyOnly: Boolean = false, update: (RuntimeOverrides) -> RuntimeOverrides) = work {
        val label = if (familyOnly) "IPv6 设置" else "规则"
        val state = mutable.value
        val selected = state.selected?.takeIf { it.id == expectedId }
            ?: throw RuleEditError("配置已切换，请重新打开设置。")
        val liveState = runtime.value
        val status = liveState.status
        if (status == CoreController.Status.STARTING || status == CoreController.Status.STOPPING)
            throw RuleEditError("连接状态正在切换，请稍后重试。")
        val running = status == CoreController.Status.RUNNING
        val service = CoreController.activeService
        if (running && (service == null || CoreController.activeProfileId != expectedId))
            throw RuleEditError("当前连接使用其他配置，请重新打开编辑器。")
        val original = store.read(selected.id)
        val candidate = prepare(original.copy(overrides = update(original.overrides)), refresh = false, stamp = true)
        val commit = {
            if (!store.compareAndSave(original, candidate.saved))
                throw RuleEditError("配置已更新，请重试。")
        }
        if (candidate.compiled.json == null || candidate.hasErrors) {
            // Offline, allow an invalid profile to be repaired one rule at a time.
            // Only accept a strict reduction of existing errors; never add another broken rule.
            val oldErrors = if (running) emptySet() else prepare(original, refresh = false, stamp = false)
                .diagnostics.filter { it.severity == Severity.ERROR }.toSet()
            val newErrors = candidate.diagnostics.filter { it.severity == Severity.ERROR }.toSet()
            if (!running && runtime.value.status == status && candidate.failures.isEmpty() &&
                oldErrors.containsAll(newErrors) && newErrors.size < oldErrors.size) {
                commit()
                show(candidate, refreshList = true)
                mutable.value = mutable.value.copy(message = "规则已保存，配置中还有其他错误需要修复。")
                withContext(Dispatchers.Main.immediate) { onApplied() }
            } else {
                mutable.value = state.copy(candidateDiagnostics = candidate.diagnostics,
                    message = "${label}未保存，请查看配置兼容报告。")
            }
            return@work
        }
        // A background resource refresh may prepare a different profile for the next
        // reconnect. Keep the live rules, mode and global selector on that engine's revision.
        val liveProfile = if (running) service?.runningProfile ?: throw RuleEditError("连接已结束。") else candidate.profile
        val storedOverrides = candidate.saved.overrides
        val liveOverrides = if (running) storedOverrides.copy(mode = liveState.mode, globalTarget = liveState.globalTarget)
            else storedOverrides
        val compiled = if (liveProfile == candidate.profile && liveOverrides == storedOverrides) candidate.compiled
            else ProfileCompiler().compile(liveProfile, liveOverrides)
        val config = prepareGeoip(compiled.json ?: throw RuleEditError("当前连接的配置不支持这个出口。"), selected.id)
        if (running) {
            // The service validates the final tunnel config before touching the current engine.
            CoreController.rememberSecrets(config)
            val request = CoreController.StartRequest(config, selected.name, liveProfile, liveOverrides.mode,
                liveOverrides.globalTarget, compiled.ruleAttributions, selected.id, liveProfile.effectiveIpv6Mode(liveOverrides))
            if (!requireNotNull(service).applyRules(request, familyOnly, commit)) {
                throw RuleEditError(if (runtime.value.status == CoreController.Status.RUNNING)
                    "${label}应用失败，原配置正在运行。" else "${label}应用失败，VPN 已停止。")
            }
        } else {
            if (CoreController.checkConfig(app, config).isFailure) throw RuleEditError("内核校验失败，${label}未保存。")
            if (runtime.value.status != status) throw RuleEditError("连接状态已改变，请重试。")
            commit()
        }
        val displayed = candidate.saved.copy(overrides = liveOverrides)
        show(candidate.copy(saved = displayed, profile = liveProfile, compiled = compiled), refreshList = true)
        // A running session can intentionally use different resources from the saved snapshot.
        if (liveProfile != candidate.profile || liveOverrides != storedOverrides) compiledFrom = null
        val message = when {
            !familyOnly && liveOverrides.mode != RoutingMode.RULE_BASED -> "规则已保存，切回规则分流后生效。"
            running -> "${label}已应用。"
            else -> "${label}已保存，下次连接时生效。"
        }
        mutable.value = mutable.value.copy(message = if (running && liveOverrides.mode != storedOverrides.mode)
            "$message 更新后的配置将在下次连接时使用规则分流。" else message)
        withContext(Dispatchers.Main.immediate) { onApplied() }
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
            compiledFrom = null
            mutable.value = state.copy(selected = record.copy(overrides = saved.overrides), profiles = refreshedProfiles(saved))
        } else load(saved)
    }
    fun retryModeReconnect() = work {
        if (runtime.value.reconnectRequired) CoreController.closeConnections().getOrThrow()
    }
    fun connect() = work {
        // Include successfully validated background resource updates on the next connection.
        mutable.value.selected?.let { selected ->
            val latest = measured("Tern.readSelectedProfile") { store.read(selected.id) }
            if (latest != compiledFrom) load(latest)
        }
        val s = mutable.value
        val text = s.compiled ?: error("配置尚未通过兼容检查")
        val selected = requireNotNull(s.selected)
        val config = prepareGeoip(text, selected.id)
        CoreController.start(app, config, selected.name, s.profile, mode = selected.overrides.mode,
            globalTarget = selected.overrides.globalTarget, ruleAttributions = s.ruleAttributions, profileId = selected.id,
            ipv6Mode = requireNotNull(s.profile).effectiveIpv6Mode(selected.overrides))
    }
    fun disconnect() { CoreController.stop(app) }
    fun closeConnections() = work { CoreController.closeConnections().getOrThrow() }
    fun dismissMessage() { mutable.value = mutable.value.copy(message = "") }

    private fun checkEditable() {
        check(runtime.value.status !in listOf(CoreController.Status.STARTING, CoreController.Status.RUNNING, CoreController.Status.STOPPING)) { "请先断开 VPN 后修改配置" }
    }
    private data class Prepared(val saved: SavedProfile, val profile: Profile, val compiled: CompileResult,
                                val diagnostics: List<Diagnostic>, val failures: List<String>, val corrected: Boolean) {
        val hasErrors get() = diagnostics.any { it.severity == Severity.ERROR } || failures.isNotEmpty()
    }

    private fun prepare(record: SavedProfile, refresh: Boolean, stamp: Boolean): Prepared {
        val resources = ResourceRepository(record.resources, refresh)
        val parsed = ProfileExpander().expand(ProfileParser().parse(record.text, record.name), resources)
        val overrides = if (parsed.hasErrors) record.overrides else record.overrides.withAvailableTargets(parsed.profile.globalProxyTargets())
        val compiled = if (!parsed.hasErrors) ProfileCompiler().compile(parsed.profile, overrides) else CompileResult(null, emptyList())
        val saved = record.copy(resources = resources.cache.toMap(), overrides = overrides,
            updatedAt = if (stamp) System.currentTimeMillis() else record.updatedAt)
        return Prepared(saved, parsed.profile, compiled, (parsed.diagnostics + compiled.diagnostics).distinct(),
            resources.failures, overrides != record.overrides)
    }

    private fun load(record: SavedProfile, refresh: Boolean = false, persist: Boolean = false, rejectErrors: Boolean = false) {
        val prepared = measured("Tern.prepareProfile") { prepare(record, refresh, stamp = persist) }
        if ((refresh || rejectErrors) && prepared.hasErrors) {
            mutable.value = mutable.value.copy(message = "更新未通过检查，保留旧配置和缓存。", candidateDiagnostics = prepared.diagnostics)
            return
        }
        val write = persist || prepared.corrected
        if (write) store.save(prepared.saved)
        show(prepared, refreshList = write)
    }

    private fun refreshedProfiles(saved: SavedProfile): List<SavedProfile> =
        (mutable.value.profiles.filterNot { it.id == saved.id } + saved).sortedByDescending { it.updatedAt }

    private fun show(prepared: Prepared, refreshList: Boolean) {
        store.rememberSelection(prepared.saved.id)
        compiledFrom = prepared.saved.takeIf { !prepared.hasErrors && prepared.compiled.json != null }
        mutable.value = mutable.value.copy(
            profiles = if (refreshList) refreshedProfiles(prepared.saved) else mutable.value.profiles,
            selected = prepared.saved, profile = prepared.profile, diagnostics = prepared.diagnostics, candidateDiagnostics = emptyList(),
            ruleAttributions = prepared.compiled.ruleAttributions,
            compiled = prepared.compiled.json?.takeIf { prepared.diagnostics.none { d -> d.severity == Severity.ERROR } },
            globalTargets = prepared.profile.globalProxyTargets(),
            message = (prepared.failures + listOfNotNull(if (prepared.corrected) "原全局代理已从配置移除，已恢复规则模式。" else null)).distinct().joinToString("；")
        )
    }
    private fun prepareGeoip(config: String, profileId: String): String = measured("Tern.prepareGeoip") {
        val root = JsonParser.parseString(config).asJsonObject
        root.getAsJsonObject("experimental").getAsJsonObject("cache_file").addProperty("cache_id", "surgebridge-profile/$profileId")
        root.getAsJsonObject("route")?.getAsJsonArray("rule_set")?.forEach { entry ->
            val obj = entry.asJsonObject
            if (obj.get("type")?.asString == "local") {
                obj.addProperty("path", geoip.materialize(obj.get("path").asString.substringAfterLast('/')).absolutePath)
            }
        }
        root.toString()
    }
}
