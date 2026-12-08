package org.openchat.android.mesh

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.ParcelUuid
import android.os.PowerManager
import android.util.Log
import androidx.annotation.RequiresApi
import java.util.UUID

/** Privacy-safe runtime telemetry for BLE troubleshooting (never includes keys, names, or full MACs). */
data class BleDiagnostics(
    val enabled: Boolean,
    val running: Boolean,
    val multiAdvSupported: Boolean,
    val hasAdvertiser: Boolean,
    val hasScanner: Boolean,
    val serverOpen: Boolean,
    val serviceAdded: Boolean,
    val advertisingActive: Boolean,
    val advertiseMode: String,
    val lastAdvertiseError: String,
    val scanning: Boolean,
    val unfilteredScan: Boolean,
    val scanMode: String,
    val lastScanError: String,
    val rawScanPackets: Long,
    val matchedScanPackets: Long,
    val centralLinks: Int,
    val peripheralLinks: Int,
    val connectingCount: Int,
)

/**
 * BLE link layer (docs/protocol-spec.md §1). Every device hosts the mesh GATT
 * service and also scans for and connects to others. Each connection becomes
 * one MeshEngine link. All engine calls happen on [handler]'s thread.
 *
 * Hardened for HarmonyOS / DroiTong Android containers as well as stock Android
 * and iOS interoperability:
 * - Fault-isolated startup: GATT server or advertiser failures never block scanning.
 * - Unfiltered foreground scanning with software 128-bit UUID matching ([BleScanMatcher]),
 *   bypassing Huawei/HarmonyOS/container hardware 128-bit `ScanFilter` bugs; switches back
 *   to hardware-filtered scanning while the screen is off.
 * - Starts advertising after `onServiceAdded` (with safety timeout), progressive fallback
 *   through legacy & API-26 `AdvertisingSet` (legacy PDU for iOS/Android interop), and backoff retry.
 * - Tolerates container `ScanResult.isConnectable == false` false-negatives on verified UUID matches
 *   and `requestMtu` callbacks that never arrive.
 */
