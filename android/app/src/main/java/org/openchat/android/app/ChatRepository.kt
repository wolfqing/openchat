package org.openchat.android.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.openchat.android.mesh.MeshPeer

/** Conversation keys: the nearby mesh room, a private chat, or a geohash location channel. */
sealed class Conversation(val key: String) {
    object Mesh : Conversation("mesh")
    data class Private(val peerHex: String) : Conversation("dm:$peerHex")
    data class Geo(val geohash: String) : Conversation("geo:$geohash")
    /** A private group (§22), keyed by its group ID. */
    data class Group(val idHex: String) : Conversation("grp:$idHex")
    /** Private chat with a location-channel persona, under my persona for that cell (§15.5). */
    data class GeoPrivate(val geohash: String, val pubkey: String) : Conversation("gdm:$geohash:$pubkey") {
        companion object {
            fun parse(key: String): GeoPrivate? = key.removePrefix("gdm:").split(':').takeIf { key.startsWith("gdm:") && it.size == 2 }?.let { GeoPrivate(it[0], it[1]) }
        }
    }
}

/**
 * Order matters: a state only ever moves forward. QUEUED and CARRIED come from the outbox (§13).
 * FAILED means we stopped waiting, not that the message was lost: a courier may still hand it
 * over, and the receipt can come back days later. So a receipt replaces FAILED, and FAILED never
 * replaces a receipt.
 */
enum class DeliveryState {
    SENDING, SENT, QUEUED, CARRIED, DELIVERED, READ, FAILED;

    fun canBecome(next: DeliveryState): Boolean = when {
        this == FAILED -> next == DELIVERED || next == READ
        next == FAILED -> this < DELIVERED
        else -> this < next
    }
}

data class ChatMessage(
    val id: String,
    val conversation: String,
    val senderName: String,
    val senderKey: String,
    val text: String,
    val timestamp: Long,
    val mine: Boolean,
    val state: DeliveryState = DeliveryState.SENT,
    val teleported: Boolean = false, // geohash sender says it is not in the cell
    val mentionsMe: Boolean = false,
    val system: Boolean = false, // a local line (command output), never sent
    val attachment: String? = null, // path of an image or voice note in the media cache (§18)
    val audio: Boolean = false,
    val bridged: Boolean = false, // came across the mesh bridge from another island (§24); senderKey is a Nostr key
    val hops: Int? = null, // links a received mesh message crossed, 1 = from a neighbour (§30)
)

/**
 * A nickname plus a #xxxx suffix. The UI shows both wherever a name appears, so duplicate
 * nicknames stay distinct (docs/design/ui-direction.md). Mesh peers use the first four hex
 * digits of the peer ID; Nostr senders use the last four of the public key, as anon#xxxx did.
 */
data class PeerLabel(val name: String, val suffix: String) {
    override fun toString() = name + suffix

    companion object {
        // A nickname typed as "name#e887" must not pass for someone else's suffix, and digits
        // right before the # (bitchat's default "anon1234") would read as a second number.
        private val TRAILING = Regex("(#[0-9A-Fa-f]{4}|[\\p{Nd}#\\s])+\$")

        private fun clean(nickname: String?) =
            nickname?.replace(TRAILING, "")?.trim()?.takeIf { it.isNotEmpty() } ?: "anon"

        private fun suffix(four: String) = if (four.length == 4) "#" + four.lowercase() else ""

        // Peers that never announced a name are stored under their first eight hex digits.
        fun mesh(nickname: String?, peerHex: String) =
            PeerLabel(clean(nickname?.takeUnless { peerHex.length >= 8 && it.equals(peerHex.take(8), ignoreCase = true) }), suffix(peerHex.take(4)))
        fun nostr(nickname: String?, pubkeyHex: String) = PeerLabel(clean(nickname), suffix(pubkeyHex.takeLast(4)))
        fun of(m: ChatMessage) =
            if (m.bridged || m.conversation.startsWith("geo:") || m.conversation.startsWith("gdm:")) nostr(m.senderName, m.senderKey) else mesh(m.senderName, m.senderKey)
    }
}

data class MeshStatus(
    val bluetoothOn: Boolean = false,
    val running: Boolean = false,
    val links: Int = 0,
    val myNickname: String = "",
    val myPeerHex: String = "",
    val fingerprint: String = "",
    val carriedCount: Int = 0, // sealed envelopes held for others (§13.4)
    val passedTodayCount: Int = 0, // distinct verified mesh peers heard today (memory-only)
    val storageLocked: Boolean = false, // the saved identity exists but could not be opened; nothing runs until it can
)

