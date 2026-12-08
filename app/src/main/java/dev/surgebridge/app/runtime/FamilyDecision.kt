package dev.surgebridge.app.runtime

import dev.surgebridge.core.Ipv6Mode

internal data class FamilyDecision(val dualStack: Boolean, val reason: String)

internal data class FamilyLink(
    val networkId: Long,
    val interfaceName: String?,
    val ipv4Addresses: Set<String>,
    val ipv6Addresses: Set<String>,
    val ipv4DefaultRoutes: Set<String>,
    val ipv6DefaultRoutes: Set<String>,
    val nat64: Boolean
)

/** The caller serializes network/mode changes and probe completions. */
internal class FamilyPolicy {
    var decision = FamilyDecision(false, "等待底层网络")
        private set
    var generation = 0L
        private set
    var shouldProbe = false
        private set
    private var mode: Ipv6Mode? = null
    private var link: FamilyLink? = null
    private var failures = 0

    /** A changed generation invalidates both running probes and their scheduled retries. */
    fun configure(nextMode: Ipv6Mode, nextLink: FamilyLink?): Boolean {
        if (mode == nextMode && link == nextLink) return false
        val retainHealthy = shouldProbe && decision.dualStack && link?.networkId == nextLink?.networkId
        val retainOffline = mode == Ipv6Mode.AUTO && decision.dualStack
        generation++
        failures = 0
        mode = nextMode
        link = nextLink
        shouldProbe = false
        decision = when {
            mode == Ipv6Mode.IPV4_ONLY -> FamilyDecision(false, "已手动选择仅 IPv4")
            mode == Ipv6Mode.DUAL_STACK -> FamilyDecision(true, "已手动选择双栈")
            nextLink == null -> FamilyDecision(retainOffline, "等待底层网络")
            nextLink.ipv6Addresses.isEmpty() -> FamilyDecision(false, "底层网络没有可用的 IPv6 地址")
            nextLink.ipv6DefaultRoutes.isEmpty() -> FamilyDecision(false, "底层网络没有 IPv6 默认路由")
            nextLink.nat64 -> FamilyDecision(true, "底层网络提供 NAT64，保留 IPv6")
            nextLink.ipv4Addresses.isEmpty() || nextLink.ipv4DefaultRoutes.isEmpty() ->
                FamilyDecision(true, "底层网络依赖 IPv6")
            else -> {
                shouldProbe = true
                FamilyDecision(retainHealthy, "正在验证底层 IPv6 连通性")
            }
        }
        return true
    }

    /** Returns the delay before the next round. A stale result schedules nothing. */
    fun probeResult(token: Long, reachable: Boolean): Long? {
        if (generation != token || !shouldProbe) return null
        if (reachable) {
            failures = 0
            decision = FamilyDecision(true, "底层 IPv6 探测成功")
            return 300_000
        }
        failures = (failures + 1).coerceAtMost(5)
        val keepDual = decision.dualStack && failures == 1
        decision = FamilyDecision(keepDual, if (keepDual) "IPv6 探测失败一次，等待复测" else "底层 IPv6 探测失败，使用 IPv4")
        return minOf(30_000L shl (failures - 1), 300_000L)
    }
}