@SuppressLint("MissingPermission")
class BleTransport(
    private val context: Context,
    private val handler: Handler,
    private val engine: () -> MeshEngine,
    private val diag: (String) -> Unit = {},
) : LinkWriter {
    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("F47B5E2D-4A9E-4C5A-9B3F-8E1D2C3A4B5C")
        val CHARACTERISTIC_UUID: UUID = UUID.fromString("A1B2C3D4-E5F6-4A5B-8C9D-0E1F2A3B4C5D")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val TAG = "BleTransport"
        private const val MAX_CENTRAL_LINKS = BleConnectionScheduler.MAX_CENTRAL_LINKS
        private const val DEFAULT_WRITE = 20
        /** Chunks a link may hold back; a frame that would not fit is refused whole, never cut (§1). */
        private const val QUEUE_CAP = 2_000
        /** Consecutive write failures after which the link is given up: the stack has stopped taking data. */
        private const val WRITE_FAILURE_LIMIT = 40
        private const val CONNECT_TIMEOUT_MS = BleConnectionScheduler.CONNECT_TIMEOUT_MS
        /** Fallback delay before calling discoverServices() if requestMtu() callback never fires. */
        private const val MTU_FALLBACK_DISCOVER_MS = 1_800L
        /** Fallback delay before starting advertising if onServiceAdded() never fires. */
        private const val SERVICE_ADD_FALLBACK_MS = 800L
        private val ADV_RETRY_DELAYS_MS = longArrayOf(5_000L, 15_000L, 30_000L, 60_000L)
    }

    private val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val adapter get() = manager.adapter

    private var server: BluetoothGattServer? = null
    private var characteristic: BluetoothGattCharacteristic? = null
    private var serviceAdded = false
    @Volatile private var running = false

    /** Outgoing queue per link: Android allows one GATT operation in flight at a time. */
    private class LinkQueue(var maxWrite: Int) {
        val chunks = ArrayDeque<ByteArray>()
        var queuedBytes = 0
        var busy = false
        var failures = 0
    }

    // Central role: we connected to them.
    private val centrals = HashMap<String, BluetoothGatt>()         // address -> gatt
    private val centralChars = HashMap<String, BluetoothGattCharacteristic>()
    // Peripheral role: they connected to us and subscribed.
    private val subscribers = HashMap<String, BluetoothDevice>()
    private val queues = HashMap<String, LinkQueue>()
    private val connecting = HashSet<String>()
    private val discoveryStarted = HashSet<String>()
    private val peripheralMtu = HashMap<String, Int>()
    private val discoveredDevices = LinkedHashMap<String, BluetoothDevice>()
    private val scheduler = BleConnectionScheduler()

    // Advertising state & progressive fallback.
    private var advertisingActive = false
    private var advertisingPending = false
    private var usingAdvertisingSet = false
    private var advertiseAttempt = 0
    private var advertiseFailures = 0
    private var advertiseModeLabel = "idle"
    private var lastAdvertiseError = ""
    private var activeAdvertisingSetCallback: Any? = null
    private val advertiseRetryTick = Runnable {
        if (running && isEnabled && !advertisingActive && !advertisingPending) {
            startAdvertising()
        }
    }

    // Scan duty cycle (aligned with bitchat BLEScanDutyPolicy).
    private var scanning = false
    private var unfilteredScanActive = false
    private var currentScanLowLatency = false
    private var scanFailures = 0
    private var scanStartedAt = 0L
    private var lastScanStartAttemptAt = 0L
    private var lastTrafficAt = 0L
    private var lastScanError = ""
    @Volatile private var rawScanPackets = 0L
    @Volatile private var matchedScanPackets = 0L
    private val loggedMatchedAddrs = HashSet<String>()
    private val scanTick = Runnable { scanCycle() }
    private val drainTick = Runnable { drainCandidates() }

    val isEnabled get() = adapter?.isEnabled == true

    private fun logDiag(msg: String) {
        Log.d(TAG, msg)
        diag(msg)
    }

    private fun maskAddr(address: String?): String {
        if (address.isNullOrEmpty()) return "?"
        return if (address.length > 5) "..${address.takeLast(5)}" else address
    }

    fun diagnostics(): BleDiagnostics {
        val a = adapter
        return BleDiagnostics(
            enabled = isEnabled,
            running = running,
            multiAdvSupported = runCatching { a?.isMultipleAdvertisementSupported == true }.getOrDefault(false),
            hasAdvertiser = runCatching { a?.bluetoothLeAdvertiser != null }.getOrDefault(false),
            hasScanner = runCatching { a?.bluetoothLeScanner != null }.getOrDefault(false),
            serverOpen = server != null,
            serviceAdded = serviceAdded,
            advertisingActive = advertisingActive,
            advertiseMode = advertiseModeLabel,
            lastAdvertiseError = lastAdvertiseError,
            scanning = scanning,
            unfilteredScan = unfilteredScanActive,
            scanMode = when {
                !scanning -> "stopped"
                currentScanLowLatency -> "LOW_LATENCY"
                else -> "BALANCED"
            },
            lastScanError = lastScanError,
            rawScanPackets = rawScanPackets,
            matchedScanPackets = matchedScanPackets,
            centralLinks = centrals.size,
            peripheralLinks = subscribers.size,
            connectingCount = connecting.size,
        )
    }

    fun start() {
        if (running || !isEnabled) return
        running = true
        serviceAdded = false
        advertisingActive = false
        advertisingPending = false
        advertiseAttempt = 0
        advertiseFailures = 0
        lastAdvertiseError = ""
        lastScanError = ""
        loggedMatchedAddrs.clear()
        val a = adapter
        logDiag(
            "start: multiAdv=${runCatching { a?.isMultipleAdvertisementSupported }.getOrNull()} " +
                "adv=${runCatching { a?.bluetoothLeAdvertiser != null }.getOrDefault(false)} " +
                "scanner=${runCatching { a?.bluetoothLeScanner != null }.getOrDefault(false)}",
        )
        // Fault-isolated startup: even if GATT server or advertising fails inside a container
        // (e.g. DroiTong on HarmonyOS), BLE scanning still launches so iOS/Android peers are found.
        openServer()
        handler.removeCallbacks(advertiseRetryTick)
        handler.postDelayed(advertiseRetryTick, SERVICE_ADD_FALLBACK_MS)
        scheduleScan(0)
    }

    /**
     * Nudges BLE discovery and advertising when the app returns to foreground or screen wakes.
     * Switches from screen-off filtered mode to screen-on unfiltered software-matched scanning.
     */
    fun refreshDiscovery() {
        if (!running || !isEnabled) return
        if (server == null) {
            openServer()
        }
        if (!advertisingActive && !advertisingPending) {
            handler.removeCallbacks(advertiseRetryTick)
            handler.post(advertiseRetryTick)
        }
        val wantUnfiltered = shouldUseUnfilteredScan()
        val links = centrals.size + subscribers.size
        val wantLowLatency = wantUnfiltered && links == 0
        if (!scanning || unfilteredScanActive != wantUnfiltered || currentScanLowLatency != wantLowLatency) {
            if (scanning) stopScanning()
            scheduleScan(0)
        }
    }

    fun stop() {
        running = false
        handler.removeCallbacks(scanTick)
        handler.removeCallbacks(drainTick)
        handler.removeCallbacks(advertiseRetryTick)
        stopScanning()
        stopAdvertising()
        centrals.values.forEach { try { it.disconnect(); it.close() } catch (_: Exception) { } }
        centrals.keys.toList().forEach { linkDown(centralLink(it)) }
        centrals.clear(); centralChars.clear(); connecting.clear(); discoveryStarted.clear()
        subscribers.keys.toList().forEach { linkDown(peripheralLink(it)) }
        subscribers.clear()
        queues.clear()
        discoveredDevices.clear()
        scheduler.reset()
        scanStartedAt = 0L
        lastTrafficAt = 0L
        serviceAdded = false
        try { server?.close() } catch (_: Exception) { }
        server = null
        characteristic = null
        logDiag("stopped")
    }

    override fun close(linkId: String) {
        if (!linkId.startsWith("c:")) return
        val address = linkId.substring(2)
        connecting.remove(address)
        discoveryStarted.remove(address)
        centralChars.remove(address)
        val gatt = centrals.remove(address)
        if (gatt != null) {
            try { gatt.disconnect(); gatt.close() } catch (_: Exception) { }
            linkDown(linkId)
            drainCandidates()
        }
    }

    private fun centralLink(address: String) = "c:$address"
    private fun peripheralLink(address: String) = "p:$address"

    // ------------------------------------------------------------- peripheral role

    private fun openServer() {
        try {
            val s = manager.openGattServer(context, serverCallback)
            if (s == null) {
                logDiag("openGattServer returned null (peripheral mode unavailable in this environment)")
                return
            }
            val ch = BluetoothGattCharacteristic(
                CHARACTERISTIC_UUID,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE or BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE,
            )
            ch.addDescriptor(BluetoothGattDescriptor(CCCD_UUID, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
            val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            service.addCharacteristic(ch)
            val queued = s.addService(service)
            server = s
            characteristic = ch
            logDiag("openGattServer ok, addService queued=$queued")
        } catch (e: Exception) {
            logDiag("openGattServer failed: ${e.javaClass.simpleName}: ${e.message}")
            server = null
            characteristic = null
        }
    }

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            handler.post {
                val ok = status == BluetoothGatt.GATT_SUCCESS && service.uuid == SERVICE_UUID
                if (ok) serviceAdded = true
                logDiag("onServiceAdded status=$status ok=$ok")
                if (running && ok && !advertisingActive && !advertisingPending) {
                    handler.removeCallbacks(advertiseRetryTick)
                    startAdvertising()
                }
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            handler.post {
                logDiag("server conn ${maskAddr(device.address)} status=$status state=$newState")
                if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    peripheralMtu.remove(device.address)
                    if (subscribers.remove(device.address) != null) linkDown(peripheralLink(device.address))
                }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            handler.post {
                val link = peripheralLink(device.address)
                peripheralMtu[device.address] = mtu - 3
                queues[link]?.maxWrite = mtu - 3
                if (subscribers.containsKey(device.address)) engine().onLinkMtu(link, mtu - 3)
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            if (responseNeeded) {
                runCatching { server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null) }
            }
            val enable = value != null && value.isNotEmpty() && value[0].toInt() != 0
            handler.post {
                val link = peripheralLink(device.address)
                if (enable && !subscribers.containsKey(device.address)) {
                    subscribers[device.address] = device
                    queues[link] = LinkQueue(peripheralMtu[device.address] ?: DEFAULT_WRITE)
                    logDiag("peripheral link UP ${maskAddr(device.address)} mtu=${queues[link]!!.maxWrite}")
                    engine().onLinkUp(link, queues[link]!!.maxWrite)
                } else if (!enable && subscribers.remove(device.address) != null) {
                    linkDown(link)
                }
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, ch: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            if (responseNeeded) {
                runCatching { server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null) }
            }
            if (value == null || value.isEmpty()) return
            handler.post {
                val link = peripheralLink(device.address)
                if (!queues.containsKey(link)) {
                    // A central may write before subscribing; treat it as a link anyway.
                    queues[link] = LinkQueue(peripheralMtu[device.address] ?: DEFAULT_WRITE)
                    subscribers[device.address] = device
                    logDiag("peripheral link UP (write-first) ${maskAddr(device.address)}")
                    engine().onLinkUp(link, queues[link]!!.maxWrite)
                }
                lastTrafficAt = System.currentTimeMillis()
                engine().onBytes(link, value)
            }
        }

        /** A central finishing a prepared (long) write expects an answer, or it stalls the link. */
        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            runCatching { server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null) }
        }

        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, ch: BluetoothGattCharacteristic) {
            runCatching { server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, ByteArray(0)) }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            handler.post { queues[peripheralLink(device.address)]?.let { it.busy = false; pump(peripheralLink(device.address)) } }
        }
    }

    private fun startAdvertising() {
        if (!running || !isEnabled) return
        val advertiser = try {
            adapter?.bluetoothLeAdvertiser
        } catch (e: Exception) {
            lastAdvertiseError = "${e.javaClass.simpleName}: ${e.message}"
            logDiag("bluetoothLeAdvertiser failed: $lastAdvertiseError")
            null
        }
        if (advertiser == null) {
            advertisingActive = false
            advertisingPending = false
            advertiseModeLabel = "unavailable"
            if (lastAdvertiseError.isEmpty()) lastAdvertiseError = "bluetoothLeAdvertiser == null"
            logDiag("advertise unavailable: $lastAdvertiseError")
            scheduleAdvertiseRetry()
            return
        }

        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .setIncludeDeviceName(false)
            .build()

        // Tier 2 fallback on API 26+: AdvertisingSet in legacy BLE 4.2 mode (100% iOS/Android compatible)
        if (Build.VERSION.SDK_INT >= 26 && advertiseAttempt >= 2) {
            startAdvertisingSetApi26(advertiser, data)
            return
        }

        val lowLatency = advertiseAttempt == 0
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(if (lowLatency) AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY else AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(if (lowLatency) AdvertiseSettings.ADVERTISE_TX_POWER_HIGH else AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(0)
            .build()

        advertiseModeLabel = if (lowLatency) "legacy-LOW_LATENCY" else "legacy-BALANCED"
        advertisingPending = true
        usingAdvertisingSet = false
        try {
            advertiser.startAdvertising(settings, data, advertiseCallback)
        } catch (e: Exception) {
            advertisingPending = false
            advertisingActive = false
            lastAdvertiseError = "${e.javaClass.simpleName}: ${e.message}"
            logDiag("startAdvertising($advertiseModeLabel) threw: $lastAdvertiseError")
            advanceAdvertiseFallback()
        }
    }

    @RequiresApi(26)
    private fun startAdvertisingSetApi26(advertiser: android.bluetooth.le.BluetoothLeAdvertiser, data: AdvertiseData) {
        val params = AdvertisingSetParameters.Builder()
            .setLegacyMode(true)
            .setConnectable(true)
            .setScannable(true)
            .setInterval(AdvertisingSetParameters.INTERVAL_MEDIUM)
            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_MEDIUM)
            .build()
        val cb = object : AdvertisingSetCallback() {
            override fun onAdvertisingSetStarted(advertisingSet: AdvertisingSet?, txPower: Int, status: Int) {
                handler.post {
                    advertisingPending = false
                    if (status == ADVERTISE_SUCCESS) {
                        advertisingActive = true
                        usingAdvertisingSet = true
                        advertiseFailures = 0
                        lastAdvertiseError = ""
                        logDiag("advertiseSet started ok txPower=$txPower")
                    } else {
                        advertisingActive = false
                        usingAdvertisingSet = false
                        lastAdvertiseError = "setStatus=$status"
                        logDiag("advertiseSet failed status=$status")
                        advanceAdvertiseFallback()
                    }
                }
            }
        }
        activeAdvertisingSetCallback = cb
        advertiseModeLabel = "advSet-legacy"
        advertisingPending = true
        try {
            advertiser.startAdvertisingSet(params, data, null, null, null, cb)
        } catch (e: Exception) {
            advertisingPending = false
            advertisingActive = false
            lastAdvertiseError = "${e.javaClass.simpleName}: ${e.message}"
            logDiag("startAdvertisingSet threw: $lastAdvertiseError")
            advanceAdvertiseFallback()
        }
    }

    private fun stopAdvertising() {
        advertisingActive = false
        advertisingPending = false
        advertiseModeLabel = "stopped"
        try {
            val adv = adapter?.bluetoothLeAdvertiser
            if (usingAdvertisingSet && Build.VERSION.SDK_INT >= 26) {
                (activeAdvertisingSetCallback as? AdvertisingSetCallback)?.let { adv?.stopAdvertisingSet(it) }
            }
            adv?.stopAdvertising(advertiseCallback)
        } catch (_: Exception) { }
        usingAdvertisingSet = false
        activeAdvertisingSetCallback = null
    }

    private fun advanceAdvertiseFallback() {
        advertiseAttempt = (advertiseAttempt + 1) % if (Build.VERSION.SDK_INT >= 26) 3 else 2
        advertiseFailures++
        scheduleAdvertiseRetry()
    }

    private fun scheduleAdvertiseRetry() {
        if (!running) return
        val delay = ADV_RETRY_DELAYS_MS[minOf(advertiseFailures, ADV_RETRY_DELAYS_MS.lastIndex)]
        handler.removeCallbacks(advertiseRetryTick)
        handler.postDelayed(advertiseRetryTick, delay)
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            handler.post {
                advertisingPending = false
                advertisingActive = true
                advertiseFailures = 0
                lastAdvertiseError = ""
                logDiag("advertise started ok ($advertiseModeLabel mode=${settingsInEffect.mode} tx=${settingsInEffect.txPowerLevel})")
            }
        }

        override fun onStartFailure(errorCode: Int) {
            handler.post {
                advertisingPending = false
                advertisingActive = false
                lastAdvertiseError = "code=$errorCode"
                Log.w(TAG, "advertise failed $errorCode ($advertiseModeLabel)")
                diag("advertise failed code=$errorCode ($advertiseModeLabel)")
                if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) {
                    advertisingActive = true
                    return@post
                }
                advanceAdvertiseFallback()
            }
        }
    }

    // ------------------------------------------------------------- central role

    private fun shouldUseUnfilteredScan(): Boolean = powerManager?.isInteractive != false

    private fun scheduleScan(delayMs: Long) {
        handler.removeCallbacks(scanTick)
        handler.postDelayed(scanTick, delayMs.coerceAtLeast(0L))
    }

    private fun scheduleDrain(delayMs: Long) {
        handler.removeCallbacks(drainTick)
        handler.postDelayed(drainTick, delayMs.coerceAtLeast(0L))
    }

    /**
     * One step of the scan cycle (aligned with bitchat `BLEScanDutyPolicy`):
     * - Continuous while sparse (0–2 links) or during recent mesh traffic, refreshing every 20 min
     *   to avoid Android's 30-minute continuous-scan downgrade.
     * - Duty-cycled (5 s on / 10 s off, or 3 s / 15 s when dense; tighter under system power-save).
     * - Enforces minimum spacing between scan starts to stay well within Android's 5 starts / 30 s cap.
     */
    private fun scanCycle() {
        if (!running) return
        val now = System.currentTimeMillis()
        val links = centrals.size + subscribers.size
        scheduler.prune(now)
        scheduler.updateRssiThreshold(links, centrals.size + connecting.size, now)
        val hasRecentTraffic = lastTrafficAt != 0L && now - lastTrafficAt <= ScanDutyCycle.RECENT_TRAFFIC_WINDOW_MS
        val lowPower = powerManager?.isPowerSaveMode == true

        if (!ScanDutyCycle.wanted(centrals.size, connecting.size, MAX_CENTRAL_LINKS)) {
            stopScanning()
            scheduleScan(ScanDutyCycle.offMs(links))
            return
        }

        val wantUnfiltered = shouldUseUnfilteredScan()
        val wantLowLatency = wantUnfiltered && links == 0 && !lowPower

        when (val plan = ScanDutyCycle.plan(links, hasRecentTraffic, lowPower)) {
            is ScanDutyCycle.ScanPlan.Continuous -> {
                if (scanning) {
                    val modeChanged = unfilteredScanActive != wantUnfiltered || currentScanLowLatency != wantLowLatency
                    if (modeChanged || now - scanStartedAt >= ScanDutyCycle.CONTINUOUS_REFRESH_MS) {
                        stopScanning()
                        startScanWithRateLimit(now, ScanDutyCycle.CONTINUOUS_RECHECK_MS)
                    } else {
                        scheduleScan(ScanDutyCycle.CONTINUOUS_RECHECK_MS)
                    }
                } else {
                    startScanWithRateLimit(now, ScanDutyCycle.CONTINUOUS_RECHECK_MS)
                }
            }
            is ScanDutyCycle.ScanPlan.DutyCycle -> {
                if (scanning) {
                    stopScanning()
                    scheduleScan(plan.offMs)
                } else {
                    startScanWithRateLimit(now, plan.onMs)
                }
            }
        }
    }

    private fun startScanWithRateLimit(now: Long, nextDelayMs: Long) {
        val elapsed = now - lastScanStartAttemptAt
        if (lastScanStartAttemptAt != 0L && elapsed < ScanDutyCycle.MIN_SCAN_START_SPACING_MS) {
            scheduleScan(ScanDutyCycle.MIN_SCAN_START_SPACING_MS - elapsed)
            return
        }
        if (startScanning()) scheduleScan(nextDelayMs)
        else scheduleScan(ScanDutyCycle.retryMs(++scanFailures))
    }

    private fun startScanning(): Boolean {
        val scanner = try {
            adapter?.bluetoothLeScanner
        } catch (e: Exception) {
            lastScanError = "${e.javaClass.simpleName}: ${e.message}"
            logDiag("bluetoothLeScanner failed: $lastScanError")
            null
        }
        if (scanner == null) {
            if (lastScanError.isEmpty()) lastScanError = "bluetoothLeScanner == null"
            logDiag("scan unavailable: $lastScanError")
            return false
        }

        val links = centrals.size + subscribers.size
        val lowPower = powerManager?.isPowerSaveMode == true
        val wantUnfiltered = shouldUseUnfilteredScan()
        val lowLatency = wantUnfiltered && links == 0 && !lowPower

        val settingsBuilder = ScanSettings.Builder()
            .setScanMode(if (lowLatency) ScanSettings.SCAN_MODE_LOW_LATENCY else ScanSettings.SCAN_MODE_BALANCED)
        if (Build.VERSION.SDK_INT >= 23) {
            settingsBuilder
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
        }
        val settings = settingsBuilder.build()
        val hwFilter = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build())
        lastScanStartAttemptAt = System.currentTimeMillis()

        if (wantUnfiltered) {
            val startedUnfiltered = try {
                scanner.startScan(null, settings, scanCallback)
                true
            } catch (_: Exception) {
                try {
                    scanner.startScan(emptyList(), settings, scanCallback)
                    true
                } catch (e: Exception) {
                    logDiag("unfiltered scan failed, falling back to hw filter: ${e.javaClass.simpleName}: ${e.message}")
                    false
                }
            }
            if (startedUnfiltered) {
                scanning = true
                unfilteredScanActive = true
                currentScanLowLatency = lowLatency
                scanStartedAt = lastScanStartAttemptAt
                lastScanError = ""
                logDiag("scan started unfiltered=${true} mode=${if (lowLatency) "LOW_LATENCY" else "BALANCED"}")
                return true
            }
        }

        return try {
            scanner.startScan(hwFilter, settings, scanCallback)
            scanning = true
            unfilteredScanActive = false
            currentScanLowLatency = lowLatency
            scanStartedAt = lastScanStartAttemptAt
            lastScanError = ""
            logDiag("scan started unfiltered=false (hw filter) mode=${if (lowLatency) "LOW_LATENCY" else "BALANCED"}")
            true
        } catch (e: Exception) {
            lastScanError = "${e.javaClass.simpleName}: ${e.message}"
            Log.w(TAG, "scan start failed: $e")
            diag("scan start failed: $lastScanError")
            false
        }
    }

    private fun stopScanning() {
        if (!scanning) return
        scanning = false
        try { adapter?.bluetoothLeScanner?.stopScan(scanCallback) } catch (_: Exception) { }
    }

    private fun handleScanResult(result: ScanResult) {
        rawScanPackets++
        val record = result.scanRecord
        val uuids = record?.serviceUuids?.map { it.uuid }
        val raw = record?.bytes
        if (unfilteredScanActive && !BleScanMatcher.matches(uuids, raw, SERVICE_UUID)) {
            return
        }
        matchedScanPackets++
        val rawConnectable = Build.VERSION.SDK_INT < 26 || result.isConnectable
        val addr = result.device.address
        if (loggedMatchedAddrs.add(addr)) {
            if (loggedMatchedAddrs.size > 64) loggedMatchedAddrs.clear()
            logDiag("matched peer ${maskAddr(addr)} rssi=${result.rssi} rawConnectable=$rawConnectable")
        }
        // Verified SERVICE_UUID adverts are always connectable OpenChat/bitchat nodes; do not let
        // virtualized container bridges that leave `isConnectable=false` drop valid peers.
        maybeConnect(result.device, result.rssi, isConnectable = true)
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handler.post { scanFailures = 0; handleScanResult(result) }
        }
        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            handler.post {
                scanFailures = 0
                results.forEach { handleScanResult(it) }
            }
        }
        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "scan failed $errorCode")
            diag("scan failed code=$errorCode")
            lastScanError = "code=$errorCode"
            if (errorCode == SCAN_FAILED_ALREADY_STARTED) return // the stack is scanning for us after all
            // The start did not take (registration failed, too many starts, hardware busy): try again later.
            handler.post { scanning = false; if (running) scheduleScan(ScanDutyCycle.retryMs(++scanFailures)) }
        }
    }

    private fun rememberDevice(device: BluetoothDevice) {
        discoveredDevices[device.address] = device
        while (discoveredDevices.size > BleConnectionScheduler.CANDIDATE_CAP * 2) {
            discoveredDevices.remove(discoveredDevices.keys.first())
        }
    }

    private fun maybeConnect(device: BluetoothDevice, rssi: Int, isConnectable: Boolean) {
        if (!running) return
        val address = device.address
        if (subscribers.containsKey(address)) return
        val now = System.currentTimeMillis()
        val totalLinks = centrals.size + subscribers.size
        val candidate = BleConnectionScheduler.Candidate(address, rssi, isConnectable, now)
        when (val decision = scheduler.onDiscovery(
            candidate = candidate,
            totalLinks = totalLinks,
            centralLinksOrConnecting = centrals.size + connecting.size,
            isConnected = centrals.containsKey(address),
            isConnecting = connecting.contains(address),
            nowMs = now,
        )) {
            is BleConnectionScheduler.DiscoveryDecision.Ignore -> Unit
            is BleConnectionScheduler.DiscoveryDecision.Queued -> rememberDevice(device)
            is BleConnectionScheduler.DiscoveryDecision.ScheduleRetry -> {
                rememberDevice(device)
                scheduleDrain(decision.delayMs)
            }
            is BleConnectionScheduler.DiscoveryDecision.ConnectNow -> {
                rememberDevice(device)
                connectDevice(device, now)
            }
        }
    }

    private fun drainCandidates() {
        if (!running) return
        val now = System.currentTimeMillis()
        val totalLinks = centrals.size + subscribers.size
        scheduler.updateRssiThreshold(totalLinks, centrals.size + connecting.size, now)
        when (val next = scheduler.nextCandidate(
            centralLinksOrConnecting = centrals.size + connecting.size,
            isAlreadyActive = { addr -> centrals.containsKey(addr) || connecting.contains(addr) || subscribers.containsKey(addr) },
            nowMs = now,
        )) {
            is BleConnectionScheduler.QueueDecision.None -> Unit
            is BleConnectionScheduler.QueueDecision.RetryAfter -> scheduleDrain(next.delayMs)
            is BleConnectionScheduler.QueueDecision.Connect -> {
                val device = discoveredDevices[next.candidate.address]
                if (device != null) {
                    connectDevice(device, now)
                    if (scheduler.candidateCount > 0 && centrals.size + connecting.size < MAX_CENTRAL_LINKS) {
                        scheduleDrain(BleConnectionScheduler.CONNECT_RATE_LIMIT_MS + 50L)
                    }
                } else if (scheduler.candidateCount > 0) {
                    scheduleDrain(50L)
                }
            }
        }
    }

    private fun connectDevice(device: BluetoothDevice, now: Long) {
        val address = device.address
        if (centrals.containsKey(address) || connecting.contains(address) || subscribers.containsKey(address)) return
        if (centrals.size + connecting.size >= MAX_CENTRAL_LINKS) return
        scheduler.recordConnectionAttempt(address, now)
        connecting.add(address)
        discoveryStarted.remove(address)
        logDiag("connectGatt -> ${maskAddr(address)}")
        val gatt = try {
            if (Build.VERSION.SDK_INT >= 23) device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            else device.connectGatt(context, false, gattCallback)
        } catch (e: Exception) {
            logDiag("connectGatt threw ${maskAddr(address)}: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
        if (gatt == null) {
            connecting.remove(address)
            scheduler.recordConnectionFailure(address)
            scheduleDrain(BleConnectionScheduler.CONNECT_RATE_LIMIT_MS)
            return
        }
        handler.postDelayed({
            // Still not ready (MTU, discovery or the CCCD write never answered): forget every trace of
            // the attempt, record timeout backoff, and try the next candidate.
            if (connecting.remove(address)) {
                discoveryStarted.remove(address)
                logDiag("connect timeout ${maskAddr(address)}")
                scheduler.recordConnectionTimeout(address, System.currentTimeMillis())
                centrals.remove(address); centralChars.remove(address); queues.remove(centralLink(address))
                try { gatt.disconnect(); gatt.close() } catch (_: Exception) { }
                drainCandidates()
            }
        }, CONNECT_TIMEOUT_MS)
    }

    private fun beginServiceDiscovery(gatt: BluetoothGatt) {
        val address = gatt.device.address
        if (!discoveryStarted.add(address)) return
        if (!gatt.discoverServices()) {
            logDiag("discoverServices returned false ${maskAddr(address)}")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            val address = gatt.device.address
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                handler.post {
                    logDiag("central connected ${maskAddr(address)}")
                    centrals[address] = gatt
                    val mtuRequested = runCatching { gatt.requestMtu(517) }.getOrDefault(false)
                    if (!mtuRequested) {
                        beginServiceDiscovery(gatt)
                    } else {
                        // Guard against Huawei / container stacks that return true from requestMtu()
                        // but never deliver onMtuChanged().
                        handler.postDelayed({
                            if (connecting.contains(address) && !discoveryStarted.contains(address) && centrals[address] === gatt) {
                                logDiag("mtu callback timeout ${maskAddr(address)}, falling back to discoverServices")
                                beginServiceDiscovery(gatt)
                            }
                        }, MTU_FALLBACK_DISCOVER_MS)
                    }
                }
            } else {
                handler.post {
                    val now = System.currentTimeMillis()
                    val wasConnecting = connecting.remove(address)
                    discoveryStarted.remove(address)
                    centralChars.remove(address)
                    val wasConnected = centrals.remove(address) != null
                    logDiag("central disconnected ${maskAddr(address)} status=$status state=$newState wasConn=$wasConnected")
                    if (wasConnected) {
                        if (wasConnecting) scheduler.recordConnectionFailure(address)
                        else scheduler.recordDisconnect(address, now)
                        linkDown(centralLink(address))
                    } else if (wasConnecting) {
                        scheduler.recordConnectionFailure(address)
                    }
                    drainCandidates()
                    val links = centrals.size + subscribers.size
                    if (running && !scanning && links <= ScanDutyCycle.SPARSE_CONTINUOUS_MAX_LINKS) {
                        scheduleScan(100L)
                    }
                }
                try { gatt.close() } catch (_: Exception) { }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            handler.post {
                val effective = if (status == BluetoothGatt.GATT_SUCCESS && mtu > 23) mtu - 3 else DEFAULT_WRITE
                queues.getOrPut(centralLink(gatt.device.address)) { LinkQueue(DEFAULT_WRITE) }.maxWrite = effective
                logDiag("central mtu ${maskAddr(gatt.device.address)} mtu=$mtu status=$status")
                beginServiceDiscovery(gatt)
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            handler.post {
                val address = gatt.device.address
                val ch = gatt.getService(SERVICE_UUID)?.getCharacteristic(CHARACTERISTIC_UUID)
                if (status != BluetoothGatt.GATT_SUCCESS || ch == null) {
                    logDiag("servicesDiscovered ${maskAddr(address)} status=$status found=${ch != null} total=${gatt.services.size}")
                    try { gatt.disconnect() } catch (_: Exception) { }
                    return@post
                }
                centralChars[address] = ch
                gatt.setCharacteristicNotification(ch, true)
                val cccd = ch.getDescriptor(CCCD_UUID)
                if (cccd != null) {
                    val wrote = if (Build.VERSION.SDK_INT >= 33) {
                        gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == android.bluetooth.BluetoothStatusCodes.SUCCESS
                    } else @Suppress("DEPRECATION") run {
                        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        gatt.writeDescriptor(cccd)
                    }
                    if (!wrote) {
                        logDiag("writeDescriptor returned false ${maskAddr(address)}, bringing link up anyway")
                        centralReady(gatt, ch)
                    }
                } else {
                    centralReady(gatt, ch)
                }
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            val ch = descriptor.characteristic
            handler.post {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    logDiag("onDescriptorWrite ${maskAddr(gatt.device.address)} status=$status")
                }
                centralReady(gatt, ch)
            }
        }

        @Deprecated("API < 33")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION") val value = ch.value ?: return
            val copy = value.copyOf()
            handler.post { lastTrafficAt = System.currentTimeMillis(); engine().onBytes(centralLink(gatt.device.address), copy) }
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            handler.post { lastTrafficAt = System.currentTimeMillis(); engine().onBytes(centralLink(gatt.device.address), value) }
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            val link = centralLink(gatt.device.address)
            handler.post { queues[link]?.let { it.busy = false; pump(link) } }
        }
    }

    private fun centralReady(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic) {
        val address = gatt.device.address
        if (!connecting.remove(address)) return
        discoveryStarted.remove(address)
        scheduler.recordConnectionSuccess(address)
        centralChars[address] = ch
        val link = centralLink(address)
        val q = queues.getOrPut(link) { LinkQueue(DEFAULT_WRITE) }
        logDiag("central link UP ${maskAddr(address)} mtu=${q.maxWrite}")
        engine().onLinkUp(link, q.maxWrite)
        drainCandidates()
    }

    private fun linkDown(link: String) {
        queues.remove(link)
        engine().onLinkDown(link)
    }

    // ------------------------------------------------------------- writing

    /** Called by MeshEngine on the handler thread. Frames larger than the link limit go out in pieces. */
    override fun write(linkId: String, bytes: ByteArray) {
        val q = queues[linkId] ?: return
        lastTrafficAt = System.currentTimeMillis()
        val step = maxOf(DEFAULT_WRITE, q.maxWrite)
        val pieces = (bytes.size + step - 1) / step
        // Dropping chunks from a full queue would cut a frame in half and leave the far end's framer
        // hunting for the next header inside our tail. A frame goes out whole or not at all.
        if (q.chunks.size + pieces > QUEUE_CAP) { Log.w(TAG, "queue full on $linkId, frame of ${bytes.size} bytes dropped"); return }
        var i = 0
        while (i < bytes.size) {
            q.chunks.addLast(bytes.copyOfRange(i, minOf(i + step, bytes.size)))
            i += step
        }
        q.queuedBytes += bytes.size
        pump(linkId)
    }

    /** Bytes still waiting on a link, so the engine can pace fragments to what the radio takes. */
    override fun pending(linkId: String): Int = queues[linkId]?.queuedBytes ?: 0

    private fun pump(linkId: String) {
        val q = queues[linkId] ?: return
        if (q.busy) return
        val chunk = q.chunks.removeFirstOrNull() ?: return
        val address = linkId.substring(2)
        val ok = if (linkId.startsWith("c:")) {
            val gatt = centrals[address]; val ch = centralChars[address]
            if (gatt == null || ch == null) false
            else {
                val writeType = if (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    gatt.writeCharacteristic(ch, chunk, writeType) == android.bluetooth.BluetoothStatusCodes.SUCCESS
                } else @Suppress("DEPRECATION") run {
                    ch.writeType = writeType
                    ch.value = chunk
                    gatt.writeCharacteristic(ch)
                }
            }
        } else {
            val device = subscribers[address]; val ch = characteristic; val s = server
            if (device == null || ch == null || s == null) false
            else if (Build.VERSION.SDK_INT >= 33) {
                s.notifyCharacteristicChanged(device, ch, false, chunk) == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else @Suppress("DEPRECATION") run {
                ch.value = chunk
                s.notifyCharacteristicChanged(device, ch, false)
            }
        }
        if (ok) {
            q.busy = true
            q.failures = 0
            q.queuedBytes -= chunk.size
            // Safety net in case the stack never reports completion.
            handler.postDelayed({ if (q.busy) { q.busy = false; pump(linkId) } }, 300)
        } else {
            q.chunks.addFirst(chunk)
            if (++q.failures >= WRITE_FAILURE_LIMIT) {
                // The stack refuses everything: the connection is gone in all but name. Drop the link
                // rather than retry every 50 ms until the phone dies.
                Log.w(TAG, "link $linkId stopped taking writes, dropping it")
                diag("link $linkId write failures hit cap, dropping")
                q.chunks.clear(); q.queuedBytes = 0
                if (linkId.startsWith("c:")) {
                    centralChars.remove(address)
                    centrals.remove(address)?.let { g -> try { g.disconnect(); g.close() } catch (_: Exception) { } }
                } else subscribers.remove(address)
                linkDown(linkId)
                return
            }
            handler.postDelayed({ pump(linkId) }, 50)
        }
    }
}
