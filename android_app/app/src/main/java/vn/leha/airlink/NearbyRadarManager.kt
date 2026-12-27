package vn.leha.airlink

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class BleProximityPing(
    val address: String,
    val name: String,
    val rssi: Int,
    val ipv4: String = "",
    val port: Int = PhoneFileServer.PORT_HTTP,
    val timestampMs: Long
)

/**
 * Instant Zero-Config BLE Discovery & Endpoint Exchange Engine.
 * Advertises the LEHA Service UUID alongside 6-byte Manufacturer Data (IPv4 + Port)
 * so nearby phones & tablets connect directly over Wi-Fi/Hotspot in <300ms with zero laptop!
 */
object NearbyRadarManager {
    private val SERVICE_UUID: ParcelUuid = ParcelUuid(UUID.fromString("4c454841-5341-4000-8000-4149524c494e"))
    private const val LEHA_MFG_ID = 0x4C48 // "LH"
    private const val CHANNEL_ID = "leha_nearby_alerts"

    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val onlinePeerIds = ConcurrentHashMap.newKeySet<String>()
    private val lastAlertAt = ConcurrentHashMap<String, Long>()
    private val lastProbeAt = ConcurrentHashMap<String, Long>()
    @Volatile private var lastSubnetSweepAt = 0L
    @Volatile private var lastAdvertisedIp = ""

    private var started = false
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private var activeAdvCallback: AdvertiseCallback? = null
    private var scanCallback: ScanCallback? = null

    private val _closestBlePing = MutableStateFlow<BleProximityPing?>(null)
    val closestBlePing: StateFlow<BleProximityPing?> = _closestBlePing.asStateFlow()

