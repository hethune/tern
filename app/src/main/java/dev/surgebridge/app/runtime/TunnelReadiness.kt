package dev.surgebridge.app.runtime

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import java.io.IOException
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import kotlin.random.Random
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** A local A question, answered by the TUN's Fake-IP rule without consulting an upstream. */
internal object TunnelDns {
    fun question(id: Int): ByteArray = byteArrayOf(
        (id ushr 8).toByte(), id.toByte(), 1, 0, 0, 1, 0, 0, 0, 0, 0, 0,
        4, 116, 101, 114, 110, 7, 105, 110, 118, 97, 108, 105, 100, 0, 0, 1, 0, 1 // tern.invalid IN A
    )

    fun valid(query: ByteArray, reply: ByteArray, length: Int): Boolean {
        if (length !in query.size + 16..reply.size) return false
        fun word(i: Int) = ((reply[i].toInt() and 255) shl 8) or (reply[i + 1].toInt() and 255)
        if (query[0] != reply[0] || query[1] != reply[1] || word(2) and 0xfa0f != 0x8000 ||
            word(4) != 1 || word(6) != 1 || (12 until query.size).any { query[it] != reply[it] }) return false
        val nameEnd = query.size - 4 // QTYPE and QCLASS follow the owner's name
        val afterName = if (word(query.size) == 0xc00c) query.size + 2 else {
            val end = query.size + (nameEnd - 12)
            if (length < end + 14 || (12 until nameEnd).any { query[it] != reply[query.size + it - 12] }) return false
            end
        }
        // Exactly one IN A record in the compiler's 198.18.0.0/15 pool.
        return word(afterName) == 1 && word(afterName + 2) == 1 && word(afterName + 8) == 4 &&
            word(afterName + 10) and 0xfffe == 0xc612
    }
}

internal class TunnelReadinessTimeout(message: String) : IOException(message)

internal class TunnelReadiness(private val connectivity: ConnectivityManager) {
    private fun current(dns: InetAddress, dual: Boolean): Network? {
        val net = connectivity.activeNetwork ?: return null
        if (connectivity.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) return null
        val link = connectivity.getLinkProperties(net) ?: return null
        if (dns !in link.dnsServers || link.linkAddresses.none { it.address.hostAddress == "172.19.0.1" }) return null
        if (link.routes.none { it.isDefaultRoute && it.destination.address is Inet4Address }) return null
        if (link.routes.any { it.isDefaultRoute && it.destination.address is Inet6Address } != dual) return null
        return net
    }

    /** Observe Android's default route, then test the current TUN. Never send on the physical network. */
    suspend fun await(dns: InetAddress, dual: Boolean, generation: () -> Long, serving: () -> Boolean) {
        val start = SystemClock.elapsedRealtime()
        val signals = Channel<Unit>(Channel.CONFLATED)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { signals.trySend(Unit) }
            override fun onLost(network: Network) { signals.trySend(Unit) }
            override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) { signals.trySend(Unit) }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { signals.trySend(Unit) }
        }
        connectivity.registerDefaultNetworkCallback(callback)
        try {
            var routeTime: Long? = null
            var attempts = 0
            var udpReady: Long? = null
            fun budget() = 2_000L - (SystemClock.elapsedRealtime() - start)
            while (true) {
                currentCoroutineContext().ensureActive()
                check(serving()) { "VPN 已停止" }
                val remaining = budget()
                if (remaining <= 0) {
                    throw TunnelReadinessTimeout(when {
                        routeTime == null -> "等待 Android VPN 路由超时"
                        udpReady == null -> "隧道 DNS 检查超时"
                        else -> "隧道 TCP DNS 检查超时"
                    })
                }
                val token = generation()
                val net = current(dns, dual)
                if (net == null) {
                    withTimeoutOrNull(minOf(remaining, 100)) { signals.receive() }
                    continue
                }
                if (routeTime == null) routeTime = SystemClock.elapsedRealtime() - start
                attempts++
                val udp = exchange(net, dns, minOf(remaining, 150).toInt())
                if (udp) udpReady = SystemClock.elapsedRealtime() - start
                if (udp && budget() > 0 && exchangeTcp(net, dns, ::budget) &&
                    net == current(dns, dual) && token == generation() && serving() && budget() >= 0) {
                    CoreController.log("VPN 就绪 · 路由 ${routeTime}ms · UDP DNS ${udpReady}ms · TCP DNS ${SystemClock.elapsedRealtime() - start}ms · 探测 ${attempts} 次")
                    return
                }
                // Only the local, idempotent DNS probe may be retried.
                withTimeoutOrNull(minOf(budget(), 20)) { signals.receive() }
            }
        } finally {
            connectivity.unregisterNetworkCallback(callback)
            signals.close()
        }
    }

    // The mixed stack has a separate TCP listener. Exercise it with DNS over TCP to
    // the same local address, never a user destination or a credentials-bearing request.
    private fun exchangeTcp(net: Network, server: InetAddress, budget: () -> Long): Boolean = try {
        Socket(Proxy.NO_PROXY).use { socket ->
            net.bindSocket(socket)
            socket.connect(InetSocketAddress(server, 53), budget().coerceIn(1, 200).toInt())
            val query = TunnelDns.question(Random.nextInt(65536))
            DataOutputStream(socket.outputStream).apply {
                writeShort(query.size)
                write(query)
                flush()
            }
            val input = DataInputStream(socket.inputStream)
            socket.soTimeout = budget().coerceIn(1, 200).toInt()
            val length = input.readUnsignedShort()
            if (length !in 1..512) return false
            socket.soTimeout = budget().coerceIn(1, 200).toInt()
            val reply = ByteArray(length)
            input.readFully(reply)
            TunnelDns.valid(query, reply, length)
        }
    } catch (_: IOException) {
        false
    }

    private fun exchange(net: Network, server: InetAddress, timeout: Int): Boolean = try {
        DatagramSocket().use { socket ->
            net.bindSocket(socket)
            socket.connect(server, 53)
            socket.soTimeout = timeout
            val query = TunnelDns.question(Random.nextInt(65536))
            socket.send(DatagramPacket(query, query.size))
            val answer = DatagramPacket(ByteArray(512), 512)
            socket.receive(answer)
            TunnelDns.valid(query, answer.data, answer.length)
        }
    } catch (_: IOException) {
        false // A replaced network or a TUN whose read loop has not started yet.
    }
}
