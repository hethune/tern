package dev.surgebridge.core

enum class RoutingMode(val nativeName: String) {
    DIRECT("Direct"), GLOBAL("Global"), RULE_BASED("Rule")
}

fun RuntimeOverrides.withAvailableTargets(targets: List<String>): RuntimeOverrides {
    if (globalTarget == null && mode != RoutingMode.GLOBAL || globalTarget in targets) return this
    return copy(mode = RoutingMode.RULE_BASED, globalTarget = null)
}

/** A group is eligible only if every possible member resolves to a configured proxy. */
fun Profile.globalProxyTargets(): List<String> {
    val nodes = proxies.map { it.name }.toSet()
    val groupsByName = groups.associateBy { it.name }
    val eligible = mutableMapOf<String, Boolean>()
    val visiting = mutableSetOf<String>()
    fun proxyOnly(name: String): Boolean {
        if (name in nodes) return true
        eligible[name]?.let { return it }
        val group = groupsByName[name] ?: return false
        if (visiting.size >= 64 || !visiting.add(name)) return false
        val result = group.members.isNotEmpty() && group.members.all(::proxyOnly)
        visiting.remove(name)
        eligible[name] = result
        return result
    }
    return nodes.toList() + groups.map { it.name }.filter(::proxyOnly)
}

fun Profile.globalSelectorTag(): String {
    val taken = (proxies.map { it.name } + groups.map { it.name }).toSet()
    val base = "surgebridge-global"
    if (base !in taken) return base
    return generateSequence(1) { it + 1 }.map { "$base-$it" }.first { it !in taken }
}
