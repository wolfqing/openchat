package org.openchat.android.mesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class LanTransportTest {
    @Test
    fun beaconEncodeDecodeRoundTrip() {
        val nonce = -0x123456789ABCDEF0L
        val raw = LanBeacon.encode(tcpPort = 54321, sessionNonce = nonce)
        assertEquals(LanBeacon.SIZE, raw.size)
        val decoded = LanBeacon.decode(raw)
        assertNotNull(decoded)
        assertEquals(54321, decoded!!.tcpPort)
        assertEquals(nonce, decoded.sessionNonce)

        // Max unsigned 16-bit port
        val maxPort = LanBeacon.decode(LanBeacon.encode(65535, 42L))
        assertEquals(65535, maxPort!!.tcpPort)
    }

    @Test
    fun beaconRejectsMalformedInputs() {
        assertNull(LanBeacon.decode(ByteArray(15)))
        val badMagic = LanBeacon.encode(12345, 99L).also { it[0] = 'X'.code.toByte() }
        assertNull(LanBeacon.decode(badMagic))
        val badVersion = LanBeacon.encode(12345, 99L).also { it[4] = 2 }
        assertNull(LanBeacon.decode(badVersion))
        assertNull(LanBeacon.decode(LanBeacon.encode(0, 99L)))
        assertNull(LanBeacon.decode(LanBeacon.encode(12345, 0L)))
    }

    @Test
    fun dialTieBreakerIsAntisymmetric() {
        val pairs = listOf(
            1L to 2L,
            -1L to 1L,
            Long.MIN_VALUE to Long.MAX_VALUE,
            0x0102030405060708L to -0x0102030405060708L,
        )
        for ((a, b) in pairs) {
            val ab = LanBeacon.shouldInitiateDial(a, b)
            val ba = LanBeacon.shouldInitiateDial(b, a)
            assertTrue("Exactly one side should dial for ($a, $b)", ab xor ba)
        }
        assertFalse(LanBeacon.shouldInitiateDial(7L, 7L))
    }

    @Test
    fun localLanAddressFilterAcceptsPrivateIpv4Only() {
        assertTrue(LanTransport.isLocalLanAddress(InetAddress.getByName("192.168.1.42")))
        assertTrue(LanTransport.isLocalLanAddress(InetAddress.getByName("192.168.43.1")))
        assertTrue(LanTransport.isLocalLanAddress(InetAddress.getByName("10.0.0.5")))
        assertTrue(LanTransport.isLocalLanAddress(InetAddress.getByName("172.16.0.1")))
        assertTrue(LanTransport.isLocalLanAddress(InetAddress.getByName("172.31.255.254")))
        assertTrue(LanTransport.isLocalLanAddress(InetAddress.getByName("169.254.10.20")))

        assertFalse(LanTransport.isLocalLanAddress(InetAddress.getByName("127.0.0.1")))
        assertFalse(LanTransport.isLocalLanAddress(InetAddress.getByName("8.8.8.8")))
        assertFalse(LanTransport.isLocalLanAddress(InetAddress.getByName("172.15.0.1")))
        assertFalse(LanTransport.isLocalLanAddress(InetAddress.getByName("172.32.0.1")))
        assertFalse(LanTransport.isLocalLanAddress(InetAddress.getByName("239.255.77.67")))
        assertFalse(LanTransport.isLocalLanAddress(InetAddress.getByName("fe80::1")))
    }

    @Test
    fun interfaceNameFilterExcludesCellularVpnAndLoopback() {
        assertTrue(LanTransport.isAllowedInterfaceName("wlan0"))
        assertTrue(LanTransport.isAllowedInterfaceName("ap0"))
        assertTrue(LanTransport.isAllowedInterfaceName("swlan0"))
        assertTrue(LanTransport.isAllowedInterfaceName("eth0"))

        assertFalse(LanTransport.isAllowedInterfaceName("tun0"))
        assertFalse(LanTransport.isAllowedInterfaceName("wg0"))
        assertFalse(LanTransport.isAllowedInterfaceName("rmnet_data0"))
        assertFalse(LanTransport.isAllowedInterfaceName("ccmni0"))
        assertFalse(LanTransport.isAllowedInterfaceName("lo"))
        assertFalse(LanTransport.isAllowedInterfaceName(""))
    }
}
