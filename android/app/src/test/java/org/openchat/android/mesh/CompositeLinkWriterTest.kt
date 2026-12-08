package org.openchat.android.mesh

import org.junit.Assert.assertEquals
import org.junit.Test

class CompositeLinkWriterTest {
    private class FakeWriter : LinkWriter {
        val writes = ArrayList<Pair<String, Int>>()
        val closed = ArrayList<String>()
        var pendingValue = 0

        override fun write(linkId: String, bytes: ByteArray) {
            writes += linkId to bytes.size
        }

        override fun pending(linkId: String): Int = pendingValue

        override fun close(linkId: String) {
            closed += linkId
        }
    }

    @Test
    fun routesByLinkIdPrefix() {
        val ble = FakeWriter().apply { pendingValue = 128 }
        val lan = FakeWriter().apply { pendingValue = 2048 }
        val composite = CompositeLinkWriter(listOf("c:" to ble, "p:" to ble, "lan:" to lan))

        composite.write("c:AA:BB", ByteArray(10))
        composite.write("p:CC:DD", ByteArray(20))
        composite.write("lan:1:192.168.1.5", ByteArray(512))
        composite.write("unknown:1", ByteArray(5))

        assertEquals(listOf("c:AA:BB" to 10, "p:CC:DD" to 20), ble.writes)
        assertEquals(listOf("lan:1:192.168.1.5" to 512), lan.writes)
        assertEquals(128, composite.pending("c:AA:BB"))
        assertEquals(2048, composite.pending("lan:1:192.168.1.5"))
        assertEquals(0, composite.pending("unknown:1"))

        composite.close("c:AA:BB")
        composite.close("lan:1:192.168.1.5")
        assertEquals(listOf("c:AA:BB"), ble.closed)
        assertEquals(listOf("lan:1:192.168.1.5"), lan.closed)
    }
}
