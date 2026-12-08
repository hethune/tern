package dev.surgebridge.core

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.Locale

enum class Ipv6Mode { AUTO, IPV4_ONLY, DUAL_STACK }

internal fun parseIpv6Vif(value: String): Ipv6Mode? = when (value.trim().lowercase(Locale.ROOT)) {
    "disabled", "off" -> Ipv6Mode.IPV4_ONLY
    "auto" -> Ipv6Mode.AUTO
    "always" -> Ipv6Mode.DUAL_STACK
    else -> null
}

fun Profile.effectiveIpv6Mode(overrides: RuntimeOverrides): Ipv6Mode =
    overrides.ipv6Mode ?: general["ipv6-vif"]?.let(::parseIpv6Vif) ?: Ipv6Mode.AUTO

/** Specialize the prepared dual-stack config immediately before native startup. */
fun applyTunnelFamily(config: String, dualStack: Boolean): String {
    if (dualStack) return config
    val root = JsonParser.parseString(config).asJsonObject
    val tun = root.getAsJsonArray("inbounds").map { it.asJsonObject }.single { it["type"].asString == "tun" }
    val addresses = tun.getAsJsonArray("address")
    val ipv4 = addresses.filter { ':' !in it.asString }
    require(ipv4.isNotEmpty()) { "Missing IPv4 tunnel address" }
    tun.add("address", JsonArray().apply { ipv4.forEach { add(it) } })

    // Keep both FakeIP pools stable: sing-box drops persisted mappings if either range changes.
    // Scope the empty AAAA response to the tunnel. Other DNS clients and proxy endpoints
    // retain the profile's real resolvers.
    val dnsRules = root.getAsJsonObject("dns").getAsJsonArray("rules").asList()
    val emptyAAAA = JsonObject().apply {
        add("inbound", JsonArray().apply { add(tun["tag"]) })
        addProperty("query_type", "AAAA")
        addProperty("action", "predefined")
        addProperty("rcode", "NOERROR")
    }
    if (dnsRules.firstOrNull() != emptyAAAA) dnsRules.add(0, emptyAAAA)
    return root.toString()
}
