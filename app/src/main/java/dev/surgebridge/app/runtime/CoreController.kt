package dev.surgebridge.app.runtime

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.surgebridge.core.Ipv6Mode
import dev.surgebridge.core.Profile
import dev.surgebridge.core.RuleAttribution
import dev.surgebridge.core.SourceLocation
import dev.surgebridge.core.RoutingMode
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
    data class CoreState(val status: Status = Status.STOPPED, val profileName: String = "", val message: String = "",
        val mode: RoutingMode = RoutingMode.RULE_BASED, val globalTarget: String? = null, val reconnectRequired: Boolean = false)
    data class FamilyStatus(val mode: Ipv6Mode = Ipv6Mode.AUTO, val dualStack: Boolean? = null, val reason: String = "")
    data class RuntimeLog(val time: Long = System.currentTimeMillis(), val message: String)
    data class ConnectionRecord(
        val id: String, val packages: List<String>, val destination: String,
        val domain: String, val network: String, val rule: String, val outbound: String,
        val chain: List<String>, val upload: Long, val download: Long, val closed: Boolean,
        val createdAt: Long = 0, val closedAt: Long? = null, val uid: Int? = null,
        val blocked: Boolean = false, val ruleLocation: SourceLocation? = null,
        val policy: String = "", val routePath: List<String> = emptyList(), val profileId: String? = null
    ) {
        val host: String get() = domain.ifBlank {
            when {
                destination.startsWith("[") -> destination.substringAfter('[').substringBefore(']')
                destination.count { it == ':' } == 1 -> destination.substringBefore(':')
                else -> destination
            }
        }
        val port: Int? get() = when {
            destination.startsWith("[") -> destination.substringAfter("]:", "").toIntOrNull()
            destination.count { it == ':' } == 1 -> destination.substringAfter(':').toIntOrNull()
            else -> null
        }
    }
    internal data class StartRequest(val config: String, val name: String, val profile: Profile?,
        val mode: RoutingMode = RoutingMode.RULE_BASED, val globalTarget: String? = null,
        val ruleAttributions: Map<Int, RuleAttribution> = emptyMap(), val profileId: String? = null,
        val ipv6Mode: Ipv6Mode = Ipv6Mode.AUTO)
    private val requests = ConcurrentHashMap<String, StartRequest>()
    private val secrets = linkedSetOf<String>()
    private val assignment = Regex("(?i)(password|uuid|username|ca-p12|ca-passphrase|token|secret)([\\\"']?\\s*[:=]\\s*)([^,\\s}]+)")
    private val urlCredentials = Regex("(https?://)[^/@\\s]+:[^/@\\s]+@")
    private val querySecret = Regex("([?&](?:token|key|secret|auth)=)[^&\\s]+", RegexOption.IGNORE_CASE)
    private var redactions = emptyList<Pair<String, Regex?>>()
    private val secretKeys = setOf("password", "uuid", "username", "token", "secret", "private_key")
    private val terminalColors = Regex("\u001B\\[[0-9;]*m")
    private val mutableState = MutableStateFlow(CoreState())
    private val mutableFamilyStatus = MutableStateFlow(FamilyStatus())
    val familyStatus = mutableFamilyStatus.asStateFlow()
    internal fun reportFamily(service: SurgeVpnService, status: FamilyStatus) {
        if (activeService === service) mutableFamilyStatus.value = status
    }
    private val mutableLogs = MutableStateFlow<List<RuntimeLog>>(emptyList())
    internal val accounting = TrafficAccounting(android.os.SystemClock::elapsedRealtime)
    val trafficStats: StateFlow<TrafficStats> = accounting.stats
    internal fun initializeTrafficAccounting(context: Context) {
        accounting.initialize { AndroidTrafficStore(context.applicationContext) }
    }
    internal val trafficHistory = TrafficHistory()
    val state: StateFlow<CoreState> = mutableState.asStateFlow()
    val logs: StateFlow<List<RuntimeLog>> = mutableLogs.asStateFlow()
    val connections: StateFlow<List<ConnectionRecord>> = trafficHistory.records
    internal val policyVisible = MutableStateFlow(false)
    private val mutableProxyHealth = MutableStateFlow<Map<String, ProxyHealth>>(emptyMap())
    val proxyHealth: StateFlow<Map<String, ProxyHealth>> = mutableProxyHealth.asStateFlow()
    fun setPolicyVisible(visible: Boolean) { policyVisible.value = visible }
    fun retestProxy(name: String? = null) { activeService?.retestProxy(name) }
    private var healthOwner: SurgeVpnService? = null
    @Synchronized internal fun reportProxyHealth(owner: SurgeVpnService, results: Map<String, ProxyHealth>) {
        if (activeService === owner) {
            healthOwner = owner
            mutableProxyHealth.value = results
        }
    }
    @Synchronized internal fun clearProxyHealth(owner: SurgeVpnService) {
        if (healthOwner === owner) {
            healthOwner = null
            mutableProxyHealth.value = emptyMap()
        }
    }

    @Volatile internal var activeService: SurgeVpnService? = null
    @Volatile internal var activeProfileId: String? = null

    suspend fun checkConfig(context: Context, json: String): Result<Unit> = withContext(Dispatchers.IO) {
        rememberSecrets(json)
        runCatching { ReflectiveLibboxBackend.checkConfig(context.applicationContext, json) }
            .recoverCatching { throw IllegalStateException(sanitize(it.message ?: "Native configuration validation failed")) }
    }

    fun start(context: Context, json: String, profileName: String, profile: Profile? = null,
              mode: RoutingMode = RoutingMode.RULE_BASED, globalTarget: String? = null,
              ruleAttributions: Map<Int, RuleAttribution> = emptyMap(), profileId: String? = null,
              ipv6Mode: Ipv6Mode = Ipv6Mode.AUTO) {
        if (state.value.status == Status.STOPPING) { log("Wait for the previous VPN service to stop."); return }
        rememberSecrets(json)
        val token = UUID.randomUUID().toString()
        requests[token] = StartRequest(json, profileName, profile, mode, globalTarget, ruleAttributions, profileId, ipv6Mode)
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
    suspend fun changeMode(mode: RoutingMode, target: String?) = withContext(Dispatchers.IO) {
        (activeService ?: error("VPN is not running")).setRoutingMode(mode, target)
    }
    internal fun routingConfirmed(mode: RoutingMode, target: String?, reconnectRequired: Boolean = false) {
        mutableState.value = mutableState.value.copy(mode = mode, globalTarget = target, reconnectRequired = reconnectRequired)
    }
    internal fun takeRequest(token: String?): StartRequest? = token?.let(requests::remove)

    internal fun publish(status: Status, name: String = "", message: String = "",
                         mode: RoutingMode = mutableState.value.mode, globalTarget: String? = mutableState.value.globalTarget) {
        val safe = sanitize(message)
        mutableState.value = CoreState(status, name, safe, mode, globalTarget)
        if (safe.isNotBlank()) log(safe)
    }
    @Synchronized internal fun rememberSecrets(json: String) {
        fun scan(value: Any?) {
            when (value) {
                is JSONObject -> value.keys().forEach { key ->
                    val child = value.opt(key)
                    if (key.lowercase() in secretKeys) {
                        (child as? String)?.takeIf { it.isNotEmpty() }?.let(secrets::add)
                    } else scan(child)
                }
                is JSONArray -> (0 until value.length()).forEach { scan(value.opt(it)) }
            }
        }
        val before = secrets.size
        runCatching { scan(JSONObject(json)) }
        if (secrets.size != before) redactions = secrets.sortedByDescending { it.length }.map { secret ->
            secret to if (secret.length >= 6) null else Regex("(?<![A-Za-z0-9])" + Regex.escape(secret) + "(?![A-Za-z0-9])")
        }
    }
    @Synchronized internal fun sanitize(message: String): String {
        // Native config diagnostics can contain credentials; never retain assignment values or URL auth.
        var safe = terminalColors.replace(message, "").replace(assignment, "$1$2[redacted]")
            .replace(urlCredentials, "$1[redacted]@")
            .replace(querySecret, "$1[redacted]")
        redactions.forEach { (secret, shortPattern) ->
            safe = if (shortPattern == null) safe.replace(secret, "[redacted]") else safe.replace(shortPattern, "[redacted]")
        }
        return safe
    }
    @Synchronized internal fun log(message: String) {
        val safe = sanitize(message)
        mutableLogs.value = (mutableLogs.value + RuntimeLog(message = safe.take(2000))).takeLast(300)
    }
}
