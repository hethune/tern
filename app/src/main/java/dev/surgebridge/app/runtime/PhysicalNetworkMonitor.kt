package dev.surgebridge.app.runtime

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.RouteInfo
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.system.OsConstants
import dev.surgebridge.core.Ipv6Mode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import kotlin.coroutines.resume

internal data class PhysicalUplink(
    val network: Network? = null,
    val properties: LinkProperties? = null,
    val metered: Boolean = false
)

/** One preferred non-VPN network for libbox, system DNS and IPv6 checks, across engine reloads. */
internal class PhysicalNetworkMonitor(private val service: SurgeVpnService, private val scope: CoroutineScope) {
    private val connectivity = service.getSystemService(ConnectivityManager::class.java)
    private val uplink = MutableStateFlow(PhysicalUplink())
    private val policy = FamilyPolicy()
    private val state = MutableStateFlow(policy.decision)
    val family: StateFlow<FamilyDecision> get() = state
    val network: Network? get() = uplink.value.network

    @Volatile var generation = 0L
        private set
    private var mode = Ipv6Mode.AUTO
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var thread: HandlerThread? = null
    private var checks: Job? = null

    @Synchronized fun setMode(value: Ipv6Mode) {
        if (mode == value) return
        mode = value
        evaluate(immediate = true)
    }

    @Synchronized fun start() {
        if (callback != null) return
        val handlerThread = HandlerThread("tern-physical-network").also { it.start() }
        thread = handlerThread
        val observer = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = event(this) {
                if (network != uplink.value.network) update(PhysicalUplink(network))
            }
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = event(this) {
                if (network == uplink.value.network) update(uplink.value.copy(properties = properties))
            }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = event(this) {
                if (network == uplink.value.network) {
                    update(uplink.value.copy(metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)))
                }
            }
            override fun onLost(network: Network) = event(this) {
                if (network == uplink.value.network) update(PhysicalUplink())
            }
        }
        callback = observer
        try {
            val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
            val handler = Handler(handlerThread.looper)
            // LISTEN receives every matching network, including idle cellular alongside Wi-Fi.
            if (Build.VERSION.SDK_INT >= 31) connectivity.registerBestMatchingNetworkCallback(request, observer, handler)
            else connectivity.requestNetwork(request, observer, handler)
            val active = connectivity.activeNetwork
            val caps = active?.let(connectivity::getNetworkCapabilities)
            if (active != null && caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true) {
                update(PhysicalUplink(active, connectivity.getLinkProperties(active),
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)), immediate = true)
            } else {
                evaluate(immediate = true)
            }
        } catch (error: Exception) {
            stop()
            throw error
        }
    }

    private inline fun event(source: ConnectivityManager.NetworkCallback, operation: () -> Unit) {
        synchronized(this) { if (callback === source) operation() }
    }

    private fun update(next: PhysicalUplink, immediate: Boolean = false) {
        val old = uplink.value
        if (next == old) return
        val changed = old.network != next.network || old.properties?.interfaceName != next.properties?.interfaceName ||
            old.properties?.dnsServers != next.properties?.dnsServers ||
            old.properties?.linkAddresses != next.properties?.linkAddresses || old.properties?.routes != next.properties?.routes ||
            old.properties?.privateDnsServerName != next.properties?.privateDnsServerName ||
            old.properties?.isPrivateDnsActive != next.properties?.isPrivateDnsActive
        if (changed) generation++
        uplink.value = next
        if (old.network != next.network) {
            // A callback can race Android revoking or replacing this VPN.
            try {
                service.setUnderlyingNetworks(next.network?.let { arrayOf(it) })
            } catch (_: RuntimeException) {
                CoreController.log("Android 未接受 VPN 底层网络更新")
            }
        }
        if (old.network != next.network || old.properties != next.properties) {
            if (changed) service.networkChanged()
            evaluate(immediate)
        }
    }

    private fun evaluate(immediate: Boolean) {
        val current = uplink.value
        val target = current.network
        val link = if (target != null) current.properties?.familyLink(target.networkHandle) else null
        if (!policy.configure(mode, link)) return
        val token = policy.generation
        checks?.cancel()
        if (immediate || callback == null) state.value = policy.decision
        if (callback == null) return
        checks = scope.launch {
            // Coalesce onAvailable, DHCP / RA and handoff callbacks before requesting a TUN change.
            if (!immediate) delay(600)
            val probe = synchronized(this@PhysicalNetworkMonitor) {
                if (policy.generation != token) return@launch
                state.value = policy.decision
                policy.shouldProbe
            }
            if (!probe || target == null) return@launch
            while (isActive) {
                val ok = probeIpv6Paths { address -> connect(target, address) }
                val wait = synchronized(this@PhysicalNetworkMonitor) {
                    val interval = policy.probeResult(token, ok) ?: return@launch
                    state.value = policy.decision
                    interval
                }
                delay(wait)
            }
        }
    }

    private suspend fun connect(target: Network, address: InetAddress): Boolean = suspendCancellableCoroutine { awaiting ->
        val socket = Socket(Proxy.NO_PROXY)
        awaiting.invokeOnCancellation { runCatching { socket.close() } }
        val ok = try {
            socket.use {
                // bindSocket creates the socket descriptor and explicitly selects this netId.
                target.bindSocket(it)
                if (!service.protect(it)) false else {
                    it.connect(InetSocketAddress(address, 443), 2_000)
                    true
                }
            }
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
        awaiting.resume(ok)
    }

    fun observeNetwork(listener: (PhysicalUplink) -> Unit): Job =
        scope.launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { uplink.collect(listener) }

    @Synchronized fun stop() {
        val cb = callback
        callback = null
        cb?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
        thread?.quitSafely()
        thread = null
        checks?.cancel()
        checks = null
        uplink.value = PhysicalUplink()
        policy.configure(mode, null)
        state.value = policy.decision
    }
}

private fun LinkProperties.familyLink(handle: Long): FamilyLink {
    val invalid = OsConstants.IFA_F_DADFAILED or OsConstants.IFA_F_TENTATIVE or OsConstants.IFA_F_DEPRECATED
    val usable = linkAddresses.filter { it.flags and invalid == 0 }.map { it.address }.filter {
        !it.isAnyLocalAddress && !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isMulticastAddress
    }
    val defaults = routes.filter {
        // Older Android exposes unicast routes via getRoutes(). Newer SDKs can include unreachable routes.
        it.isDefaultRoute && (Build.VERSION.SDK_INT < 33 || it.type == RouteInfo.RTN_UNICAST)
    }
    fun gateways(ipv6: Boolean) = defaults.filter { (it.destination.address is Inet6Address) == ipv6 }
        .map { it.gateway?.hostAddress.orEmpty() }.toSet()
    return FamilyLink(handle, interfaceName,
        usable.filterIsInstance<Inet4Address>().map { it.hostAddress.orEmpty() }.toSet(),
        usable.filterIsInstance<Inet6Address>().map { it.hostAddress.orEmpty() }.toSet(),
        gateways(false), gateways(true), Build.VERSION.SDK_INT >= 30 && nat64Prefix != null)
}

// Fixed IPv6 literals avoid DNS and bootstrap circularity. Only a TCP handshake is sent.
private val probeAddresses = listOf("2606:4700:4700::1111", "2001:4860:4860::8888").map(InetAddress::getByName)

internal suspend fun probeIpv6Paths(connect: suspend (InetAddress) -> Boolean): Boolean = coroutineScope {
    probeAddresses.map { address -> async(Dispatchers.IO) { connect(address) } }.awaitAll().any { it }
}
