package org.openchat.android.mesh

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.util.Log
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Privacy-safe runtime telemetry for the local Wi-Fi / hotspot LAN mesh transport. */
data class LanDiagnostics(
    val running: Boolean,
    val listenPort: Int,
    val localInterfaces: Int,
    val multicastJoined: Boolean,
    val beaconsSent: Long,
    val beaconsReceived: Long,
    val activeLinks: Int,
    val lastError: String,
)

/**
 * Ephemeral 16-byte LAN discovery beacon (`"OCM1" + ver(1) + flags(1) + tcpPort(2) + nonce(8)`).
 * Carries zero identity, nickname, public key, or fingerprint — real OpenChat signed announcements
 * and Noise XX handshakes run strictly over the subsequent TCP stream.
 */
data class LanBeacon(
    val tcpPort: Int,
    val sessionNonce: Long,
) {
    companion object {
        const val SIZE = 16
        private val MAGIC = byteArrayOf('O'.code.toByte(), 'C'.code.toByte(), 'M'.code.toByte(), '1'.code.toByte())
        private const val VERSION: Byte = 1

        fun encode(tcpPort: Int, sessionNonce: Long): ByteArray {
            val buf = ByteBuffer.allocate(SIZE).order(ByteOrder.BIG_ENDIAN)
            buf.put(MAGIC)
            buf.put(VERSION)
            buf.put(0)
            buf.putShort((tcpPort and 0xFFFF).toShort())
            buf.putLong(sessionNonce)
            return buf.array()
        }

        fun decode(bytes: ByteArray, length: Int = bytes.size): LanBeacon? {
            if (length < SIZE || bytes.size < SIZE) return null
            for (i in MAGIC.indices) if (bytes[i] != MAGIC[i]) return null
            if (bytes[4] != VERSION) return null
            val buf = ByteBuffer.wrap(bytes, 6, 10).order(ByteOrder.BIG_ENDIAN)
            val port = buf.short.toInt() and 0xFFFF
            if (port !in 1..65535) return null
            val nonce = buf.long
            if (nonce == 0L) return null
            return LanBeacon(port, nonce)
        }

        /** Deterministic tie-breaker so only one peer dials when two devices discover each other simultaneously. */
        fun shouldInitiateDial(myNonce: Long, remoteNonce: Long): Boolean =
            myNonce.toULong() > remoteNonce.toULong()
    }
}

/**
 * Zero-config local Wi-Fi / personal-hotspot LAN mesh transport carrying the exact same
 * `docs/protocol-spec.md` §2 byte stream as [BleTransport].
 *
 * Designed to complement BLE seamlessly inside [MeshEngine]:
 * - Works completely offline (same Wi-Fi AP or one phone's hotspot, no internet required).
 * - Automatically bridges devices whose Android compatibility container (e.g. DroiTong on
 *   HarmonyOS NEXT) restricts BLE Peripheral advertising, while still letting any BLE-capable
 *   node relay seamlessly to iOS & Android peers.
 * - Strictly scoped to private RFC1918 / link-local IPv4 LAN interfaces; never beacons on cellular
 *   or VPN interfaces, and never puts user identity data in UDP discovery beacons.
 */
