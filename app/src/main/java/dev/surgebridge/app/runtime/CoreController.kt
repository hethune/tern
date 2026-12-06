package dev.surgebridge.app.runtime

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.surgebridge.core.Profile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/** One process owns both the activity and VPN service. Credentials never enter an Intent. */
object CoreController {
    enum class Status { STOPPED, STARTING, RUNNING, STOPPING, ERROR }
    data class CoreState(val status: Status = Status.STOPPED, val profileName: String = "", val message: String = "")
    data class RuntimeLog(val time: Long = System.currentTimeMillis(), val message: String)
    data class ConnectionRecord(
        val id: String, val packages: List<String>, val destination: String,
        val domain: String, val network: String, val rule: String, val outbound: String,
        val chain: List<String>, val upload: Long, val download: Long, val closed: Boolean
    )
    internal data class StartRequest(val config: String, val name: String, val profile: Profile?)
    private val requests = ConcurrentHashMap<String, StartRequest>()
    private val secrets = linkedSetOf<String>()
    private val terminalColors = Regex("\u001B\\[[0-9;]*m")
    private val mutableState = MutableStateFlow(CoreState())
    private val mutableLogs = MutableStateFlow<List<RuntimeLog>>(emptyList())
    private val mutableConnections = MutableStateFlow<List<ConnectionRecord>>(emptyList())
    val state: StateFlow<CoreState> = mutableState.asStateFlow()
    val logs: StateFlow<List<RuntimeLog>> = mutableLogs.asStateFlow()
    val connections: StateFlow<List<ConnectionRecord>> = mutableConnections.asStateFlow()
    @Volatile internal var activeService: SurgeVpnService? = null

    suspend fun checkConfig(context: Context, json: String): Result<Unit> = withContext(Dispatchers.IO) {
        rememberSecrets(json)
        runCatching { ReflectiveLibboxBackend.checkConfig(context.applicationContext, json) }
            .recoverCatching { throw IllegalStateException(sanitize(it.message ?: "Native configuration validation failed")) }
    }

    fun start(context: Context, json: String, profileName: String, profile: Profile? = null) {
        if (state.value.status == Status.STOPPING) { log("Wait for the previous VPN service to stop."); return }
        rememberSecrets(json)
        val token = UUID.randomUUID().toString()
        requests[token] = StartRequest(json, profileName, profile)
        publish(Status.STARTING, profileName)
        try {
            ContextCompat.startForegroundService(context, Intent(context, SurgeVpnService::class.java)
                .setAction(SurgeVpnService.ACTION_START).putExtra("request", token))
        } catch (error: Exception) {
            requests.remove(token)
            publish(Status.ERROR, profileName, "Unable to start VPN service: ${error.javaClass.simpleName}")
        }
    }

    fun stop(context: Context) {
        requests.clear()
        activeService?.requestStop() ?: run { context.stopService(Intent(context, SurgeVpnService::class.java)); publish(Status.STOPPED) }
    }

    suspend fun select(context: Context, group: String, member: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { (activeService ?: error("VPN is not running")).select(group, member) }
    }
    suspend fun closeConnections(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { (activeService ?: error("VPN is not running")).closeConnections() }
    }
    internal fun takeRequest(token: String?): StartRequest? = token?.let(requests::remove)
    @Synchronized internal fun resetConnections() { mutableConnections.value = emptyList() }
    @Synchronized internal fun connection(record: ConnectionRecord) {
        mutableConnections.value = (mutableConnections.value.filterNot { it.id == record.id } + record).takeLast(500)
    }
    @Synchronized internal fun connectionDelta(id: String, upload: Long, download: Long, closed: Boolean) {
        mutableConnections.value = mutableConnections.value.map {
            if (it.id == id) it.copy(upload = it.upload + upload, download = it.download + download, closed = it.closed || closed) else it
        }
    }
    internal fun publish(status: Status, name: String = "", message: String = "") {
        val safe = sanitize(message)
        mutableState.value = CoreState(status, name, safe)
        if (safe.isNotBlank()) log(safe)
    }
    @Synchronized private fun rememberSecrets(json: String) {
        fun scan(value: Any?) {
            when (value) {
                is JSONObject -> value.keys().forEach { key ->
                    val child = value.opt(key)
                    if (key.lowercase() in setOf("password", "uuid", "username", "token", "secret", "private_key")) {
                        (child as? String)?.takeIf { it.isNotEmpty() }?.let(secrets::add)
                    } else scan(child)
                }
                is JSONArray -> (0 until value.length()).forEach { scan(value.opt(it)) }
            }
        }
        runCatching { scan(JSONObject(json)) }
    }
    @Synchronized internal fun sanitize(message: String): String {
        // Native config diagnostics can contain credentials; never retain assignment values or URL auth.
        var safe = terminalColors.replace(message, "").replace(Regex("(?i)(password|uuid|username|ca-p12|ca-passphrase|token|secret)([\\\"']?\\s*[:=]\\s*)([^,\\s}]+)"), "$1$2[redacted]")
            .replace(Regex("(https?://)[^/@\\s]+:[^/@\\s]+@"), "$1[redacted]@")
            .replace(Regex("([?&](?:token|key|secret|auth)=)[^&\\s]+", RegexOption.IGNORE_CASE), "$1[redacted]")
        secrets.sortedByDescending { it.length }.forEach { secret ->
            safe = if (secret.length >= 6) safe.replace(secret, "[redacted]") else safe.replace(Regex("(?<![A-Za-z0-9])" + Regex.escape(secret) + "(?![A-Za-z0-9])"), "[redacted]")
        }
        return safe
    }
    @Synchronized internal fun log(message: String) {
        val safe = sanitize(message)
        mutableLogs.value = (mutableLogs.value + RuntimeLog(message = safe.take(2000))).takeLast(300)
    }
}
