package org.openchat.android.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import org.openchat.android.R
import org.openchat.android.core.BoardPost
import org.openchat.android.core.FilePacket
import org.openchat.android.core.Mentions
import org.openchat.android.core.NoisePayloadType
import org.openchat.android.core.NostrEmbedded
import org.openchat.android.core.PrivateMessage
import org.openchat.android.core.RateLimiter
import org.openchat.android.core.VerifyQr
import org.openchat.android.core.hexToBytes
import org.openchat.android.core.sha256
import org.openchat.android.core.toHex
import org.openchat.android.mesh.BleTransport
import org.openchat.android.mesh.Cancellable
import org.openchat.android.mesh.CompositeLinkWriter
import org.openchat.android.mesh.Identity
import org.openchat.android.mesh.LanTransport
import org.openchat.android.mesh.MeshEngine
import org.openchat.android.mesh.MeshListener
import org.openchat.android.mesh.MeshPeer
import org.openchat.android.mesh.Scheduler
import org.openchat.android.nostr.Geohash
import org.openchat.android.nostr.NostrKey
import org.openchat.android.nostr.RelayDirectory
import org.openchat.android.ui.MainActivity

/**
 * Foreground service that keeps the mesh alive while the screen is off.
 * MeshEngine and BLE run on one dedicated thread; Nostr runs on OkHttp's threads.
 */
