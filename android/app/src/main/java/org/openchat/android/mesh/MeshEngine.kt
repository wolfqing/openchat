package org.openchat.android.mesh

import org.openchat.android.core.Announcement
import org.openchat.android.core.Board
import org.openchat.android.core.BoardPost
import org.openchat.android.core.BoardStore
import org.openchat.android.core.BoardTombstone
import org.openchat.android.core.CourierEnvelope
import org.openchat.android.core.Deduplicator
import org.openchat.android.core.FilePacket
import org.openchat.android.core.FragmentAssembler
import org.openchat.android.core.Fragmenter
import org.openchat.android.core.GcsFilter
import org.openchat.android.core.LocalPrekeys
import org.openchat.android.core.PrekeyBundle
import org.openchat.android.core.PrekeyCache
import org.openchat.android.core.MessageType
import org.openchat.android.core.PacketId
import org.openchat.android.core.AuthPeerState
import org.openchat.android.core.SyncRequest
import org.openchat.android.core.SyncTypes
import org.openchat.android.core.VerifyQr
import org.openchat.android.core.NoisePayload
import org.openchat.android.core.NoisePayloadType
import org.openchat.android.core.Packet
import org.openchat.android.core.PacketCodec
import org.openchat.android.core.PrivateMessage
import org.openchat.android.core.RelayPolicy
import org.openchat.android.core.StreamFramer
import org.openchat.android.core.hexToBytes
import org.openchat.android.core.splitUtf8
import org.openchat.android.core.toHex
import org.openchat.android.crypto.CipherState
import org.openchat.android.crypto.Crypto
import org.openchat.android.crypto.HandshakeXX
import org.openchat.android.crypto.NoiseX
import java.util.UUID
import kotlin.random.Random

/** Runs tasks on one thread. Every MeshEngine method must be called through it. */
interface Scheduler {
    fun post(task: () -> Unit)
    fun schedule(delayMs: Long, task: () -> Unit): Cancellable
    fun now(): Long
}

fun interface Cancellable { fun cancel() }

/** Platform side of a link: writes raw bytes. One link = one connected remote device. */
fun interface LinkWriter {
    fun write(linkId: String, bytes: ByteArray)
    /** Bytes accepted by [write] and not yet on the air; lets the engine pace fragments to the radio. */
    fun pending(linkId: String): Int = 0
    /** Retires a redundant link (e.g. a stale central duplicate after a peer rotated its BLE address). */
    fun close(linkId: String) {}
}

data class MeshPeer(
    val peerIdHex: String,
    val nickname: String,
    val noisePublicKey: ByteArray,
    val signingPublicKey: ByteArray,
    val lastSeen: Long,
    val direct: Boolean,
    /** Links crossed by its latest announce: 1 for a neighbour, null when unknown (§30). */
    val hops: Int? = null,
    /** Peer IDs this peer's latest announce claimed as direct links (for topology & /trace). */
    val neighbors: Set<String> = emptySet(),
    /** Direct neighbour through which we last heard this relayed peer's announce (local only). */
    val heardViaPeerHex: String? = null,
) {
    val fingerprint: String get() = org.openchat.android.core.sha256(noisePublicKey).toHex()
}

/** A pong: round trip in milliseconds, and links crossed on the way back when the TTLs add up. */
data class PingResult(val rttMs: Long, val hops: Int?)

interface MeshListener {
    fun onPeersChanged(peers: List<MeshPeer>) {}
    /** [replayed]: it came from history sync (§14) rather than live. */
    /** [hops] counts the links a message crossed (1 = straight from a neighbour); null when unknown, as for synced history. */
    fun onPublicMessage(senderHex: String, nickname: String, text: String, timestamp: Long, replayed: Boolean = false, hops: Int? = null) {}
    fun onPrivateMessage(senderHex: String, nickname: String, messageId: String, text: String, timestamp: Long, hops: Int? = null) {}
    fun onDelivered(peerHex: String, messageId: String) {}
    fun onRead(peerHex: String, messageId: String) {}
    fun onSessionEstablished(peerHex: String) {}
    /** A private message is waiting in the outbox because the peer is out of reach (§13.1). */
    fun onQueued(peerHex: String, messageId: String) {}
    /** A sealed copy of the message was handed to a courier (§13.1). */
    fun onCarried(peerHex: String, messageId: String) {}
    /** A private message left the outbox without a receipt: it was never confirmed delivered. */
    fun onExpired(peerHex: String, messageId: String) {}
    /** Outbox, carried mail or remembered keys changed; the owner should persist [MeshEngine.exportState]. */
    fun onStateChanged() {}
    /** An image or voice note arrived, public or private (§18). Already type-checked. */
    fun onFile(senderHex: String, nickname: String, file: FilePacket, isPrivate: Boolean, timestamp: Long, hops: Int? = null) {}
    /** The peer proved it holds the keys from the verification QR we scanned (§16.2). */
    fun onVerified(peerHex: String) {}
    /** A live voice packet (§29) from an authenticated sender. */
    fun onVoiceFrame(senderHex: String, nickname: String, content: ByteArray, isPrivate: Boolean, hops: Int? = null) {}
    /** A vouch batch over Noise from the holder of [sessionKey], whose announced signing key is [signingKey] (§26). */
    fun onVouch(peerHex: String, sessionKey: ByteArray, signingKey: ByteArray, batch: ByteArray) {}
    /**
     * Group state arrived inside the Noise session with [peerHex] (§22.2). [sessionKey] is the
     * Noise static key that session authenticated, so the caller can check it is the creator.
     */
    fun onGroupState(peerHex: String, sessionKey: ByteArray, invite: Boolean, payload: ByteArray) {}
    /** A sealed group message (§22.3); only members can open it. */
    fun onGroupMessage(payload: ByteArray, timestamp: Long) {}
    /** A Nostr carrier packet (§24.3); [directed] when it was addressed to us. */
    fun onCarrier(senderHex: String, payload: ByteArray, directed: Boolean) {}
    /** Mail for an absent peer was sealed; with the bridge on it may also be parked on relays (§24.4). */
    fun onDrop(envelope: ByteArray, recipientTagHex: String, expiresAt: Long) {}
    /** The board changed (§23). [arrived] is a post first seen just now; [live] is false for synced history. */
    fun onBoardChanged(arrived: BoardPost?, live: Boolean) {}
}

/**
 * Transport-agnostic mesh node: framing, dedup, relaying, presence and Noise
 * sessions as described in docs/protocol-spec.md. The BLE layer feeds it link
 * events and bytes; it never touches Android APIs.
 */
