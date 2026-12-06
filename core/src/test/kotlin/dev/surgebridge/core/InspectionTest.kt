package dev.surgebridge.core

import org.junit.Assert.*
import org.junit.Test

class InspectionTest {
    @Test fun arbitraryRenamingDoesNotChangeRoutingStructure() {
        fun profile(name: String, group: String) = ProfileParser().parse("""
            [Proxy]
            $name=http,example.test,8080
            [Proxy Group]
            $group=select,$name,DIRECT
            [Rule]
            DOMAIN-SUFFIX,example.test,$group
            FINAL,DIRECT
        """.trimIndent()).profile
        val first = ProfileCompiler().compile(profile("东京 出口", "Preferred route"))
        val second = ProfileCompiler().compile(profile("Arbitrary-827", "Work network"))
        assertTrue(first.diagnostics.toString(), first.canActivate)
        assertTrue(second.diagnostics.toString(), second.canActivate)
        assertEquals(first.json!!.replace("东京 出口", "Arbitrary-827").replace("Preferred route", "Work network"), second.json)
    }

    @Test fun inspectorSummaryDoesNotExposeConfigSecrets() {
        val report = ProfileInspector.inspect("""
            [Proxy]
            PRIVATE_NODE=ss,private-host.test,443,encrypt-method=aes-128-gcm,password="PRIVATE_PASSWORD"
            [MITM]
            ca-p12=PRIVATE_CERTIFICATE
            [Rule]
            DOMAIN,private-service.test,PRIVATE_NODE
            FINAL,DIRECT
        """.trimIndent())
        assertTrue(report.canCompile)
        assertEquals(1, report.proxies)
        assertFalse(report.toString().contains("PRIVATE_"))
        assertFalse(report.toString().contains("private-host"))
        assertFalse(report.toString().contains("private-service"))
    }

    @Test fun unknownProtocolValueCannotLeakThroughSummary() {
        val report = ProfileInspector.inspect("[Proxy]\nname=PRIVATE_PASSWORD,example.test,443\n[Rule]\nFINAL,DIRECT")
        assertFalse(report.canCompile)
        assertEquals(mapOf("UNSUPPORTED" to 1), report.protocols)
        assertFalse(report.toString().contains("PRIVATE_PASSWORD"))
    }

    @Test fun changesInRuleOrderRemainObservableAfterCompilation() {
        fun compile(rules: String) = ProfileCompiler().compile(ProfileParser().parse("[Rule]\n$rules\nFINAL,DIRECT").profile)
        val first = compile("DOMAIN-SUFFIX,example.test,REJECT\nDOMAIN-SUFFIX,example.test,DIRECT")
        val second = compile("DOMAIN-SUFFIX,example.test,DIRECT\nDOMAIN-SUFFIX,example.test,REJECT")
        assertTrue(first.canActivate && second.canActivate)
        assertNotEquals(first.json, second.json)
    }
}
