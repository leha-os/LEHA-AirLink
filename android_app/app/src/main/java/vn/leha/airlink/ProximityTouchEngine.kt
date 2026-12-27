package vn.leha.airlink

import android.app.Activity
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt

enum class TouchBeamPhase {
    IDLE,
    READY,           // User opened Touch Beam or peer approached; pick files / pick peer (stays open!)
    WAITING_ACCEPT,  // Sender sent /api/touch/offer; pulsing aura waiting for receiver to tap Accept
    INCOMING_OFFER,  // Receiver received offer; shows Accept & Decline buttons (stays open 60s!)
    TRANSFERRING,    // Both phones accepted -> shockwave burst + live transfer progress bar
    COMPLETED,       // Emerald completion burst + Done button
    DECLINED         // Receiver declined or timed out
}

data class TouchBeamUiState(
    val phase: TouchBeamPhase = TouchBeamPhase.IDLE,
    val intensity: Float = 0f,
    val sessionId: String = "",
    val peer: MeshDeviceItem? = null,
    val incoming: Boolean = false,
    val fileNames: List<String> = emptyList(),
    val fileCount: Int = 0,
    val totalBytes: Long = 0L,
    val progress: Int = 0,
    val completedCount: Int = 0,
    val speedMbps: Double = 0.0,
    val statusText: String = "",
    val pulseToken: Long = 0L
)

/**
 * Full end-to-end iPhone NameDrop / AirDrop-style Head-to-Head Touch Beam engine.
 * - Detects nearby devices via BLE RSSI (with embedded IPv4), NFC ReaderMode, mDNS/NSD, and top-bezel proximity+bump.
 * - Executes a REAL two-way session protocol:
 *   Sender -> POST /api/touch/offer -> Receiver shows Accept / Decline ->
 *   Receiver taps Accept -> BOTH phones fire shockwave burst + stream files directly over TCP 53413 with live sync progress!
 */
