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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class BleProximityPing(
    val address: String,
    val name: String,
    val rssi: Int,
    val timestampMs: Long
)

object NearbyRadarManager {
    private val SERVICE_UUID: ParcelUuid = ParcelUuid(UUID.fromString("4c454841-5341-4000-8000-4149524c494e"))
    private const val CHANNEL_ID = "leha_nearby_alerts"
    private val onlinePeerIds = ConcurrentHashMap.newKeySet<String>()
    private val lastAlertAt = ConcurrentHashMap<String, Long>()
    private var started = false
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null

    private val _closestBlePing = MutableStateFlow<BleProximityPing?>(null)
    val closestBlePing: StateFlow<BleProximityPing?> = _closestBlePing.asStateFlow()

    private val advCallback = object : AdvertiseCallback() {}
    private var scanCallback: ScanCallback? = null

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

    @SuppressLint("MissingPermission")
    fun startBleRadar(context: Context) {
        if (started) return
        val appCtx = context.applicationContext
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
            runCatching {
                advertiser = adapter.bluetoothLeAdvertiser
                val settings = AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                    .setConnectable(false)
                    .build()
                val data = AdvertiseData.Builder()
                    .addServiceUuid(SERVICE_UUID)
                    .setIncludeDeviceName(false)
                    .build()
                val scanResp = AdvertiseData.Builder()
                    .setIncludeDeviceName(true)
                    .build()
                advertiser?.startAdvertising(settings, data, scanResp, advCallback)
            }
        }

        if (canScan) {
            runCatching {
                scanner = adapter.bluetoothLeScanner
                val cb = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        val addr = result.device?.address ?: return
                        val rawName = result.scanRecord?.deviceName ?: "LEHA AirLink Device"
                        val rssi = result.rssi
                        val now = System.currentTimeMillis()
                        val prev = _closestBlePing.value
                        if (prev == null || (now - prev.timestampMs) > 3500L || rssi >= prev.rssi - 4 || prev.address == addr) {
                            _closestBlePing.value = BleProximityPing(addr, rawName, rssi, now)
                        }
                        notifyIfNew(appCtx, "ble-$addr", rawName, "Bluetooth BLE (${rssi}dBm)")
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
        if (!started) startBleRadar(context)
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