/** A notice-board post as the UI shows it (§23). */
data class BoardItem(
    val idHex: String, val nickname: String, val authorKeyHex: String, val content: String,
    val createdAt: Long, val expiresAt: Long, val urgent: Boolean, val mine: Boolean, val geohash: String,
)

/** A note left at a place (§17), visible to anyone nearby for 24 hours. */
data class LocationNote(val id: String, val pubkey: String, val nickname: String, val text: String, val createdAt: Long, val geohash: String, val mine: Boolean)

/** Someone actively streaming a live walkie-talkie voice burst (§29) in [conversation]. */
data class LiveSpeaker(
    val conversation: String,
    val senderKey: String,
    val senderName: String,
    val startedAt: Long,
    val hops: Int? = null,
)

data class GeoStatus(
    val locationGeohash: String? = null, // full-precision cell of the device, if known
    val relaysConnected: Int = 0,
    val connectedChannels: Set<String> = emptySet(), // joined geohashes with at least one connected relay
    val joined: Set<String> = emptySet(),
    val bookmarks: Set<String> = emptySet(),
    val participants: Map<String, Int> = emptyMap(),
    val notesCell: String? = null,          // building-level cell whose notes are listed
    val notes: List<LocationNote> = emptyList(),
    val internetActive: Boolean = false,
    val tor: TorState = TorState.STANDBY,
    val torProgress: Int = 0,
    val torStalled: Boolean = false,
    val torProxy: String = "",
    val torDetail: String = "",
)

/** UI-facing actions; the running MeshService installs itself here. */
interface ChatController {
    fun sendPublic(text: String)
    fun sendPrivate(peerHex: String, text: String)
    fun markRead(peerHex: String, messageIds: List<String>)
    /** Noise static key of a mesh peer we have heard from, if known. */
    fun noiseKey(peerHex: String): ByteArray?
    /** A fresh signed verification link for my QR code (§16). */
    fun myVerifyUrl(): String
    /** Checks a scanned QR; on success marks that identity verified and returns its nickname. */
    fun verifyScanned(url: String): String?
    fun setFavorite(peerHex: String, nickname: String, on: Boolean)
    fun myNpub(): String
    fun setNickname(name: String)
    fun joinGeo(geohash: String, teleported: Boolean)
    fun leaveGeo(geohash: String)
    fun toggleGeoBookmark(geohash: String) {}
    fun sendGeo(geohash: String, text: String)
    fun sendGeoPrivate(geohash: String, pubkey: String, text: String)
    /** Creates a group and returns its conversation key, or null for an empty name. */
    fun createGroup(name: String): String?
    fun groupInvite(idHex: String, peerHex: String)
    fun groupRemove(idHex: String, fingerprint: String)
    fun groupLeave(idHex: String)
    fun sendGroup(idHex: String, text: String)
    fun postToBoard(text: String, urgent: Boolean, days: Int, geohash: String = ""): Boolean
    fun deleteBoardPost(idHex: String)
    fun setBridge(on: Boolean)
    /** Sends a failed private message again as a new message, replacing the failed one. */
    fun retry(conversation: String, messageId: String)
    /** Pings a mesh peer; the answer, or its absence, appears later as a local line in [conversation]. */
    fun ping(peerHex: String, label: String, conversation: String)
    /** Labels of the peers between us and [peerHex] (empty for a neighbour), or null when no path is known. */
    fun estimatePath(peerHex: String): List<String>?
    /** Leaves a note at the device's building-level cell; false when the place is unknown. */
    fun dropNote(text: String): Boolean
    fun watchNotes(cell: String?)
    /** Sends a photo or voice note into a Nearby or private chat; returns a reason string resource on immediate refusal, or 0. A refusal decided later shows as a local line in that chat. */
    fun sendMedia(conversation: String, bytes: ByteArray, mime: String, fileName: String? = null): Int
    /** Pre-warms a Noise XX session when opening the Walkie-Talkie drawer in a private chat. */
    fun preparePtt(conversation: String) {}
    /** Acquires the half-duplex floor and starts live Walkie-Talkie PTT transmission (§29). */
    fun startPtt(conversation: String): PttStartResult = PttStartResult.MIC_FAILED
    /** Releases the PTT button; returns true when held long enough to transmit, false when a brief tap. */
    fun stopPtt(): Boolean = false
    /** Immediately aborts any active local PTT transmission (`Canceled` packet). */
    fun cancelPtt() {}
    fun setTor(on: Boolean)
    fun retryTor() {}
    fun setTorProxy(spec: String) {}
    /** Explicitly wakes lazy internet activation (e.g. for an on-demand update check). */
    fun requestInternetActivation() {}
    /** Nudges BLE scanning/advertising and LAN discovery when the app returns to foreground. */
    fun refreshMeshDiscovery() {}
    /** Privacy-safe snapshot of BLE & LAN transport state for [DiagLog]. */
    fun transportDiagnostics(): String = ""
    fun refreshLocation()
    fun panic()
}