    fun ensurePermissionsAndStart(activity: Activity) {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            for (perm in listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT
            )) {
                if (ContextCompat.checkSelfPermission(activity, perm) != PackageManager.PERMISSION_GRANTED) {
                    needed.add(perm)
                }
            }
        } else if (ContextCompat.checkSelfPermission(activity, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(activity, needed.toTypedArray(), 9401)
        }
        startBleRadar(activity.applicationContext)
    }

    private fun encodeEndpointBytes(ip: String, port: Int): ByteArray? {
        val parts = ip.trim().split(".")
        if (parts.size != 4) return null
        val bytes = ByteArray(6)
        for (i in 0..3) {
            val v = parts[i].toIntOrNull() ?: return null
            if (v !in 0..255) return null
            bytes[i] = v.toByte()
        }
        bytes[4] = ((port shr 8) and 0xFF).toByte()
        bytes[5] = (port and 0xFF).toByte()
        return bytes
    }

    private fun decodeEndpointBytes(raw: ByteArray?): Pair<String, Int>? {
        if (raw == null || raw.size < 6) return null
        val ip = "${raw[0].toInt() and 0xFF}.${raw[1].toInt() and 0xFF}.${raw[2].toInt() and 0xFF}.${raw[3].toInt() and 0xFF}"
        val port = ((raw[4].toInt() and 0xFF) shl 8) or (raw[5].toInt() and 0xFF)
        if (ip.startsWith("0.") || ip.startsWith("127.")) return null
        return ip to if (port in 1024..65535) port else PhoneFileServer.PORT_HTTP
    }

    @SuppressLint("MissingPermission")
    fun refreshAdvertisingEndpoint(context: Context) {
        val appCtx = context.applicationContext
        val currentIp = LanBridgeClient.getLocalWifiIp()
        if (currentIp.isBlank() || currentIp == lastAdvertisedIp) return
        val bm = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        val adapter = bm.adapter ?: return
        if (!adapter.isEnabled) return
        val canAdv = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(appCtx, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
        } else true
        if (!canAdv) return

        val adv = adapter.bluetoothLeAdvertiser ?: return
        advertiser = adv
        activeAdvCallback?.let { prev -> runCatching { adv.stopAdvertising(prev) } }
        startAdvertisingWithEndpoint(adv, currentIp)
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertisingWithEndpoint(adv: BluetoothLeAdvertiser, ip: String) {
        val epBytes = encodeEndpointBytes(ip, PhoneFileServer.PORT_HTTP)
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            .build()

        // Primary packet: 128-bit Service UUID (fits comfortably in 31 bytes)
        val primaryData = AdvertiseData.Builder()
            .addServiceUuid(SERVICE_UUID)
            .setIncludeDeviceName(false)
            .build()

        // Scan response: 6-byte IPv4+Port manufacturer data + device name (fallback without device name if name is too long)
        val scanRespBuilder = AdvertiseData.Builder().setIncludeDeviceName(true)
        if (epBytes != null) {
            scanRespBuilder.addManufacturerData(LEHA_MFG_ID, epBytes)
        }
        val scanRespWithName = scanRespBuilder.build()

        val fallbackCb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                lastAdvertisedIp = ip
            }
        }
        val primaryCb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                lastAdvertisedIp = ip
            }
            override fun onStartFailure(errorCode: Int) {
                if (errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE && epBytes != null) {
                    val compactResp = AdvertiseData.Builder()
                        .setIncludeDeviceName(false)
                        .addManufacturerData(LEHA_MFG_ID, epBytes)
                        .build()
                    activeAdvCallback = fallbackCb
                    runCatching { adv.startAdvertising(settings, primaryData, compactResp, fallbackCb) }
                }
            }
        }
        activeAdvCallback = primaryCb
        runCatching { adv.startAdvertising(settings, primaryData, scanRespWithName, primaryCb) }
    }

    @SuppressLint("MissingPermission")
    fun startBleRadar(context: Context) {
        val appCtx = context.applicationContext
        if (started) {
            refreshAdvertisingEndpoint(appCtx)
            return
        }
        val bm = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        val adapter: BluetoothAdapter = bm.adapter ?: return
        if (!adapter.isEnabled) return

        val canScan = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(appCtx, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(appCtx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
        val canAdv = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(appCtx, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
        } else true

        if (canAdv) {
            adapter.bluetoothLeAdvertiser?.let { adv ->
                advertiser = adv
                startAdvertisingWithEndpoint(adv, LanBridgeClient.getLocalWifiIp())
            }
        }

        if (canScan) {
            runCatching {
                scanner = adapter.bluetoothLeScanner
                val cb = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        val addr = result.device?.address ?: return
                        val record = result.scanRecord
                        val rawName = record?.deviceName ?: "LEHA AirLink Device"
                        val rssi = result.rssi
                        val mfg = record?.getManufacturerSpecificData(LEHA_MFG_ID)
                        val decoded = decodeEndpointBytes(mfg)
                        val peerIp = decoded?.first ?: ""
                        val peerPort = decoded?.second ?: PhoneFileServer.PORT_HTTP
                        val now = System.currentTimeMillis()

                        val prev = _closestBlePing.value
                        if (prev == null || (now - prev.timestampMs) > 3500L || rssi >= prev.rssi - 4 || prev.address == addr) {
                            _closestBlePing.value = BleProximityPing(addr, rawName, rssi, peerIp, peerPort, now)
                        }

                        // INSTANT AUTO-CONNECT: Probe discovered BLE peer over Wi-Fi/Hotspot immediately!
                        if (peerIp.isNotBlank() && peerIp != LanBridgeClient.getLocalWifiIp()) {
                            val lastP = lastProbeAt[peerIp] ?: 0L
                            if (now - lastP > 6000L) {
                                lastProbeAt[peerIp] = now
                                bgScope.launch {
                                    LanBridgeClient.probeAndroidPeer(appCtx, peerIp, peerPort)
                                }
                            }
                        } else if (PhoneFileServer.getLiveDirectPeers().none { it.online } && now - lastSubnetSweepAt > 12000L) {
                            // Peer is running an older BLE beacon without embedded IP -> auto-sweep /24 LAN immediately!
                            lastSubnetSweepAt = now
                            bgScope.launch {
                                LanBridgeClient.scanLanForAndroidPeers(appCtx)
                            }
                        }

                        notifyIfNew(appCtx, "ble-$addr", rawName, if (peerIp.isNotBlank()) "Wi-Fi + BLE (${rssi}dBm)" else "Bluetooth BLE (${rssi}dBm)")
                    }
                }
                scanCallback = cb
                val filter = ScanFilter.Builder().setServiceUuid(SERVICE_UUID).build()
                val scanSettings = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build()
                scanner?.startScan(listOf(filter), scanSettings, cb)
                started = true
            }
        }
    }

    fun onMeshSnapshot(context: Context, devices: List<MeshDeviceItem>) {
        if (!started) startBleRadar(context) else refreshAdvertisingEndpoint(context)
        val selfId = runCatching { LanBridgeClient.getLocalDeviceId(context) }.getOrDefault("")
        val nowOnline = mutableSetOf<String>()
        for (d in devices) {
            if (!d.online || d.deviceId.isBlank() || d.deviceId == selfId) continue
            nowOnline.add(d.deviceId)
            if (!onlinePeerIds.contains(d.deviceId)) {
                val label = if (d.deviceType == "pc") "PC · Wi-Fi" else "Android · Wi-Fi"
                notifyIfNew(context.applicationContext, d.deviceId, d.name, label)
            }
        }
        onlinePeerIds.retainAll(nowOnline)
        onlinePeerIds.addAll(nowOnline)
    }

    private fun notifyIfNew(context: Context, key: String, deviceName: String, via: String) {
        val now = System.currentTimeMillis()
        val prev = lastAlertAt[key] ?: 0L
        if (now - prev < 45_000L) return
        lastAlertAt[key] = now

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Nearby LEHA AirLink Devices", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Instant alerts when nearby PC or Android devices running LEHA AirLink are detected"
            }
            mgr.createNotificationChannel(ch)
        }

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getActivity(context, key.hashCode(), openIntent, piFlags)

        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Nearby Device: $deviceName")
            .setContentText("Ready for instant wireless transfer ($via)")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        mgr.notify(key.hashCode(), notif)
    }
}
