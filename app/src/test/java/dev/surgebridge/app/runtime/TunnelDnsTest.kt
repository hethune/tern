package dev.surgebridge.app.runtime

import org.junit.Assert.*
import org.junit.Test

class TunnelDnsTest {
    private val question = TunnelDns.question(0x92fa)
    private fun answer(compressed: Boolean = true): ByteArray {
        val label = if (compressed) byteArrayOf(0xc0.toByte(), 12) else question.copyOfRange(12, question.size - 4)
        val rr = byteArrayOf(0, 1, 0, 1, 0, 0, 0, 1, 0, 4, 198.toByte(), 19, 1, 2)
        return (question + label + rr).apply { this[2] = 0x81.toByte(); this[3] = 0x80.toByte(); this[7] = 1 }
    }

    @Test fun acceptsOnlyCompleteLocalAnswers() {
        for (compressed in listOf(true, false)) {
            val packet = answer(compressed)
            for (length in packet.indices) assertFalse(TunnelDns.valid(question, packet, length))
            assertTrue(TunnelDns.valid(question, packet, packet.size))
            assertTrue(TunnelDns.valid(question, packet.copyOf(512), packet.size))
            packet[packet.size - 3] = 18
            assertTrue(TunnelDns.valid(question, packet, packet.size))
            packet[packet.size - 3] = 20
            assertFalse(TunnelDns.valid(question, packet, packet.size))
        }
    }

    @Test fun rejectsStaleMalformedAndNegativeReplies() {
        val rr = question.size + 2
        for ((offset, value) in listOf(0 to 5, 2 to 1, 2 to 0x83, 3 to 0x83, 7 to 0,
            13 to 0, question.size + 1 to 14, rr + 1 to 28, rr + 3 to 2, rr + 9 to 16, rr + 10 to 10)) {
            val packet = answer().apply { this[offset] = value.toByte() }
            assertFalse("offset $offset value $value", TunnelDns.valid(question, packet, packet.size))
        }
    }
}
