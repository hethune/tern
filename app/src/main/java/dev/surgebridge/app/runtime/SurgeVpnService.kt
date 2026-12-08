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
    private var backend: ReflectiveLibboxBackend? = null
    internal var tunDescriptor: ParcelFileDescriptor? = null
    @Volatile private var current: CoreController.StartRequest? = null
    internal val runningProfile get() = current?.profile
    private val liveSelections = mutableMapOf<String, String>()
    private var probeJob: Job? = null
    @Volatile private var probes: ProxyProbeSession? = null
    @Volatile private var networkGeneration = 0L
    @Volatile private var destroyed = false

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Proxy connection", NotificationManager.IMPORTANCE_LOW))
        CoreController.activeService = this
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
    internal suspend fun applyRules(request: CoreController.StartRequest, commit: () -> Unit): Boolean = mutation.withLock {
        val state = CoreController.state.value
        check(!destroyed && CoreController.activeService === this && state.status == CoreController.Status.RUNNING)
        check(current?.profileId == request.profileId && request.profileId != null)
        check(state.mode == request.mode && state.globalTarget == request.globalTarget)
        activate(request, commit)
    }

    private fun activate(request: CoreController.StartRequest, commit: (() -> Unit)? = null): Boolean {
        val previous = current
        val previousRouting = CoreController.state.value
        val previousSelections = liveSelections.toMap()
        var replacing = false
        try {
            check(!destroyed) { "Service has stopped" }
            check(prepare(this) == null) { "VPN permission is required" }
            ReflectiveLibboxBackend.checkConfig(this, request.config)
            replacing = true
            stopProbes()
            backend?.close()
            backend = null
            closeTun()
            val next = ReflectiveLibboxBackend(this, request.ruleAttributions, request.profileId, continueSession = commit != null)
            backend = next
            next.start(request.config)
            if (commit != null) previousSelections.forEach { (group, member) -> next.select(group, member) }
            check(next.confirmedMode() == request.mode) { "Unexpected initial routing mode" }
            check(!destroyed) { "Service stopped during activation" }
            next.beginAccounting()
            startProbes(request, if (commit != null) previousSelections else emptyMap())
            commit?.invoke()
            if (commit == null) liveSelections.clear()
            current = request
            CoreController.activeProfileId = request.profileId
            CoreController.publish(CoreController.Status.RUNNING, request.name, mode = request.mode, globalTarget = request.globalTarget)
            return true
        } catch (error: Exception) {
            if (!replacing && previous != null && !destroyed) {
                CoreController.publish(CoreController.Status.RUNNING, previous.name, "New configuration rejected; existing VPN remains active: ${error.message}")
                return false
            }
            stopProbes()
            backend?.close()
            backend = null
            closeTun()
            if (previous != null && previous !== request && !destroyed) {
                try {
                    val restored = ReflectiveLibboxBackend(this, previous.ruleAttributions, previous.profileId, continueSession = true)
                    backend = restored
                    restored.start(previous.config)
                    previousSelections.forEach { (group, member) -> restored.select(group, member) }
                    current = previous
                    CoreController.activeProfileId = previous.profileId
                    if (previousRouting.mode == RoutingMode.GLOBAL) {
                        restored.select(requireNotNull(previous.profile).globalSelectorTag(), requireNotNull(previousRouting.globalTarget))
                    }
                    restored.setRoutingMode(previousRouting.mode)
                    restored.beginAccounting()
                    CoreController.publish(CoreController.Status.RUNNING, previous.name, "Configuration activation failed; previous configuration restored.",
                        previousRouting.mode, previousRouting.globalTarget)
                    startProbes(previous, previousSelections)
                    return false
                } catch (_: Exception) { backend?.close(); backend = null; closeTun() }
            }
            current = null
            CoreController.activeProfileId = null
            CoreController.publish(CoreController.Status.ERROR, request.name, "VPN start failed: ${error.message ?: error.javaClass.simpleName}")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return false
        }
    }
    internal fun networkChanged() {
        scope.launch {
            mutation.withLock {
                networkGeneration++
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
        val tests = ProxyProbeSession(profile, scope, CoreController.policyVisible, native::probe, { results ->
            CoreController.reportProxyHealth(this, results)
        })
        probes = tests
        tests.start()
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
                        if (current === request && backend === native && networkGeneration == generation) {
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
        check(current?.profile?.groups?.firstOrNull { it.name == group }?.let { member in it.members } != false) { "Member is not part of group" }
        (backend ?: error("VPN is not running")).select(group, member)
        liveSelections[group] = member
    }
    suspend fun setRoutingMode(mode: RoutingMode, target: String?) = mutation.withLock {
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
        scope.launch { mutation.withLock {
            if (!preserveError) CoreController.publish(CoreController.Status.STOPPING)
            cleanup()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } }
    }
    private fun cleanup() {
        stopProbes()
        backend?.close(); backend = null
        closeTun(); current = null
    }
    internal fun closeTun() { runCatching { tunDescriptor?.close() }; tunDescriptor = null }
    override fun onRevoke() { requestStop(); super.onRevoke() }
    override fun onDestroy() {
        destroyed = true
        scope.cancel()
        if (CoreController.activeService === this) {
            CoreController.activeService = null
            CoreController.activeProfileId = null
        }
        // Android may destroy a service while a native probe is in progress. Do not
        // wait for its bounded socket timeout on the Android main thread.
        val preserveError = CoreController.state.value.status == CoreController.Status.ERROR
        if (!preserveError) CoreController.publish(CoreController.Status.STOPPING)
        val finalizer = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        finalizer.launch {
            mutation.withLock { cleanup() }
            if (!preserveError && CoreController.activeService == null) CoreController.publish(CoreController.Status.STOPPED)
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
