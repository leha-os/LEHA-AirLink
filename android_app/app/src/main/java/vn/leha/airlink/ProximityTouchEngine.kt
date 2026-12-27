package vn.leha.airlink

import android.app.Activity
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.sqrt

enum class TouchBeamPhase {
    IDLE,
    APPROACHING,
    LOCKING,
    BEAMING,
    COMPLETED
}

data class TouchBeamUiState(
    val phase: TouchBeamPhase = TouchBeamPhase.IDLE,
    val intensity: Float = 0f,
    val peer: MeshDeviceItem? = null,
    val incoming: Boolean = false,
    val statusText: String = "",
    val pulseToken: Long = 0L
)

/**
 * Coordinates iPhone NameDrop-style head-to-head phone touch transfer by fusing:
 * 1) NFC reader-mode leha-peer:// tag detection (when NFC hardware is enabled)
 * 2) BLE RSSI ultra-close range detection (>= -48 dBm)
 * 3) Top-edge Proximity + Accelerometer light-bump sensor fusion
 * 4) Direct LAN/P2P /api/touch/beam handshake so both devices animate simultaneously
 */
class ProximityTouchEngine(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val peersProvider: () -> List<MeshDeviceItem>,
    private val onBeamLocked: (MeshDeviceItem) -> Unit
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

        // Monitor BLE close-range RSSI ticks
        bleMonitorJob = scope.launch {
            NearbyRadarManager.closestBlePing.collect { ping ->
                if (!active || ping == null) return@collect
                if (System.currentTimeMillis() - ping.timestampMs > 3000L) return@collect
                val candidate = resolveClosestAndroidPeer(ping.name) ?: return@collect
                if (ping.rssi >= -47 && _state.value.phase == TouchBeamPhase.IDLE) {
                    if (nearTopBezel) {
                        initiateHeadToHeadLock(candidate, incoming = false)
                    } else {
                        _state.value = TouchBeamUiState(
                            phase = TouchBeamPhase.APPROACHING,
                            intensity = ((ping.rssi + 62).coerceIn(0, 20) / 20f).coerceIn(0.25f, 0.78f),
                            peer = candidate,
                            statusText = "Bring top edges closer to beam to ${candidate.name}"
                        )
                    }
                }
            }
        }

        // Listen for incoming head-to-head beam handshake from the touching peer
        incomingMonitorJob = scope.launch {
            PhoneFileServer.incomingTouchBeam.collect { incomingPeer ->
                if (!active || incomingPeer == null) return@collect
                if (_state.value.phase == TouchBeamPhase.IDLE || _state.value.phase == TouchBeamPhase.APPROACHING) {
                    initiateHeadToHeadLock(incomingPeer, incoming = true)
                }
            }
        }
    }

    fun stop() {
        active = false
        bleMonitorJob?.cancel()
        incomingMonitorJob?.cancel()
        sensorManager?.unregisterListener(this)
        runCatching { nfcAdapter?.disableReaderMode(activity) }
    }

    fun dismiss() {
        _state.value = TouchBeamUiState(phase = TouchBeamPhase.IDLE)
    }

    fun markCompleted(message: String) {
        val cur = _state.value
        vibratePulse(longArrayOf(0, 35, 50, 70), intArrayOf(0, 180, 0, 255))
        _state.value = cur.copy(
            phase = TouchBeamPhase.COMPLETED,
            intensity = 1f,
            statusText = message,
            pulseToken = System.currentTimeMillis()
        )
        scope.launch {
            delay(2200)
            if (_state.value.phase == TouchBeamPhase.COMPLETED) {
                _state.value = TouchBeamUiState(phase = TouchBeamPhase.IDLE)
            }
        }
    }

    fun triggerManualBeam(targetPeer: MeshDeviceItem? = null) {
        val peer = targetPeer ?: resolveClosestAndroidPeer("")
        if (peer == null) {
            _state.value = TouchBeamUiState(
                phase = TouchBeamPhase.APPROACHING,
                intensity = 0.55f,
                peer = null,
                statusText = "Hold another LEHA AirLink phone close on the same Wi-Fi"
            )
            scope.launch {
                delay(2600)
                if (_state.value.phase == TouchBeamPhase.APPROACHING && _state.value.peer == null) {
                    dismiss()
                }
            }
            return
        }
        initiateHeadToHeadLock(peer, incoming = false)
    }

    private fun enableNfcReader() {
        val adapter = nfcAdapter ?: return
        if (!adapter.isEnabled) return
        val flags = NfcAdapter.FLAG_READER_NFC_A or
            NfcAdapter.FLAG_READER_NFC_B or
            NfcAdapter.FLAG_READER_NFC_F or
            NfcAdapter.FLAG_READER_NFC_V
        runCatching {
            adapter.enableReaderMode(activity, { tag: Tag ->
                handleNfcTag(tag)
            }, flags, null)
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
            initiateHeadToHeadLock(peer, incoming = false)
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
                        initiateHeadToHeadLock(peer, incoming = false)
                    }
                } else if (_state.value.phase == TouchBeamPhase.APPROACHING) {
                    dismiss()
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
                // Gentle top-edge bump while top proximity sensor is covered
                if (nearTopBezel && delta > 3.2f && _state.value.phase in setOf(TouchBeamPhase.IDLE, TouchBeamPhase.APPROACHING)) {
                    val peer = resolveClosestAndroidPeer("")
                    if (peer != null) {
                        initiateHeadToHeadLock(peer, incoming = false)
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

    private fun initiateHeadToHeadLock(peer: MeshDeviceItem, incoming: Boolean) {
        val now = System.currentTimeMillis()
        if (now - lastTriggerAtMs < 3500L) return
        lastTriggerAtMs = now

        // Progressive NameDrop-like rising haptic curve
        vibratePulse(
            longArrayOf(0, 22, 35, 32, 35, 45, 30, 85),
            intArrayOf(0, 60, 0, 110, 0, 175, 0, 255)
        )

        _state.value = TouchBeamUiState(
            phase = TouchBeamPhase.LOCKING,
            intensity = 0.85f,
            peer = peer,
            incoming = incoming,
            statusText = if (incoming) "Connected head-to-head with ${peer.name}" else "Locking onto ${peer.name}...",
            pulseToken = now
        )

        if (!incoming) {
            scope.launch(Dispatchers.IO) {
                notifyPeerTouchBeam(peer)
            }
        }

        scope.launch {
            delay(520)
            if (_state.value.phase != TouchBeamPhase.LOCKING) return@launch
            _state.value = _state.value.copy(
                phase = TouchBeamPhase.BEAMING,
                intensity = 1f,
                statusText = if (incoming) "Ready to receive from ${peer.name}" else "Beaming to ${peer.name}...",
                pulseToken = System.currentTimeMillis()
            )
            if (!incoming) {
                onBeamLocked(peer)
            } else {
                delay(2800)
                if (_state.value.phase == TouchBeamPhase.BEAMING && _state.value.incoming) {
                    dismiss()
                }
            }
        }
    }

    private fun notifyPeerTouchBeam(peer: MeshDeviceItem) {
        runCatching {
            val payload = JSONObject().apply {
                put("device_id", LanBridgeClient.getLocalDeviceId(activity))
                put("name", LanBridgeClient.getLocalDeviceName(activity))
                put("device_type", LanBridgeClient.getLocalDeviceType(activity))
                put("port", PhoneFileServer.PORT_HTTP)
            }.toString().toByteArray(Charsets.UTF_8)

            val conn = (URL("http://${peer.ip}:${peer.agentPort}/api/touch/beam").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 1200
                readTimeout = 1500
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(payload) }
            conn.responseCode
            conn.disconnect()
        }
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