class LanTransport(
    private val context: Context?,
    private val handler: Handler,
    private val engine: () -> MeshEngine,
    private val discoveryPort: Int = DEFAULT_DISCOVERY_PORT,
    private val diag: (String) -> Unit = {},
) : LinkWriter {
    companion object {
        const val LINK_PREFIX = "lan:"
        const val DEFAULT_DISCOVERY_PORT = 42_117
        const val MULTICAST_GROUP = "239.255.77.67"
        const val MAX_WRITE = 4096
        private const val TAG = "LanTransport"
        private const val MAX_LINKS = 12
        private const val WRITE_QUEUE_CAP = 256
        private const val CONNECT_TIMEOUT_MS = 3_000
        private const val DIAL_COOLDOWN_MS = 4_000L
        private const val PASSIVE_FALLBACK_DIAL_MS = 6_000L
        private const val BEACON_SPARSE_MS = 2_500L
        private const val BEACON_CONNECTED_MS = 8_000L
        private val EXCLUDED_IFACE_PREFIXES = listOf("tun", "tap", "ppp", "wg", "rmnet", "ccmni", "pdp", "lo", "dummy")

        /** True only for IPv4 RFC1918 private LAN or IPv4 link-local (169.254.0.0/16) addresses. */
        fun isLocalLanAddress(addr: InetAddress): Boolean {
            if (addr !is Inet4Address) return false
            if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isMulticastAddress) return false
            val b = addr.address
            val a0 = b[0].toInt() and 0xFF
            val a1 = b[1].toInt() and 0xFF
            return a0 == 10 ||
                (a0 == 172 && a1 in 16..31) ||
                (a0 == 192 && a1 == 168) ||
                (a0 == 169 && a1 == 254)
        }

        internal fun isAllowedInterfaceName(name: String?): Boolean {
            if (name.isNullOrBlank()) return false
            val lower = name.lowercase()
            return EXCLUDED_IFACE_PREFIXES.none { lower.startsWith(it) }
        }
    }

    private data class LanInterface(val local: Inet4Address, val broadcast: Inet4Address?)

    private inner class TcpLink(
        val id: String,
        val remoteIp: String,
        val socket: Socket,
    ) {
        val queue = ArrayBlockingQueue<ByteArray>(WRITE_QUEUE_CAP)
        val pendingBytes = AtomicInteger(0)
        val closed = AtomicBoolean(false)

        fun startIo() {
            Thread({ readLoop() }, "lan-rx-$id").apply { isDaemon = true; start() }
            Thread({ writeLoop() }, "lan-tx-$id").apply { isDaemon = true; start() }
        }

        fun enqueue(bytes: ByteArray) {
            if (closed.get()) return
            if (queue.offer(bytes)) {
                pendingBytes.addAndGet(bytes.size)
            } else {
                logDiag("tx queue full on $id, dropping ${bytes.size}B frame")
            }
        }

        fun closeQuietly() {
            if (!closed.compareAndSet(false, true)) return
            queue.clear()
            pendingBytes.set(0)
            runCatching { socket.close() }
        }

        private fun readLoop() {
            val buf = ByteArray(MAX_WRITE)
            try {
                val input = socket.getInputStream()
                while (!closed.get() && running.get()) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    val chunk = buf.copyOf(n)
                    handler.post {
                        if (running.get() && links.containsKey(id)) {
                            engine().onBytes(id, chunk)
                        }
                    }
                }
            } catch (_: IOException) {
                // Normal on disconnect or close
            } finally {
                teardownLink(this)
            }
        }

        private fun writeLoop() {
            try {
                val out = socket.getOutputStream()
                while (!closed.get() && running.get()) {
                    val frame = queue.take()
                    pendingBytes.addAndGet(-frame.size)
                    out.write(frame)
                    out.flush()
                }
            } catch (_: InterruptedException) {
                // Shutdown
            } catch (_: IOException) {
                // Peer disconnected
            } finally {
                teardownLink(this)
            }
        }
    }

    private val running = AtomicBoolean(false)
    private val linkSeq = AtomicInteger(0)
    private val beaconsSent = AtomicLong(0)
    private val beaconsReceived = AtomicLong(0)
    @Volatile private var sessionNonce: Long = 0L
    @Volatile private var listenPort: Int = 0
    @Volatile private var multicastJoined = false
    @Volatile private var lastError = ""
    @Volatile private var lastIfaceCount = 0

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var udpSocket: DatagramSocket? = null
    @Volatile private var multicastLock: WifiManager.MulticastLock? = null

    private val links = ConcurrentHashMap<String, TcpLink>()
    private val activeRemoteIps = ConcurrentHashMap<String, String>() // remoteIp -> linkId
    private val dialingIps = ConcurrentHashMap<String, Long>()        // remoteIp -> lastAttemptMs
    private val passiveFirstSeen = ConcurrentHashMap<String, Long>()  // remoteIp -> firstSeenMs

    private val beaconTick = Runnable {
        if (!running.get()) return@Runnable
        Thread({ sendBeaconOnce() }, "lan-beacon").apply { isDaemon = true; start() }
        val delay = if (links.isEmpty()) BEACON_SPARSE_MS else BEACON_CONNECTED_MS
        handler.postDelayed(beaconTickRef(), delay)
    }

    private fun beaconTickRef(): Runnable = beaconTick

    private fun logDiag(msg: String) {
        Log.d(TAG, msg)
        diag(msg)
    }

    fun diagnostics(): LanDiagnostics = LanDiagnostics(
        running = running.get(),
        listenPort = listenPort,
        localInterfaces = lastIfaceCount,
        multicastJoined = multicastJoined,
        beaconsSent = beaconsSent.get(),
        beaconsReceived = beaconsReceived.get(),
        activeLinks = links.size,
        lastError = lastError,
    )

    fun start() {
        if (!running.compareAndSet(false, true)) return
        sessionNonce = generateNonce()
        lastError = ""
        acquireMulticastLock()
        try {
            val ss = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(0))
            }
            serverSocket = ss
            listenPort = ss.localPort
            logDiag("TCP server listening on port $listenPort")
            Thread({ acceptLoop(ss) }, "lan-accept").apply { isDaemon = true; start() }
        } catch (e: Exception) {
            lastError = "tcpBind: ${e.javaClass.simpleName}: ${e.message}"
            logDiag(lastError)
            stop()
            return
        }

        Thread({ udpListenLoop() }, "lan-udp-rx").apply { isDaemon = true; start() }
        handler.removeCallbacks(beaconTick)
        handler.postDelayed(beaconTick, 300L)
    }

    /** Sends an immediate discovery beacon (e.g. when returning to foreground or switching Wi-Fi). */
    fun refreshDiscovery() {
        if (!running.get()) return
        handler.removeCallbacks(beaconTick)
        handler.post(beaconTick)
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        handler.removeCallbacks(beaconTick)
        listenPort = 0
        multicastJoined = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { udpSocket?.close() }
        udpSocket = null
        releaseMulticastLock()
        val snapshot = links.values.toList()
        links.clear()
        activeRemoteIps.clear()
        dialingIps.clear()
        passiveFirstSeen.clear()
        snapshot.forEach { link ->
            link.closeQuietly()
            handler.post { engine().onLinkDown(link.id) }
        }
        logDiag("stopped")
    }

    override fun write(linkId: String, bytes: ByteArray) {
        links[linkId]?.enqueue(bytes)
    }

    override fun pending(linkId: String): Int = links[linkId]?.pendingBytes?.get() ?: 0

    override fun close(linkId: String) {
        val link = links[linkId] ?: return
        teardownLink(link)
    }

    private fun generateNonce(): Long {
        val rng = SecureRandom()
        var n: Long
        do { n = rng.nextLong() } while (n == 0L)
        return n
    }

    private fun acquireMulticastLock() {
        val ctx = context ?: return
        runCatching {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val lock = wm.createMulticastLock("openchat-lan-mesh")
            lock.setReferenceCounted(false)
            lock.acquire()
            multicastLock = lock
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            multicastLock?.let { if (it.isHeld) it.release() }
        }
        multicastLock = null
    }

    private fun enumerateLanInterfaces(): List<LanInterface> {
        val out = ArrayList<LanInterface>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback || !isAllowedInterfaceName(iface.name)) continue
                for (ia in iface.interfaceAddresses) {
                    val addr = ia.address
                    if (addr is Inet4Address && isLocalLanAddress(addr)) {
                        val bcast = ia.broadcast as? Inet4Address
                        out.add(LanInterface(addr, bcast))
                    }
                }
            }
        }
        lastIfaceCount = out.size
        return out
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get() && !ss.isClosed) {
            val sock = try {
                ss.accept()
            } catch (_: IOException) {
                break
            }
            val remote = sock.inetAddress
            if (remote == null || !isLocalLanAddress(remote) || links.size >= MAX_LINKS) {
                runCatching { sock.close() }
                continue
            }
            val remoteIp = remote.hostAddress ?: run { runCatching { sock.close() }; continue }
            if (activeRemoteIps.containsKey(remoteIp)) {
                runCatching { sock.close() }
                continue
            }
            configureSocket(sock)
            registerSocket(remoteIp, sock, inbound = true)
        }
    }

    private fun udpListenLoop() {
        val sock: DatagramSocket = try {
            val ms = MulticastSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(discoveryPort))
            }
            val group = InetAddress.getByName(MULTICAST_GROUP)
            @Suppress("DEPRECATION")
            val joined = runCatching { ms.joinGroup(group); true }.getOrDefault(false)
            multicastJoined = joined
            logDiag("UDP listening on :$discoveryPort multicastJoined=$joined")
            ms
        } catch (e: Exception) {
            lastError = "udpBind: ${e.javaClass.simpleName}: ${e.message}"
            logDiag(lastError)
            return
        }
        udpSocket = sock
        val buf = ByteArray(64)
        val packet = DatagramPacket(buf, buf.size)
        while (running.get() && !sock.isClosed) {
            try {
                packet.length = buf.size
                sock.receive(packet)
                val sender = packet.address ?: continue
                if (!isLocalLanAddress(sender)) continue
                val beacon = LanBeacon.decode(packet.data, packet.length) ?: continue
                if (beacon.sessionNonce == sessionNonce) continue // our own beacon reflected back
                beaconsReceived.incrementAndGet()
                val remoteIp = sender.hostAddress ?: continue
                onPeerBeacon(remoteIp, beacon)
            } catch (_: SocketException) {
                break
            } catch (_: IOException) {
                if (!running.get()) break
            }
        }
    }

    private fun sendBeaconOnce() {
        val port = listenPort
        if (!running.get() || port <= 0) return
        val ifaces = enumerateLanInterfaces()
        if (ifaces.isEmpty()) return
        val payload = LanBeacon.encode(port, sessionNonce)
        val targets = LinkedHashSet<InetAddress>()
        runCatching { targets.add(InetAddress.getByName(MULTICAST_GROUP)) }
        ifaces.forEach { iface -> iface.broadcast?.let { targets.add(it) } }
        runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }

        try {
            DatagramSocket().use { ds ->
                ds.broadcast = true
                var sentAny = false
                for (dst in targets) {
                    runCatching {
                        ds.send(DatagramPacket(payload, payload.size, dst, discoveryPort))
                        sentAny = true
                    }
                }
                if (sentAny) beaconsSent.incrementAndGet()
            }
        } catch (e: Exception) {
            lastError = "beaconSend: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    private fun onPeerBeacon(remoteIp: String, beacon: LanBeacon) {
        if (!running.get() || links.size >= MAX_LINKS) return
        if (activeRemoteIps.containsKey(remoteIp)) {
            passiveFirstSeen.remove(remoteIp)
            return
        }
        val now = System.currentTimeMillis()
        val weDialFirst = LanBeacon.shouldInitiateDial(sessionNonce, beacon.sessionNonce)
        if (!weDialFirst) {
            val first = passiveFirstSeen.putIfAbsent(remoteIp, now) ?: now
            if (now - first < PASSIVE_FALLBACK_DIAL_MS) return
        }
        val prevAttempt = dialingIps[remoteIp]
        if (prevAttempt != null && now - prevAttempt < DIAL_COOLDOWN_MS) return
        dialingIps[remoteIp] = now

        Thread({ dialPeer(remoteIp, beacon.tcpPort) }, "lan-dial-$remoteIp").apply { isDaemon = true; start() }
    }

    private fun dialPeer(remoteIp: String, remotePort: Int) {
        if (!running.get() || activeRemoteIps.containsKey(remoteIp)) return
        val sock = Socket()
        try {
            configureSocket(sock)
            sock.connect(InetSocketAddress(remoteIp, remotePort), CONNECT_TIMEOUT_MS)
            if (!running.get() || activeRemoteIps.containsKey(remoteIp)) {
                runCatching { sock.close() }
                return
            }
            registerSocket(remoteIp, sock, inbound = false)
        } catch (e: Exception) {
            runCatching { sock.close() }
            logDiag("dial failed: ${e.javaClass.simpleName}")
        }
    }

    private fun configureSocket(sock: Socket) {
        runCatching {
            sock.tcpNoDelay = true
            sock.keepAlive = true
        }
    }

    private fun registerSocket(remoteIp: String, sock: Socket, inbound: Boolean) {
        val seq = linkSeq.incrementAndGet()
        val id = "$LINK_PREFIX$seq:$remoteIp"
        if (activeRemoteIps.putIfAbsent(remoteIp, id) != null) {
            runCatching { sock.close() }
            return
        }
        passiveFirstSeen.remove(remoteIp)
        val link = TcpLink(id, remoteIp, sock)
        links[id] = link
        logDiag("LAN link UP lan#$seq (${if (inbound) "in" else "out"})")
        handler.post {
            if (running.get() && links.containsKey(id)) {
                engine().onLinkUp(id, MAX_WRITE)
                link.startIo()
            } else {
                teardownLink(link)
            }
        }
    }

    private fun teardownLink(link: TcpLink) {
        link.closeQuietly()
        val removed = links.remove(link.id)
        activeRemoteIps.remove(link.remoteIp, link.id)
        if (removed != null) {
            logDiag("LAN link DOWN ${link.id.substringBeforeLast(':')}")
            handler.post { engine().onLinkDown(link.id) }
        }
    }
}
