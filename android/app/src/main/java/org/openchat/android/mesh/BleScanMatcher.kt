package org.openchat.android.mesh

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * Software matcher for BLE advertisements carrying the OpenChat / bitchat 128-bit service UUID.
 *
 * Huawei / HarmonyOS / Android-container (e.g. DroiTong) BLE stacks frequently return zero results
 * when a hardware 128-bit `ScanFilter` is passed to `BluetoothLeScanner.startScan`, either due to
 * controller filter bugs, AD type `0x06` vs `0x07` mismatch, or 128-bit UUID endianness quirks.
 * Performing an unfiltered foreground scan and matching the raw AD TLV structures in software
 * reliably catches Android, iOS, and HarmonyOS peripherals alike.
 */
object BleScanMatcher {
    private const val AD_TYPE_INCOMPLETE_128_UUIDS = 0x06
    private const val AD_TYPE_COMPLETE_128_UUIDS = 0x07
    private const val AD_TYPE_SOLICITATION_128_UUIDS = 0x15
    private const val AD_TYPE_SERVICE_DATA_128_UUID = 0x21

    fun matches(
        serviceUuids: List<UUID>?,
        rawBytes: ByteArray?,
        targetUuid: UUID = BleTransport.SERVICE_UUID,
    ): Boolean {
        if (serviceUuids != null && serviceUuids.any { it == targetUuid }) {
            return true
        }
        if (rawBytes == null || rawBytes.size < 18) return false
        val expectedLe = uuidToLittleEndianBytes(targetUuid)
        val expectedBe = uuidToBigEndianBytes(targetUuid)
        return matchesRawAdRecord(rawBytes, expectedLe, expectedBe)
    }

    internal fun uuidToLittleEndianBytes(uuid: UUID): ByteArray {
        val be = uuidToBigEndianBytes(uuid)
        val le = ByteArray(16)
        for (i in 0 until 16) le[i] = be[15 - i]
        return le
    }

    internal fun uuidToBigEndianBytes(uuid: UUID): ByteArray {
        val buf = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
        buf.putLong(uuid.mostSignificantBits)
        buf.putLong(uuid.leastSignificantBits)
        return buf.array()
    }

    private fun matchesRawAdRecord(raw: ByteArray, expectedLe: ByteArray, expectedBe: ByteArray): Boolean {
        var offset = 0
        while (offset < raw.size) {
            val len = raw[offset].toInt() and 0xFF
            if (len == 0) break // trailing zero padding in 31/62-byte BLE AD buffers
            val dataStart = offset + 2
            val recordEnd = offset + 1 + len
            if (recordEnd > raw.size || len < 1) break
            val adType = raw[offset + 1].toInt() and 0xFF
            when (adType) {
                AD_TYPE_INCOMPLETE_128_UUIDS,
                AD_TYPE_COMPLETE_128_UUIDS,
                AD_TYPE_SOLICITATION_128_UUIDS,
                -> {
                    var pos = dataStart
                    while (pos + 16 <= recordEnd) {
                        if (regionEquals(raw, pos, expectedLe) || regionEquals(raw, pos, expectedBe)) {
                            return true
                        }
                        pos += 16
                    }
                }
                AD_TYPE_SERVICE_DATA_128_UUID -> {
                    if (dataStart + 16 <= recordEnd &&
                        (regionEquals(raw, dataStart, expectedLe) || regionEquals(raw, dataStart, expectedBe))
                    ) {
                        return true
                    }
                }
            }
            offset = recordEnd
        }
        return false
    }

    private fun regionEquals(haystack: ByteArray, offset: Int, needle: ByteArray): Boolean {
        for (i in 0 until 16) {
            if (haystack[offset + i] != needle[i]) return false
        }
        return true
    }
}