/** Process-wide in-memory state. Timelines live in memory only and die with the process or a panic wipe. */
object ChatRepository {
    private const val TIMELINE_CAP = 500

    private val _messages = MutableStateFlow<Map<String, List<ChatMessage>>>(emptyMap())
    val messages: StateFlow<Map<String, List<ChatMessage>>> = _messages.asStateFlow()

    private val _peers = MutableStateFlow<List<MeshPeer>>(emptyList())
    val peers: StateFlow<List<MeshPeer>> = _peers.asStateFlow()

    private val _mesh = MutableStateFlow(MeshStatus())
    val mesh: StateFlow<MeshStatus> = _mesh.asStateFlow()

    private val _geo = MutableStateFlow(GeoStatus())
    val geo: StateFlow<GeoStatus> = _geo.asStateFlow()

    private val _unread = MutableStateFlow<Map<String, Int>>(emptyMap())
    val unread: StateFlow<Map<String, Int>> = _unread.asStateFlow()

    /** Nicknames of private-chat partners, so a chat keeps its title after the peer leaves range. */
    private val _names = MutableStateFlow<Map<String, String>>(emptyMap())
    val names: StateFlow<Map<String, String>> = _names.asStateFlow()

    @Volatile var controller: ChatController? = null
    @Volatile var openConversation: String? = null
    /** Whether the app is on screen; live voice never starts playing from the background. */
    @Volatile var foreground = false

    fun add(m: ChatMessage) {
        var added = false
        _messages.update { all ->
            val list = all[m.conversation].orEmpty()
            added = list.none { it.id == m.id && it.senderKey == m.senderKey }
            if (!added) return@update all
            all + (m.conversation to (list + m).sortedBy { it.timestamp }.takeLast(TIMELINE_CAP))
        }
        if (added && !m.mine && openConversation != m.conversation) {
            _unread.update { it + (m.conversation to (it[m.conversation] ?: 0) + 1) }
        }
    }

    fun setState(conversation: String, messageId: String, state: DeliveryState) {
        _messages.update { all ->
            val list = all[conversation] ?: return@update all
            all + (conversation to list.map { if (it.id == messageId && it.mine && it.state.canBecome(state)) it.copy(state = state) else it })
        }
    }

    fun clearUnread(conversation: String) = _unread.update { it - conversation }

    /** A message sent before its final ID existed (location channels mine proof of work first). */
    fun replaceId(conversation: String, oldId: String, newId: String, state: DeliveryState) = _messages.update { all ->
        val list = all[conversation] ?: return@update all
        all + (conversation to list.map { if (it.id == oldId) it.copy(id = newId, state = state) else it })
    }

    fun addLocal(conversation: String, text: String) {
        val now = System.currentTimeMillis()
        add(ChatMessage("local-$now-${text.hashCode()}", conversation, "", "", text, now, mine = true, system = true))
    }

    fun clear(conversation: String) = _messages.update { it - conversation }

    /** Clears all local in-memory chat timelines while keeping identity keys, friends, and peers intact. */
    fun clearAllMessages() {
        _messages.value = emptyMap()
        _unread.value = emptyMap()
    }

    fun remove(conversation: String, id: String) = _messages.update { all ->
        all[conversation]?.let { list -> all + (conversation to list.filter { it.id != id }) } ?: all
    }

    private val _bridge = MutableStateFlow(BridgeStatus())
    val bridge: StateFlow<BridgeStatus> = _bridge.asStateFlow()
    fun setBridge(s: BridgeStatus) { _bridge.value = s }

    private val _board = MutableStateFlow<List<BoardItem>>(emptyList())
    val board: StateFlow<List<BoardItem>> = _board.asStateFlow()
    private val _boardUnseen = MutableStateFlow(0)
    val boardUnseen: StateFlow<Int> = _boardUnseen.asStateFlow()
    fun setBoard(items: List<BoardItem>) { _board.value = items }
    fun addBoardUnseen() = _boardUnseen.update { it + 1 }
    fun clearBoardUnseen() { _boardUnseen.value = 0 }

