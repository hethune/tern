package dev.surgebridge.app.runtime

import android.content.Context
import android.net.*
import android.os.Process
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.system.OsConstants
import dev.surgebridge.app.R
import dev.surgebridge.core.RoutingMode
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.net.NetworkInterface as JavaInterface
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Isolates the gomobile ABI. Reflection also lets a configuration-only build explain a
 * missing native artifact instead of installing a fake VPN. All calls target the pinned
 * 1.14.4 API; an unknown ABI fails before TUN activation.
 */
internal class ReflectiveLibboxBackend(
    private val service: SurgeVpnService,
    private val ruleAttributions: Map<Int, dev.surgebridge.core.RuleAttribution> = emptyMap(),
    private val profileId: String? = null,
    private val continueSession: Boolean = false
) {
    private var trafficSession: Long? = null
    companion object {
        const val VERSION = "1.14.4"
        private const val PREFIX = "io.nekohasekai.libbox."
        @Volatile private var initialized = false
        @Synchronized private fun setup(context: Context) {
            if (initialized) return
            val api = try { Class.forName(PREFIX + "Libbox") } catch (e: Throwable) {
                throw IllegalStateException("Native proxy engine is unavailable. Build app/libs/libbox.aar with scripts/build-libbox.sh.", e)
            }
            Class.forName("go.Seq").getMethod("setContext", Context::class.java).invoke(null, context.applicationContext)
            val version = invoke(api, "version") as String
            require(version.removePrefix("v") == VERSION) { "Unsupported native engine version; expected $VERSION" }
            require(clazz("CommandServer").methods.any { it.name.equals("newBridgeProber", true) }) { "Native engine lacks the proxy probe extension; rebuild libbox.aar." }
            require(clazz("CommandServer").methods.any { it.name.equals("bridgeRoutingMode", true) }) { "Native engine lacks routing mode readback; rebuild libbox.aar." }
            require(clazz("Connection").methods.any { it.name == "getRuleOrdinal" }) { "Native engine lacks rule attribution; rebuild libbox.aar." }
            require(clazz("CommandServer").methods.any { it.name.equals("bridgeCloseWithTrafficTotals", true) }) { "Native engine lacks final traffic accounting; rebuild libbox.aar." }
            val root = File(context.noBackupFilesDir, "core").apply { mkdirs() }
            val temp = File(context.cacheDir, "core").apply { mkdirs() }
            val options = construct("SetupOptions")
            set(options, "BasePath", root.absolutePath)
            set(options, "WorkingPath", root.absolutePath)
            set(options, "TempPath", temp.absolutePath)
            set(options, "FixAndroidStack", true)
            set(options, "LogMaxLines", 300L)
            set(options, "Debug", false)
            set(options, "CrashReportSource", "surgebridge")
            set(options, "CommandServerListenPort", 0)
            set(options, "CommandServerSecret", java.util.UUID.randomUUID().toString())
            invoke(api, "setup", options)
            initialized = true
        }
        fun checkConfig(context: Context, json: String) { setup(context); invoke(clazz("Libbox"), "checkConfig", json) }
        private fun clazz(name: String): Class<*> = Class.forName(PREFIX + name)
        private fun construct(name: String, vararg args: Any?): Any {
            val ctor = clazz(name).constructors.firstOrNull { matches(it.parameterTypes, args) }
                ?: error("Incompatible native constructor: $name")
            return try { ctor.newInstance(*convert(ctor.parameterTypes, args)) } catch (e: InvocationTargetException) { throw nativeError(e) }
        }
        private fun nativeError(error: InvocationTargetException): RuntimeException = IllegalStateException(error.targetException.message ?: "Native operation failed", error.targetException)
        private fun matches(types: Array<Class<*>>, args: Array<out Any?>): Boolean = types.size == args.size && types.indices.all { i ->
            args[i] == null || types[i].isInstance(args[i]) || (types[i].isPrimitive && (args[i] is Number || args[i] is Boolean))
        }
        private fun convert(types: Array<Class<*>>, args: Array<out Any?>): Array<Any?> = Array(args.size) { i ->
            val value = args[i]
            if (value is Number) when (types[i]) { java.lang.Integer.TYPE -> value.toInt(); java.lang.Long.TYPE -> value.toLong(); java.lang.Short.TYPE -> value.toShort(); else -> value } else value
        }
        private fun invoke(receiver: Any, name: String, vararg args: Any?): Any? {
            // gomobile returns non-public proxy classes for Go-owned interface values.
            // Invoke their public interface methods so Java access checks succeed on ART.
            val type = if (receiver is Class<*>) receiver else receiver.javaClass.let { actual ->
                if (java.lang.reflect.Modifier.isPublic(actual.modifiers)) actual
                else actual.interfaces.firstOrNull { it.name.startsWith(PREFIX) } ?: actual
            }
            val method = type.methods.firstOrNull { it.name.equals(name, true) && matches(it.parameterTypes, args) }
                ?: error("Incompatible native method: ${type.simpleName}.$name")
            return try { method.invoke(if (receiver is Class<*>) null else receiver, *convert(method.parameterTypes, args)) }
            catch (e: InvocationTargetException) { throw nativeError(e) }
        }
        private fun get(receiver: Any, field: String): Any? = invoke(receiver, "get$field")
        private fun set(receiver: Any, field: String, value: Any?) { invoke(receiver, "set$field", value) }
        private fun iterate(value: Any?): List<Any> {
            if (value == null) return emptyList()
            val result = mutableListOf<Any>()
            while (invoke(value, "hasNext") as Boolean) invoke(value, "next")?.let(result::add)
            return result
        }
        private fun proxy(name: String, callback: (String, Array<out Any?>) -> Any?): Any {
            val type = clazz(name)
            return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, method, args ->
                when (method.name) {
                    "toString" -> "SurgeBridge$name"
                    "hashCode" -> System.identityHashCode(self)
                    "equals" -> self === args?.firstOrNull()
                    else -> callback(method.name.lowercase(), args ?: emptyArray())
                }
            }
        }
        private fun iterator(name: String, values: List<Any>): Any {
            val iterator = values.iterator()
            return proxy(name) { method, _ -> when (method) { "hasnext" -> iterator.hasNext(); "next" -> iterator.next(); "len" -> values.size; else -> error("Unknown iterator operation") } }
        }
        private fun strings(values: List<String>): Any = iterator("StringIterator", values)
    }
    private val connectivity = service.getSystemService(ConnectivityManager::class.java)
    private val probeLifetime = ReentrantReadWriteLock()
    @Volatile private var prober: Any? = null
    private var server: Any? = null
    private var client: Any? = null
    private var logClient: Any? = null
    @Volatile private var listener: Any? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var underlying: Network? = null
    private var monitorThread: HandlerThread? = null

    @Synchronized fun start(json: String) {
        setup(service)
        val platform = proxy("PlatformInterface", ::platformCall)
        val handler = proxy("CommandServerHandler") { name, args -> when (name) {
            "servicestop" -> { service.requestStop(); null }
            "servicereload" -> throw UnsupportedOperationException("Reload configurations through the app")
            "getsystemproxystatus" -> construct("SystemProxyStatus")
            "setsystemproxyenabled" -> throw UnsupportedOperationException("System HTTP proxy is not enabled")
            "writedebugmessage" -> { CoreController.log(args[0].toString()); null }
            "triggernativecrash", "connectsshagent" -> throw UnsupportedOperationException("Operation is disabled")
            else -> throw UnsupportedOperationException("Unknown native service callback: $name")
        } }
        try {
            val native = construct("CommandServer", handler, platform)
            server = native
            invoke(native, "start")
            invoke(native, "startOrReloadService", json, construct("OverrideOptions"))
            prober = invoke(native, "newBridgeProber")
            client = invoke(clazz("Libbox"), "newStandaloneCommandClient")
            val session = CoreController.trafficHistory.begin(continueSession)
            trafficSession = session
            attachLogs(session)
        } catch (error: Exception) { close(); throw error }
    }
    @Synchronized fun select(group: String, member: String) { invoke(client ?: error("Engine not running"), "selectOutbound", group, member) }
    fun confirmedMode(): RoutingMode {
        val value = invoke(server ?: error("Engine not running"), "bridgeRoutingMode")
        return RoutingMode.entries.first { it.nativeName == value }
    }
    fun setRoutingMode(mode: RoutingMode) {
        invoke(client ?: error("Engine not running"), "setClashMode", mode.nativeName)
        check(confirmedMode() == mode) { "Engine did not confirm requested routing mode" }
    }
    @Synchronized fun closeConnections() { invoke(client ?: error("Engine not running"), "closeConnections") }
    fun probe(member: String, url: String, timeoutMs: Long): Long = probeLifetime.read {
        (invoke(prober ?: error("Engine not running"), "urlTest", member, url, timeoutMs) as Number).toLong()
    }
    @Synchronized fun resetProbeNetwork() {
        val previous = prober ?: return
        prober = invoke(server ?: return, "newBridgeProber")
        invoke(previous, "cancel")
    }
    fun beginAccounting() {
        CoreController.initializeTrafficAccounting(service)
        CoreController.accounting.begin(requireNotNull(trafficSession), continueSession)
    }

    private fun recordStatus(session: Long, message: Any) {
        if (get(message, "TrafficAvailable") != true) {
            CoreController.accounting.unavailable(session)
            return
        }
        CoreController.accounting.sample(session, (get(message, "UplinkTotal") as Number).toLong(),
            (get(message, "DownlinkTotal") as Number).toLong())
    }

    private fun attachLogs(session: Long) {
        val options = construct("CommandClientOptions")
        invoke(options, "addCommand", 0) // CommandLog in pinned libbox.
        invoke(options, "addCommand", 1) // CommandStatus, aggregate traffic for the engine lifetime.
        invoke(options, "addCommand", 4) // CommandConnections in pinned libbox.
        set(options, "StatusInterval", 1_000_000_000L)
        val handler = proxy("CommandClientHandler") { name, args ->
            when (name) {
                "writestatus" -> args[0]?.let { recordStatus(session, it) }
                "writelogs" -> iterate(args[0]).forEach { CoreController.log(get(it, "Message") as String) }
                "writeconnectionevents" -> connectionEvents(session, args[0]!!)
                "disconnected" -> {
                    CoreController.accounting.unavailable(session)
                    CoreController.log("Native status and log stream disconnected")
                }
            }
            null
        }
        val stream = construct("CommandClient", handler, options)
        logClient = stream
        invoke(stream, "connect")
    }
    private fun connectionEvents(session: Long, events: Any) {
        val changes = iterate(invoke(events, "iterator")).map { event ->
            val type = (get(event, "Type") as Number).toInt()
            val id = "$session/${get(event, "ID")}"
            val connection = get(event, "Connection")
            if (connection == null) {
                val closedAt = if (type == 2) (get(event, "ClosedAt") as Number).toLong() else null
                TrafficHistory.Change.Delta(id, (get(event, "UplinkDelta") as Number).toLong(),
                    (get(event, "DownlinkDelta") as Number).toLong(), closedAt)
            } else {
                fun string(field: String) = get(connection, field) as String
                fun number(field: String) = (get(connection, field) as Number).toLong()
                val process = get(connection, "ProcessInfo")
                val packages = process?.let { iterate(invoke(it, "packageNames")).map(Any::toString) }.orEmpty()
                val uid = process?.let { (get(it, "UserID") as Number).toInt().takeIf { value -> value >= 0 } }
                val attribution = ruleAttributions[number("RuleOrdinal").toInt() - 1]
                val blocked = string("OutboundType") == "block"
                val outbound = string("Outbound")
                val chain = iterate(invoke(connection, "chain")).map(Any::toString)
                val path = chain.asReversed().filterNot { attribution?.hidePolicy == true && it == attribution.policy }
                    .ifEmpty { listOfNotNull(outbound.takeIf(String::isNotBlank)) }
                val closedAt = number("ClosedAt").takeIf { it > 0 }
                val record = CoreController.ConnectionRecord(id, packages, string("Destination"), string("Domain"), string("Network"),
                    attribution?.description ?: string("Rule"), outbound, chain,
                    number("UplinkTotal"), number("DownlinkTotal"), type == 2 || closedAt != null, number("CreatedAt"), closedAt,
                    uid, blocked, attribution?.location?.forDisplay(), attribution?.policy?.takeUnless { attribution.hidePolicy }
                        ?: path.firstOrNull().orEmpty(), path, profileId)
                TrafficHistory.Change.Record(record)
            }
        }
        CoreController.trafficHistory.apply(session, changes, get(events, "Reset") == true)
    }

    @Synchronized fun close() {
        runCatching { logClient?.let { invoke(it, "disconnect") } }; logClient = null
        val session = trafficSession
        trafficSession = null
        session?.let { CoreController.trafficHistory.end(it) }
        runCatching { client?.let { invoke(it, "disconnect") } }; client = null
        val previous = prober
        prober = null
        runCatching { previous?.let { invoke(it, "cancel") } }
        // Await in-flight JNI calls after cancelling their contexts before releasing the outbounds.
        probeLifetime.write {
            val finalTotals = runCatching { server?.let { invoke(it, "bridgeCloseWithTrafficTotals") } }
                .onFailure { CoreController.log("Could not read final traffic counters; retaining latest sample.") }.getOrNull()
            if (session != null) {
                finalTotals?.let { recordStatus(session, it) }
                CoreController.accounting.end(session)
            }
        }
        runCatching { server?.let { invoke(it, "close") } }; server = null
        stopMonitor()
    }
    private fun platformCall(name: String, args: Array<out Any?>): Any? = when (name) {
        "useplatformautodetectinterfacecontrol" -> true
        "autodetectinterfacecontrol" -> { check(service.protect((args[0] as Number).toInt())) { "Could not protect proxy socket" }; null }
        "opentun" -> openTun(args[0]!!)
        "findconnectionowner" -> connectionOwner(args)
        "startdefaultinterfacemonitor" -> { startMonitor(args[0]!!); null }
        "closedefaultinterfacemonitor" -> { stopMonitor(); null }
        "getinterfaces" -> interfaces()
        "localdnstransport" -> systemDnsTransport()
        "readwifistate" -> null
        "undernetworkextension", "includeallnetworks", "useplatformshell", "useplatformbridge" -> false
        "cleardnscache", "registermyinterface", "cancelnotification", "closeneighbormonitor" -> null
        "sendnotification" -> { CoreController.log("Proxy engine notification"); null }
        "tailscalehostname" -> ""
        "checkplatformshell", "openshellsession", "lookupuser", "lookupsftpserver", "readsystemsshhostkey", "createbridge", "startneighbormonitor" -> throw UnsupportedOperationException("Platform feature is not supported")
        else -> throw UnsupportedOperationException("Unknown native platform callback: $name")
    }
    private fun systemDnsTransport() = proxy("LocalDNSTransport") { method, args ->
        when (method) {
            "raw" -> true
            "exchange" -> {
                val exchange = requireNotNull(args[0])
                val network = underlying ?: error("No underlying network for system DNS")
                val cancellation = CancellationSignal()
                val result = CompletableFuture<ByteArray>()
                invoke(exchange, "onCancel", proxy("Func") { _, _ ->
                    cancellation.cancel()
                    result.cancel(false)
                    null
                })
                DnsResolver.getInstance().rawQuery(network, args[1] as ByteArray, DnsResolver.FLAG_EMPTY,
                    Executor { it.run() }, cancellation, object : DnsResolver.Callback<ByteArray> {
                        override fun onAnswer(answer: ByteArray, rcode: Int) { result.complete(answer) }
                        override fun onError(error: DnsResolver.DnsException) { result.completeExceptionally(error) }
                    })
                invoke(exchange, "rawSuccess", result.get())
            }
            else -> error("Unsupported system DNS operation: $method")
        }
    }
    private fun openTun(options: Any): Int {
        check(VpnService.prepare(service) == null) { "VPN permission was revoked" }
        val builder = service.Builder().setSession(service.getString(R.string.app_name)).setMtu((get(options, "MTU") as Number).toInt()).setMetered(false)
        listOf("Inet4Address", "Inet6Address").forEach { field -> iterate(get(options, field)).forEach { prefix ->
            builder.addAddress(invoke(prefix, "address") as String, (invoke(prefix, "prefix") as Number).toInt())
        } }
        check(get(options, "AutoRoute") == true) { "TUN auto routing is required" }
        iterate(get(options, "DNSServerAddress")).forEach { builder.addDnsServer(it as String) }
        // libbox computes route exclusions as disjoint ranges, works on API 29 as well.
        listOf("Inet4RouteRange", "Inet6RouteRange").forEach { field -> iterate(get(options, field)).forEach { prefix ->
            builder.addRoute(invoke(prefix, "address") as String, (invoke(prefix, "prefix") as Number).toInt())
        } }
        check(iterate(get(options, "IncludePackage")).isEmpty() && iterate(get(options, "ExcludePackage")).isEmpty()) { "Use routing rules for App policy overrides" }
        underlying?.let { builder.setUnderlyingNetworks(arrayOf(it)) }
        val descriptor = builder.establish() ?: error("Android rejected VPN interface")
        service.closeTun()
        service.tunDescriptor = descriptor
        return descriptor.fd // libbox duplicates the descriptor; Android retains ownership of this one.
    }
    private fun connectionOwner(args: Array<out Any?>): Any {
        val uid = connectivity.getConnectionOwnerUid((args[0] as Number).toInt(),
            InetSocketAddress(args[1] as String, (args[2] as Number).toInt()), InetSocketAddress(args[3] as String, (args[4] as Number).toInt()))
        check(uid != Process.INVALID_UID) { "Connection owner is unknown" }
        val packages = service.packageManager.getPackagesForUid(uid)?.toList().orEmpty()
        return construct("ConnectionOwner").also {
            set(it, "UserId", uid); set(it, "UserName", packages.firstOrNull().orEmpty())
            invoke(it, "setAndroidPackageNames", strings(packages))
        }
    }
    private fun startMonitor(value: Any) {
        stopMonitor(); listener = value
        val thread = HandlerThread("physical-network").also { it.start() }
        monitorThread = thread
        val handler = Handler(thread.looper)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { if (callback === this) updateDefault(network) }
            override fun onLost(network: Network) { if (callback === this && underlying == network) updateDefault(null) }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { if (callback === this && underlying == network) updateDefault(network) }
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                if (callback === this && underlying == network) { updateDefault(network); service.networkChanged() }
            }
        }
        callback = cb
        val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        val active = connectivity.activeNetwork?.takeIf { connectivity.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true }
        updateDefault(active)
        // A generic LISTEN callback reports all matching networks, not the preferred
        // physical route. Default callbacks report our VPN itself on recent Android.
        if (Build.VERSION.SDK_INT >= 31) connectivity.registerBestMatchingNetworkCallback(request, cb, handler)
        else connectivity.requestNetwork(request, cb, handler)
    }
    private fun updateDefault(best: Network?) {
        val properties = best?.let(connectivity::getLinkProperties)
        val name = properties?.interfaceName.orEmpty()
        val index = if (name.isEmpty()) -1 else runCatching { JavaInterface.getByName(name)?.index ?: -1 }.getOrDefault(-1)
        val caps = best?.let(connectivity::getNetworkCapabilities)
        val changed = underlying != best
        underlying = best
        service.setUnderlyingNetworks(best?.let { arrayOf(it) })
        listener?.let { nativeListener -> runCatching {
            invoke(nativeListener, "updateDefaultInterface", name, index, caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false, false)
        }.onFailure { CoreController.log("Native network monitor update failed") } }
        if (changed) service.networkChanged()
    }
    private fun stopMonitor() {
        listener = null
        callback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }; callback = null
        monitorThread?.quitSafely(); monitorThread = null
        underlying = null
    }
    private fun interfaces(): Any {
        val values = connectivity.allNetworks.mapNotNull { network ->
            val caps = connectivity.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return@mapNotNull null
            val properties = connectivity.getLinkProperties(network) ?: return@mapNotNull null
            val name = properties.interfaceName ?: return@mapNotNull null
            val iface = JavaInterface.getByName(name) ?: return@mapNotNull null
            construct("NetworkInterface").also {
                set(it, "Name", name); set(it, "Index", iface.index); set(it, "MTU", iface.mtu)
                set(it, "Addresses", strings(properties.linkAddresses.map { address -> address.toString() }))
                set(it, "DNSServer", strings(properties.dnsServers.mapNotNull { address -> address.hostAddress }))
                set(it, "Gateway", strings(properties.routes.mapNotNull { route -> route.gateway?.hostAddress }))
                set(it, "Metered", !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
                val kind = when { caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "InterfaceTypeWIFI"; caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "InterfaceTypeCellular"; caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "InterfaceTypeEthernet"; else -> "InterfaceTypeOther" }
                set(it, "Type", clazz("Libbox").getField(kind).get(null))
                var flags = OsConstants.IFF_UP or OsConstants.IFF_RUNNING
                if (iface.isLoopback) flags = flags or OsConstants.IFF_LOOPBACK
                if (iface.isPointToPoint) flags = flags or OsConstants.IFF_POINTOPOINT
                if (iface.supportsMulticast()) flags = flags or OsConstants.IFF_MULTICAST
                set(it, "Flags", flags)
            }
        }
        return iterator("NetworkInterfaceIterator", values)
    }
}