class MeshService : Service(), ChatController {
    companion object {
        private const val CHANNEL_STATUS = "mesh-status"
        private const val CHANNEL_MESSAGES = "messages"
        private const val NOTIFICATION_ID = 1
        private const val NOTE_PRECISION = 8 // building level, as bitchat
        // A repeated Nostr message newer than this is the sender's own resend and gets its receipt again (§15.3).
        private const val RESEND_ACK_WINDOW_MS = 10 * 60_000L
        // How long the UI thread waits for the mesh thread before giving up on an answer.
        private const val MESH_ANSWER_MS = 2_000L

        fun start(context: Context) {
            val i = Intent(context, MeshService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
        }
    }

    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private lateinit var store: IdentityStore
    private lateinit var stateStore: MeshStateStore
    private lateinit var socialStore: SealedFile
    private lateinit var nostr: NostrDirect
    private lateinit var tor: Tor
    private lateinit var groups: GroupManager
    private lateinit var bridge: Bridge
    private val vouching = Vouching { engine }
    private lateinit var liveVoice: LiveVoice
    private val pttLock = Any()
    @Volatile private var pttCapture: Pair<LivePttCapture, String>? = null // active PTT burst and its chat
    @Volatile private var pttFocusRequest: AudioFocusRequest? = null
    private lateinit var nostrSeenStore: SealedFile
    private lateinit var geoJoinedStore: SealedFile
    private lateinit var geoBookmarksStore: SealedFile
    private val geoBookmarks = LinkedHashSet<String>()
    private val dailyEncounters = DailyEncounterCounter()
    private val publicLimiter = RateLimiter()
    private val nostrSeen = LinkedHashSet<String>() // message IDs already shown from Nostr, kept across restarts
    // Noise static keys by peer ID, readable from the UI thread (the engine's maps are not).
    private val noiseKeys = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
    private val saveSchedule = SaveSchedule()
    private val saveState = Runnable { saveSchedule.saved(); stateStore.save(engine.exportState()) }
    private lateinit var engine: MeshEngine
    private lateinit var ble: BleTransport
    private lateinit var lan: LanTransport
    private lateinit var geo: GeoChannels
    private var directoryUpdater: RelayDirectoryUpdater? = null
    private var bleStarted = false
    // Set when onCreate could not bring the service up (permission gone, identity locked): every later callback is a no-op.
    private var disabled = false
    @Volatile private var networkReachable = true
    @Volatile private var manualInternetDemand = false
    private var reachabilityRegistered = false
    private var lastInternetActive: Boolean? = null

    private val reachabilityCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            updateReachability()
            if (!disabled) handler.post { lan.refreshDiscovery() }
        }
        override fun onLost(network: Network) = updateReachability()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = updateReachability()
    }

    private val scheduler = object : Scheduler {
        override fun post(task: () -> Unit) { handler.post(task) }
        override fun schedule(delayMs: Long, task: () -> Unit): Cancellable {
            val token = Any()
            handler.postAtTime(Runnable { task() }, token, SystemClock.uptimeMillis() + delayMs)
            return Cancellable { handler.removeCallbacksAndMessages(token) }
        }
        override fun now() = System.currentTimeMillis()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // Notification text follows the in-app language from the next service start.
    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(AppLanguage.wrap(newBase))

    override fun onCreate() {
        super.onCreate()
        createChannels()
        // Android 14+ refuses a connectedDevice foreground service without a Bluetooth permission. A sticky
        // restart after the user revoked it must stop quietly, not crash and be restarted into the same crash.
        if (!canRunInForeground()) { disabled = true; stopSelf(); return }
        try { startInForeground() } catch (e: Exception) { disabled = true; stopSelf(); return }
        thread = HandlerThread("mesh").apply { start() }
        handler = Handler(thread.looper)
        store = IdentityStore(this)
        stateStore = MeshStateStore(this)
        val identity = try { store.loadOrCreate() } catch (e: IdentityStore.Locked) {
            // The keys are on disk but will not open right now. Never replace them: tell the UI and wait for a retry.
            ChatRepository.updateMesh { it.copy(storageLocked = true, running = false) }
            disabled = true
            thread.quitSafely()
            stopSelf()
            return
        }
        ChatRepository.updateMesh { it.copy(storageLocked = false) }
        // Media is kept in the clear in the cache for the timeline, which does not survive a restart; neither should it.
        Media.dir(this).deleteRecursively()
        ble = BleTransport(this, handler, { engine }, diag = { DiagLog.record("BLE", it) })
        lan = LanTransport(this, handler, { engine }, diag = { DiagLog.record("LAN", it) })
        val linkWriter = CompositeLinkWriter(
            listOf(
                "c:" to ble,
                "p:" to ble,
                LanTransport.LINK_PREFIX to lan,
            ),
        )
        engine = MeshEngine(identity, scheduler, linkWriter, listener)
        stateStore.load()?.let { s -> engine.importState(s); s.known.forEach { (hex, k) -> noiseKeys[hex] = k.noiseKey } }
        publishBoard()
        // Route relay traffic fail-closed (§19); actual Tor bootstrap waits for the lazy internet gate.
        tor = Tor(this) { s, pct, stalled, detail ->
            ChatRepository.updateGeo { it.copy(tor = s, torProgress = pct, torStalled = stalled, torDetail = detail) }
        }
        ChatRepository.updateGeo { it.copy(torProxy = tor.upstreamProxy) }
        tor.apply()
        socialStore = SealedFile(this, "social.bin")
        socialStore.readOrNull()?.let { Social.deserialize(it) }?.let { Social.load(it) }
        engine.isBlocked = { key -> sha256(key).toHex() in Social.state.value.blocked }
        // Favorites and verified people keep their place among the remembered keys when strangers flood in.
        engine.isPinned = { key -> val fp = sha256(key).toHex(); Social.state.value.let { fp in it.favorites || fp in it.verified } }
        Social.state.value.favorites.values.forEach { f -> f.noiseKeyHex.hexToBytes()?.let { noiseKeys[Identity.peerIdFor(it).toHex()] = it } }
        nostrSeenStore = SealedFile(this, "nostr-seen.bin")
        nostrSeenStore.readOrNull()?.let { nostrSeen.addAll(String(it, Charsets.UTF_8).split('\n').filter { id -> id.isNotEmpty() }) }
        nostr = NostrDirect(identity.nostrSeed, { sender, content, createdAt, _ -> handler.post { onNostrDirect(sender, content, createdAt) } }) { g, sender, content, createdAt ->
            handler.post { onGeoPrivate(g, sender, content, createdAt) }
        }
        nostr.setExtraRelays(Social.state.value.relays)
        nostr.start(active = false)
        // Installed only now that everything it touches exists.
        Social.onChanged = { s ->
            handler.post {
                socialStore.write(Social.serialize(s))
                nostr.setExtraRelays(s.relays)
                vouching.attemptAll()
                reevaluateInternetActivation()
            }
        }
        val bundledRelaysCsv = assets.open("relays.csv").bufferedReader().use { it.readText() }
        val (directory, baselineRelays) = RelayDirectoryUpdater.loadInitial(this, bundledRelaysCsv)
        bridge = Bridge(this, directory, { engine }, { geo }, { task -> handler.post(task) }) { s -> ChatRepository.setBridge(s) }
        bridge.setActive(false)
        geo = GeoChannels(directory, identity.nostrSeed, { engine.identity.nickname }) { from, text ->
            notifyMention(from, text)
        }
        geo.setActive(false)
        directory.onUpdated = { handler.post { geo.onDirectoryUpdated(); bridge.tick() } }
        directoryUpdater = RelayDirectoryUpdater(this, directory, baselineRelays).also { it.start(active = false) }
        geoJoinedStore = SealedFile(this, "geo-joined.bin")
        geoJoinedStore.readOrNull()?.let { LocationPresets.parseJoined(it) }?.forEach { (g, tp) ->
            geo.join(g, tp)
            nostr.addInbox(g, NostrKey.forGeohash(identity.nostrSeed, g))
        }
        geoBookmarksStore = SealedFile(this, "geo-bookmarks.bin")
        geoBookmarksStore.readOrNull()?.let { LocationPresets.parseBookmarks(it) }?.let { saved ->
            synchronized(geoBookmarks) { geoBookmarks.addAll(saved) }
            ChatRepository.updateGeo { it.copy(bookmarks = saved) }
        }
        liveVoice = LiveVoice(this, handler) { conv -> abortLocalPttOnPreempt(conv) }
        geo.onLive = { ev, g -> handler.post { bridge.onChannelEvent(ev, g) } }
        geo.onOfflineSend = { ev, g -> handler.post { bridge.uplinkChannelEvent(ev, g) } }
        groups = GroupManager(this, SealedFile(this, "groups.bin"), { engine }) { from, text -> notifyPrivate(from, text) }
        handler.post { groups.load() }
        ChatRepository.controller = this
        registerReceiver(btReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        androidx.core.content.ContextCompat.registerReceiver(
            this,
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            },
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        networkReachable = currentNetworkReachable()
        registerReachabilityWatcher()
        handler.post {
            reevaluateInternetActivation()
            engine.start()
            startBleIfPossible()
            lan.start()
            publishStatus()
            periodic()
        }
        refreshLocation()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (disabled) return START_NOT_STICKY
        handler.post { startBleIfPossible(); publishStatus() }
        return START_STICKY
    }

    /** Android 14+ requires one of these for FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE. */
    private fun canRunInForeground(): Boolean {
        if (Build.VERSION.SDK_INT < 34) return true
        return listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE)
            .any { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    override fun onDestroy() {
        if (disabled) { super.onDestroy(); return }
        cancelPtt()
        ChatRepository.controller = null
        Social.onChanged = null
        unregisterReachabilityWatcher()
        try { unregisterReceiver(btReceiver) } catch (_: Exception) { }
        try { unregisterReceiver(screenReceiver) } catch (_: Exception) { }
        handler.post {
            engine.stop()
            ble.stop()
            lan.stop()
            thread.quitSafely()
        }
        directoryUpdater?.stop()
        directoryUpdater = null
        geo.close()
        nostr.close()
        bridge.close()
        tor.destroy()
        ChatRepository.updateMesh { it.copy(running = false, links = 0) }
        super.onDestroy()
    }

    private fun startBleIfPossible() {
        if (bleStarted || !ble.isEnabled) return
        try {
            ble.start()
            bleStarted = true
        } catch (e: SecurityException) {
            bleStarted = false
        }
    }

    private fun periodic() {
        publishStatus()
        bridge.tick()
        tor.poll()
        handler.postDelayed({ periodic() }, 5_000)
    }

    private var lastHeartbeat = 0L
    private fun publishStatus() {
        val id = engine.identity
        val now = System.currentTimeMillis()
        val passedToday = dailyEncounters.currentCount(now)
        ChatRepository.setSessionPeers(engine.establishedSessionPeers())
        ChatRepository.updateMesh {
            it.copy(
                bluetoothOn = ble.isEnabled,
                running = bleStarted,
                links = engine.linkCount,
                myNickname = id.nickname,
                myPeerHex = id.peerIdHex,
                fingerprint = id.fingerprint,
                carriedCount = engine.carriedCount,
                passedTodayCount = passedToday,
            )
        }
        if (now - lastHeartbeat > 5 * 60_000) { lastHeartbeat = now; geo.heartbeatAll() }
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            handler.post {
                if (state == BluetoothAdapter.STATE_ON) startBleIfPossible()
                if (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF) { cancelPtt(); ble.stop(); bleStarted = false }
                publishStatus()
            }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (disabled) return
            handler.post {
                ble.refreshDiscovery()
                if (intent.action == Intent.ACTION_SCREEN_ON) lan.refreshDiscovery()
            }
        }
    }

    override fun refreshMeshDiscovery() {
        if (disabled) return
        handler.post {
            startBleIfPossible()
            ble.refreshDiscovery()
            lan.refreshDiscovery()
            publishStatus()
        }
    }

    override fun transportDiagnostics(): String {
        if (disabled) return "MeshService disabled"
        val b = runCatching { ble.diagnostics() }.getOrNull()
        val l = runCatching { lan.diagnostics() }.getOrNull()
        return buildString {
            if (b != null) {
                appendLine(
                    "BLE: enabled=${b.enabled} running=${b.running} multiAdv=${b.multiAdvSupported} " +
                        "hasAdv=${b.hasAdvertiser} hasScan=${b.hasScanner}",
                )
                appendLine(
                    "BLE-Peripheral: serverOpen=${b.serverOpen} serviceAdded=${b.serviceAdded} " +
                        "advActive=${b.advertisingActive} mode=${b.advertiseMode} err=${b.lastAdvertiseError.ifEmpty { "(none)" }}",
                )
                appendLine(
                    "BLE-Central: scanning=${b.scanning} unfiltered=${b.unfilteredScan} mode=${b.scanMode} " +
                        "rawPkts=${b.rawScanPackets} matchedPkts=${b.matchedScanPackets} " +
                        "err=${b.lastScanError.ifEmpty { "(none)" }}",
                )
                appendLine("BLE-Links: central=${b.centralLinks} peripheral=${b.peripheralLinks} connecting=${b.connectingCount}")
            }
            if (l != null) {
                append(
                    "LAN: running=${l.running} port=${l.listenPort} ifaces=${l.localInterfaces} " +
                        "mcast=${l.multicastJoined} txBeacons=${l.beaconsSent} rxBeacons=${l.beaconsReceived} " +
                        "links=${l.activeLinks} err=${l.lastError.ifEmpty { "(none)" }}",
                )
            }
        }.trimEnd()
    }

    // ------------------------------------------------------------------ engine events

    private val listener = object : MeshListener {
        override fun onPeersChanged(peers: List<MeshPeer>) {
            peers.forEach { noiseKeys[it.peerIdHex] = it.noisePublicKey }
            val passedToday = dailyEncounters.record(
                myPeerHex = engine.identity.peerIdHex,
                peerHexes = peers.map { it.peerIdHex },
                nowMs = System.currentTimeMillis(),
            )
            ChatRepository.setPeers(peers)
            ChatRepository.updateMesh { it.copy(links = engine.linkCount, passedTodayCount = passedToday) }
            vouching.attemptAll() // a capability-bearing announce can land after the session
        }

        override fun onPublicMessage(senderHex: String, nickname: String, text: String, timestamp: Long, replayed: Boolean, hops: Int?) {
            // Synced history arrives in a burst by design; only live traffic is limited.
            bridge.onRadioMessage(senderHex, timestamp, text)
            if (!replayed && !publicLimiter.allow("mesh:$senderHex", text)) return
            val me = engine.identity
            val ambiguous = ChatRepository.peers.value.any { it.peerIdHex != me.peerIdHex && it.nickname.equals(me.nickname, ignoreCase = true) }
            val mentioned = Mentions.mentionsMe(text, me.nickname, me.peerIdHex.take(4), ambiguous)
            ChatRepository.add(ChatMessage("$senderHex-$timestamp", Conversation.Mesh.key, nickname, senderHex, text, timestamp, mine = false, mentionsMe = mentioned, hops = hops))
            if (mentioned && ChatRepository.openConversation != Conversation.Mesh.key) notifyMention(PeerLabel.mesh(nickname, senderHex).toString(), text)
        }

        override fun onPrivateMessage(senderHex: String, nickname: String, messageId: String, text: String, timestamp: Long, hops: Int?) {
            val key = engine.noiseKeyOf(senderHex)?.also { noiseKeys[senderHex] = it }
            val notice = NostrEmbedded.parseFavoriteNotice(text)
            if (notice != null) { key?.let { favoriteNoticeFrom(it, nickname, notice.first, notice.second) }; return }
            deliverPrivate(senderHex, nickname, messageId, text, timestamp, hops)
        }

        override fun onDelivered(peerHex: String, messageId: String) =
            ChatRepository.setState(Conversation.Private(peerHex).key, messageId, DeliveryState.DELIVERED)

        override fun onRead(peerHex: String, messageId: String) =
            ChatRepository.setState(Conversation.Private(peerHex).key, messageId, DeliveryState.READ)

        override fun onQueued(peerHex: String, messageId: String) =
            ChatRepository.setState(Conversation.Private(peerHex).key, messageId, DeliveryState.QUEUED)

        override fun onCarried(peerHex: String, messageId: String) =
            ChatRepository.setState(Conversation.Private(peerHex).key, messageId, DeliveryState.CARRIED)

        override fun onExpired(peerHex: String, messageId: String) =
            ChatRepository.setState(Conversation.Private(peerHex).key, messageId, DeliveryState.FAILED)

        override fun onFile(senderHex: String, nickname: String, file: FilePacket, isPrivate: Boolean, timestamp: Long, hops: Int?) {
            val kind = file.kind ?: return
            val stored = Media.store(this@MeshService, file.content, FilePacket.extension(file.mimeType))
            // The finished note of a live burst we already show takes over that bubble (§29).
            if (kind == FilePacket.Kind.AUDIO && liveVoice.absorb(senderHex, isPrivate, file.fileName, stored)) return
            val conv = if (isPrivate) Conversation.Private(senderHex).key else Conversation.Mesh.key
            ChatRepository.rememberName(senderHex, nickname)
            ChatRepository.add(ChatMessage("file-${stored.nameWithoutExtension}", conv, nickname, senderHex, "", minOf(timestamp, System.currentTimeMillis()), mine = false,
                attachment = stored.absolutePath, audio = kind == FilePacket.Kind.AUDIO, hops = hops))
            if (isPrivate && ChatRepository.openConversation != conv) {
                notifyPrivate(PeerLabel.mesh(nickname, senderHex).toString(), getString(if (kind == FilePacket.Kind.AUDIO) R.string.media_voice else R.string.media_photo))
            }
        }

        override fun onGroupState(peerHex: String, sessionKey: ByteArray, invite: Boolean, payload: ByteArray) =
            groups.onState(peerHex, sessionKey, invite, payload)

        override fun onGroupMessage(payload: ByteArray, timestamp: Long) = groups.onMessage(payload, timestamp)

        override fun onCarrier(senderHex: String, payload: ByteArray, directed: Boolean) = bridge.onCarrier(senderHex, payload, directed)

        override fun onDrop(envelope: ByteArray, recipientTagHex: String, expiresAt: Long) = bridge.deposit(envelope, recipientTagHex, expiresAt)

        override fun onBoardChanged(arrived: BoardPost?, live: Boolean) {
            publishBoard()
            arrived ?: return
            ChatRepository.addBoardUnseen()
            // Only something happening now earns a line in the chat; synced history just counts.
            if (arrived.urgent && live && System.currentTimeMillis() - arrived.createdAt < 10 * 60_000L) {
                // The post carries a signing key, not a peer ID; name it by peer only if we have met them.
                val who = engine.peersSnapshot().firstOrNull { it.signingPublicKey.contentEquals(arrived.authorKey) }
                    ?.let { PeerLabel.mesh(it.nickname, it.peerIdHex).toString() } ?: arrived.nickname
                ChatRepository.addLocal(Conversation.Mesh.key, getString(R.string.board_urgent_line, who, arrived.content.take(200)))
            }
        }

        override fun onVerified(peerHex: String) {
            engine.noiseKeyOf(peerHex)?.let { Social.setVerified(sha256(it).toHex(), true) }
        }

        override fun onSessionEstablished(peerHex: String) {
            ChatRepository.setSessionPeers(engine.establishedSessionPeers())
            vouching.attempt(peerHex)
        }

        override fun onVoiceFrame(senderHex: String, nickname: String, content: ByteArray, isPrivate: Boolean, hops: Int?) =
            liveVoice.onFrame(engine.myPeerHex, senderHex, nickname, content, isPrivate, hops)

        override fun onVouch(peerHex: String, sessionKey: ByteArray, signingKey: ByteArray, batch: ByteArray) = vouching.receive(sessionKey, signingKey, batch)

        // Coalesce bursts of changes into one write, but do not let a steady stream put it off for good.
        override fun onStateChanged() {
            handler.removeCallbacks(saveState)
            handler.postDelayed(saveState, saveSchedule.delayAfterChange(SystemClock.uptimeMillis()))
        }
    }

    private fun deliverPrivate(senderHex: String, nickname: String, messageId: String, text: String, timestamp: Long, hops: Int? = null) {
        val conv = Conversation.Private(senderHex).key
        ChatRepository.rememberName(senderHex, nickname)
        ChatRepository.add(ChatMessage(messageId, conv, nickname, senderHex, text, timestamp, mine = false, hops = hops))
        if (ChatRepository.openConversation == conv) sendRead(senderHex, messageId)
        else notifyPrivate(PeerLabel.mesh(nickname, senderHex).toString(), text)
    }

    // ------------------------------------------------------------------ favorites over Nostr (§15)

    private fun mutualNpubHex(peerHex: String): String? =
        Social.state.value.favoriteOf(peerHex)?.takeIf { it.mine && it.theyFavorited }?.theirNpub?.let { NostrDirect.npubToHex(it) }

    private fun sendRead(peerHex: String, messageId: String) {
        val viaNostr = if (engine.isReachable(peerHex)) null else mutualNpubHex(peerHex)
        if (viaNostr == null) { engine.sendReadReceipt(peerHex, messageId); return }
        NostrEmbedded.receipt(NoisePayloadType.READ_RECEIPT, messageId, engine.identity.peerId, peerHex.hexToBytes()!!, System.currentTimeMillis())
            ?.let { nostr.send(viaNostr, it, paced = true) }
    }

    /** They favorited or unfavorited us; remember their npub so we can reach them over Nostr. */
    private fun favoriteNoticeFrom(noiseKey: ByteArray, nickname: String, on: Boolean, npub: String) {
        if (NostrDirect.npubToHex(npub) == null) return
        val fp = sha256(noiseKey).toHex()
        val peerHex = Identity.peerIdFor(noiseKey).toHex()
        val old = Social.state.value.favorites[fp]
        val f = (old ?: Favorite(noiseKey.toHex(), nickname, mine = false)).copy(nickname = nickname, theirNpub = npub, theyFavorited = on)
        Social.putFavorite(fp, if (!f.mine && !f.theyFavorited) null else f)
        ChatRepository.rememberName(peerHex, nickname)
        ChatRepository.addLocal(Conversation.Private(peerHex).key, getString(if (on) R.string.fav_they_on else R.string.fav_they_off, PeerLabel.mesh(nickname, peerHex).toString()))
    }

    /** True the first time this Nostr message ID is seen; the set survives restarts so relay replays stay silent. */
    private fun rememberNostrMessage(id: String): Boolean {
        if (!nostrSeen.add(id)) return false
        while (nostrSeen.size > 1000) nostrSeen.remove(nostrSeen.first())
        nostrSeenStore.write(nostrSeen.joinToString("\n").toByteArray(Charsets.UTF_8))
        return true
    }

    private fun onNostrDirect(senderPubkey: String, content: String, createdAt: Long) {
        val d = NostrEmbedded.decode(content) ?: return
        val social = Social.state.value
        // Only the npub we already hold for someone speaks for them here (§15.3). The sender field inside
        // the envelope is unsigned, so a npub is bound to a Noise key over a Noise session or a QR, never by Nostr.
        val fav = NostrSenders.resolve(social.favorites.values, senderPubkey, d.senderId) ?: return
        val noiseKey = fav.noiseKeyHex.hexToBytes() ?: return
        if (sha256(noiseKey).toHex() in social.blocked) return
        val peerHex = Identity.peerIdFor(noiseKey).toHex()
        val nickname = fav.nickname
        when (d.payload.type) {
            NoisePayloadType.PRIVATE_MESSAGE -> {
                val pm = PrivateMessage.decode(d.payload.body) ?: return
                val notice = NostrEmbedded.parseFavoriteNotice(pm.content)
                if (notice != null) {
                    // They may favorite or unfavorite us again, under the npub we know them by.
                    if (NostrDirect.npubToHex(notice.second) == senderPubkey) favoriteNoticeFrom(noiseKey, nickname, notice.first, notice.second)
                    return
                }
                val now = System.currentTimeMillis()
                // Relays replay stored envelopes on every reconnect. A repeat is answered only when it is
                // recent enough to be the sender's own resend of a receipt that got lost.
                val first = rememberNostrMessage(pm.messageId)
                if (first || now - createdAt * 1000 < RESEND_ACK_WINDOW_MS) {
                    NostrEmbedded.receipt(NoisePayloadType.DELIVERED, pm.messageId, engine.identity.peerId, d.senderId, now)
                        ?.let { nostr.send(senderPubkey, it, paced = true) }
                }
                if (!first) return
                deliverPrivate(peerHex, nickname, pm.messageId, pm.content, minOf(createdAt * 1000, now))
            }
            NoisePayloadType.DELIVERED -> ChatRepository.setState(Conversation.Private(peerHex).key, String(d.payload.body, Charsets.UTF_8), DeliveryState.DELIVERED)
            NoisePayloadType.READ_RECEIPT -> ChatRepository.setState(Conversation.Private(peerHex).key, String(d.payload.body, Charsets.UTF_8), DeliveryState.READ)
        }
    }

    // ------------------------------------------------------------------ ChatController

    override fun sendPublic(text: String) {
        val id = engine.identity
        val now = System.currentTimeMillis()
        val allowBridge = ChatRepository.nearbyAllowBridge.value
        ChatRepository.add(ChatMessage("${id.peerIdHex}-$now", Conversation.Mesh.key, id.nickname, id.peerIdHex, text, now, mine = true))
        handler.post {
            val ts = engine.sendPublic(text)
            if (ts > 0 && allowBridge) bridge.outgoing(text, ts)
        }
    }

    override fun sendPrivate(peerHex: String, text: String) {
        handler.post {
            val id = engine.identity
            val npubHex = if (engine.isReachable(peerHex) || !nostr.connected) null else mutualNpubHex(peerHex)
            if (npubHex != null) {
                // Apart, but mutual favorites: over the internet (§15).
                val now = System.currentTimeMillis()
                org.openchat.android.core.splitUtf8(text, org.openchat.android.core.PrivateMessage.MAX_CONTENT_BYTES).forEachIndexed { i, part ->
                    val mid = java.util.UUID.randomUUID().toString().uppercase()
                    NostrEmbedded.privateMessage(mid, part, id.peerId, peerHex.hexToBytes()!!, now)?.let { nostr.send(npubHex, it) }
                    ChatRepository.add(ChatMessage(mid, Conversation.Private(peerHex).key, id.nickname, id.peerIdHex, part, now + i, mine = true, state = DeliveryState.SENT))
                }
                return@post
            }
            val ids = engine.sendPrivate(peerHex, text)
            val parts = org.openchat.android.core.splitUtf8(text, org.openchat.android.core.PrivateMessage.MAX_CONTENT_BYTES)
            val now = System.currentTimeMillis()
            ids.zip(parts).forEachIndexed { i, (mid, part) ->
                val state = when (engine.outboxState(mid)) { 2 -> DeliveryState.CARRIED; 1 -> DeliveryState.QUEUED; else -> DeliveryState.SENT }
                ChatRepository.add(ChatMessage(mid, Conversation.Private(peerHex).key, id.nickname, id.peerIdHex, part, now + i, mine = true, state = state))
            }
        }
    }

    override fun retry(conversation: String, messageId: String) {
        val peerHex = conversation.removePrefix("dm:").takeIf { conversation.startsWith("dm:") } ?: return
        val m = ChatRepository.messages.value[conversation]?.firstOrNull { it.id == messageId && it.mine && it.state == DeliveryState.FAILED } ?: return
        if (m.attachment != null) return // media is not kept for resending
        ChatRepository.remove(conversation, messageId)
        sendPrivate(peerHex, m.text)
    }

    override fun markRead(peerHex: String, messageIds: List<String>) {
        // A location-channel chat passes its whole conversation key.
        Conversation.GeoPrivate.parse(peerHex)?.let { c -> handler.post { markGeoRead(c.geohash, c.pubkey, messageIds) }; return }
        handler.post { messageIds.forEach { sendRead(peerHex, it) } }
    }

    override fun setNickname(name: String) {
        val clean = name.trim().take(32).ifEmpty { return }
        handler.post {
            engine.updateNickname(clean)
            store.save(engine.identity)
            publishStatus()
        }
    }

    override fun noiseKey(peerHex: String): ByteArray? = noiseKeys[peerHex]

    override fun myVerifyUrl(): String {
        val id = engine.identity
        return VerifyQr.build(id.noise.publicKey, id.signing, id.nickname, null, System.currentTimeMillis() / 1000).toUrl()
    }

    override fun setFavorite(peerHex: String, nickname: String, on: Boolean) {
        val key = noiseKeys[peerHex] ?: return
        val fp = sha256(key).toHex()
        val old = Social.state.value.favorites[fp]
        Social.putFavorite(fp, if (on) (old ?: Favorite(key.toHex(), nickname)).copy(mine = true) else old?.takeIf { it.theyFavorited }?.copy(mine = false))
        // Tell them, with our npub, so they can reach us over Nostr once it is mutual.
        handler.post {
            val notice = NostrEmbedded.favoriteNotice(on, nostr.npub)
            val theirs = old?.theirNpub?.let { NostrDirect.npubToHex(it) }
            if (engine.isReachable(peerHex) || theirs == null) engine.sendPrivate(peerHex, notice)
            else NostrEmbedded.privateMessage(java.util.UUID.randomUUID().toString().uppercase(), notice, engine.identity.peerId, peerHex.hexToBytes()!!, System.currentTimeMillis())
                ?.let { nostr.send(theirs, it) }
        }
    }

    override fun myNpub(): String = nostr.npub

    override fun verifyScanned(url: String): String? {
        val qr = VerifyQr.verify(url.trim(), System.currentTimeMillis() / 1000) ?: return null
        val key = qr.noiseKeyHex.hexToBytes() ?: return null
        if (key.contentEquals(engine.identity.noise.publicKey)) return null
        Social.setVerified(sha256(key).toHex(), true)
        val peerHex = org.openchat.android.mesh.Identity.peerIdFor(key).toHex()
        noiseKeys.putIfAbsent(peerHex, key)
        ChatRepository.rememberName(peerHex, qr.nickname)
        // If they are around, make them prove they hold the key the QR names.
        handler.post { engine.sendVerifyChallenge(peerHex) }
        return qr.nickname
    }

    override fun joinGeo(geohash: String, teleported: Boolean) {
        val g = geohash.lowercase()
        geo.join(g, teleported)
        nostr.addInbox(g, NostrKey.forGeohash(engine.identity.nostrSeed, g))
        persistGeoJoined()
        handler.post { reevaluateInternetActivation() }
    }

    override fun leaveGeo(geohash: String) {
        geo.leave(geohash)
        nostr.removeInbox(geohash)
        persistGeoJoined()
        handler.post { reevaluateInternetActivation() }
    }

    override fun toggleGeoBookmark(geohash: String) {
        val g = geohash.trim().lowercase(java.util.Locale.ROOT)
        if (!Geohash.isValid(g) || g.length < 2) return
        val snapshot: Set<String> = synchronized(geoBookmarks) {
            if (!geoBookmarks.remove(g)) geoBookmarks.add(g)
            LinkedHashSet(geoBookmarks)
        }
        ChatRepository.updateGeo { it.copy(bookmarks = snapshot) }
        handler.post {
            if (snapshot.isEmpty()) geoBookmarksStore.delete()
            else geoBookmarksStore.write(LocationPresets.serializeBookmarks(snapshot))
        }
    }

    private fun persistGeoJoined() {
        val snapshot = geo.joinedSnapshot()
        handler.post {
            if (snapshot.isEmpty()) geoJoinedStore.delete()
            else geoJoinedStore.write(LocationPresets.serializeJoined(snapshot))
        }
    }

    override fun sendGeoPrivate(geohash: String, pubkey: String, text: String) {
        val me = NostrKey.forGeohash(engine.identity.nostrSeed, geohash)
        val conv = Conversation.GeoPrivate(geohash, pubkey).key
        val now = System.currentTimeMillis()
        org.openchat.android.core.splitUtf8(text, PrivateMessage.MAX_CONTENT_BYTES).forEachIndexed { i, part ->
            val mid = java.util.UUID.randomUUID().toString().uppercase()
            NostrEmbedded.privateMessageAnonymous(mid, part, now)?.let { nostr.send(pubkey, it, from = me) }
            ChatRepository.add(ChatMessage(mid, conv, engine.identity.nickname, me.publicKeyHex, part, now + i, mine = true, state = DeliveryState.SENT))
        }
    }

    /** A private message to one of my location-channel personas (§15.5). */
    private fun onGeoPrivate(geohash: String, senderPubkey: String, content: String, createdAt: Long) {
        if (senderPubkey in Social.state.value.geoBlocked) return
        val d = NostrEmbedded.decode(content) ?: return
        val me = NostrKey.forGeohash(engine.identity.nostrSeed, geohash)
        val conv = Conversation.GeoPrivate(geohash, senderPubkey).key
        when (d.payload.type) {
            NoisePayloadType.PRIVATE_MESSAGE -> {
                val pm = PrivateMessage.decode(d.payload.body) ?: return
                val now = System.currentTimeMillis()
                val first = rememberNostrMessage(pm.messageId)
                if (first || now - createdAt * 1000 < RESEND_ACK_WINDOW_MS) {
                    NostrEmbedded.receiptAnonymous(NoisePayloadType.DELIVERED, pm.messageId, now)?.let { nostr.send(senderPubkey, it, paced = true, from = me) }
                }
                if (!first) return
                // Their name, if they spoke in the channel; otherwise anon plus the key suffix.
                val nick = ChatRepository.messages.value[Conversation.Geo(geohash).key]?.lastOrNull { it.senderKey == senderPubkey }?.senderName.orEmpty()
                ChatRepository.rememberName(senderPubkey, nick)
                ChatRepository.add(ChatMessage(pm.messageId, conv, nick, senderPubkey, pm.content, minOf(createdAt * 1000, System.currentTimeMillis()), mine = false))
                if (ChatRepository.openConversation == conv) markGeoRead(geohash, senderPubkey, listOf(pm.messageId))
                else notifyPrivate(PeerLabel.nostr(nick, senderPubkey).toString() + " · #" + geohash, pm.content)
            }
            NoisePayloadType.DELIVERED -> ChatRepository.setState(conv, String(d.payload.body, Charsets.UTF_8), DeliveryState.DELIVERED)
            NoisePayloadType.READ_RECEIPT -> ChatRepository.setState(conv, String(d.payload.body, Charsets.UTF_8), DeliveryState.READ)
        }
    }

    private fun markGeoRead(geohash: String, pubkey: String, ids: List<String>) {
        val me = NostrKey.forGeohash(engine.identity.nostrSeed, geohash)
        ids.forEach { id -> NostrEmbedded.receiptAnonymous(NoisePayloadType.READ_RECEIPT, id, System.currentTimeMillis())?.let { nostr.send(pubkey, it, paced = true, from = me) } }
    }
    override fun sendGeo(geohash: String, text: String) = geo.send(geohash, text)

    override fun dropNote(text: String): Boolean {
        val cell = ChatRepository.geo.value.locationGeohash?.take(NOTE_PRECISION) ?: return false
        geo.dropNote(cell, text)
        return true
    }

    override fun sendMedia(conversation: String, bytes: ByteArray, mime: String, fileName: String?): Int {
        if (bytes.size > Media.MAX_SEND_BYTES) return R.string.media_too_big
        if (conversation.startsWith("geo:")) return R.string.media_geo_unsupported
        val file = FilePacket(fileName ?: ((if (mime.startsWith("audio")) "voice_" else "img_") + java.util.UUID.randomUUID() + "." + FilePacket.extension(mime)), mime, bytes)
        val kind = file.kind ?: return R.string.media_too_big
        val peerHex = conversation.removePrefix("dm:").takeIf { conversation.startsWith("dm:") }
        // The capability check reads engine state and the copy touches disk: both belong on the mesh
        // thread, and the UI thread never waits for it (it would hang for good once the service is gone).
        handler.post {
            if (peerHex != null && !engine.canSendPrivateFile(peerHex)) {
                ChatRepository.addLocal(conversation, getString(R.string.media_private_unsupported))
                return@post
            }
            val stored = Media.store(this, bytes, FilePacket.extension(mime))
            val id = engine.identity
            val now = System.currentTimeMillis()
            ChatRepository.add(ChatMessage("file-${stored.nameWithoutExtension}", conversation, id.nickname, id.peerIdHex, "", now, mine = true,
                attachment = stored.absolutePath, audio = kind == FilePacket.Kind.AUDIO))
            if (peerHex != null) engine.sendPrivateFile(peerHex, file) else engine.sendPublicFile(file)
        }
        return 0
    }

    override fun preparePtt(conversation: String) {
        val peerHex = conversation.removePrefix("dm:").takeIf { conversation.startsWith("dm:") } ?: return
        handler.post {
            engine.ensureSession(peerHex)
            ChatRepository.setSessionPeers(engine.establishedSessionPeers())
        }
    }

    override fun startPtt(conversation: String): PttStartResult {
        if (!LiveVoicePrefs.enabled(this)) return PttStartResult.MUTED
        val peerHex = conversation.removePrefix("dm:").takeIf { conversation.startsWith("dm:") }
        if (peerHex == null && conversation != Conversation.Mesh.key) return PttStartResult.MIC_FAILED
        val myHex = ChatRepository.mesh.value.myPeerHex
        val peers = ChatRepository.peers.value
        if (peerHex == null) {
            if (peers.none { it.peerIdHex != myHex }) return PttStartResult.NO_PEERS
        } else {
            if (peers.none { it.peerIdHex == peerHex }) return PttStartResult.PEER_UNREACHABLE
            if (peerHex !in ChatRepository.sessionPeers.value) {
                preparePtt(conversation)
                return PttStartResult.HANDSHAKING
            }
        }
        synchronized(pttLock) {
            pttCapture?.let { (old, oldConv) ->
                pttCapture = null
                abandonPttAudioFocus()
                liveVoice.coordinator.cancelTx(oldConv)
                Thread { old.cancel() }.start()
            }
            val res = liveVoice.coordinator.tryAcquireTx(conversation)
            if (res != PttStartResult.STARTED) {
                if (res == PttStartResult.BUSY) PttTones.playBusy(this)
                return res
            }
            requestPttAudioFocus()
            val c = LivePttCapture(
                context = this,
                send = { packet -> handler.post { engine.sendVoiceFrame(peerHex, packet) } },
                onMaxDurationReached = { stopPtt() },
            )
            if (!c.start()) {
                abandonPttAudioFocus()
                liveVoice.coordinator.cancelTx(conversation)
                liveVoice.syncUiStates()
                return PttStartResult.MIC_FAILED
            }
            pttCapture = c to conversation
            liveVoice.syncUiStates()
            return PttStartResult.STARTED
        }
    }

    override fun stopPtt(): Boolean {
        val pair: Pair<LivePttCapture, String>
        val valid: Boolean
        synchronized(pttLock) {
            pair = pttCapture ?: return false
            pttCapture = null
            abandonPttAudioFocus()
            valid = liveVoice.coordinator.releaseTx(pair.second)
            liveVoice.syncUiStates()
        }
        Thread {
            val sent = pair.first.finish(valid)
            if (sent) PttTones.playEnd(this)
        }.start()
        return valid
    }

    override fun cancelPtt() {
        val pair: Pair<LivePttCapture, String>
        synchronized(pttLock) {
            pair = pttCapture ?: return
            pttCapture = null
            abandonPttAudioFocus()
            liveVoice.coordinator.cancelTx(pair.second)
            liveVoice.syncUiStates()
        }
        Thread { pair.first.cancel() }.start()
    }

    private fun abortLocalPttOnPreempt(conversation: String) {
        val pair: Pair<LivePttCapture, String>? = synchronized(pttLock) {
            val cur = pttCapture
            if (cur != null && cur.second == conversation) {
                pttCapture = null
                abandonPttAudioFocus()
                cur
            } else null
        }
        pair?.let { (c, _) -> Thread { c.cancel() }.start() }
    }

    private fun requestPttAudioFocus() {
        val am = getSystemService(AudioManager::class.java) ?: return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    cancelPtt()
                }
            }
            .build()
        pttFocusRequest = req
        try { am.requestAudioFocus(req) } catch (e: Exception) { }
    }

    private fun abandonPttAudioFocus() {
        val req = pttFocusRequest ?: return
        pttFocusRequest = null
        val am = getSystemService(AudioManager::class.java) ?: return
        try { am.abandonAudioFocusRequest(req) } catch (e: Exception) { }
    }

    override fun setTor(on: Boolean) {
        tor.setWanted(on)
        handler.post { reevaluateInternetActivation() }
    }

    override fun retryTor() {
        manualInternetDemand = true
        handler.post {
            reevaluateInternetActivation()
            tor.retry()
        }
    }

    override fun setTorProxy(spec: String) {
        val saved = tor.setUpstreamProxy(spec)
        ChatRepository.updateGeo { it.copy(torProxy = saved) }
        if (saved.isNotEmpty()) {
            manualInternetDemand = true
            handler.post { reevaluateInternetActivation() }
        }
    }

    override fun requestInternetActivation() {
        manualInternetDemand = true
        handler.post { reevaluateInternetActivation() }
    }

    override fun setBridge(on: Boolean) {
        handler.post {
            bridge.setEnabled(on)
            reevaluateInternetActivation()
        }
    }

    /** The UI thread asks, the mesh thread answers; never an open-ended wait (see [askMesh]). */
    private fun <T> ask(fallback: T, block: () -> T): T = askMesh({ handler.post(it) }, MESH_ANSWER_MS, fallback, block)

    override fun postToBoard(text: String, urgent: Boolean, days: Int, geohash: String): Boolean =
        ask(false) { engine.postToBoard(text, urgent, days, geohash) }
    override fun deleteBoardPost(idHex: String) { handler.post { engine.deleteBoardPost(idHex) } }

    /** The board as the UI shows it: urgent first, then newest. Runs on the mesh thread. */
    private fun publishBoard() {
        val me = engine.identity.signing.publicKey
        ChatRepository.setBoard(engine.boardPosts().map { p ->
            BoardItem(p.idHex, p.nickname, p.authorKey.toHex(), p.content, p.createdAt, p.expiresAt, p.urgent, p.authorKey.contentEquals(me), p.geohash)
        }.sortedWith(compareByDescending<BoardItem> { it.urgent }.thenByDescending { it.createdAt }))
    }

    override fun ping(peerHex: String, label: String, conversation: String) {
        handler.post {
            engine.ping(peerHex) { r ->
                ChatRepository.addLocal(conversation, when {
                    r == null -> getString(R.string.cmd_ping_none, label)
                    r.hops == null -> getString(R.string.cmd_pong, label, r.rttMs.toInt())
                    r.hops == 1 -> getString(R.string.cmd_pong_direct, label, r.rttMs.toInt())
                    else -> getString(R.string.cmd_pong_hops, label, r.rttMs.toInt(), r.hops)
                })
            }
        }
    }

    override fun estimatePath(peerHex: String): List<String>? = ask(null) {
        val names = engine.peersSnapshot().associate { it.peerIdHex to it.nickname }
        engine.estimatePath(peerHex)?.map { hex -> PeerLabel.mesh(names[hex], hex).toString() }
    }

    override fun createGroup(name: String): String? = ask(null) { groups.create(name) }
    override fun groupInvite(idHex: String, peerHex: String) { handler.post { groups.invite(idHex, peerHex) } }
    override fun groupRemove(idHex: String, fingerprint: String) { handler.post { groups.remove(idHex, fingerprint) } }
    override fun groupLeave(idHex: String) { handler.post { groups.leave(idHex) } }
    override fun sendGroup(idHex: String, text: String) { handler.post { groups.send(idHex, text) } }

    override fun watchNotes(cell: String?) {
        geo.watchNotes(cell?.take(NOTE_PRECISION))
        handler.post { reevaluateInternetActivation() }
    }

    @SuppressLint("MissingPermission")
    override fun refreshLocation() {
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        fun use(loc: Location?) {
            loc ?: return
            ChatRepository.updateGeo { it.copy(locationGeohash = Geohash.encode(loc.latitude, loc.longitude, 8)) }
        }
        try {
            val last = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.PASSIVE_PROVIDER)
                .mapNotNull { p -> try { lm.getLastKnownLocation(p) } catch (e: Exception) { null } }
                .maxByOrNull { it.time }
            use(last)
            val provider = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER).firstOrNull { lm.isProviderEnabled(it) }
            if (provider != null) {
                if (Build.VERSION.SDK_INT >= 30) lm.getCurrentLocation(provider, null, mainExecutor) { use(it) }
                else @Suppress("DEPRECATION") lm.requestSingleUpdate(provider, { use(it) }, mainLooper)
            }
        } catch (e: SecurityException) { }
        handler.post { reevaluateInternetActivation() }
    }

    private fun hasLocationPermission(): Boolean =
        checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun currentNetworkReachable(): Boolean = runCatching {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)

    private fun updateReachability() {
        val reachable = currentNetworkReachable()
        if (reachable == networkReachable) return
        networkReachable = reachable
        handler.post { reevaluateInternetActivation() }
    }

    private fun registerReachabilityWatcher() {
        if (reachabilityRegistered) return
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            cm.registerDefaultNetworkCallback(reachabilityCallback)
            reachabilityRegistered = true
        }
    }

    private fun unregisterReachabilityWatcher() {
        if (!reachabilityRegistered) return
        reachabilityRegistered = false
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            cm.unregisterNetworkCallback(reachabilityCallback)
        }
    }

    /**
     * Lazy internet gate aligned with bitchat `NetworkActivationService`:
     * starts Tor and Nostr relays only when a network path exists AND an internet feature is active.
     */
    private fun reevaluateInternetActivation() {
        if (disabled) return
        val input = NetworkActivationInput(
            networkReachable = networkReachable,
            hasLocationPermission = hasLocationPermission(),
            hasMutualFavorites = Social.state.value.favorites.values.any { it.mine && it.theyFavorited },
            hasJoinedGeoChannels = geo.joinedSnapshot().isNotEmpty(),
            watchingNotes = geo.isWatchingNotes,
            bridgeEnabled = bridge.enabled,
            manualInternetDemand = manualInternetDemand || AppUpdater.autoCheck(this),
        )
        val decision = NetworkActivationPolicy.evaluate(input, tor.wanted)
        val active = decision.activationAllowed
        if (active != lastInternetActive) {
            lastInternetActive = active
            DiagLog.record(
                "Net",
                "activationAllowed=$active torDesired=${decision.torDesired} reachable=${input.networkReachable} " +
                    "loc=${input.hasLocationPermission} fav=${input.hasMutualFavorites} geo=${input.hasJoinedGeoChannels} " +
                    "notes=${input.watchingNotes} bridge=${input.bridgeEnabled} manual=${input.manualInternetDemand}",
            )
        }
        ChatRepository.updateGeo { it.copy(internetActive = active) }
        if (!active) {
            // Disconnect relay sockets BEFORE stopping Tor so nothing can race across the boundary.
            nostr.setActive(false)
            geo.setActive(false)
            bridge.setActive(false)
            directoryUpdater?.setActive(false)
            tor.setAutoStartAllowed(false)
        } else {
            tor.setAutoStartAllowed(true)
            nostr.setActive(true)
            geo.setActive(true)
            bridge.setActive(true)
            directoryUpdater?.setActive(true)
        }
    }

    /**
     * Triple-tap panic wipe (docs/protocol-spec.md §10): new keys and peer ID,
     * no timelines, no channels, no caches. No confirmation by design.
     */
    override fun panic() {
        cancelPtt()
        manualInternetDemand = false
        lastInternetActive = null
        ChatRepository.wipe()
        NotificationPrivacy.reset(this)
        Social.wipe()
        noiseKeys.clear()
        val nm = getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        startInForeground()
        // Stop all internet transports synchronously at the panic boundary (matching bitchat).
        nostr.setActive(false)
        geo.setActive(false)
        bridge.setActive(false)
        directoryUpdater?.setActive(false)
        tor.setAutoStartAllowed(false)
        // Tor's guards, state and circuits were chosen under the old identity; relays would see the new
        // keys arrive over the same circuits. Stop it (relay sockets fail closed meanwhile), wipe its
        // directory, and come back on fresh guards after a pause that does not line up with the wipe.
        tor.wipeAndRestart(Handler(mainLooper), delayMs = 2_000L + (Math.random() * 6_000).toLong())
        handler.post {
            handler.removeCallbacks(saveState)
            saveSchedule.saved()
            bridge.wipe()
            groups.wipe()
            liveVoice.wipe()
            val previousName = engine.identity.nickname
            stateStore.destroy()
            socialStore.delete()
            store.destroy()
            // Whatever else is in there (a write caught half way, a file a later feature added).
            Panic.eraseDirectory(noBackupFilesDir, overwrite = true)
            val locale = resources.configuration.locales.takeIf { !it.isEmpty }?.get(0) ?: java.util.Locale.getDefault()
            val fresh = Identity.generate(RandomNicknames.next(previousName, locale))
            store.save(fresh)
            IdentityStore.markMigrated(this@MeshService)
            engine.resetIdentity(fresh)
            lan.stop()
            lan.start()
            geo.reset(fresh.nostrSeed)
            geoJoinedStore.delete()
            synchronized(geoBookmarks) { geoBookmarks.clear() }
            geoBookmarksStore.delete()
            dailyEncounters.clear()
            nostr.reset(fresh.nostrSeed)
            nostrSeen.clear(); nostrSeenStore.delete()
            cacheDir.listFiles()?.forEach { it.deleteRecursively() }
            reevaluateInternetActivation()
            publishStatus()
        }
    }

    // ------------------------------------------------------------------ notifications

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_STATUS, getString(R.string.channel_status), NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_MESSAGES, getString(R.string.channel_messages), NotificationManager.IMPORTANCE_HIGH))
    }

    private fun openAppIntent() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun startInForeground() {
        val n = builder(CHANNEL_STATUS)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.status_running))
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(NOTIFICATION_ID, n)
    }

    private var notifySeq = 100
    /**
     * A message notification. Unless the user chose to show previews, it names neither the
     * sender nor the place nor the text (§21.3); the lock screen always gets that quiet form.
     */
    private fun notifyPrivate(from: String, text: String, mention: Boolean = false) {
        val quiet = builder(CHANNEL_MESSAGES)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(if (mention) R.string.notify_quiet_mention else R.string.notify_quiet_message))
            .setAutoCancel(true)
            .build()
        val n = if (!NotificationPrivacy.showPreviews(this)) quiet else builder(CHANNEL_MESSAGES)
            .setContentTitle(if (mention) getString(R.string.mention_notify, from) else from)
            .setContentText(text.take(120))
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(quiet)
            .build()
        try { getSystemService(NotificationManager::class.java).notify(notifySeq++, n) } catch (e: SecurityException) { }
    }

    private fun notifyMention(from: String, text: String) = notifyPrivate(from, text, mention = true)

    private fun builder(channel: String): Notification.Builder {
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, channel) else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setSmallIcon(R.drawable.ic_stat_mesh).setContentIntent(openAppIntent())
    }
}

/**
 * Memory-only UTC-day unique peer encounter counter for the empty-nearby radar.
 * Rolls over automatically at UTC midnight and wipes completely on panic.
 */
internal class DailyEncounterCounter {
    private var currentUtcDay: Long = Long.MIN_VALUE
    private val seenPeerHexes = HashSet<String>()

    @Synchronized
    fun record(myPeerHex: String, peerHexes: Iterable<String>, nowMs: Long): Int {
        rollOverIfNeeded(nowMs)
        for (p in peerHexes) {
            if (p.isNotEmpty() && p != myPeerHex) seenPeerHexes.add(p)
        }
        return seenPeerHexes.size
    }

    @Synchronized
    fun currentCount(nowMs: Long): Int {
        rollOverIfNeeded(nowMs)
        return seenPeerHexes.size
    }

    @Synchronized
    fun clear() {
        seenPeerHexes.clear()
        currentUtcDay = Long.MIN_VALUE
    }

    private fun rollOverIfNeeded(nowMs: Long) {
        val day = Math.floorDiv(nowMs, 86_400_000L)
        if (day != currentUtcDay) {
            currentUtcDay = day
            seenPeerHexes.clear()
        }
    }
}
