package dev.surgebridge.app.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import dev.surgebridge.app.MainActivity
import dev.surgebridge.app.R
import dev.surgebridge.app.displayName
import dev.surgebridge.app.formatTrafficBytes
import dev.surgebridge.core.GroupProbeController
import dev.surgebridge.core.RoutingMode
import dev.surgebridge.core.applyTunnelFamily
import dev.surgebridge.core.globalProxyTargets
import dev.surgebridge.core.globalSelectorTag
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class SurgeVpnService : VpnService() {
    companion object {
        const val ACTION_START = "dev.surgebridge.START"
        const val ACTION_STOP = "dev.surgebridge.STOP"
        private const val CHANNEL = "proxy_connection"
        private const val NOTIFICATION_ID = 71
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutation = Mutex()
    internal val physicalNetworkMonitor by lazy { PhysicalNetworkMonitor(this, scope) }
    private var currentFamily = CoreController.FamilyStatus()
    private var backend: ReflectiveLibboxBackend? = null
    internal var tunDescriptor: ParcelFileDescriptor? = null
    @Volatile private var current: CoreController.StartRequest? = null
    internal val runningProfile get() = current?.profile
    private val liveSelections = mutableMapOf<String, String>()
    private var probeJob: Job? = null
    @Volatile private var probes: ProxyProbeSession? = null
    @Volatile private var networkGeneration = 0L
    @Volatile private var destroyed = false
    @Volatile private var stopping = false
    private val serving get() = !destroyed && !stopping && CoreController.activeService === this

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Proxy connection", NotificationManager.IMPORTANCE_LOW))
        CoreController.activeService = this
        CoreController.reportFamily(this, currentFamily)
        scope.launch {
            physicalNetworkMonitor.family.collect {
                mutation.withLock {
                    val request = current ?: return@withLock
                    val routing = CoreController.state.value
                    if (!serving || routing.status != CoreController.Status.RUNNING) return@withLock
                    // A profile edit or a newer network callback may have superseded the queued value.
                    val decision = physicalNetworkMonitor.family.value
                    if (decision.dualStack == currentFamily.dualStack) {
                        publishFamily(CoreController.FamilyStatus(request.ipv6Mode, decision.dualStack, decision.reason))
                    } else {
                        activate(request.copy(mode = routing.mode, globalTarget = routing.globalTarget), continueSession = true)
                    }
                }
            }
        }
        observeNotification()
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { requestStop(); return START_NOT_STICKY }
        try {
            startForeground(NOTIFICATION_ID, notification("正在连接…"))
        } catch (error: Exception) {
            CoreController.publish(CoreController.Status.ERROR, message = "Android denied foreground VPN startup: ${error.javaClass.simpleName}")
            stopSelf()
            return START_NOT_STICKY
        }
        val request = CoreController.takeRequest(intent?.getStringExtra("request"))
        if (request == null) {
            CoreController.publish(CoreController.Status.ERROR, message = "No prepared configuration. Open the app and connect again.")
            requestStop(preserveError = true)
            return START_NOT_STICKY
        }
        scope.launch { mutation.withLock { activate(request) } }
        // Restarting without in-memory configuration must never create an empty/direct VPN.
        return START_NOT_STICKY
    }
    internal suspend fun applyRules(request: CoreController.StartRequest, familyOnly: Boolean = false, commit: () -> Unit): Boolean = mutation.withLock {
        val state = CoreController.state.value
        check(serving && state.status == CoreController.Status.RUNNING)
        val active = checkNotNull(current)
        check(active.profileId == request.profileId && request.profileId != null)
        check(state.mode == request.mode && state.globalTarget == request.globalTarget)
        // Group selections and the routing switch can be updated live after compilation.
        // A family-only edit uses the installed rules and preserves those live selections.
        val candidate = if (familyOnly) active.copy(mode = state.mode, globalTarget = state.globalTarget,
            ipv6Mode = request.ipv6Mode) else request
        activate(candidate, continueSession = true, commit = commit)
    }

    private fun publishFamily(value: CoreController.FamilyStatus) {
        currentFamily = value
        CoreController.reportFamily(this, value)
    }

    private suspend fun activate(request: CoreController.StartRequest, continueSession: Boolean = false, commit: (() -> Unit)? = null): Boolean {
        if (!serving) return false
        val previous = current
        val previousFamily = currentFamily
        val previousRouting = CoreController.state.value
        val previousSelections = liveSelections.toMap()
        var replacing = false
        try {
            check(prepare(this) == null) { "VPN permission is required" }
            physicalNetworkMonitor.setMode(request.ipv6Mode)
            if (previous == null) physicalNetworkMonitor.start()
            val decision = physicalNetworkMonitor.family.value
            val family = CoreController.FamilyStatus(request.ipv6Mode, decision.dualStack, decision.reason)
            if (continueSession && previous?.copy(mode = request.mode, globalTarget = request.globalTarget, ipv6Mode = request.ipv6Mode) == request &&
                previousFamily.dualStack == family.dualStack) {
                commit?.invoke()
                current = request
                publishFamily(family)
                return true
            }
            val json = applyTunnelFamily(request.config, decision.dualStack)
            ReflectiveLibboxBackend.checkConfig(this, json)
            check(serving) { "Service has stopped" }
            replacing = true
            if (previous != null) CoreController.publish(CoreController.Status.STARTING, request.name)
            stopProbes()
            backend?.close()
            backend = null
            closeTun()
            publishFamily(CoreController.FamilyStatus(request.ipv6Mode, reason = "正在建立隧道"))
            val next = ReflectiveLibboxBackend(this, request.ruleAttributions, request.profileId, continueSession)
            backend = next
            val started = android.os.SystemClock.elapsedRealtime()
            next.start(json)
            CoreController.log("内核启动 ${android.os.SystemClock.elapsedRealtime() - started}ms")
            if (continueSession) {
                restoreRouting(next, request, previousSelections)
            } else {
                check(next.confirmedMode() == request.mode) { "Unexpected initial routing mode" }
            }
            next.awaitReady(decision.dualStack) { serving && backend === next }
            check(serving) { "Service stopped during activation" }
            next.beginAccounting()
            commit?.invoke()
            if (!continueSession) liveSelections.clear()
            current = request
            CoreController.activeProfileId = request.profileId
            publishFamily(family)
            CoreController.log("隧道地址族：${if (decision.dualStack) "IPv4 + IPv6" else "IPv4"} · ${decision.reason}")
            CoreController.publish(CoreController.Status.RUNNING, request.name, mode = request.mode, globalTarget = request.globalTarget)
            startProbes(request, if (continueSession) previousSelections else emptyMap())
            return true
        } catch (error: Exception) {
            if (!serving) return false // Shutdown owns final cleanup.
            if (previous != null) physicalNetworkMonitor.setMode(previous.ipv6Mode)
            if (!replacing && previous != null) {
                publishFamily(previousFamily.copy(reason = "新设置未生效，正在使用原有隧道"))
                CoreController.publish(CoreController.Status.RUNNING, previous.name, "New configuration rejected; existing VPN remains active: ${error.message}")
                return false
            }
            stopProbes()
            backend?.close()
            backend = null
            closeTun()
            if (previous != null && previousFamily.dualStack != null) {
                try {
                    val restored = ReflectiveLibboxBackend(this, previous.ruleAttributions, previous.profileId, continueSession = true)
                    backend = restored
                    restored.start(applyTunnelFamily(previous.config, previousFamily.dualStack))
                    restoreRouting(restored, previous.copy(mode = previousRouting.mode, globalTarget = previousRouting.globalTarget), previousSelections)
                    restored.awaitReady(previousFamily.dualStack) { serving && backend === restored }
                    check(serving) { "Service stopped during recovery" }
                    current = previous
                    CoreController.activeProfileId = previous.profileId
                    restored.beginAccounting()
                    publishFamily(previousFamily.copy(reason = "新设置未生效，已恢复原有隧道"))
                    val reason = if (error is TunnelReadinessTimeout) "${error.message}，已恢复原有隧道。" else
                        "Configuration activation failed; previous configuration restored."
                    CoreController.publish(CoreController.Status.RUNNING, previous.name, reason,
                        previousRouting.mode, previousRouting.globalTarget)
                    startProbes(previous, previousSelections)
                    return false
                } catch (_: Exception) { backend?.close(); backend = null; closeTun() }
            }
            if (!serving) return false
            current = null
            CoreController.activeProfileId = null
            publishFamily(CoreController.FamilyStatus(request.ipv6Mode, reason = "隧道启动失败"))
            CoreController.publish(CoreController.Status.ERROR, request.name, "VPN start failed: ${error.message ?: error.javaClass.simpleName}")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return false
        }
    }

    private fun restoreRouting(native: ReflectiveLibboxBackend, request: CoreController.StartRequest, selections: Map<String, String>) {
        selections.forEach { (group, member) -> native.select(group, member) }
        if (request.mode == RoutingMode.GLOBAL) {
            native.select(requireNotNull(request.profile).globalSelectorTag(), requireNotNull(request.globalTarget))
        }
        if (native.confirmedMode() != request.mode) native.setRoutingMode(request.mode)
    }
    internal fun networkChanged() {
        scope.launch {
            mutation.withLock {
                // The initial snapshot was already used to construct this engine. Coalesce
                // callbacks queued while activation held the mutex, including old generations.
                val latest = physicalNetworkMonitor.generation
                if (!serving || latest == networkGeneration) return@withLock
                networkGeneration = latest
                CoreController.log("底层网络更新 · 代次 $latest")
                backend?.resetProbeNetwork()
                probes?.invalidate()
            }
        }
    }
    internal fun retestProxy(name: String?) { probes?.retest(name) }

    private fun stopProbes() {
        probeJob?.cancel()
        probeJob = null
        probes?.close()
        probes = null
        CoreController.clearProxyHealth(this)
    }

    private fun startProbes(request: CoreController.StartRequest, selections: Map<String, String>) {
        val profile = request.profile ?: return
        val native = backend ?: return
        networkGeneration = physicalNetworkMonitor.generation
        val tests = ProxyProbeSession(profile, scope, CoreController.policyVisible, native::probe, { results ->
            CoreController.reportProxyHealth(this, results)
        })
        probes = tests
        tests.start(dashboardDelayMs = 1_500L)
        val groups = profile.groups.filter { it.type == "fallback" || it.type == "url-test" }
        if (groups.isEmpty()) return
        probeJob = scope.launch {
            val due = mutableMapOf<String, Long>()
            val selected = groups.associate { it.name to (selections[it.name] ?: it.members.first()) }.toMutableMap()
            var generation = networkGeneration
            while (isActive) {
                if (generation != networkGeneration) { due.clear(); generation = networkGeneration }
                val now = android.os.SystemClock.elapsedRealtime()
                for (group in groups) {
                    if (now < (due[group.name] ?: 0L)) continue
                    val intervalMs = ((group.options["interval"]?.toDoubleOrNull() ?: 600.0) * 1000).toLong().coerceAtLeast(1)
                    // Start together so dashboard and group checks share pending work and the same three slots.
                    val batch = group.members.associateWith { tests.test(it, minOf(intervalMs, 1_000L)) }
                    val results = batch.mapValues { (_, task) -> task.await().latencyMs }
                    ensureActive()
                    val chosen = GroupProbeController.choose(group, results, selected[group.name])
                    mutation.withLock {
                        if (serving && backend === native && networkGeneration == generation) {
                            runCatching { native.select(group.name, chosen) }
                                .onSuccess {
                                    selected[group.name] = chosen
                                    liveSelections[group.name] = chosen
                                    CoreController.log("${group.type} ${group.name}: $chosen")
                                }
                                .onFailure { CoreController.log("Automatic group selection failed; previous selection retained.") }
                        }
                    }
                    due[group.name] = android.os.SystemClock.elapsedRealtime() + intervalMs
                }
                val untilNext = due.values.fold(1000L) { wait, deadline -> minOf(wait, deadline - android.os.SystemClock.elapsedRealtime()) }
                delay(untilNext.coerceAtLeast(1))
            }
        }
    }
    suspend fun select(group: String, member: String) = mutation.withLock {
        check(serving) { "VPN is stopping" }
        check(current?.profile?.groups?.firstOrNull { it.name == group }?.let { member in it.members } != false) { "Member is not part of group" }
        (backend ?: error("VPN is not running")).select(group, member)
        liveSelections[group] = member
    }
    suspend fun setRoutingMode(mode: RoutingMode, target: String?) = mutation.withLock {
        check(serving) { "VPN is stopping" }
        val native = backend ?: error("VPN is not running")
        val profile = current?.profile ?: error("Profile unavailable")
        val old = CoreController.state.value
        check(old.status == CoreController.Status.RUNNING)
        if (mode == old.mode && target == old.globalTarget) return@withLock
        if (mode == RoutingMode.GLOBAL) {
            require(target != null && target in profile.globalProxyTargets()) { "Select an available proxy" }
            native.select(profile.globalSelectorTag(), target)
        }
        native.setRoutingMode(mode)
        // Publish the observed result even if closing an existing flow subsequently fails.
        CoreController.routingConfirmed(mode, target)
        try {
            native.closeConnections()
        } catch (_: Exception) {
            CoreController.routingConfirmed(mode, target, reconnectRequired = true)
        }
    }
    suspend fun closeConnections() = mutation.withLock {
        (backend ?: error("VPN is not running")).closeConnections()
        val state = CoreController.state.value
        if (state.reconnectRequired) CoreController.routingConfirmed(state.mode, state.globalTarget)
    }
    fun requestStop(preserveError: Boolean = false) {
        stopping = true
        scope.launch { mutation.withLock {
            if (!preserveError) CoreController.publish(CoreController.Status.STOPPING)
            cleanup()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } }
    }
    private fun cleanup() {
        physicalNetworkMonitor.stop()
        stopProbes()
        backend?.close(); backend = null
        closeTun(); current = null
        publishFamily(CoreController.FamilyStatus())
    }
    internal fun closeTun() { runCatching { tunDescriptor?.close() }; tunDescriptor = null }
    override fun onRevoke() { requestStop(); super.onRevoke() }
    override fun onDestroy() {
        destroyed = true
        scope.cancel()
        val owner = CoreController.activeService === this
        val preserveError = CoreController.state.value.status == CoreController.Status.ERROR
        if (owner) {
            CoreController.reportFamily(this, CoreController.FamilyStatus())
            if (!preserveError) CoreController.publish(CoreController.Status.STOPPING)
            CoreController.activeService = null
            CoreController.activeProfileId = null
        }
        // Android may destroy a service while a native probe is in progress. Do not
        // wait for its bounded socket timeout on the Android main thread.
        val finalizer = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        finalizer.launch {
            mutation.withLock { cleanup() }
            if (owner && !preserveError && CoreController.activeService == null) CoreController.publish(CoreController.Status.STOPPED)
            finalizer.cancel()
        }
        super.onDestroy()
    }
    private data class NotificationText(val speeds: String, val expanded: String)

    private fun observeNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        scope.launch {
            combine(CoreController.state, CoreController.trafficStats) { state, traffic ->
                if (state.status != CoreController.Status.RUNNING) return@combine null
                fun rate(value: Long?) = value?.takeIf { traffic.running }?.let { formatTrafficBytes(it) + "/s" } ?: "—"
                val speeds = "↓ ${rate(traffic.downloadBytesPerSecond)}    ↑ ${rate(traffic.uploadBytesPerSecond)}"
                val download = if (traffic.running) formatTrafficBytes(traffic.sessionDownload) else "—"
                val upload = if (traffic.running) formatTrafficBytes(traffic.sessionUpload) else "—"
                val expanded = "$speeds\n${state.profileName} · ${state.mode.displayName}\n本次连接    ↓ $download    ↑ $upload"
                NotificationText(speeds, expanded)
            }.distinctUntilChanged().collect { content ->
                if (content != null) mutation.withLock {
                    // Serialize with shutdown so a late sample cannot recreate a removed notification.
                    if (!destroyed && current != null && CoreController.state.value.status == CoreController.Status.RUNNING) {
                        manager.notify(NOTIFICATION_ID, notification(content.speeds, content.expanded))
                    }
                }
            }
        }
    }

    private fun notification(text: String, expanded: String? = null): Notification {
        val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val home = Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_SHOW_HOME)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val launch = PendingIntent.getActivity(this, 1, home, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_tern)
            .setContentTitle(getString(R.string.app_name)).setContentText(text)
            .apply { if (expanded != null) setStyle(NotificationCompat.BigTextStyle().bigText(expanded)) }
            .setOnlyAlertOnce(true).setSilent(true).setShowWhen(false).setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(launch).addAction(0, "断开", stop).build()
    }
}
