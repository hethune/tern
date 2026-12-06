package dev.surgebridge.core

import com.google.gson.GsonBuilder
import java.io.File
import kotlin.system.exitProcess

/** This report intentionally contains no policy names, source text, addresses, passwords or URLs. */
data class InspectionReport(
    val proxies: Int,
    val groups: Int,
    val rules: Int,
    val ignoredEntries: Int,
    val protocols: Map<String, Int>,
    val ruleTypes: Map<String, Int>,
    val diagnostics: Map<String, Int>,
    val errorCount: Int,
    val canCompile: Boolean
)

object ProfileInspector {
    fun inspect(text: String, resolver: ResourceResolver = ResourceResolver { null }): InspectionReport {
        val parsed = ProfileParser().parse(text)
        val expanded = ProfileExpander().expand(parsed, resolver)
        val compiled = if (!expanded.hasErrors) ProfileCompiler().compile(expanded.profile) else null
        val diagnostics = (expanded.diagnostics + (compiled?.diagnostics ?: emptyList())).distinct()
        return InspectionReport(
            expanded.profile.proxies.size, expanded.profile.groups.size, expanded.profile.rules.size,
            expanded.profile.ignored.size,
            expanded.profile.proxies.groupingBy { if (it.protocol in CapabilityRegistry.protocols) it.protocol else "UNSUPPORTED" }.eachCount().toSortedMap(),
            expanded.profile.rules.groupingBy { if (it.condition.type in CapabilityRegistry.ruleTypes) it.condition.type else "UNSUPPORTED" }.eachCount().toSortedMap(),
            diagnostics.groupingBy { it.code }.eachCount().toSortedMap(),
            diagnostics.count { it.severity == Severity.ERROR },
            compiled?.canActivate == true && !expanded.hasErrors
        )
    }
}

/** Usage: InspectProfileKt profile.conf [--resources approved-directory]. Never accesses the network. */
fun main(args: Array<String>) {
    if (args.isEmpty() || (args.size != 1 && !(args.size == 3 && args[1] == "--resources"))) {
        System.err.println("Usage: InspectProfileKt profile.conf [--resources approved-directory]")
        exitProcess(64)
    }
    try {
        val file = File(args[0])
        require(file.isFile && file.length() <= 10 * 1024 * 1024) { "Invalid input" }
        val root = if (args.size == 3) File(args[2]).canonicalFile else null
        if (root != null) require(root.isDirectory) { "Invalid resources directory" }
        val resolver = ResourceResolver { reference ->
            if (root == null || reference.contains("://") || File(reference).isAbsolute) null else {
                val child = File(root, reference).canonicalFile
                if (!child.path.startsWith(root.path + File.separator) || !child.isFile || child.length() > 10 * 1024 * 1024) null else child.readText(Charsets.UTF_8)
            }
        }
        val report = ProfileInspector.inspect(file.readText(Charsets.UTF_8), resolver)
        println(GsonBuilder().setPrettyPrinting().create().toJson(report))
        exitProcess(if (report.canCompile) 0 else 2)
    } catch (_: Exception) {
        // Paths and exception messages can contain credentials. Emit only a fixed failure code.
        System.err.println("INSPECTION_IO_ERROR: input or explicitly permitted resource could not be read")
        exitProcess(74)
    }
}
