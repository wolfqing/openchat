package org.openchat.android.mesh

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class BleScanMatcherTest {
    private val target = BleTransport.SERVICE_UUID
    private val other = UUID.fromString("0000180D-0000-1000-8000-00805F9B34FB")

    private fun tlv(type: Int, payload: ByteArray): ByteArray =
        byteArrayOf((payload.size + 1).toByte(), type.toByte()) + payload

    @Test
    fun matchesParsedServiceUuids() {
        assertTrue(BleScanMatcher.matches(listOf(other, target), null, target))
        assertFalse(BleScanMatcher.matches(listOf(other), null, target))
        assertFalse(BleScanMatcher.matches(emptyList(), null, target))
    }

    @Test
    fun matchesStandardLittleEndianCompleteAndIncomplete128BitUuid() {
        val flags = tlv(0x01, byteArrayOf(0x06))
        val le = BleScanMatcher.uuidToLittleEndianBytes(target)
        val otherLe = BleScanMatcher.uuidToLittleEndianBytes(other)

        // AD type 0x07: Complete List of 128-bit Service UUIDs + trailing zero padding
        val complete = flags + tlv(0x07, le) + ByteArray(8)
        assertTrue(BleScanMatcher.matches(null, complete, target))

        // AD type 0x06: Incomplete List with multiple UUIDs
        val incomplete = flags + tlv(0x06, otherLe + le)
        assertTrue(BleScanMatcher.matches(null, incomplete, target))

        // AD type 0x15: Solicitation UUID
        val solicit = tlv(0x15, le)
        assertTrue(BleScanMatcher.matches(null, solicit, target))

        // AD type 0x21: Service Data with 128-bit UUID + extra bytes
        val serviceData = flags + tlv(0x21, le + byteArrayOf(0x01, 0x02))
        assertTrue(BleScanMatcher.matches(null, serviceData, target))
    }

    @Test
    fun toleratesBigEndian128BitUuidQuirkFromContainerOrOemStack() {
        val flags = tlv(0x01, byteArrayOf(0x06))
        val be = BleScanMatcher.uuidToBigEndianBytes(target)
        val adv = flags + tlv(0x07, be)
        assertTrue(BleScanMatcher.matches(null, adv, target))
    }

    @Test
    fun rejectsUnrelatedAndMalformedRecords() {
        val otherLe = BleScanMatcher.uuidToLittleEndianBytes(other)
        val unrelated = tlv(0x01, byteArrayOf(0x06)) + tlv(0x07, otherLe)
        assertFalse(BleScanMatcher.matches(null, unrelated, target))

        // Truncated length header pointing past buffer end must not throw or match
        val truncated = byteArrayOf(0x40, 0x07, 0x01, 0x02, 0x03)
        assertFalse(BleScanMatcher.matches(null, truncated, target))

        // Target bytes placed inside Manufacturer Data (0xFF) must not false-match as Service UUID
        val inManuf = tlv(0xFF, BleScanMatcher.uuidToLittleEndianBytes(target))
        assertFalse(BleScanMatcher.matches(null, inManuf, target))
    }
}
