package dev.surgebridge.app.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import dev.surgebridge.core.GroupProbeController
import kotlinx.coroutines.*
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
    private var current: CoreController.StartRequest? = null
    private var probeJob: Job? = null
    @Volatile private var networkGeneration = 0L
    @Volatile private var destroyed = false

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Proxy connection", NotificationManager.IMPORTANCE_LOW))
        CoreController.activeService = this
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { requestStop(); return START_NOT_STICKY }
        try {
            startForeground(NOTIFICATION_ID, notification("Starting"))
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
    private fun activate(request: CoreController.StartRequest) {
        val previous = current
        var replacing = false
        try {
            check(!destroyed) { "Service has stopped" }
            check(prepare(this) == null) { "VPN permission is required" }
            ReflectiveLibboxBackend.checkConfig(this, request.config)
            replacing = true
            probeJob?.cancel()
            backend?.close()
            backend = null
            closeTun()
            val next = ReflectiveLibboxBackend(this)
            backend = next
            next.start(request.config)
            check(!destroyed) { "Service stopped during activation" }
            current = request
            CoreController.publish(CoreController.Status.RUNNING, request.name)
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(request.name))
            startProbes(request)
        } catch (error: Exception) {
            if (!replacing && previous != null && !destroyed) {
                CoreController.publish(CoreController.Status.RUNNING, previous.name, "New configuration rejected; existing VPN remains active: ${error.message}")
                return
            }
            backend?.close()
            backend = null
            closeTun()
            if (previous != null && previous !== request && !destroyed) {
                try {
                    val restored = ReflectiveLibboxBackend(this)
                    backend = restored
                    restored.start(previous.config)
                    current = previous
                    CoreController.publish(CoreController.Status.RUNNING, previous.name, "Configuration activation failed; previous configuration restored.")
                    startProbes(previous)
                    return
                } catch (_: Exception) { backend?.close(); backend = null; closeTun() }
            }
            current = null
            CoreController.publish(CoreController.Status.ERROR, request.name, "VPN start failed: ${error.message ?: error.javaClass.simpleName}")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }
    internal fun networkChanged() { networkGeneration++ }
    private fun startProbes(request: CoreController.StartRequest) {
        val profile = request.profile ?: return
        val groups = profile.groups.filter { it.type == "fallback" || it.type == "url-test" }
        if (groups.isEmpty()) return
        val native = backend ?: return
        probeJob = scope.launch {
            val due = mutableMapOf<String, Long>()
            val selected = groups.associate { it.name to it.members.first() }.toMutableMap()
            var generation = networkGeneration
            while (isActive) {
                if (generation != networkGeneration) { due.clear(); generation = networkGeneration }
                val now = android.os.SystemClock.elapsedRealtime()
                for (group in groups) {
                    if (now < (due[group.name] ?: 0L)) continue
                    val results = mutableMapOf<String, Long?>()
                    for (member in group.members) {
                        ensureActive()
                        val policy = profile.proxies.firstOrNull { it.name == member }
                        val timeout = (policy?.options?.get("test-timeout")?.toDoubleOrNull() ?: profile.general["test-timeout"]?.toDoubleOrNull() ?: 5.0).times(1000).toLong()
                        val url = policy?.options?.get("test-url") ?: profile.general[if (member == "DIRECT") "internet-test-url" else "proxy-test-url"] ?: "https://www.gstatic.com/generate_204"
                        results[member] = runCatching { native.probe(member, url, timeout) }.getOrNull()
                    }
                    ensureActive()
                    val chosen = GroupProbeController.choose(group, results, selected[group.name])
                    mutation.withLock {
                        if (current === request && backend === native) {
                            runCatching { native.select(group.name, chosen) }
                                .onSuccess { selected[group.name] = chosen; CoreController.log("${group.type} ${group.name}: $chosen") }
                                .onFailure { CoreController.log("Automatic group selection failed; previous selection retained.") }
                        }
                    }
                    due[group.name] = android.os.SystemClock.elapsedRealtime() + ((group.options["interval"]?.toDoubleOrNull() ?: 600.0) * 1000).toLong().coerceAtLeast(1)
                }
                val untilNext = due.values.fold(1000L) { wait, deadline -> minOf(wait, deadline - android.os.SystemClock.elapsedRealtime()) }
                delay(untilNext.coerceAtLeast(1))
            }
        }
    }
    suspend fun select(group: String, member: String) = mutation.withLock {
        check(current?.profile?.groups?.firstOrNull { it.name == group }?.let { member in it.members } != false) { "Member is not part of group" }
        (backend ?: error("VPN is not running")).select(group, member)
    }
    suspend fun closeConnections() = mutation.withLock { (backend ?: error("VPN is not running")).closeConnections() }
    fun requestStop(preserveError: Boolean = false) {
        scope.launch { mutation.withLock {
            if (!preserveError) CoreController.publish(CoreController.Status.STOPPING)
            cleanup()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } }
    }
    private fun cleanup() {
        probeJob?.cancel(); probeJob = null
        backend?.close(); backend = null
        closeTun(); current = null
    }
    internal fun closeTun() { runCatching { tunDescriptor?.close() }; tunDescriptor = null }
    override fun onRevoke() { requestStop(); super.onRevoke() }
    override fun onDestroy() {
        destroyed = true
        scope.cancel()
        if (CoreController.activeService === this) CoreController.activeService = null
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
    private fun notification(text: String): Notification {
        val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val launch = packageManager.getLaunchIntentForPackage(packageName)?.let { PendingIntent.getActivity(this, 1, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Surge Bridge").setContentText(text).setOngoing(true)
            .setContentIntent(launch).addAction(0, "Disconnect", stop).build()
    }
}