class MeshEngine(
    @Volatile var identity: Identity,
    private val scheduler: Scheduler,
    private val writer: LinkWriter,
    private val listener: MeshListener,
    private val random: Random = Random.Default,
) {
    private class Link(val id: String, var maxWrite: Int, val connectedAt: Long = 0L) {
        val framer = StreamFramer()
        var peerHex: String? = null
    }

    private class PeerState(
        var nickname: String,
        val noiseKey: ByteArray,
        val signingKey: ByteArray,
        var lastSeen: Long,
        var directLinks: MutableSet<String> = mutableSetOf(),
        var announce: Packet? = null, // latest verified announce, served to sync requests (§14.4)
        var capabilities: Long = 0,
        var bridgeCell: String? = null, // the rendezvous cell a bridge phone advertises (§24.2)
        var neighbors: Set<String> = emptySet(), // peer IDs its announce claims as direct links, for /trace (§25.2)
        var hops: Int? = null, // links its latest live announce crossed (§30)
        var heardViaPeerHex: String? = null, // local observation: which direct neighbour relayed its latest announce
    )

    private class Session(val handshake: HandshakeXX?, val startedAt: Long) {
        var send: CipherState? = null
        var recv: CipherState? = null
        var establishedAt = 0L
        var lastUsed = startedAt
        var messagesSent = 0
        var decryptFailures = 0
        var remoteStatic: ByteArray? = null // the Noise key the handshake proved
        val established get() = send != null
        val pending get() = handshake != null && send == null
        /** Zeroes every key this attempt or session holds, including a half-done handshake's. */
        fun wipe() { send?.clear(); recv?.clear(); send = null; recv = null; handshake?.destroy() }
    }

    private val links = LinkedHashMap<String, Link>()
    private val peers = HashMap<String, PeerState>()
    private val sessions = HashMap<String, Session>()
    // A peer re-handshaking while we still hold a session with it: the old session keeps working
    // until the new one completes, so a forged message 1 cannot cut an established session (§8.1).
    private val candidates = HashMap<String, Session>()
    private val pendingNoise = HashMap<String, ArrayDeque<ByteArray>>()
    // Ciphertexts that overtook the last handshake message on a relay path.
    private val earlyCiphertexts = HashMap<String, ArrayDeque<Pair<ByteArray, Int?>>>() // ciphertext, hops
    private val lastHandshakeStart = HashMap<String, Long>()
    private val dedup = Deduplicator(maxEntries = DEDUP_ENTRIES, clock = scheduler::now)
    private var assembler = FragmentAssembler(clock = scheduler::now)
    private val pendingRelays = HashMap<String, Cancellable>()
    // Store-and-forward (§13).
    private val known = HashMap<String, KnownPeer>()
    private val outbox = LinkedHashMap<String, QueuedMessage>()
    private val carried = ArrayList<CarriedEnvelope>()
    private val seenIds = LinkedHashSet<String>()   // private message IDs already delivered to the listener
    private val acked = LinkedHashMap<String, Int>() // message ID -> best receipt seen (1 delivered, 2 read)
    private val pendingAcks = HashMap<String, MutableSet<String>>()
    private val pendingVerify = HashMap<String, ByteArray>() // peer hex -> challenge nonce
    // Mesh diagnostics (§25): outstanding pings by nonce, and the pong budget per ingress link.
    private class Probe(val peerHex: String, val sentAt: Long, val timeout: Cancellable, val done: (PingResult?) -> Unit)
    private val probes = HashMap<String, Probe>()
    private val pingReplies = HashMap<String, ArrayDeque<Long>>()
    private val peerCaps = HashMap<String, Long>() // from authenticated peer state, per peer (§18.2)
    // History sync (§14).
    private val history = LinkedHashMap<String, Packet>() // packet ID hex -> verified public message
    private val board = BoardStore(scheduler::now)
    private val groupHistory = LinkedHashMap<String, Packet>() // packet ID hex -> sealed group message (§22.3)
    // One-time prekeys (§27).
    private val localPrekeys = LocalPrekeys(scheduler::now)
    private val prekeyCache = PrekeyCache(scheduler::now)
    private val pendingBundles = LinkedHashMap<String, Packet>() // owner peer hex -> bundle waiting for its announce
    private var myBundle: Packet? = null
    private var lastBundleSent = 0L
    private var myAnnounce: Packet? = null
    private val pendingSync = HashMap<String, Long>()     // peer hex -> when we last asked it
    private val syncReplies = HashMap<String, ArrayList<Long>>() // peer hex -> times we answered it
    private var lastSyncRound = 0L
    private var lastPrune = 0L
    private var lastSeenUnsavedSince = 0L // when a remembered peer's lastSeen first moved without being saved
    private var lastAnnounce = 0L
    private var nextAnnounceDue = 0L
    private var lastTrafficAt = 0L
    private val bridgeDeposited = LinkedHashSet<String>()
    private var running = false

    /** Local block list, by Noise static key: messages from these senders are dropped unanswered. */
    @Volatile var isBlocked: (noiseKey: ByteArray) -> Boolean = { false }

    /** People whose keys must survive the remembered-peer cap (favorites, verified): a flood of strangers cannot push them out. */
    @Volatile var isPinned: (noiseKey: ByteArray) -> Boolean = { false }

    val myPeerHex get() = identity.peerIdHex
    val carriedCount get() = carried.size
    val outboxCount get() = outbox.size
    val historyCount get() = history.size
    /** Sessions in any state, including handshakes still running; for tests and diagnostics. */
    val sessionCount get() = sessions.size + candidates.size
    val knownCount get() = known.size

    fun exportState(): MeshState {
        lastSeenUnsavedSince = 0 // whatever is exported carries the current times
        return MeshState(
            HashMap(known), outbox.values.toList(), carried.toList(), history.values.toList(), board.entries(),
            localPrekeys.serialize(), prekeyCache.all().map { MeshState.StoredBundle(it.packet, it.used.toSet(), it.assigned.toMap()) },
        )
    }

    fun importState(s: MeshState) {
        known.putAll(s.known)
        s.outbox.forEach { outbox[it.messageId] = it }
        carried.addAll(s.carried)
        s.history.forEach { storeHistory(it) }
        // Re-verified on the way in: the file is ours, but the posts came from strangers.
        s.board.forEach { e -> Board.decode(e.packet.payload)?.takeIf(::boardSigned)?.let { board.ingest(it, e.packet, e.retainUntil) } }
        s.localPrekeys?.let { localPrekeys.restore(it) }
        // Re-verified on the way in, like board posts.
        for (b in s.bundles) {
            val bundle = PrekeyBundle.decode(b.packet.payload) ?: continue
            val key = known[Identity.peerIdFor(bundle.noiseKey).toHex()]?.takeIf { it.noiseKey.contentEquals(bundle.noiseKey) }?.signingKey ?: continue
            if (bundle.verify(key) && verify(b.packet, key)) prekeyCache.ingest(bundle, b.packet, b.used, b.assigned)
        }
        prune(scheduler.now())
    }

    /** 0 = not queued, 1 = waiting for the peer, 2 = at least one courier holds a copy. */
    fun outboxState(messageId: String): Int = outbox[messageId]?.let { if (it.couriers.isEmpty()) 1 else 2 } ?: 0

    // ---------------------------------------------------------------- lifecycle

    fun start() {
        running = true
        sendAnnounce(force = true)
        tick()
    }

    fun stop() {
        if (running) sendLeave()
        running = false
    }

    /** Clears every piece of state tied to the old identity (panic wipe, §10). */
    fun resetIdentity(newIdentity: Identity) {
        val old = identity
        identity = newIdentity
        peers.clear(); sessions.values.forEach { it.wipe() }; sessions.clear(); candidates.values.forEach { it.wipe() }; candidates.clear()
        pendingNoise.clear(); lastHandshakeStart.clear(); earlyCiphertexts.clear()
        known.clear(); outbox.clear(); carried.clear(); seenIds.clear(); acked.clear(); pendingAcks.clear()
        history.clear(); groupHistory.clear(); board.clear(); pendingVerify.clear(); peerCaps.clear(); myAnnounce = null; pendingSync.clear(); syncReplies.clear()
        probes.values.forEach { it.timeout.cancel() }; probes.clear(); pingReplies.clear()
        localPrekeys.clear(); prekeyCache.clear(); pendingBundles.clear(); myBundle = null; lastBundleSent = 0
        pendingRelays.values.forEach { it.cancel() }; pendingRelays.clear()
        dedup.clear()
        bridgeDeposited.clear()
        lastTrafficAt = 0L
        lastSeenUnsavedSince = 0
        assembler = FragmentAssembler(clock = scheduler::now)
        links.values.forEach { it.peerHex = null; it.framer.reset() }
        // The old private keys stay in memory only as long as the garbage collector pleases; zero them now.
        if (old !== newIdentity) old.destroy()
        publishPeers()
        sendAnnounce(force = true)
    }

    fun updateNickname(name: String) {
        identity = identity.withNickname(name)
        lastAnnounce = 0
        sendAnnounce(force = true)
    }

    private fun tick() {
        if (!running) return
        val now = scheduler.now()
        val trafficAnnounceDue = links.isNotEmpty() && lastTrafficAt != 0L &&
            now - lastTrafficAt <= RECENT_TRAFFIC_ANNOUNCE_MS && now - lastAnnounce >= RECENT_TRAFFIC_ANNOUNCE_MS
        if (now >= nextAnnounceDue) sendAnnounce(force = false)
        else if (trafficAnnounceDue) sendAnnounce(force = true)
        expirePeers(now)
        expireHandshakes(now)
        rekeyOldSessions(now)
        if (now - lastPrune > 30_000) { lastPrune = now; prune(now) }
        if (lastSeenUnsavedSince != 0L && now - lastSeenUnsavedSince >= LAST_SEEN_SAVE_MS) { lastSeenUnsavedSince = 0; listener.onStateChanged() }
        if (now - lastSyncRound >= SYNC_INTERVAL_MS) { lastSyncRound = now; syncRound() }
        scheduler.schedule(1000) { tick() }
    }

    // ---------------------------------------------------------------- links

    fun onLinkUp(linkId: String, maxWrite: Int) {
        links[linkId] = Link(linkId, maxWrite, connectedAt = scheduler.now())
        sendAnnounce(force = true)
    }

    fun onLinkMtu(linkId: String, maxWrite: Int) { links[linkId]?.maxWrite = maxWrite }

    fun onLinkDown(linkId: String) {
        val link = links.remove(linkId) ?: return
        pingReplies.remove(linkId)
        link.peerHex?.let { hex -> peers[hex]?.directLinks?.remove(linkId) }
        publishPeers()
    }

    val linkCount get() = links.size

    fun onBytes(linkId: String, bytes: ByteArray) {
        val link = links[linkId] ?: return
        for (frame in link.framer.append(bytes)) {
            val packet = PacketCodec.decode(frame) ?: continue
            receive(packet, linkId)
        }
    }

    // ---------------------------------------------------------------- sending API

    /** Returns the packet timestamp, which the bridge needs for its stable message ID, or 0. */
    fun sendPublic(text: String): Long {
        val now = scheduler.now()
        lastTrafficAt = now
        val p = sign(Packet(type = MessageType.MESSAGE, senderId = identity.peerId, timestamp = now, payload = text.toByteArray(Charsets.UTF_8)))
            ?: return 0
        dedup.markIfNew(Deduplicator.key(p))
        storeHistory(p)
        broadcast(p, exclude = null)
        return p.timestamp
    }

    /**
     * Sends a private message; returns the message IDs used (one per 255-byte chunk).
     * Each chunk stays in the outbox until a receipt arrives (§13.1). A peer out of
     * reach gets the message by courier.
     */
    fun sendPrivate(peerHex: String, text: String): List<String> {
        val ids = ArrayList<String>()
        val now = scheduler.now()
        lastTrafficAt = now
        val reachable = peers.containsKey(peerHex)
        for (chunk in splitUtf8(text, PrivateMessage.MAX_CONTENT_BYTES)) {
            val id = UUID.randomUUID().toString().uppercase()
            val body = PrivateMessage(id, chunk).encode() ?: continue
            val plain = NoisePayload(NoisePayloadType.PRIVATE_MESSAGE, body).encode()
            val q = QueuedMessage(id, peerHex, plain, now)
            outbox[id] = q
            while (outbox.size > OUTBOX_CAP) outbox.remove(outbox.keys.first())?.let { listener.onExpired(it.peerHex, it.messageId) }
            if (reachable) sendNoise(peerHex, plain) else { listener.onQueued(peerHex, id); deposit(q); drop(q) }
            ids.add(id)
        }
        listener.onStateChanged()
        return ids
    }

    /** Asks a peer to prove it holds its Noise key, after we scanned its QR (§16.2). */
    fun sendVerifyChallenge(peerHex: String) {
        val key = noiseKeyOf(peerHex) ?: return
        val nonce = random.nextBytes(16)
        pendingVerify[peerHex] = nonce
        sendNoise(peerHex, NoisePayload(NoisePayloadType.VERIFY_CHALLENGE, VerifyQr.challenge(key.toHex(), nonce)).encode())
    }

    fun sendReadReceipt(peerHex: String, messageId: String) =
        sendNoise(peerHex, NoisePayload(NoisePayloadType.READ_RECEIPT, messageId.toByteArray(Charsets.UTF_8)).encode())

    fun peersSnapshot(): List<MeshPeer> = peers.map { (hex, s) ->
        val direct = s.directLinks.any { links.containsKey(it) }
        MeshPeer(
            peerIdHex = hex,
            nickname = s.nickname,
            noisePublicKey = s.noiseKey,
            signingPublicKey = s.signingKey,
            lastSeen = s.lastSeen,
            direct = direct,
            hops = if (direct) 1 else s.hops,
            neighbors = s.neighbors,
            heardViaPeerHex = if (direct) null else s.heardViaPeerHex,
        )
    }.sortedBy { it.nickname.lowercase() }

    /** Heard from recently, directly or through relays: mesh delivery is worth trying. */
    fun isReachable(peerHex: String) = peers.containsKey(peerHex)

    fun hasSession(peerHex: String) = sessions[peerHex]?.established == true

    /** Peers with an active established Noise XX session, for live private PTT readiness. */
    fun establishedSessionPeers(): Set<String> = sessions.filterValues { it.established }.keys.toSet()

    /** Pre-warms a Noise XX session with a reachable peer before private live PTT starts. */
    fun ensureSession(peerHex: String) {
        if (isReachable(peerHex) && !hasSession(peerHex)) startHandshake(peerHex)
    }

    // ---------------------------------------------------------------- presence

    private fun sendAnnounce(force: Boolean) {
        val now = scheduler.now()
        if (!force && now < nextAnnounceDue) return
        if (now - lastAnnounce < 1000) {
            // Rate-limited. A forced announce (new link, new name) must still go out promptly: the
            // tick sends it the moment the limit allows instead of at the next periodic slot.
            if (force) nextAnnounceDue = minOf(nextAnnounceDue, lastAnnounce + 1000)
            return
        }
        // No neighbour list: it hands any listener the local social graph, and routing falls back to flooding (§20).
        val caps = myCapabilities
        val payload = Announcement(identity.nickname, identity.noise.publicKey, identity.signing.publicKey, emptyList(), caps, bridgeCell).encode() ?: return
        val p = sign(Packet(type = MessageType.ANNOUNCE, senderId = identity.peerId, timestamp = now, payload = payload)) ?: return
        dedup.markIfNew(Deduplicator.key(p))
        myAnnounce = p
        lastAnnounce = now
        sendPrekeyBundle(force = false)
        nextAnnounceDue = now + when {
            links.isEmpty() -> 4_000L
            links.size >= RelayPolicy.HIGH_DEGREE -> 30_000L + random.nextLong(-8_000, 8_001)
            else -> 15_000L + random.nextLong(-4_000, 4_001)
        }
        broadcast(p, exclude = null)
    }

    private fun sendLeave() {
        val p = sign(Packet(type = MessageType.LEAVE, senderId = identity.peerId, timestamp = scheduler.now(), payload = ByteArray(0))) ?: return
        broadcast(p, exclude = null)
    }

    private fun expirePeers(now: Long) {
        val gone = peers.filterValues { it.directLinks.isEmpty() && now - it.lastSeen > 60_000 }.keys
        if (gone.isEmpty()) return
        gone.forEach { peers.remove(it); peerCaps.remove(it); pendingVerify.remove(it) }
        publishPeers()
    }

    /**
     * A handshake that did not finish in [HANDSHAKE_TIMEOUT_MS] lost a message somewhere: drop it
     * and, if something is waiting to be sent, try again. Also forgets strangers' half-open
     * handshakes and idle sessions of peers long gone, so neither table grows without bound.
     */
    private fun expireHandshakes(now: Long) {
        val timedOut = sessions.filterValues { it.pending && now - it.startedAt > HANDSHAKE_TIMEOUT_MS }.keys.toList()
        for (hex in timedOut) {
            sessions.remove(hex)?.wipe()
            earlyCiphertexts.remove(hex)
            if (pendingNoise[hex]?.isNotEmpty() == true && peers.containsKey(hex)) startHandshake(hex)
        }
        candidates.entries.removeAll { (now - it.value.startedAt > HANDSHAKE_TIMEOUT_MS).also { gone -> if (gone) it.value.wipe() } }
        lastHandshakeStart.entries.removeAll { now - it.value > HANDSHAKE_TIMEOUT_MS }
        sessions.entries.removeAll { (hex, s) ->
            (s.established && !peers.containsKey(hex) && now - s.lastUsed > SESSION_IDLE_MS).also { if (it) s.wipe() }
        }
    }

    private fun publishPeers() = listener.onPeersChanged(peersSnapshot())

    /**
     * Links a packet crossed, read off its TTL: every bitchat client sends at 7 and each relay
     * takes one off, so 7 on arrival means straight from a neighbour (§30). Synced copies and
     * TTLs above the default say nothing about the path.
     */
    private fun hopsOf(p: Packet): Int? = if (p.isRsr || p.ttl > Packet.DEFAULT_TTL) null else Packet.DEFAULT_TTL - p.ttl + 1

    // ---------------------------------------------------------------- receive pipeline

    private fun receive(p: Packet, linkId: String?, relayable: Boolean = true) {
        // A sync reply is only taken from a neighbour we asked recently (§14.5).
        if (p.isRsr && !solicited(linkId)) return
        if (p.type == MessageType.FRAGMENT) {
            // Relay fragments independently, and try to reassemble locally.
            if (!dedup.markIfNew(Deduplicator.key(p))) { if (!p.isRsr) pendingRelays.remove(Deduplicator.key(p))?.cancel(); return }
            val addressedToMe = p.recipientId?.toHex() == myPeerHex
            // The original keeps its full TTL inside the fragments; the fragments' own TTL says how far
            // it travelled, so a reassembled announce cannot pass for a neighbour's (§4.1).
            if (p.isBroadcast || addressedToMe) assembler.accept(p)?.let { receive(it.copy(ttl = minOf(it.ttl, p.ttl)), linkId, relayable = false) }
            maybeRelay(p, linkId)
            return
        }
        val key = Deduplicator.key(p)
        // A duplicate means someone else already relayed it, so ours can be dropped. A sync reply
        // does not: it went to us alone (TTL 0), and the flood still needs our relay (§14.5).
        if (!dedup.markIfNew(key)) { if (!p.isRsr) pendingRelays.remove(key)?.cancel(); return }

        val senderHex = p.senderId.toHex()
        if (senderHex == myPeerHex) return
        val forMe = !p.isBroadcast && p.recipientId!!.toHex() == myPeerHex
        if (!p.isRsr && p.type != MessageType.ANNOUNCE && p.type != MessageType.REQUEST_SYNC) {
            lastTrafficAt = scheduler.now()
        }

        when (p.type) {
            MessageType.ANNOUNCE -> if (!handleAnnounce(p, linkId)) return
            MessageType.LEAVE -> if (!handleLeave(p)) return
            MessageType.MESSAGE -> if (!handlePublic(p)) return
            MessageType.NOISE_HANDSHAKE -> if (forMe) { handleHandshake(senderHex, p.payload); return }
            MessageType.NOISE_ENCRYPTED -> if (forMe) { handleEncrypted(senderHex, p.payload, hopsOf(p)); return }
            MessageType.COURIER_ENVELOPE -> if (forMe) { handleCourier(p, linkId); return }
            MessageType.REQUEST_SYNC -> { if (forMe || p.isBroadcast) handleSyncRequest(p, linkId); return }
            MessageType.GROUP_MESSAGE -> if (p.isBroadcast && !handleGroupMessage(p)) return
            MessageType.BOARD_POST -> if (p.isBroadcast && !handleBoard(p)) return
            MessageType.NOSTR_CARRIER -> {
                if (forMe) {
                    // A deposit is work done on the sender's behalf: only from a peer whose signature we can check.
                    val key = peers[senderHex]?.signingKey ?: return
                    if (verify(p, key)) listener.onCarrier(senderHex, p.payload, directed = true)
                    return
                }
                if (p.isBroadcast) listener.onCarrier(senderHex, p.payload, directed = false)
            }
            MessageType.PREKEY_BUNDLE -> if (p.isBroadcast && !handlePrekeyBundle(p)) return
            MessageType.VOICE_FRAME -> if (!p.isBroadcast || !handleVoiceFrame(p)) return
            MessageType.PING -> if (forMe) { handlePing(p, linkId); return }
            MessageType.PONG -> if (forMe) { handlePong(p); return }
            MessageType.FILE_TRANSFER -> if (p.isBroadcast || forMe) { if (!handleFile(p, forMe)) return; if (forMe) return }
        }
        // Reassembled packets were already relayed as fragments.
        if (relayable && linkId != null) maybeRelay(p, linkId)
    }

    private fun maybeRelay(p: Packet, ingress: String?) {
        val senderIsSelf = p.senderId.toHex() == myPeerHex
        val forMe = !p.isBroadcast && p.recipientId!!.toHex() == myPeerHex
        val d = RelayPolicy.decide(p, senderIsSelf, forMe, links.size, random)
        if (!d.relay) return
        val relayed = p.copy(ttl = d.newTtl)
        val key = Deduplicator.key(p)
        pendingRelays[key] = scheduler.schedule(d.delayMs) {
            pendingRelays.remove(key)
            // Directed packets go straight to the recipient when it is a neighbour.
            val target = p.recipientId?.toHex()?.let { hex -> peers[hex]?.directLinks?.firstOrNull { it != ingress && links.containsKey(it) } }
            if (!p.isBroadcast && target != null) sendOn(listOf(target), relayed) else broadcast(relayed, exclude = ingress, relaying = true)
        }
    }

    private fun handleAnnounce(p: Packet, linkId: String?): Boolean {
        val a = Announcement.decode(p.payload) ?: return false
        if (a.noisePublicKey.size != 32 || a.signingPublicKey.size != 32) return false
        if (!Identity.peerIdFor(a.noisePublicKey).contentEquals(p.senderId)) return false
        if (!verify(p, a.signingPublicKey)) return false
        val hex = p.senderId.toHex()
        val existing = peers[hex]
        // The signing key is pinned to the Noise key for as long as we remember the peer (§4.2):
        // a copy of someone's Noise key under a different signing key is an impersonation attempt.
        val pinned = existing?.signingKey ?: known[hex]?.signingKey
        if (pinned != null && !pinned.contentEquals(a.signingPublicKey)) return false
        val now = scheduler.now()
        if (p.isRsr) {
            // A neighbour's cached copy says the peer was around, not that it still is: it keeps the
            // keys for verifying synced messages but must not create or refresh presence, or two
            // neighbours would keep a departed peer alive between them for as long as the cache lasts.
            remember(hex, a.noisePublicKey, a.signingPublicKey, a.nickname, now)
            existing?.let { if ((it.announce?.timestamp ?: 0) <= p.timestamp) it.announce = p }
            return true
        }
        val state = existing ?: PeerState(a.nickname, a.noisePublicKey, a.signingPublicKey, now).also { peers[hex] = it }
        val newNeighbors = a.directNeighbors.map { it.toHex() }.toSet()
        val newHops = hopsOf(p)
        val ingressPeer = linkId?.let { links[it]?.peerHex }?.takeIf { it != hex && it != myPeerHex }
        val newVia = if (p.ttl < Packet.DEFAULT_TTL && ingressPeer != null) ingressPeer else state.heardViaPeerHex
        val changed = existing == null ||
            existing.nickname != a.nickname ||
            existing.neighbors != newNeighbors ||
            (newHops != null && existing.hops != newHops) ||
            existing.heardViaPeerHex != newVia
        state.nickname = a.nickname
        state.lastSeen = now
        state.capabilities = a.capabilities ?: 0
        state.bridgeCell = a.bridgeGeohash?.takeIf { it.isNotEmpty() }
        state.neighbors = newNeighbors
        newHops?.let { state.hops = it }
        state.heardViaPeerHex = newVia
        if ((state.announce?.timestamp ?: 0) <= p.timestamp) state.announce = p
        // An announce at full TTL straight off a link came from that link's device.
        var newlyDirect = false
        if (linkId != null && p.ttl >= Packet.DEFAULT_TTL) {
            val link = links[linkId]
            if (link != null && link.peerHex != hex) {
                // The device on this link now speaks as someone else (a panic wipe, or a peer-ID
                // rotation); the old peer is no longer direct here and may expire like any other.
                link.peerHex?.let { old -> peers[old]?.directLinks?.remove(linkId) }
                link.peerHex = hex
                state.directLinks.add(linkId)
                state.heardViaPeerHex = null
                newlyDirect = true
                consolidateCentralLinks(state, linkId)
                publishPeers()
                scheduler.schedule(INITIAL_SYNC_DELAY_MS) { if (links[linkId]?.peerHex == hex) requestSyncFrom(hex, linkId) }
            }
        }
        if (changed && !newlyDirect) publishPeers()
        pendingBundles.remove(hex)?.let { handlePrekeyBundle(it) }
        flushIfPossible(hex)
        remember(hex, a.noisePublicKey, a.signingPublicKey, a.nickname, now)
        if (existing == null || newlyDirect) { flushOutboxTo(hex); flushAcksTo(hex) }
        val direct = state.directLinks.any { links.containsKey(it) }
        handoverTo(hex, a.noisePublicKey, direct)
        if (direct) { sprayTo(hex, a.noisePublicKey); depositWith(hex, a.noisePublicKey) }
        return true
    }

    private fun handleLeave(p: Packet): Boolean {
        val hex = p.senderId.toHex()
        val peer = peers[hex] ?: return false
        if (!verify(p, peer.signingKey)) return false
        peers.remove(hex)
        sessions.remove(hex)?.wipe()
        candidates.remove(hex)
        publishPeers()
        return true
    }

    private fun handlePublic(p: Packet): Boolean {
        val hex = p.senderId.toHex()
        // A synced message may come from a peer that already left; its remembered key still verifies it.
        val peer = peers[hex]
        val signingKey = peer?.signingKey ?: known[hex]?.signingKey ?: return false
        if (!verify(p, signingKey)) return false
        if (!isPublicFresh(p, scheduler.now())) return false
        (peer?.noiseKey ?: known[hex]?.noiseKey)?.let { if (isBlocked(it)) return true } // relayed and synced, never shown
        val text = try { String(p.payload, Charsets.UTF_8) } catch (e: Exception) { return false }
        if (peer != null && !p.isRsr) peer.lastSeen = scheduler.now()
        if (p.isBroadcast) storeHistory(p)
        listener.onPublicMessage(hex, peer?.nickname ?: known[hex]!!.nickname, text, p.timestamp, replayed = p.isRsr, hops = hopsOf(p))
        return true
    }

    // ---------------------------------------------------------------- media (§18)

    /** Encrypted private media is sent only to a peer that said, inside the session, it can take it. */
    fun canSendPrivateFile(peerHex: String) =
        hasSession(peerHex) && (peerCaps[peerHex] ?: 0L) and AuthPeerState.CAP_PRIVATE_MEDIA != 0L

    fun sendPrivateFile(peerHex: String, file: FilePacket): Boolean {
        if (!canSendPrivateFile(peerHex)) return false
        val body = file.encode() ?: return false
        sendNoise(peerHex, NoisePayload(NoisePayloadType.PRIVATE_FILE, body).encode())
        return true
    }

    // ---------------------------------------------------------------- mesh bridge (§24)

    /** Our advertised rendezvous cell while the bridge is on, or null. Re-announces on change. */
    @Volatile var bridgeCell: String? = null
        private set
    @Volatile var gateway = false
        private set

    /** Retires older duplicate central links to the same peer (e.g. after BLE privacy-address rotation). */
    private fun consolidateCentralLinks(state: PeerState, activeLinkId: String) {
        if (!activeLinkId.startsWith("c:")) return
        val liveCentrals = state.directLinks.mapNotNull { id ->
            if (id.startsWith("c:")) links[id] else null
        }
        if (liveCentrals.size <= 1) return
        val keep = liveCentrals.maxWithOrNull(
            compareBy<Link> { it.connectedAt }.thenBy { if (it.id == activeLinkId) 1 else 0 },
        ) ?: return
        for (dup in liveCentrals) {
            if (dup.id != keep.id) {
                state.directLinks.remove(dup.id)
                writer.close(dup.id)
            }
        }
    }

    fun setBridgeCell(cell: String?) {
        if (cell == bridgeCell) return
        bridgeCell = cell
        if (cell == null) bridgeDeposited.clear()
        lastAnnounce = 0
        sendAnnounce(force = true)
    }

    /** What we can do, as announced (§4) and stated in-session (§18.2). */
    private val myCapabilities get() = CAP_PREKEYS or CAP_PRIVATE_MEDIA or CAP_GROUPS or CAP_BOARD or CAP_VOUCH or CAP_DIAGNOSTICS or
        (if (bridgeCell != null) CAP_BRIDGE else 0L) or (if (gateway) CAP_GATEWAY else 0L)

    /** Capability bits from a peer's announce; 0 when it announced none. */
    fun capabilitiesOf(peerHex: String) = peers[peerHex]?.capabilities ?: 0L

    /** The Ed25519 key a peer's announce bound to its identity, while we remember it. */
    fun signingKeyOf(peerHex: String): ByteArray? = peers[peerHex]?.signingKey ?: known[peerHex]?.signingKey

    fun sendVouches(peerHex: String, batch: ByteArray) = sendNoise(peerHex, NoisePayload(NoisePayloadType.VOUCH, batch).encode())

    /** Whether we advertise the gateway bit: internet shared with the mesh for location channels (§24.5). */
    fun setGateway(on: Boolean) {
        if (on == gateway) return
        gateway = on
        lastAnnounce = 0
        sendAnnounce(force = true)
    }

    /** Reachable peers that carry location-channel events to and from the internet. */
    fun gatewayPeers(): List<String> = peers.filter { (_, s) -> s.capabilities and CAP_GATEWAY != 0L }.keys.toList()

    /** Reachable peers that bridge, with the cell they advertise. */
    fun bridgePeers(): List<Pair<String, String?>> =
        peers.filter { (_, s) -> s.capabilities and CAP_BRIDGE != 0L }.map { (hex, s) -> hex to s.bridgeCell }

    fun sendCarrier(payload: ByteArray, toPeerHex: String?) {
        val p = sign(Packet(type = MessageType.NOSTR_CARRIER, senderId = identity.peerId, recipientId = toPeerHex?.hexToBytes(), timestamp = scheduler.now(), payload = payload)) ?: return
        if (toPeerHex != null) { sendDirected(toPeerHex, p); return }
        dedup.markIfNew(Deduplicator.key(p))
        broadcast(p, exclude = null)
    }

    private fun drop(q: QueuedMessage) {
        val key = noiseKeyOf(q.peerHex) ?: return
        val bytes = seal(q, key, scheduler.now(), 1) ?: return
        val env = CourierEnvelope.decode(bytes) ?: return
        if (bridgeCell != null) bridgeDeposited.add(q.messageId)
        listener.onDrop(bytes, env.recipientTag.toHex(), env.expiry)
    }

    /**
     * Periodic bridge courier-drop sweep (matching bitchat's 120 s sweep): parks outbox messages
     * whose recipient dropped out of mesh reach after the original send raced the 60 s reachability window.
     */
    fun retryBridgeDrops() {
        if (bridgeCell == null || outbox.isEmpty()) return
        val now = scheduler.now()
        for (q in outbox.values) {
            if (q.messageId in bridgeDeposited) continue
            if (isReachable(q.peerHex)) continue
            if (now - q.createdAt > CourierEnvelope.LIFETIME_MS) continue
            drop(q)
        }
    }

    /** Recipient tags worth watching on relays: ours, and those of verified peers in reach (gateway duty). */
    fun dropTags(maxPeers: Int = 16): Set<String> {
        val now = scheduler.now()
        val out = CourierEnvelope.candidateTags(identity.noise.publicKey, now).toMutableSet()
        peers.values.filter { it.directLinks.any { l -> links.containsKey(l) } }.take(maxPeers)
            .forEach { out += CourierEnvelope.candidateTags(it.noiseKey, now) }
        return out
    }

    /** A drop fetched from a relay: open it if it is ours, else hand it to the peer in reach it is for. */
    fun receiveDrop(envelope: ByteArray) {
        val env = CourierEnvelope.decode(envelope) ?: return
        val now = scheduler.now()
        if (env.isExpired(now)) return
        val tag = env.recipientTag.toHex()
        if (tag in CourierEnvelope.candidateTags(identity.noise.publicKey, now)) { open(env); return }
        for ((hex, s) in peers) {
            if (tag !in CourierEnvelope.candidateTags(s.noiseKey, now)) continue
            courierPacket(env.withCopies(1).encode() ?: return, hex)?.let { sendOnDirectLink(hex, it) }
            return
        }
    }

    // ---------------------------------------------------------------- prekeys (§27)

    /** Broadcasts our signed bundle: with announces at most hourly, at once when it changed. */
    private fun sendPrekeyBundle(force: Boolean) {
        val now = scheduler.now()
        if (links.isEmpty()) return // nobody to hear it yet; the first neighbour gets it with the next announce
        if (!force && myBundle != null && now - lastBundleSent < BUNDLE_REBROADCAST_MS) return
        localPrekeys.replenish()
        val keys = localPrekeys.bundleKeys()
        val payload = PrekeyBundle.signed(identity.noise.publicKey, keys, localPrekeys.generatedAt, identity.signing).encode() ?: return
        val p = sign(Packet(type = MessageType.PREKEY_BUNDLE, senderId = identity.peerId, timestamp = now, payload = payload)) ?: return
        lastBundleSent = now
        myBundle = p
        dedup.markIfNew(Deduplicator.key(p))
        broadcast(p, exclude = null)
    }

    /**
     * A gossiped bundle. The packet must come from the bundle's owner, and both the bundle and
     * the packet must verify under the signing key the owner's announce bound; one that arrives
     * before that announce waits for it.
     */
    private fun handlePrekeyBundle(p: Packet): Boolean {
        val bundle = PrekeyBundle.decode(p.payload) ?: return false
        if (bundle.noiseKey.contentEquals(identity.noise.publicKey)) return false
        val owner = Identity.peerIdFor(bundle.noiseKey).toHex()
        if (p.senderId.toHex() != owner) return false
        val key = peers[owner]?.takeIf { it.noiseKey.contentEquals(bundle.noiseKey) }?.signingKey
            ?: known[owner]?.takeIf { it.noiseKey.contentEquals(bundle.noiseKey) }?.signingKey
        if (key == null) {
            if (owner in pendingBundles || pendingBundles.size < PENDING_BUNDLES) pendingBundles[owner] = p
            return false
        }
        if (!bundle.verify(key) || !verify(p, key)) return false
        prekeyCache.ingest(bundle, p)
        return true
    }

    private fun bundlePackets(now: Long): List<Packet> =
        (listOfNotNull(myBundle) + prekeyCache.all().map { it.packet }).filter { now - it.timestamp <= BUNDLE_SYNC_AGE_MS }

    // ---------------------------------------------------------------- live voice (§29)

    /** One packet of a live burst: to [peerHex] inside its session, or signed to everyone nearby when null. */
    fun sendVoiceFrame(peerHex: String?, content: ByteArray) {
        if (peerHex != null) { if (hasSession(peerHex)) sendNoise(peerHex, NoisePayload(NoisePayloadType.VOICE_FRAME, content).encode()); return }
        val p = sign(Packet(type = MessageType.VOICE_FRAME, senderId = identity.peerId, timestamp = scheduler.now(), payload = content)) ?: return
        dedup.markIfNew(Deduplicator.key(p))
        broadcast(p, exclude = null)
    }

    /** Public voice: only fresh, signed by a peer we know; anything else is neither shown nor relayed. */
    private fun handleVoiceFrame(p: Packet): Boolean {
        if (Math.abs(scheduler.now() - p.timestamp) > VOICE_MAX_AGE_MS) return false
        val hex = p.senderId.toHex()
        val peer = peers[hex] ?: return false
        if (!verify(p, peer.signingKey)) return false
        if (!isBlocked(peer.noiseKey)) listener.onVoiceFrame(hex, peer.nickname, p.payload, isPrivate = false, hops = hopsOf(p))
        return true
    }

    // ---------------------------------------------------------------- diagnostics (§25)

    /**
     * Sends an unsigned ping to [peerHex]; [done] runs once on the engine thread, with the
     * round trip, or with null when no pong came back in time.
     */
    fun ping(peerHex: String, done: (PingResult?) -> Unit) {
        val nonce = ByteArray(PING_NONCE).also { random.nextBytes(it) }
        val key = nonce.toHex()
        val now = scheduler.now()
        val timeout = scheduler.schedule(PING_TIMEOUT_MS) { probes.remove(key)?.done?.invoke(null) }
        probes[key] = Probe(peerHex, now, timeout, done)
        val payload = nonce + byteArrayOf(Packet.DEFAULT_TTL.toByte())
        sendDirected(peerHex, Packet(type = MessageType.PING, senderId = identity.peerId, recipientId = peerHex.hexToBytes(), timestamp = now, payload = payload))
    }

    private fun handlePing(p: Packet, linkId: String?) {
        if (p.payload.size < PING_NONCE + 1) return
        // Pings are unsigned, so the claimed sender is anyone's to forge: the budget follows
        // the link the ping came in on, or one neighbour could make us pong without end.
        val link = linkId ?: return
        val now = scheduler.now()
        val times = pingReplies.getOrPut(link) { ArrayDeque() }
        while (times.isNotEmpty() && now - times.first() > PING_REPLY_WINDOW_MS) times.removeFirst()
        if (times.size >= PING_REPLY_LIMIT) return
        times.addLast(now)
        val payload = p.payload.copyOfRange(0, PING_NONCE) + byteArrayOf(Packet.DEFAULT_TTL.toByte())
        sendDirected(p.senderId.toHex(), Packet(type = MessageType.PONG, senderId = identity.peerId, recipientId = p.senderId, timestamp = now, payload = payload))
    }

    private fun handlePong(p: Packet) {
        if (p.payload.size < PING_NONCE + 1) return
        val key = p.payload.copyOfRange(0, PING_NONCE).toHex()
        // The nonce only we know, from the peer we asked.
        if (probes[key]?.peerHex != p.senderId.toHex()) return
        val probe = probes.remove(key)!!
        probe.timeout.cancel()
        val origin = p.payload[PING_NONCE].toInt() and 0xFF
        val hops = if (origin >= p.ttl) origin - p.ttl + 1 else null
        probe.done(PingResult(maxOf(0, scheduler.now() - probe.sentAt), hops))
    }

    /**
     * An estimated path to [peerHex]: the peers in between, empty when it is a neighbour,
     * null when no path is known. Built from the neighbour lists other phones announce; a
     * link claimed by either end counts, since openchat phones send no list (§25.2).
     */
    fun estimatePath(peerHex: String): List<String>? {
        fun direct(hex: String) = peers[hex]?.directLinks?.any { links.containsKey(it) } == true
        if (direct(peerHex)) return emptyList()
        val adjacent = HashMap<String, MutableSet<String>>()
        for ((hex, s) in peers) for (n in s.neighbors) {
            adjacent.getOrPut(hex) { mutableSetOf() }.add(n)
            adjacent.getOrPut(n) { mutableSetOf() }.add(hex)
        }
        val from = HashMap<String, String?>()
        var frontier = peers.keys.filter(::direct)
        frontier.forEach { from[it] = null }
        repeat(MAX_TRACE_HOPS) {
            val next = ArrayList<String>()
            for (hex in frontier) for (n in adjacent[hex].orEmpty()) {
                if (n in from || n == myPeerHex) continue
                from[n] = hex
                if (n == peerHex) return generateSequence(hex) { from[it] }.toList().reversed()
                next.add(n)
            }
            frontier = next
        }
        return null
    }

    // ---------------------------------------------------------------- notice board (§23)

    fun boardPosts(): List<BoardPost> = board.posts()

    /** Posts on the mesh board; false if the text is empty or over 512 bytes. */
    fun postToBoard(content: String, urgent: Boolean, days: Int, geohash: String = ""): Boolean {
        val post = Board.newPost(content, geohash, identity.nickname, identity.signing, scheduler.now(), days, urgent) ?: return false
        publishBoard(post, Board.encode(post))
        listener.onBoardChanged(null, live = true)
        return true
    }

    /** Withdraws one of our own posts with a signed tombstone that spreads like the post did. */
    fun deleteBoardPost(postIdHex: String): Boolean {
        val post = board.posts().firstOrNull { it.idHex == postIdHex && it.authorKey.contentEquals(identity.signing.publicKey) } ?: return false
        val t = Board.tombstoneFor(post, identity.signing, scheduler.now())
        publishBoard(t, Board.encode(t))
        listener.onBoardChanged(null, live = true)
        return true
    }

    private fun publishBoard(item: Any, payload: ByteArray) {
        val p = sign(Packet(type = MessageType.BOARD_POST, senderId = identity.peerId, timestamp = scheduler.now(), payload = payload)) ?: return
        dedup.markIfNew(Deduplicator.key(p))
        board.ingest(item, p)
        listener.onStateChanged()
        broadcast(p, exclude = null)
    }

    private fun boardSigned(item: Any) = (item as? BoardPost)?.verify() ?: (item as? BoardTombstone)?.verify() ?: false

    /** Posts verify by their own signature, so they need no announce. False: invalid or deleted, do not relay. */
    private fun handleBoard(p: Packet): Boolean {
        val item = Board.decode(p.payload)?.takeIf(::boardSigned) ?: return false
        if (item is BoardPost && isBlocked(noiseKeyFor(item.authorKey) ?: ByteArray(0))) return true
        return when (board.ingest(item, p)) {
            BoardStore.Result.ACCEPTED -> {
                listener.onStateChanged()
                listener.onBoardChanged(item as? BoardPost, live = !p.isRsr)
                true
            }
            BoardStore.Result.DUPLICATE -> true
            BoardStore.Result.REJECTED -> false
        }
    }

    /** The Noise key of whoever announced this signing key, if we know them (for the block list). */
    private fun noiseKeyFor(signingKey: ByteArray): ByteArray? =
        peers.values.firstOrNull { it.signingKey.contentEquals(signingKey) }?.noiseKey
            ?: known.values.firstOrNull { it.signingKey?.contentEquals(signingKey) == true }?.noiseKey

    // ---------------------------------------------------------------- groups (§22)

    fun sendGroupState(peerHex: String, invite: Boolean, payload: ByteArray) =
        sendNoise(peerHex, NoisePayload(if (invite) NoisePayloadType.GROUP_INVITE else NoisePayloadType.GROUP_KEY_UPDATE, payload).encode())

    /** Unsigned outer packet: the author's signature is inside the ciphertext (§22.3). */
    fun broadcastGroupMessage(payload: ByteArray) {
        val p = Packet(type = MessageType.GROUP_MESSAGE, senderId = identity.peerId, timestamp = scheduler.now(), payload = payload)
        dedup.markIfNew(Deduplicator.key(p))
        storeGroupHistory(p)
        broadcast(p, exclude = null)
    }

    private fun handleGroupMessage(p: Packet): Boolean {
        if (p.payload.isEmpty() || !isFresh(p, scheduler.now())) return false
        storeGroupHistory(p)
        listener.onGroupMessage(p.payload, p.timestamp)
        return true
    }

    private fun storeGroupHistory(p: Packet) {
        if (!isFresh(p, scheduler.now())) return
        groupHistory[PacketId.compute(p).toHex()] = p
        while (groupHistory.size > GROUP_HISTORY_CAP) groupHistory.remove(groupHistory.keys.first())
    }

    fun sendPublicFile(file: FilePacket): Boolean {
        val body = file.encode() ?: return false
        val p = sign(Packet(type = MessageType.FILE_TRANSFER, senderId = identity.peerId, timestamp = scheduler.now(), payload = body)) ?: return false
        dedup.markIfNew(Deduplicator.key(p))
        broadcast(p, exclude = null)
        return true
    }

    /** A signed fileTransfer: broadcast, or the legacy unencrypted form addressed to us. */
    private fun handleFile(p: Packet, forMe: Boolean): Boolean {
        val hex = p.senderId.toHex()
        val peer = peers[hex]
        val signingKey = peer?.signingKey ?: known[hex]?.signingKey ?: return false
        if (!verify(p, signingKey)) return false
        if (!isFresh(p, scheduler.now())) return false
        if ((peer?.noiseKey ?: known[hex]?.noiseKey)?.let(isBlocked) == true) return true
        val file = FilePacket.decode(p.payload)?.takeIf { it.kind != null } ?: return true
        listener.onFile(hex, peer?.nickname ?: known[hex]!!.nickname, file, isPrivate = forMe, timestamp = p.timestamp, hops = hopsOf(p))
        return true
    }

    // ---------------------------------------------------------------- history sync (§14)

    private fun isFresh(p: Packet, now: Long) = now - p.timestamp <= HISTORY_MAX_AGE_MS && p.timestamp - now <= FUTURE_SKEW_MS

    /** Public messages stay syncable for 6 hours (matching bitchat's `syncPublicMessageMaxAgeSeconds`). */
    private fun isPublicFresh(p: Packet, now: Long) = now - p.timestamp <= PUBLIC_HISTORY_MAX_AGE_MS && p.timestamp - now <= FUTURE_SKEW_MS

    private fun storeHistory(p: Packet) {
        if (!isPublicFresh(p, scheduler.now())) return
        val id = PacketId.compute(p).toHex()
        if (history.put(id, p) == null) {
            while (history.size > HISTORY_CAP) history.remove(history.keys.first())
            listener.onStateChanged()
        }
    }

    private fun solicited(linkId: String?): Boolean {
        val hex = links[linkId ?: return false]?.peerHex ?: return false
        val at = pendingSync[hex] ?: return false
        return scheduler.now() - at <= SYNC_REPLY_WINDOW_MS
    }

    private fun syncCandidates(now: Long): List<Packet> {
        val out = ArrayList<Packet>()
        myAnnounce?.let { out.add(it) }
        peers.values.mapNotNullTo(out) { it.announce }
        history.values.filterTo(out) { isPublicFresh(it, now) }
        groupHistory.values.filterTo(out) { isFresh(it, now) }
        out.addAll(board.packets())
        bundlePackets(now).forEach { out.add(it) }
        out.sortByDescending { it.timestamp }
        return out
    }

    private fun syncRound() {
        for (link in links.values.toList()) link.peerHex?.let { requestSyncFrom(it, link.id) }
    }

    /** Asks one neighbour for the announces and public messages we are missing (§14.3). */
    private fun requestSyncFrom(peerHex: String, linkId: String) {
        if (!links.containsKey(linkId)) return
        val now = scheduler.now()
        val candidates = syncCandidates(now)
        val p = GcsFilter.deriveP(SYNC_FPR)
        val take = minOf(candidates.size, GcsFilter.estimateMaxElements(SYNC_FILTER_BYTES, p), HISTORY_CAP)
        val request = if (take == 0) SyncRequest(p, 1, ByteArray(0), SYNC_TYPES) else {
            val included = candidates.take(take)
            val f = GcsFilter.build(included.map { PacketId.compute(it) }, SYNC_FILTER_BYTES, SYNC_FPR)
            val since = if (f.includedCount in 1 until candidates.size) included[f.includedCount - 1].timestamp else null
            SyncRequest(f.p, f.m, f.data, SYNC_TYPES, since)
        }
        val pkt = sign(Packet(type = MessageType.REQUEST_SYNC, senderId = identity.peerId, recipientId = peerHex.hexToBytes(), timestamp = now, payload = request.encode(), ttl = 0)) ?: return
        pendingSync[peerHex] = now
        dedup.markIfNew(Deduplicator.key(pkt))
        sendOn(listOf(linkId), pkt)
    }

    /** Answers with every stored packet the asker's filter does not cover (§14.4). */
    private fun handleSyncRequest(p: Packet, linkId: String?) {
        if (linkId == null || !links.containsKey(linkId)) return
        val hex = p.senderId.toHex()
        val signingKey = peers[hex]?.signingKey ?: known[hex]?.signingKey ?: return
        if (!verify(p, signingKey)) return
        val now = scheduler.now()
        val recent = syncReplies.getOrPut(hex) { ArrayList() }
        recent.removeAll { now - it > SYNC_REPLY_WINDOW_MS }
        if (recent.size >= SYNC_REPLY_LIMIT) return
        recent.add(now)
        val request = SyncRequest.decode(p.payload) ?: return
        val filter = GcsFilter.decode(request.p, request.m, request.data)
        fun missing(pkt: Packet) = !GcsFilter.contains(filter, GcsFilter.bucket(PacketId.compute(pkt), request.m))
        val replies = ArrayList<Packet>()
        if (request.wants(SyncTypes.ANNOUNCE)) {
            myAnnounce?.let { if (isFresh(it, now) && missing(it)) replies.add(it) }
            for (peer in peers.values) peer.announce?.let { if (isFresh(it, now) && missing(it)) replies.add(it) }
        }
        fun offer(stored: Collection<Packet>, fresh: (Packet) -> Boolean) {
            for (m in stored) {
                if (!fresh(m)) continue
                if (request.since != null && m.timestamp < request.since) continue
                if (missing(m)) replies.add(m)
            }
        }
        if (request.wants(SyncTypes.MESSAGE)) offer(history.values) { isPublicFresh(it, now) }
        if (request.wants(SyncTypes.GROUP)) offer(groupHistory.values) { isFresh(it, now) }
        // Board posts live for days, past the 900 s window: only their own expiry applies.
        if (request.wants(SyncTypes.BOARD)) for (b in board.packets()) {
            if (request.since != null && b.timestamp < request.since) continue
            if (missing(b)) replies.add(b)
        }
        // Prekey bundles, like announces, ignore the since cursor; a day is their window.
        if (request.wants(SyncTypes.PREKEY)) bundlePackets(now).filterTo(replies, ::missing)
        for (r in replies) sendOn(listOf(linkId), r.copy(ttl = 0, isRsr = true))
    }

    // ---------------------------------------------------------------- Noise

    private fun sendNoise(peerHex: String, plaintext: ByteArray) {
        val s = sessions[peerHex]
        if (s != null && s.established) {
            encryptAndSend(peerHex, s, plaintext)
            return
        }
        val queue = pendingNoise.getOrPut(peerHex) { ArrayDeque() }
        if (queue.size >= 100) queue.removeFirst()
        queue.addLast(plaintext)
        startHandshake(peerHex)
    }

    private fun startHandshake(peerHex: String) {
        val now = scheduler.now()
        val existing = sessions[peerHex]
        if (existing != null && existing.pending && now - existing.startedAt <= HANDSHAKE_TIMEOUT_MS) return
        if (now - (lastHandshakeStart[peerHex] ?: 0L) < 2_000) return
        lastHandshakeStart[peerHex] = now
        val hs = HandshakeXX(initiator = true, localStatic = identity.noise)
        sessions[peerHex] = Session(hs, now)
        sendHandshake(peerHex, hs.writeMessage())
    }

    /** Half-open handshakes are capped; the oldest goes when a new one arrives. */
    private fun capPendingHandshakes() {
        while (sessions.count { it.value.pending } + candidates.size >= PENDING_HANDSHAKE_CAP) {
            val oldest = (sessions.entries.filter { it.value.pending } + candidates.entries).minByOrNull { it.value.startedAt } ?: return
            if (!sessions.remove(oldest.key, oldest.value)) candidates.remove(oldest.key, oldest.value)
            oldest.value.wipe()
            earlyCiphertexts.remove(oldest.key)
        }
    }

    private fun sendHandshake(peerHex: String, message: ByteArray) {
        val p = Packet(type = MessageType.NOISE_HANDSHAKE, senderId = identity.peerId, recipientId = peerHex.hexToBytes(), timestamp = scheduler.now(), payload = message)
        sendDirected(peerHex, p)
    }

    private fun handleHandshake(peerHex: String, message: ByteArray) {
        val now = scheduler.now()
        val current = sessions[peerHex]
        val freshInitiator = current?.handshake?.initiator == true && current.pending && now - current.startedAt <= HANDSHAKE_TIMEOUT_MS

        // Message 1 is a bare 32-byte ephemeral key. Handshake packets are not signed, so until
        // message 3 proves the static key this is only a claim; it must not disturb what we hold.
        if (message.size == 32) {
            if (freshInitiator && myPeerHex < peerHex) return // we keep the initiator role (§8.1)
            val hs = HandshakeXX(initiator = false, localStatic = identity.noise)
            try { hs.readMessage(message) } catch (e: Exception) { return }
            capPendingHandshakes()
            val s = Session(hs, now)
            if (current != null && current.established) candidates[peerHex] = s else sessions[peerHex] = s
            sendHandshake(peerHex, hs.writeMessage())
            return
        }
        val target = current?.takeIf { it.pending } ?: candidates[peerHex] ?: return
        val hs = target.handshake!!
        try {
            hs.readMessage(message)
            if (hs.shouldWrite) sendHandshake(peerHex, hs.writeMessage())
        } catch (e: Exception) {
            // A bad message poisons the Noise state; drop this attempt. The timeout sweep retries if we still have mail.
            if (!candidates.remove(peerHex, target)) sessions.remove(peerHex, target)
            target.wipe()
            return
        }
        if (hs.isComplete) completeHandshake(peerHex, hs, target)
    }

    private fun completeHandshake(peerHex: String, hs: HandshakeXX, attempt: Session) {
        val remote = hs.remoteStatic
        if (remote == null || Identity.peerIdFor(remote).toHex() != peerHex) {
            if (!candidates.remove(peerHex, attempt)) sessions.remove(peerHex, attempt)
            attempt.wipe()
            return
        }
        val (send, recv) = hs.split()
        hs.destroy() // the transport keys are out; nothing else from the handshake is needed
        val now = scheduler.now()
        val s = Session(null, now).also { it.send = send; it.recv = recv; it.establishedAt = now; it.remoteStatic = remote }
        val replaced = sessions.put(peerHex, s)
        candidates.remove(peerHex)
        replaced?.wipe()
        listener.onSessionEstablished(peerHex)
        // The peer started over: anything still unacknowledged went out on keys it no longer has.
        if (replaced?.established == true) flushOutboxTo(peerHex)
        // Tell the peer, inside the session, that it may send us encrypted media (§18.2).
        sendNoise(peerHex, NoisePayload(NoisePayloadType.AUTHENTICATED_PEER_STATE, AuthPeerState.encode(myCapabilities, identity.signing.publicKey)).encode())
        earlyCiphertexts.remove(peerHex)?.forEach { (c, hops) -> handleEncrypted(peerHex, c, hops) }
        flushIfPossible(peerHex)
    }

    private fun flushIfPossible(peerHex: String) {
        val s = sessions[peerHex] ?: return
        if (!s.established) return
        val queue = pendingNoise.remove(peerHex) ?: return
        while (queue.isNotEmpty()) encryptAndSend(peerHex, s, queue.removeFirst())
    }

    private fun encryptAndSend(peerHex: String, s: Session, plaintext: ByteArray) {
        val ct = try { s.send!!.encrypt(plaintext) } catch (e: Exception) {
            sessions.remove(peerHex, s); s.wipe()
            pendingNoise.getOrPut(peerHex) { ArrayDeque() }.addFirst(plaintext)
            startHandshake(peerHex)
            return
        }
        s.messagesSent++
        s.lastUsed = scheduler.now()
        val p = Packet(type = MessageType.NOISE_ENCRYPTED, senderId = identity.peerId, recipientId = peerHex.hexToBytes(), timestamp = scheduler.now(), payload = ct)
        sendDirected(peerHex, p)
    }

    private fun handleEncrypted(peerHex: String, ciphertext: ByteArray, hops: Int? = null) {
        val s = sessions[peerHex]
        val plain = try { s?.recv?.decrypt(ciphertext) } catch (e: Exception) { null }
        if (plain == null) {
            if (s == null) {
                // The peer holds a session we lost (restart or wipe); start over.
                startHandshake(peerHex)
                return
            }
            if (s.pending) {
                // Handshake still running: keep it until the session exists.
                val q = earlyCiphertexts.getOrPut(peerHex) { ArrayDeque() }
                if (q.size < EARLY_CIPHERTEXT_CAP && q.sumOf { it.first.size } + ciphertext.size <= EARLY_CIPHERTEXT_BYTES) q.addLast(ciphertext to hops)
                return
            }
            // Undecryptable bytes on a working session: anyone can forge the sender field, so this
            // alone never costs the session. Only a run of failures with nothing genuine in between
            // means the peer really lost its side; then we start over.
            s.decryptFailures++
            val now = scheduler.now()
            if (s.decryptFailures >= DECRYPT_FAILURE_LIMIT && now - s.lastUsed > DECRYPT_FAILURE_QUIET_MS) {
                sessions.remove(peerHex, s); s.wipe(); startHandshake(peerHex)
            }
            return
        }
        s!!.decryptFailures = 0
        s.lastUsed = scheduler.now()
        val payload = NoisePayload.decode(plain) ?: return
        val nickname = peers[peerHex]?.nickname ?: peerHex.take(8)
        when (payload.type) {
            NoisePayloadType.PRIVATE_MESSAGE -> {
                val pm = PrivateMessage.decode(payload.body) ?: return
                if (noiseKeyOf(peerHex)?.let(isBlocked) == true) return
                // Resends and courier copies share an ID: deliver once, but always answer so the sender can settle.
                if (markSeen(pm.messageId)) listener.onPrivateMessage(peerHex, nickname, pm.messageId, pm.content, scheduler.now(), hops)
                sendNoise(peerHex, NoisePayload(NoisePayloadType.DELIVERED, pm.messageId.toByteArray(Charsets.UTF_8)).encode())
            }
            NoisePayloadType.DELIVERED -> { val id = String(payload.body, Charsets.UTF_8); if (settle(id, 1)) listener.onDelivered(peerHex, id) }
            NoisePayloadType.READ_RECEIPT -> { val id = String(payload.body, Charsets.UTF_8); if (settle(id, 2)) listener.onRead(peerHex, id) }
            NoisePayloadType.AUTHENTICATED_PEER_STATE -> {
                val (caps, key) = AuthPeerState.decode(payload.body) ?: return
                if (peers[peerHex]?.signingKey?.contentEquals(key) == true) peerCaps[peerHex] = caps
            }
            NoisePayloadType.PRIVATE_FILE, NoisePayloadType.PRIVATE_FILE_PRERELEASE -> {
                if (noiseKeyOf(peerHex)?.let(isBlocked) == true) return
                val file = FilePacket.decode(payload.body)?.takeIf { it.kind != null } ?: return
                listener.onFile(peerHex, nickname, file, isPrivate = true, timestamp = scheduler.now(), hops = hops)
            }
            NoisePayloadType.GROUP_INVITE, NoisePayloadType.GROUP_KEY_UPDATE -> {
                val key = sessions[peerHex]?.remoteStatic ?: return
                if (isBlocked(key)) return
                listener.onGroupState(peerHex, key, payload.type == NoisePayloadType.GROUP_INVITE, payload.body)
            }
            NoisePayloadType.VOICE_FRAME -> {
                if (noiseKeyOf(peerHex)?.let(isBlocked) == true) return
                listener.onVoiceFrame(peerHex, nickname, payload.body, isPrivate = true, hops = hops)
            }
            NoisePayloadType.VOUCH -> {
                // The voucher is whoever holds this session; its announced signing key checks the batch.
                val key = sessions[peerHex]?.remoteStatic ?: return
                if (noiseKeyOf(peerHex)?.contentEquals(key) != true) return
                val signing = peers[peerHex]?.signingKey ?: known[peerHex]?.signingKey ?: return
                listener.onVouch(peerHex, key, signing, payload.body)
            }
            NoisePayloadType.VERIFY_CHALLENGE -> {
                val (keyHex, nonce) = VerifyQr.parseChallenge(payload.body) ?: return
                if (!keyHex.equals(identity.noise.publicKey.toHex(), ignoreCase = true)) return
                sendNoise(peerHex, NoisePayload(NoisePayloadType.VERIFY_RESPONSE, VerifyQr.response(keyHex, nonce, identity.signing)).encode())
            }
            NoisePayloadType.VERIFY_RESPONSE -> {
                val nonce = pendingVerify[peerHex] ?: return
                val peer = peers[peerHex] ?: return
                if (VerifyQr.checkResponse(payload.body, peer.noiseKey.toHex(), nonce, peer.signingKey)) {
                    pendingVerify.remove(peerHex)
                    listener.onVerified(peerHex)
                }
            }
            else -> Unit // other payload types are not implemented
        }
    }

    // ---------------------------------------------------------------- store-and-forward (§13)

    private fun remember(hex: String, noiseKey: ByteArray, signingKey: ByteArray?, nickname: String, now: Long) {
        val k = known[hex]
        if (k == null) {
            if (known.size >= KNOWN_CAP) {
                // Evict the least recently seen stranger; people we owe mail to or care about stay.
                val victim = known.entries.filter { (h, kp) -> !isPinned(kp.noiseKey) && outbox.values.none { it.peerHex == h } }
                    .minByOrNull { it.value.lastSeen } ?: return
                known.remove(victim.key)
            }
            known[hex] = KnownPeer(noiseKey, signingKey, nickname, now)
        } else {
            val changed = k.nickname != nickname || (k.signingKey == null && signingKey != null)
            k.nickname = nickname; k.lastSeen = now
            if (k.signingKey == null && signingKey != null) k.signingKey = signingKey
            if (!changed) {
                // Only the time moved, as it does with every announce of every peer. That alone is not
                // worth sealing the whole state to disk: it goes out with the next real change, or
                // from the tick once it has waited long enough.
                if (lastSeenUnsavedSince == 0L) lastSeenUnsavedSince = now
                return
            }
        }
        listener.onStateChanged()
    }

    fun noiseKeyOf(hex: String): ByteArray? = peers[hex]?.noiseKey ?: known[hex]?.noiseKey

    /** Clears the outbox copy; true when this receipt advances what the listener already heard. */
    private fun settle(messageId: String, level: Int): Boolean {
        bridgeDeposited.remove(messageId)
        if (outbox.remove(messageId) != null) listener.onStateChanged()
        if ((acked[messageId] ?: 0) >= level) return false
        acked[messageId] = level
        while (acked.size > OPENED_CAP) acked.remove(acked.keys.first())
        return true
    }

    private fun markSeen(messageId: String): Boolean {
        if (!seenIds.add(messageId)) return false
        while (seenIds.size > OPENED_CAP) seenIds.remove(seenIds.first())
        return true
    }

    /** The peer is back: resend everything still waiting for it on the session. */
    private fun flushOutboxTo(hex: String) {
        outbox.values.filter { it.peerHex == hex }.forEach { sendNoise(hex, it.plaintext) }
    }

    private fun flushAcksTo(hex: String) {
        pendingAcks.remove(hex)?.forEach { id -> sendNoise(hex, NoisePayload(NoisePayloadType.DELIVERED, id.toByteArray(Charsets.UTF_8)).encode()) }
    }

    private fun seal(q: QueuedMessage, recipientKey: ByteArray, now: Long, copies: Int): ByteArray? {
        // A fresh prekey of theirs gives forward secrecy (envelope v2); a peer on the mesh that
        // does not announce prekeys vetoes it, since a cached bundle can outlive its keys (§27).
        val hex = Identity.peerIdFor(recipientKey).toHex()
        val veto = peers[hex]?.let { it.capabilities and CAP_PREKEYS == 0L } == true
        val prekey = if (veto) null else prekeyCache.assign(q.messageId, recipientKey)
        val ct = try {
            if (prekey != null) NoiseX.seal(identity.noise, prekey.publicKey, PrekeyBundle.prologue(prekey.id), q.plaintext)
            else NoiseX.seal(identity.noise, recipientKey, COURIER_PROLOGUE, q.plaintext)
        } catch (e: Exception) { return null }
        val env = CourierEnvelope(CourierEnvelope.recipientTag(recipientKey, CourierEnvelope.epochDay(now)), now + CourierEnvelope.LIFETIME_MS, ct, copies, prekey?.id)
        return env.encode()
    }

    private fun courierPacket(payload: ByteArray, toHex: String): Packet? =
        sign(Packet(type = MessageType.COURIER_ENVELOPE, senderId = identity.peerId, recipientId = toHex.hexToBytes(), timestamp = scheduler.now(), payload = payload))

    /** Sends only over the peer's own link, never relayed (§13.4 step 3 on the far side). */
    private fun sendOnDirectLink(hex: String, p: Packet): Boolean {
        val link = peers[hex]?.directLinks?.firstOrNull { links.containsKey(it) } ?: return false
        dedup.markIfNew(Deduplicator.key(p))
        sendOn(listOf(link), p)
        return true
    }

    /** Hands [q] to connected verified peers until [MAX_COURIERS] hold a copy (§13.1). */
    private fun deposit(q: QueuedMessage) {
        val recipientKey = noiseKeyOf(q.peerHex) ?: return
        val now = scheduler.now()
        val candidates = peers.entries.filter { (hex, s) ->
            hex != q.peerHex && s.directLinks.any { links.containsKey(it) } && s.noiseKey.keyHex() !in q.couriers && !s.noiseKey.contentEquals(recipientKey)
        }.take(MAX_COURIERS - q.couriers.size)
        if (candidates.isEmpty()) return
        val payload = seal(q, recipientKey, now, CourierEnvelope.INITIAL_COPIES) ?: return
        for ((hex, s) in candidates) {
            val p = courierPacket(payload, hex) ?: continue
            if (sendOnDirectLink(hex, p)) { q.couriers.add(s.noiseKey.keyHex()); listener.onCarried(q.peerHex, q.messageId) }
        }
    }

    /** A verified peer just connected: give it any outbox mail it is not carrying yet (§13.6 deposit). */
    private fun depositWith(courierHex: String, courierKey: ByteArray) {
        val keyHex = courierKey.keyHex()
        val now = scheduler.now()
        var changed = false
        for (q in outbox.values) {
            if (q.peerHex == courierHex || q.couriers.size >= MAX_COURIERS || keyHex in q.couriers) continue
            if (now - q.createdAt > CourierEnvelope.LIFETIME_MS) continue
            val recipientKey = noiseKeyOf(q.peerHex) ?: continue
            if (recipientKey.contentEquals(courierKey)) continue
            val payload = seal(q, recipientKey, now, CourierEnvelope.INITIAL_COPIES) ?: continue
            val p = courierPacket(payload, courierHex) ?: continue
            if (sendOnDirectLink(courierHex, p)) { q.couriers.add(keyHex); listener.onCarried(q.peerHex, q.messageId); changed = true }
        }
        if (changed) listener.onStateChanged()
    }

    /** An envelope addressed to us: open it, or carry it for someone else (§13.4). */
    private fun handleCourier(p: Packet, linkId: String?) {
        val env = CourierEnvelope.decode(p.payload) ?: return
        val now = scheduler.now()
        if (env.isExpired(now)) return
        if (env.recipientTag.toHex() in CourierEnvelope.candidateTags(identity.noise.publicKey, now)) { open(env); return }
        val link = linkId?.let { links[it] } ?: return
        val senderHex = p.senderId.toHex()
        if (link.peerHex != senderHex) return
        val depositor = peers[senderHex] ?: return
        if (!verify(p, depositor.signingKey)) return
        if (env.expiry > now + CourierEnvelope.LIFETIME_MS + EXPIRY_SLACK_MS) return
        val depositorHex = depositor.noiseKey.keyHex()
        carried.firstOrNull { it.envelope.ciphertext.contentEquals(env.ciphertext) }?.let { c ->
            if (c.sprayedTo.isEmpty()) c.copies = maxOf(c.copies, env.copies)
            return
        }
        if (carried.count { it.depositorKeyHex == depositorHex } >= PER_DEPOSITOR) return
        while (carried.size >= CARRY_CAP) carried.removeAt(0)
        carried.add(CarriedEnvelope(env, depositorHex, now, env.copies))
        listener.onStateChanged()
    }

    private fun open(env: CourierEnvelope) {
        val prekeyId = env.prekeyId
        val opened = try {
            if (prekeyId == null) NoiseX.open(identity.noise, COURIER_PROLOGUE, env.ciphertext)
            else NoiseX.open(localPrekeys.keyPair(prekeyId) ?: return, PrekeyBundle.prologue(prekeyId), env.ciphertext)
        } catch (e: Exception) { return }
        // Spending a prekey shrinks our bundle: publish the new one so nobody seals to the spent key again.
        if (prekeyId != null && localPrekeys.markConsumed(prekeyId)) { localPrekeys.replenish(); sendPrekeyBundle(force = true) }
        val payload = NoisePayload.decode(opened.payload) ?: return
        if (payload.type != NoisePayloadType.PRIVATE_MESSAGE) return
        val pm = PrivateMessage.decode(payload.body) ?: return
        if (isBlocked(opened.senderStatic)) return
        if (!markSeen(pm.messageId)) return
        val senderHex = Identity.peerIdFor(opened.senderStatic).toHex()
        val now = scheduler.now()
        if (known[senderHex] == null) remember(senderHex, opened.senderStatic, null, senderHex.take(8), now)
        val nickname = peers[senderHex]?.nickname ?: known[senderHex]?.nickname ?: senderHex.take(8)
        listener.onPrivateMessage(senderHex, nickname, pm.messageId, pm.content, now)
        if (peers.containsKey(senderHex)) sendNoise(senderHex, NoisePayload(NoisePayloadType.DELIVERED, pm.messageId.toByteArray(Charsets.UTF_8)).encode())
        else pendingAcks.getOrPut(senderHex) { LinkedHashSet() }.let { if (it.size < 64) it.add(pm.messageId) }
    }

    /** Carried mail for a peer we just heard from (§13.6). */
    private fun handoverTo(hex: String, noiseKey: ByteArray, direct: Boolean) {
        if (carried.isEmpty()) return
        val now = scheduler.now()
        val tags = CourierEnvelope.candidateTags(noiseKey, now)
        val mine = carried.filter { it.envelope.recipientTag.toHex() in tags }
        if (mine.isEmpty()) return
        var changed = false
        for (c in mine) {
            val payload = c.envelope.withCopies(1).encode() ?: continue
            val p = courierPacket(payload, hex) ?: continue
            if (direct) {
                if (sendOnDirectLink(hex, p)) { carried.remove(c); changed = true }
            } else if (now - c.lastRemoteHandover > REMOTE_HANDOVER_COOLDOWN_MS) {
                c.lastRemoteHandover = now
                dedup.markIfNew(Deduplicator.key(p))
                broadcast(p, exclude = null)
                changed = true
            }
        }
        if (changed) listener.onStateChanged()
    }

    /** Spray-and-wait: split copy budgets with another courier (§13.6). */
    private fun sprayTo(hex: String, noiseKey: ByteArray) {
        if (carried.isEmpty()) return
        val keyHex = noiseKey.keyHex()
        val tags = CourierEnvelope.candidateTags(noiseKey, scheduler.now())
        var changed = false
        for (c in carried) {
            if (c.copies <= 1 || c.depositorKeyHex == keyHex || keyHex in c.sprayedTo) continue
            if (c.envelope.recipientTag.toHex() in tags) continue
            val give = c.copies / 2
            val payload = c.envelope.withCopies(give).encode() ?: continue
            val p = courierPacket(payload, hex) ?: continue
            if (sendOnDirectLink(hex, p)) { c.copies -= give; c.sprayedTo.add(keyHex); changed = true }
        }
        if (changed) listener.onStateChanged()
    }

    private fun prune(now: Long) {
        val expired = outbox.values.filter { now - it.createdAt > CourierEnvelope.LIFETIME_MS }
        expired.forEach { outbox.remove(it.messageId); bridgeDeposited.remove(it.messageId); listener.onExpired(it.peerHex, it.messageId) }
        var changed = expired.isNotEmpty()
        changed = carried.removeAll { it.envelope.isExpired(now) } || changed
        changed = history.values.removeAll { !isPublicFresh(it, now) } || changed
        groupHistory.values.removeAll { !isFresh(it, now) }
        pendingSync.values.removeAll { now - it > SYNC_REPLY_WINDOW_MS }
        syncReplies.values.removeAll { times -> times.removeAll { now - it > SYNC_REPLY_WINDOW_MS }; times.isEmpty() }
        if (changed) listener.onStateChanged()
    }

    private fun rekeyOldSessions(now: Long) {
        for ((hex, s) in sessions.entries.toList()) {
            if (s.established && (now - s.establishedAt > 3_600_000 || s.messagesSent > 10_000)) {
                if (myPeerHex < hex) { sessions.remove(hex)?.wipe(); startHandshake(hex) }
            }
        }
    }

    // ---------------------------------------------------------------- signing

    companion object {
        private val COURIER_PROLOGUE = "bitchat-courier-v1".toByteArray(Charsets.US_ASCII)
        private const val MAX_COURIERS = 3
        private const val OUTBOX_CAP = 200
        private const val KNOWN_CAP = 500
        // How stale a remembered peer's saved lastSeen may get. It only orders evictions among 500 entries.
        private const val LAST_SEEN_SAVE_MS = 5 * 60_000L
        // bitchat keeps 1000 packet keys (§11). That was sized for messages and fragments; live voice
        // bursts, prekey bundles, board posts and group messages now share the table, and a key
        // pushed out early lets its packet be processed and relayed a second time.
        private const val DEDUP_ENTRIES = 4096
        // Noise session liveness (§8.1).
        private const val HANDSHAKE_TIMEOUT_MS = 10_000L
        private const val PENDING_HANDSHAKE_CAP = 64
        private const val EARLY_CIPHERTEXT_CAP = 32
        private const val EARLY_CIPHERTEXT_BYTES = 64 * 1024
        private const val DECRYPT_FAILURE_LIMIT = 16
        private const val DECRYPT_FAILURE_QUIET_MS = 30_000L
        private const val SESSION_IDLE_MS = 60 * 60 * 1000L
        private const val CARRY_CAP = 40
        private const val PER_DEPOSITOR = 2
        private const val OPENED_CAP = 512
        private const val EXPIRY_SLACK_MS = 60 * 60 * 1000L
        private const val REMOTE_HANDOVER_COOLDOWN_MS = 10 * 60 * 1000L
        // History sync (§14, §11).
        private const val HISTORY_CAP = 1000
        private const val GROUP_HISTORY_CAP = 200
        const val CAP_BRIDGE = 1L shl 7
        const val CAP_PREKEYS = 1L shl 0
        const val CAP_GATEWAY = 1L shl 2
        const val CAP_GROUPS = 1L shl 3
        const val CAP_BOARD = 1L shl 4
        const val CAP_VOUCH = 1L shl 5
        const val CAP_DIAGNOSTICS = 1L shl 6
        private const val CAP_PRIVATE_MEDIA = AuthPeerState.CAP_PRIVATE_MEDIA
        private val SYNC_TYPES = SyncTypes.PUBLIC or SyncTypes.GROUP or SyncTypes.BOARD or SyncTypes.PREKEY
        private const val HISTORY_MAX_AGE_MS = 900_000L
        /** Public broadcast messages stay syncable for 6 hours (matching bitchat interop). */
        private const val PUBLIC_HISTORY_MAX_AGE_MS = 6 * 3_600_000L
        private const val RECENT_TRAFFIC_ANNOUNCE_MS = 10_000L
        private const val FUTURE_SKEW_MS = 120_000L
        private const val SYNC_INTERVAL_MS = 15_000L
        private const val BUNDLE_REBROADCAST_MS = 3600_000L
        private const val BUNDLE_SYNC_AGE_MS = 24 * 3600_000L
        private const val PENDING_BUNDLES = 64
        private const val VOICE_MAX_AGE_MS = 30_000L
        private const val PING_NONCE = 8
        private const val PING_TIMEOUT_MS = 10_000L
        private const val PING_REPLY_LIMIT = 5
        private const val PING_REPLY_WINDOW_MS = 10_000L
        private const val MAX_TRACE_HOPS = 6
        private const val INITIAL_SYNC_DELAY_MS = 5_000L
        private const val SYNC_REPLY_WINDOW_MS = 30_000L
        private const val SYNC_REPLY_LIMIT = 8
        private const val SYNC_FILTER_BYTES = 400
        private const val SYNC_FPR = 0.01
        // Fragment pacing (§1, §12): wait while a link holds this much, give up after the assembler would have.
        private const val FRAGMENT_BACKLOG_BYTES = 4 * 1024
        private const val FRAGMENT_RETRY_MS = 100L
        private const val FRAGMENT_SEND_TIMEOUT_MS = 30_000L
    }

    private fun sign(p: Packet): Packet? {
        val bytes = PacketCodec.signingBytes(p) ?: return null
        return p.copy(signature = Crypto.ed25519Sign(identity.signing.privateKey, bytes))
    }

    private fun verify(p: Packet, signingKey: ByteArray): Boolean {
        val sig = p.signature ?: return false
        val bytes = PacketCodec.signingBytes(p) ?: return false
        return Crypto.ed25519Verify(signingKey, bytes, sig)
    }

    // ---------------------------------------------------------------- output

    private fun sendDirected(peerHex: String, p: Packet) {
        val direct = peers[peerHex]?.directLinks?.filter { links.containsKey(it) }.orEmpty()
        dedup.markIfNew(Deduplicator.key(p))
        val bestDirect = direct.maxByOrNull { links[it]?.maxWrite ?: 0 }
        if (bestDirect != null) sendOn(listOf(bestDirect), p) else broadcast(p, exclude = null)
    }

    /** Our own packets go to every neighbour; only relayed copies take the §7 fanout subset. */
    private fun broadcast(p: Packet, exclude: String?, relaying: Boolean = false) {
        val targets = links.keys.filter { it != exclude }
        if (targets.isEmpty()) return
        sendOn(if (relaying) RelayPolicy.fanout(p, targets, random) else targets, p)
    }

    private fun sendOn(targets: List<String>, p: Packet) {
        val frame = PacketCodec.encode(p) ?: return
        val limit = targets.mapNotNull { links[it]?.maxWrite }.minOrNull() ?: return
        if (frame.size <= limit || p.type == MessageType.FRAGMENT) {
            targets.forEach { writer.write(it, frame) }
            return
        }
        val chunk = maxOf(Fragmenter.MIN_CHUNK, minOf(Fragmenter.DEFAULT_CHUNK, limit - 50))
        val fragments = Fragmenter.split(p, chunk) ?: return
        val spacing = if (p.isBroadcast) 30L else 25L
        val encoded = fragments.map { f -> (PacketCodec.encode(f) ?: return).also { dedup.markIfNew(Deduplicator.key(f)) } }
        val deadline = scheduler.now() + FRAGMENT_SEND_TIMEOUT_MS
        // Fragments are paced to what the links actually take rather than a fixed clock: a radio
        // slower than the schedule would otherwise pile up a queue it can only shed by cutting frames.
        fun sendFrom(i: Int) {
            if (i >= encoded.size) return
            val live = targets.filter { links.containsKey(it) }
            if (live.isEmpty()) return
            if (live.any { writer.pending(it) > FRAGMENT_BACKLOG_BYTES }) {
                if (scheduler.now() < deadline) scheduler.schedule(FRAGMENT_RETRY_MS) { sendFrom(i) }
                return
            }
            live.forEach { writer.write(it, encoded[i]) }
            if (i + 1 < encoded.size) scheduler.schedule(spacing) { sendFrom(i + 1) }
        }
        sendFrom(0)
    }
}