class ProximityTouchEngine(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val peersProvider: () -> List<MeshDeviceItem>,
    private val stagedUrisProvider: () -> List<Uri> = { emptyList() }
) : SensorEventListener {

    private val _state = MutableStateFlow(TouchBeamUiState())
    val state: StateFlow<TouchBeamUiState> = _state.asStateFlow()

    private val sensorManager = activity.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val proximitySensor = sensorManager?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
    private val accelSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val nfcAdapter: NfcAdapter? = runCatching { NfcAdapter.getDefaultAdapter(activity) }.getOrNull()

    private var nearTopBezel = false
    private var lastTriggerAtMs = 0L
    private var bleMonitorJob: Job? = null
    private var incomingMonitorJob: Job? = null
    private var activeTransferJob: Job? = null
    private var gravityMag = 9.81f
    private var active = false

    fun start() {
        if (active) return
        active = true

        proximitySensor?.let {
            sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        accelSensor?.let {
            sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        enableNfcReader()

        // 1. Monitor BLE close-range RSSI ticks (-48 dBm or closer)
        bleMonitorJob = scope.launch {
            NearbyRadarManager.closestBlePing.collect { ping ->
                if (!active || ping == null) return@collect
                if (System.currentTimeMillis() - ping.timestampMs > 3500L) return@collect
                val candidate = resolveClosestAndroidPeer(ping.name) ?: return@collect
                if (ping.rssi >= -48 && _state.value.phase == TouchBeamPhase.IDLE) {
                    if (nearTopBezel) {
                        onPhysicalHeadTouch(candidate)
                    } else {
                        // Gentle proximity approach glow while devices are very close
                        _state.value = TouchBeamUiState(
                            phase = TouchBeamPhase.READY,
                            intensity = ((ping.rssi + 62).coerceIn(0, 22) / 22f).coerceIn(0.4f, 0.85f),
                            peer = candidate,
                            statusText = "Nearby: ${candidate.name} (${ping.rssi}dBm) — Touch tops or pick files to beam",
                            pulseToken = System.currentTimeMillis()
                        )
                    }
                }
            }
        }

        // 2. Listen for incoming Touch Beam offers & live progress updates from sender
        incomingMonitorJob = scope.launch {
            PhoneFileServer.incomingTouchOffer.collect { offer ->
                if (!active) return@collect
                if (offer == null) {
                    if (_state.value.incoming && _state.value.phase == TouchBeamPhase.INCOMING_OFFER) {
                        _state.value = TouchBeamUiState(phase = TouchBeamPhase.IDLE)
                    }
                    return@collect
                }
                val peer = MeshDeviceItem(
                    deviceId = offer.senderId.ifBlank { "peer-${offer.senderIp}" },
                    name = offer.senderName,
                    deviceType = if (offer.senderName.lowercase().contains("tab")) "tablet" else "phone",
                    ip = offer.senderIp,
                    agentPort = offer.senderPort,
                    mac = "",
                    online = true,
                    isSelf = false,
                    remoteScreenActive = false
                )
                when (offer.status) {
                    "pending" -> {
                        if (_state.value.sessionId != offer.sessionId) {
                            vibrateRisingWave()
                        }
                        _state.value = TouchBeamUiState(
                            phase = TouchBeamPhase.INCOMING_OFFER,
                            intensity = 0.92f,
                            sessionId = offer.sessionId,
                            peer = peer,
                            incoming = true,
                            fileNames = offer.fileNames,
                            fileCount = offer.fileCount,
                            totalBytes = offer.totalBytes,
                            statusText = "${offer.senderName} wants to beam ${offer.fileCount} file(s)",
                            pulseToken = offer.createdAtMs
                        )
                    }
                    "accepted", "transferring" -> {
                        _state.value = TouchBeamUiState(
                            phase = TouchBeamPhase.TRANSFERRING,
                            intensity = 1f,
                            sessionId = offer.sessionId,
                            peer = peer,
                            incoming = true,
                            fileNames = offer.fileNames,
                            fileCount = offer.fileCount,
                            totalBytes = offer.totalBytes,
                            progress = offer.progress,
                            completedCount = offer.completedCount,
                            speedMbps = offer.speedMbps,
                            statusText = if (offer.currentFile.isNotBlank()) "Receiving: ${offer.currentFile}" else "Receiving from ${offer.senderName}...",
                            pulseToken = if (_state.value.phase != TouchBeamPhase.TRANSFERRING) System.currentTimeMillis() else _state.value.pulseToken
                        )
                    }
                    "completed" -> {
                        if (_state.value.phase != TouchBeamPhase.COMPLETED) {
                            vibrateSuccessBurst()
                        }
                        _state.value = TouchBeamUiState(
                            phase = TouchBeamPhase.COMPLETED,
                            intensity = 1f,
                            sessionId = offer.sessionId,
                            peer = peer,
                            incoming = true,
                            fileNames = offer.fileNames,
                            fileCount = offer.fileCount,
                            totalBytes = offer.totalBytes,
                            progress = 100,
                            completedCount = offer.fileCount,
                            statusText = "Saved ${offer.fileCount} file(s) from ${offer.senderName} to Gallery & Downloads!",
                            pulseToken = System.currentTimeMillis()
                        )
                    }
                }
            }
        }
    }

    fun stop() {
        active = false
        bleMonitorJob?.cancel()
        incomingMonitorJob?.cancel()
        activeTransferJob?.cancel()
        sensorManager?.unregisterListener(this)
        runCatching { nfcAdapter?.disableReaderMode(activity) }
    }

    fun dismiss() {
        activeTransferJob?.cancel()
        if (_state.value.incoming && _state.value.sessionId.isNotBlank()) {
            PhoneFileServer.setTouchOfferDecision(_state.value.sessionId, accepted = false)
            PhoneFileServer.clearIncomingTouchOffer()
        }
        _state.value = TouchBeamUiState(phase = TouchBeamPhase.IDLE)
    }

    /** Receiver taps Accept on the glowing top-edge plasma overlay! */
    fun acceptIncomingOffer() {
        val cur = _state.value
        if (!cur.incoming || cur.sessionId.isBlank()) return
        vibrateSuccessBurst()
        PhoneFileServer.setTouchOfferDecision(cur.sessionId, accepted = true)
        _state.value = cur.copy(
            phase = TouchBeamPhase.TRANSFERRING,
            intensity = 1f,
            statusText = "Accepted! Receiving from ${cur.peer?.name ?: "sender"}...",
            pulseToken = System.currentTimeMillis()
        )
    }

    /** Receiver taps Decline on the glowing top-edge plasma overlay. */
    fun declineIncomingOffer() {
        val cur = _state.value
        if (cur.sessionId.isNotBlank()) {
            PhoneFileServer.setTouchOfferDecision(cur.sessionId, accepted = false)
        }
        PhoneFileServer.clearIncomingTouchOffer()
        _state.value = TouchBeamUiState(phase = TouchBeamPhase.IDLE)
    }

    /** User taps the Touch Beam button manually -> stays open cleanly, auto-scans if no peer yet! */
    fun openTouchBeamPanel(targetPeer: MeshDeviceItem? = null) {
        vibrateRisingWave()
        val peer = targetPeer ?: resolveClosestAndroidPeer("")
        val staged = stagedUrisProvider()
        if (peer != null && staged.isNotEmpty()) {
            sendOfferAndBeam(peer, staged)
            return
        }
        _state.value = TouchBeamUiState(
            phase = TouchBeamPhase.READY,
            intensity = 0.78f,
            peer = peer,
            incoming = false,
            statusText = if (peer != null) {
                "Ready to beam to ${peer.name}. Pick files or touch phones top-to-top."
            } else {
                "Scanning Wi-Fi + BLE for nearby LEHA AirLink phones & tablets..."
            },
            pulseToken = System.currentTimeMillis()
        )
        // Automatically kick off a fast LAN sweep if no peer is online yet!
        if (peer == null) {
            scope.launch {
                val found = LanBridgeClient.scanLanForAndroidPeers(activity)
                val firstOnline = found.firstOrNull { it.online && it.deviceType != "pc" }
                if (_state.value.phase == TouchBeamPhase.READY && firstOnline != null) {
                    _state.value = _state.value.copy(
                        peer = firstOnline,
                        intensity = 0.88f,
                        statusText = "Found ${firstOnline.name}! Pick files to beam now.",
                        pulseToken = System.currentTimeMillis()
                    )
                }
            }
        }
    }

    fun selectPeer(peer: MeshDeviceItem) {
        if (_state.value.phase == TouchBeamPhase.READY) {
            _state.value = _state.value.copy(
                peer = peer,
                statusText = "Target: ${peer.name}. Pick files to beam.",
                pulseToken = System.currentTimeMillis()
            )
        }
    }

    /** Sender initiates a REAL interactive Touch Beam transfer: Offer -> Wait for Accept -> Stream files with live progress! */
    fun sendOfferAndBeam(peer: MeshDeviceItem, uris: List<Uri>) {
        if (uris.isEmpty()) return
        activeTransferJob?.cancel()
        vibrateRisingWave()

        val sessionId = UUID.randomUUID().toString().replace("-", "").take(10)
        val fileNames = uris.map { LanBridgeClient.resolveDisplayName(activity, it) }
        val totalBytes = uris.sumOf { maxOf(0L, LanBridgeClient.resolveFileSize(activity, it)) }

        _state.value = TouchBeamUiState(
            phase = TouchBeamPhase.WAITING_ACCEPT,
            intensity = 0.9f,
            sessionId = sessionId,
            peer = peer,
            incoming = false,
            fileNames = fileNames,
            fileCount = uris.size,
            totalBytes = totalBytes,
            statusText = "Waiting for ${peer.name} to tap Accept...",
            pulseToken = System.currentTimeMillis()
        )

        activeTransferJob = scope.launch(Dispatchers.IO) {
            val offerSent = postOfferToPeer(peer, sessionId, fileNames, totalBytes)
            if (!offerSent) {
                _state.value = _state.value.copy(
                    phase = TouchBeamPhase.DECLINED,
                    statusText = "Could not reach ${peer.name} (${peer.ip}:${peer.agentPort}). Check Wi-Fi."
                )
                return@launch
            }

            // Poll receiver's Accept / Decline decision for up to 60 seconds
            var decision = "pending"
            val deadline = System.currentTimeMillis() + 60_000L
            while (System.currentTimeMillis() < deadline && _state.value.sessionId == sessionId) {
                delay(280)
                decision = pollOfferStatus(peer, sessionId)
                if (decision == "accepted" || decision == "declined") break
            }

            if (decision != "accepted") {
                _state.value = _state.value.copy(
                    phase = TouchBeamPhase.DECLINED,
                    intensity = 0.35f,
                    statusText = if (decision == "declined") "${peer.name} declined the transfer." else "No response from ${peer.name} (timed out)."
                )
                return@launch
            }

            // Receiver tapped Accept! Fire shockwave burst + stream all files concurrently!
            vibrateSuccessBurst()
            _state.value = _state.value.copy(
                phase = TouchBeamPhase.TRANSFERRING,
                intensity = 1f,
                progress = 0,
                completedCount = 0,
                statusText = "Beaming ${uris.size} file(s) to ${peer.name}...",
                pulseToken = System.currentTimeMillis()
            )

            val sem = Semaphore(3)
            val okCounter = AtomicInteger(0)
            val doneCounter = AtomicInteger(0)
            val startedMs = System.currentTimeMillis()

            uris.mapIndexed { idx, uri ->
                async {
                    sem.withPermit {
                        val fname = fileNames.getOrElse(idx) { "File ${idx + 1}" }
                        val res = LanBridgeClient.uploadDirectToAndroidPeer(activity, peer.ip, peer.agentPort, uri) { pct ->
                            val doneNow = doneCounter.get()
                            val overall = (((doneNow.toFloat() + (pct / 100f)) / uris.size.coerceAtLeast(1)) * 100f).toInt().coerceIn(0, 99)
                            val elapsedSec = maxOf(0.1, (System.currentTimeMillis() - startedMs) / 1000.0)
                            val estBytes = (totalBytes * overall) / 100.0
                            val mbps = (estBytes / 1048576.0) / elapsedSec
                            _state.value = _state.value.copy(
                                progress = overall,
                                completedCount = doneNow,
                                speedMbps = mbps,
                                statusText = "Beaming $fname ($overall%)"
                            )
                            postProgressToPeer(peer, sessionId, overall, doneNow, uris.size, fname, mbps, false)
                        }
                        if (res.isSuccess) okCounter.incrementAndGet()
                        val finished = doneCounter.incrementAndGet()
                        val overall = ((finished * 100) / uris.size.coerceAtLeast(1)).coerceIn(0, 100)
                        val elapsedSec = maxOf(0.1, (System.currentTimeMillis() - startedMs) / 1000.0)
                        val mbps = (totalBytes / 1048576.0) / elapsedSec
                        _state.value = _state.value.copy(progress = overall, completedCount = finished, speedMbps = mbps)
                        postProgressToPeer(peer, sessionId, overall, finished, uris.size, fname, mbps, finished >= uris.size)
                    }
                }
            }.awaitAll()

            vibrateSuccessBurst()
            _state.value = _state.value.copy(
                phase = TouchBeamPhase.COMPLETED,
                intensity = 1f,
                progress = 100,
                completedCount = okCounter.get(),
                statusText = "Beamed ${okCounter.get()}/${uris.size} file(s) to ${peer.name}!",
                pulseToken = System.currentTimeMillis()
            )
        }
    }

    private fun onPhysicalHeadTouch(peer: MeshDeviceItem) {
        val now = System.currentTimeMillis()
        if (now - lastTriggerAtMs < 3500L) return
        lastTriggerAtMs = now
        val staged = stagedUrisProvider()
        if (staged.isNotEmpty()) {
            sendOfferAndBeam(peer, staged)
        } else {
            openTouchBeamPanel(peer)
        }
    }

    private fun enableNfcReader() {
        val adapter = nfcAdapter ?: return
        if (!adapter.isEnabled) return
        val flags = NfcAdapter.FLAG_READER_NFC_A or
            NfcAdapter.FLAG_READER_NFC_B or
            NfcAdapter.FLAG_READER_NFC_F or
            NfcAdapter.FLAG_READER_NFC_V
        runCatching {
            adapter.enableReaderMode(activity, { tag: Tag -> handleNfcTag(tag) }, flags, null)
        }
    }

    private fun handleNfcTag(tag: Tag) {
        var parsedPeer: MeshDeviceItem? = null
        runCatching {
            val ndef = Ndef.get(tag)
            val msg: NdefMessage? = ndef?.cachedNdefMessage
            if (msg != null) {
                for (rec in msg.records) {
                    val uri = rec.toUri()?.toString() ?: continue
                    val p = LanBridgeClient.parsePeerQrUri(uri)
                    if (p != null) {
                        parsedPeer = p
                        break
                    }
                }
            }
        }
        val peer = parsedPeer ?: resolveClosestAndroidPeer("") ?: return
        scope.launch(Dispatchers.Main) {
            onPhysicalHeadTouch(peer)
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!active) return
        when (event.sensor.type) {
            Sensor.TYPE_PROXIMITY -> {
                val maxR = proximitySensor?.maximumRange ?: 5f
                val isNear = event.values[0] < minOf(maxR, 3.5f)
                nearTopBezel = isNear
                if (isNear) {
                    val ping = NearbyRadarManager.closestBlePing.value
                    val freshBle = ping != null && (System.currentTimeMillis() - ping.timestampMs) < 4000L && ping.rssi >= -54
                    val peer = resolveClosestAndroidPeer(ping?.name ?: "")
                    if (peer != null && freshBle && _state.value.phase == TouchBeamPhase.IDLE) {
                        onPhysicalHeadTouch(peer)
                    }
                }
            }
            Sensor.TYPE_LINEAR_ACCELERATION, Sensor.TYPE_ACCELEROMETER -> {
                val x = event.values[0]
                val y = event.values[1]
                val z = event.values[2]
                val mag = sqrt(x * x + y * y + z * z)
                val delta = if (event.sensor.type == Sensor.TYPE_LINEAR_ACCELERATION) {
                    mag
                } else {
                    gravityMag = 0.85f * gravityMag + 0.15f * mag
                    kotlin.math.abs(mag - gravityMag)
                }
                if (nearTopBezel && delta > 3.2f && _state.value.phase == TouchBeamPhase.IDLE) {
                    val peer = resolveClosestAndroidPeer("")
                    if (peer != null) {
                        onPhysicalHeadTouch(peer)
                    }
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun resolveClosestAndroidPeer(preferredName: String): MeshDeviceItem? {
        val online = (peersProvider() + PhoneFileServer.getLiveDirectPeers())
            .distinctBy { it.deviceId }
            .filter { it.online && it.deviceType != "pc" && it.ip.isNotBlank() }
        if (online.isEmpty()) return null
        if (preferredName.isNotBlank()) {
            online.firstOrNull { it.name.contains(preferredName, ignoreCase = true) || preferredName.contains(it.name, ignoreCase = true) }
                ?.let { return it }
        }
        return online.first()
    }

    private fun postOfferToPeer(peer: MeshDeviceItem, sessionId: String, fileNames: List<String>, totalBytes: Long): Boolean {
        return runCatching {
            val payload = JSONObject().apply {
                put("session_id", sessionId)
                put("sender_id", LanBridgeClient.getLocalDeviceId(activity))
                put("sender_name", LanBridgeClient.getLocalDeviceName(activity))
                put("device_type", LanBridgeClient.getLocalDeviceType(activity))
                put("sender_port", PhoneFileServer.PORT_HTTP)
                put("file_count", fileNames.size)
                put("total_bytes", totalBytes)
                put("file_names", JSONArray(fileNames.take(10)))
            }.toString().toByteArray(Charsets.UTF_8)

            val conn = (URL("http://${peer.ip}:${peer.agentPort}/api/touch/offer").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 2500
                readTimeout = 3000
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(payload) }
            val ok = conn.responseCode in 200..299
            conn.disconnect()
            ok
        }.getOrDefault(false)
    }

    private fun pollOfferStatus(peer: MeshDeviceItem, sessionId: String): String {
        return runCatching {
            val url = "http://${peer.ip}:${peer.agentPort}/api/touch/status?session_id=${URLEncoder.encode(sessionId, "UTF-8")}"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 1200
                readTimeout = 1500
            }
            val code = conn.responseCode
            val status = if (code in 200..299) {
                val txt = conn.inputStream.bufferedReader().use { it.readText() }
                JSONObject(txt).optString("status", "pending")
            } else "pending"
            conn.disconnect()
            status
        }.getOrDefault("pending")
    }

    private fun postProgressToPeer(
        peer: MeshDeviceItem,
        sessionId: String,
        progress: Int,
        completedCount: Int,
        totalCount: Int,
        currentFile: String,
        speedMbps: Double,
        done: Boolean
    ) {
        runCatching {
            val payload = JSONObject().apply {
                put("session_id", sessionId)
                put("progress", progress)
                put("completed_count", completedCount)
                put("total_count", totalCount)
                put("current_file", currentFile)
                put("speed_mbps", speedMbps)
                put("done", done)
            }.toString().toByteArray(Charsets.UTF_8)
            val conn = (URL("http://${peer.ip}:${peer.agentPort}/api/touch/progress").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 800
                readTimeout = 1000
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(payload) }
            conn.responseCode
            conn.disconnect()
        }
    }

    private fun vibrateRisingWave() {
        vibratePulse(
            longArrayOf(0, 22, 35, 32, 35, 45, 30, 85),
            intArrayOf(0, 60, 0, 110, 0, 175, 0, 255)
        )
    }

    private fun vibrateSuccessBurst() {
        vibratePulse(
            longArrayOf(0, 35, 45, 80),
            intArrayOf(0, 180, 0, 255)
        )
    }

    @Suppress("DEPRECATION")
    private fun vibratePulse(timings: LongArray, amplitudes: IntArray) {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = activity.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                activity.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return
            if (!vibrator.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createWaveform(timings, amplitudes, -1))
            } else {
                vibrator.vibrate(timings, -1)
            }
        }
    }
}