    private val _groups = MutableStateFlow<Map<String, GroupInfo>>(emptyMap())
    val groups: StateFlow<Map<String, GroupInfo>> = _groups.asStateFlow()
    fun setGroups(g: Map<String, GroupInfo>) { _groups.value = g }

    /** A chat the UI should open next (from /msg); consumed by the main screen. */
    private val _openRequest = MutableStateFlow<String?>(null)
    val openRequest: StateFlow<String?> = _openRequest.asStateFlow()
    fun requestOpen(conversation: String?) { _openRequest.value = conversation }

    private val _liveSpeakers = MutableStateFlow<Map<String, LiveSpeaker>>(emptyMap())
    val liveSpeakers: StateFlow<Map<String, LiveSpeaker>> = _liveSpeakers.asStateFlow()
    fun setLiveSpeaker(burstKey: String, speaker: LiveSpeaker?) {
        _liveSpeakers.update { if (speaker == null) it - burstKey else it + (burstKey to speaker) }
    }
    fun replaceLiveSpeakers(speakers: Map<String, LiveSpeaker>) { _liveSpeakers.value = speakers }
    fun clearLiveSpeakers() { _liveSpeakers.value = emptyMap() }

    private val _pttStates = MutableStateFlow<Map<String, PttFloorState>>(emptyMap())
    val pttStates: StateFlow<Map<String, PttFloorState>> = _pttStates.asStateFlow()
    fun setPttStates(states: Map<String, PttFloorState>) { _pttStates.value = states }

    private val _pttOpen = MutableStateFlow<Set<String>>(emptySet())
    val pttOpen: StateFlow<Set<String>> = _pttOpen.asStateFlow()
    fun setPttOpen(conversation: String, open: Boolean) {
        _pttOpen.update { if (open) it + conversation else it - conversation }
    }
    fun togglePttOpen(conversation: String) {
        _pttOpen.update { if (conversation in it) it - conversation else it + conversation }
    }

    private val _sessionPeers = MutableStateFlow<Set<String>>(emptySet())
    val sessionPeers: StateFlow<Set<String>> = _sessionPeers.asStateFlow()
    fun setSessionPeers(peers: Set<String>) { _sessionPeers.value = peers }

    /** Per-send Nearby scope toggle when global Mesh Bridge is enabled (`true` = Nearby + Bridge, `false` = BLE only). */
    private val _nearbyAllowBridge = MutableStateFlow(true)
    val nearbyAllowBridge: StateFlow<Boolean> = _nearbyAllowBridge.asStateFlow()
    fun setNearbyAllowBridge(allow: Boolean) { _nearbyAllowBridge.value = allow }

    private val _liveMicLevel = MutableStateFlow(0f)
    val liveMicLevel: StateFlow<Float> = _liveMicLevel.asStateFlow()
    fun setLiveMicLevel(level: Float) { _liveMicLevel.value = level.coerceIn(0f, 1f) }

    private val _liveRxLevel = MutableStateFlow(0f)
    val liveRxLevel: StateFlow<Float> = _liveRxLevel.asStateFlow()
    fun setLiveRxLevel(level: Float) { _liveRxLevel.value = level.coerceIn(0f, 1f) }

    @Volatile var onLiveVoiceEnabledChanged: ((Boolean) -> Unit)? = null

    fun rememberName(peerHex: String, name: String) = _names.update { it + (peerHex to name) }

    fun setPeers(p: List<MeshPeer>) {
        _peers.value = p
        p.forEach { if (_names.value[it.peerIdHex] != it.nickname) rememberName(it.peerIdHex, it.nickname) }
    }

    fun updateMesh(f: (MeshStatus) -> MeshStatus) = _mesh.update(f)
    fun updateGeo(f: (GeoStatus) -> GeoStatus) = _geo.update(f)

    /** Panic wipe of everything held in memory. */
    fun wipe() {
        _board.value = emptyList(); _boardUnseen.value = 0
        // A running service republishes these as it resets; without one, nobody else would clear them.
        _groups.value = emptyMap(); _bridge.value = BridgeStatus(); _openRequest.value = null
        _pttStates.value = emptyMap(); _pttOpen.value = emptySet(); _sessionPeers.value = emptySet()
        _nearbyAllowBridge.value = true
        _liveSpeakers.value = emptyMap(); _liveMicLevel.value = 0f; _liveRxLevel.value = 0f
        _messages.value = emptyMap()
        _peers.value = emptyList()
        _unread.value = emptyMap()
        _names.value = emptyMap()
        _geo.update { GeoStatus(locationGeohash = it.locationGeohash) }
    }
}
