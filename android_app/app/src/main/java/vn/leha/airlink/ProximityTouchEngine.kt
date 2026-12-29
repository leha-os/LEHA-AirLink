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
    APPROACHING,
    READY,
    WAITING_ACCEPT,
    INCOMING_OFFER,
    TRANSFERRING,
    COMPLETED,
    DECLINED
}

data class TouchBeamUiState(
    val phase: TouchBeamPhase = TouchBeamPhase.IDLE,
    val intensity: Float = 0f,
    val approachRatio: Float = 0f,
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

        proximitySensor?.let { sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        accelSensor?.let { sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        enableNfcReader()

        bleMonitorJob = scope.launch {
            NearbyRadarManager.closestBlePing.collect { ping ->
                if (!active || ping == null) return@collect
                if (System.currentTimeMillis() - ping.timestampMs > 3000L) return@collect

                var candidate = resolveClosestAndroidPeer(ping.name)
                if (candidate == null && ping.ipv4.isNotBlank() && ping.ipv4 != LanBridgeClient.getLocalWifiIp()) {
                    candidate = LanBridgeClient.probeAndroidPeer(activity, ping.ipv4, ping.port)
                }

                val ratio = ((ping.rssi + 62) / 28f).coerceIn(0f, 1f)

                if (ping.rssi >= -44 && candidate != null && _state.value.phase in setOf(TouchBeamPhase.IDLE, TouchBeamPhase.APPROACHING)) {
                    onPhysicalHeadTouch(candidate)
                } else if (ping.rssi >= -54 && nearTopBezel && candidate != null && _state.value.phase in setOf(TouchBeamPhase.IDLE, TouchBeamPhase.APPROACHING)) {
                    onPhysicalHeadTouch(candidate)
                } else if (ping.rssi >= -58 && candidate != null && _state.value.phase == TouchBeamPhase.APPROACHING) {
                    _state.value = _state.value.copy(
                        intensity = (0.45f + ratio * 0.5f).coerceIn(0.45f, 0.95f),
                        approachRatio = ratio,
                        peer = candidate,
                        statusText = "Đưa 2 đầu máy chạm nhau để nối ${candidate.name}"
                    )
                } else if (ping.rssi >= -50 && candidate != null && _state.value.phase == TouchBeamPhase.IDLE) {
                    vibrateSoftTick()
                    _state.value = TouchBeamUiState(
                        phase = TouchBeamPhase.APPROACHING,
                        intensity = (0.5f + ratio * 0.45f).coerceIn(0.5f, 0.95f),
                        approachRatio = ratio,
                        peer = candidate,
                        statusText = "Đưa 2 đầu máy gần hơn — ${candidate.name}",
                        pulseToken = System.currentTimeMillis()
                    )
                }
            }
        }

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
                        if (_state.value.sessionId != offer.sessionId) vibrateRisingWave()
                        _state.value = TouchBeamUiState(
                            phase = TouchBeamPhase.INCOMING_OFFER,
                            intensity = 0.95f,
                            approachRatio = 0.92f,
                            sessionId = offer.sessionId,
                            peer = peer,
                            incoming = true,
                            fileNames = offer.fileNames,
                            fileCount = offer.fileCount,
                            totalBytes = offer.totalBytes,
                            statusText = "${offer.senderName} muốn gửi ${offer.fileCount} tệp",
                            pulseToken = offer.createdAtMs
                        )
                    }
                    "accepted", "transferring" -> {
                        _state.value = TouchBeamUiState(
                            phase = TouchBeamPhase.TRANSFERRING,
                            intensity = 1f,
                            approachRatio = 1f,
                            sessionId = offer.sessionId,
                            peer = peer,
                            incoming = true,
                            fileNames = offer.fileNames,
                            fileCount = offer.fileCount,
                            totalBytes = offer.totalBytes,
                            progress = offer.progress,
                            completedCount = offer.completedCount,
                            speedMbps = offer.speedMbps,
                            statusText = if (offer.currentFile.isNotBlank()) "Đang nhận: ${offer.currentFile}" else "Đang nhận từ ${offer.senderName}...",
                            pulseToken = if (_state.value.phase != TouchBeamPhase.TRANSFERRING) System.currentTimeMillis() else _state.value.pulseToken
                        )
                    }
                    "completed" -> {
                        if (_state.value.phase != TouchBeamPhase.COMPLETED) vibrateSuccessBurst()
                        _state.value = TouchBeamUiState(
                            phase = TouchBeamPhase.COMPLETED,
                            intensity = 1f,
                            approachRatio = 1f,
                            sessionId = offer.sessionId,
                            peer = peer,
                            incoming = true,
                            fileNames = offer.fileNames,
                            fileCount = offer.fileCount,
                            totalBytes = offer.totalBytes,
                            progress = 100,
                            completedCount = offer.fileCount,
                            statusText = "Đã lưu ${offer.fileCount} tệp từ ${offer.senderName} vào Bộ sưu tập!",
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

    fun acceptIncomingOffer() {
        val cur = _state.value
        if (!cur.incoming || cur.sessionId.isBlank()) return
        vibrateSuccessBurst()
        PhoneFileServer.setTouchOfferDecision(cur.sessionId, accepted = true)
        _state.value = cur.copy(
            phase = TouchBeamPhase.TRANSFERRING,
            intensity = 1f,
            approachRatio = 1f,
            statusText = "Đã chấp nhận! Đang nhận từ ${cur.peer?.name ?: "máy gửi"}...",
            pulseToken = System.currentTimeMillis()
        )
    }

    fun declineIncomingOffer() {
        val cur = _state.value
        if (cur.sessionId.isNotBlank()) {
            PhoneFileServer.setTouchOfferDecision(cur.sessionId, accepted = false)
        }
        PhoneFileServer.clearIncomingTouchOffer()
        _state.value = TouchBeamUiState(phase = TouchBeamPhase.IDLE)
    }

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
            intensity = 0.85f,
            approachRatio = if (peer != null) 0.85f else 0.55f,
            peer = peer,
            incoming = false,
            statusText = if (peer != null) {
                "Đã khóa ${peer.name} · Chọn tệp để bắn ngay"
            } else {
                "Đang quét nhanh Wi-Fi + BLE tìm máy LEHA ở gần..."
            },
            pulseToken = System.currentTimeMillis()
        )
        if (peer == null) {
            scope.launch {
                val ping = NearbyRadarManager.closestBlePing.value
                var discovered: MeshDeviceItem? = null
                if (ping != null && ping.ipv4.isNotBlank() && ping.ipv4 != LanBridgeClient.getLocalWifiIp()) {
                    discovered = LanBridgeClient.probeAndroidPeer(activity, ping.ipv4, ping.port)
                }
                if (discovered == null) {
                    val found = LanBridgeClient.scanLanForAndroidPeers(activity)
                    discovered = found.firstOrNull { it.online && it.deviceType != "pc" && it.deviceType != "iphone" }
                }
                if (_state.value.phase == TouchBeamPhase.READY && discovered != null) {
                    vibrateSoftTick()
                    _state.value = _state.value.copy(
                        peer = discovered,
                        intensity = 0.95f,
                        approachRatio = 0.92f,
                        statusText = "Đã tìm thấy ${discovered.name}! Chọn tệp để truyền ngay.",
                        pulseToken = System.currentTimeMillis()
                    )
                }
            }
        }
    }

    fun selectPeer(peer: MeshDeviceItem) {
        if (_state.value.phase in setOf(TouchBeamPhase.READY, TouchBeamPhase.APPROACHING)) {
            vibrateSoftTick()
            _state.value = _state.value.copy(
                phase = TouchBeamPhase.READY,
                peer = peer,
                intensity = 0.92f,
                approachRatio = 0.9f,
                statusText = "Đích nhận: ${peer.name} · Chọn tệp để bắn",
                pulseToken = System.currentTimeMillis()
            )
        }
    }

    fun sendOfferAndBeam(peer: MeshDeviceItem, uris: List<Uri>) {
        if (uris.isEmpty()) return
        activeTransferJob?.cancel()
        vibrateRisingWave()

        val sessionId = UUID.randomUUID().toString().replace("-", "").take(10)
        val fileNames = uris.map { LanBridgeClient.resolveDisplayName(activity, it) }
        val totalBytes = uris.sumOf { maxOf(0L, LanBridgeClient.resolveFileSize(activity, it)) }

        _state.value = TouchBeamUiState(
            phase = TouchBeamPhase.WAITING_ACCEPT,
            intensity = 0.95f,
            approachRatio = 0.95f,
            sessionId = sessionId,
            peer = peer,
            incoming = false,
            fileNames = fileNames,
            fileCount = uris.size,
            totalBytes = totalBytes,
            statusText = "Đang chờ ${peer.name} bấm Chấp nhận...",
            pulseToken = System.currentTimeMillis()
        )

        activeTransferJob = scope.launch(Dispatchers.IO) {
            val offerSent = postOfferToPeer(peer, sessionId, fileNames, totalBytes)
            if (!offerSent) {
                _state.value = _state.value.copy(
                    phase = TouchBeamPhase.DECLINED,
                    statusText = "Không kết nối được tới ${peer.name} (${peer.ip}). Kiểm tra cùng Wi-Fi."
                )
                return@launch
            }

            var decision = "pending"
            val deadline = System.currentTimeMillis() + 60_000L
            while (System.currentTimeMillis() < deadline && _state.value.sessionId == sessionId) {
                delay(260)
                decision = pollOfferStatus(peer, sessionId)
                if (decision == "accepted" || decision == "declined") break
            }

            if (decision != "accepted") {
                _state.value = _state.value.copy(
                    phase = TouchBeamPhase.DECLINED,
                    intensity = 0.35f,
                    statusText = if (decision == "declined") "${peer.name} đã từ chối nhận tệp." else "${peer.name} không phản hồi."
                )
                return@launch
            }

            vibrateSuccessBurst()
            _state.value = _state.value.copy(
                phase = TouchBeamPhase.TRANSFERRING,
                intensity = 1f,
                approachRatio = 1f,
                progress = 0,
                completedCount = 0,
                statusText = "Đang truyền ${uris.size} tệp sang ${peer.name}...",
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
                            val mbps = ((totalBytes * overall / 100.0) / 1048576.0) / elapsedSec
                            _state.value = _state.value.copy(
                                progress = overall,
                                completedCount = doneNow,
                                speedMbps = mbps,
                                statusText = "Đang truyền $fname ($overall%)"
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
                approachRatio = 1f,
                progress = 100,
                completedCount = okCounter.get(),
                statusText = "Đã truyền xong ${okCounter.get()}/${uris.size} tệp sang ${peer.name}!",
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
                    if (p != null) { parsedPeer = p; break }
                }
            }
        }
        val peer = parsedPeer ?: resolveClosestAndroidPeer("") ?: return
        scope.launch(Dispatchers.Main) { onPhysicalHeadTouch(peer) }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!active) return
        when (event.sensor.type) {
            Sensor.TYPE_PROXIMITY -> {
                val maxR = proximitySensor?.maximumRange ?: 5f
                val isNear = event.values[0] < minOf(maxR, 3.5f)
                nearTopBezel = isNear
                if (isNear && _state.value.phase in setOf(TouchBeamPhase.IDLE, TouchBeamPhase.APPROACHING)) {
                    val ping = NearbyRadarManager.closestBlePing.value
                    val freshBle = ping != null && (System.currentTimeMillis() - ping.timestampMs) < 4000L && ping.rssi >= -58
                    val peer = resolveClosestAndroidPeer(ping?.name ?: "")
                    if (peer != null && freshBle) {
                        onPhysicalHeadTouch(peer)
                    }
                }
            }
            Sensor.TYPE_LINEAR_ACCELERATION, Sensor.TYPE_ACCELEROMETER -> {
                val x = event.values[0]; val y = event.values[1]; val z = event.values[2]
                val mag = sqrt(x * x + y * y + z * z)
                val delta = if (event.sensor.type == Sensor.TYPE_LINEAR_ACCELERATION) mag else {
                    gravityMag = 0.85f * gravityMag + 0.15f * mag
                    kotlin.math.abs(mag - gravityMag)
                }
                if (nearTopBezel && delta > 3.0f && _state.value.phase in setOf(TouchBeamPhase.IDLE, TouchBeamPhase.APPROACHING)) {
                    val peer = resolveClosestAndroidPeer("")
                    if (peer != null) onPhysicalHeadTouch(peer)
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun resolveClosestAndroidPeer(preferredName: String): MeshDeviceItem? {
        val online = (peersProvider() + PhoneFileServer.getLiveDirectPeers())
            .distinctBy { it.deviceId }
            .filter { it.online && it.deviceType != "pc" && it.deviceType != "iphone" && it.ip.isNotBlank() && it.agentPort > 0 }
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
                requestMethod = "POST"; doOutput = true; connectTimeout = 2500; readTimeout = 3000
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
            val conn = (URL(url).openConnection() as HttpURLConnection).apply { connectTimeout = 1200; readTimeout = 1500 }
            val status = if (conn.responseCode in 200..299) {
                JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optString("status", "pending")
            } else "pending"
            conn.disconnect()
            status
        }.getOrDefault("pending")
    }

    private fun postProgressToPeer(
        peer: MeshDeviceItem, sessionId: String, progress: Int, completedCount: Int,
        totalCount: Int, currentFile: String, speedMbps: Double, done: Boolean
    ) {
        runCatching {
            val payload = JSONObject().apply {
                put("session_id", sessionId); put("progress", progress)
                put("completed_count", completedCount); put("total_count", totalCount)
                put("current_file", currentFile); put("speed_mbps", speedMbps); put("done", done)
            }.toString().toByteArray(Charsets.UTF_8)
            val conn = (URL("http://${peer.ip}:${peer.agentPort}/api/touch/progress").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; doOutput = true; connectTimeout = 800; readTimeout = 1000
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(payload) }
            conn.responseCode; conn.disconnect()
        }
    }

    private fun vibrateSoftTick() = vibratePulse(longArrayOf(0, 18), intArrayOf(0, 95))
    private fun vibrateRisingWave() = vibratePulse(longArrayOf(0, 20, 32, 30, 30, 42, 28, 78), intArrayOf(0, 55, 0, 105, 0, 175, 0, 255))
    private fun vibrateSuccessBurst() = vibratePulse(longArrayOf(0, 32, 40, 82), intArrayOf(0, 185, 0, 255))

    @Suppress("DEPRECATION")
    private fun vibratePulse(timings: LongArray, amplitudes: IntArray) {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (activity.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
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
