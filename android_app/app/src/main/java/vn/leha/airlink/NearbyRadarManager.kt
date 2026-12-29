package vn.leha.airlink

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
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
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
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
 * 100% SILENT Zero-Config BLE Discovery & Endpoint Exchange Engine.
 * - Embeds 6-byte IPv4+Port directly inside the PRIMARY BLE advertisement packet (16-bit Service UUID + Mfg 0x4C48)
 *   so Samsung/Android phones discover and TCP-probe each other in <250ms without relying on dropped scan responses.
 * - NEVER spams OS notifications during scanning (Samsung Quick Share / AirDrop style: peers silently appear live in UI).
 */
object NearbyRadarManager {
    private val SHORT_SERVICE_UUID: ParcelUuid = ParcelUuid(UUID.fromString("00004c48-0000-1000-8000-00805f9b34fb"))
    private val LEGACY_SERVICE_UUID: ParcelUuid = ParcelUuid(UUID.fromString("4c454841-5341-4000-8000-4149524c494e"))
    private const val LEHA_MFG_ID = 0x4C48 // "LH"
    const val PERM_REQUEST_CODE = 9401

    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lastProbeAt = ConcurrentHashMap<String, Long>()
    @Volatile private var lastSubnetSweepAt = 0L
    @Volatile private var lastAdvertisedIp = ""
    @Volatile private var scanActive = false
    @Volatile private var advActive = false

    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private var activeAdvCallback: AdvertiseCallback? = null
    private var scanCallback: ScanCallback? = null

    private val _closestBlePing = MutableStateFlow<BleProximityPing?>(null)
    val closestBlePing: StateFlow<BleProximityPing?> = _closestBlePing.asStateFlow()

    fun isRadarRunning(): Boolean = scanActive || advActive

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
            ActivityCompat.requestPermissions(activity, needed.toTypedArray(), PERM_REQUEST_CODE)
        }
        startBleRadar(activity.applicationContext)
    }

    fun onPermissionsOrResume(context: Context) {
        startBleRadar(context.applicationContext)
        refreshAdvertisingEndpoint(context.applicationContext)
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
        if (currentIp.isBlank() || (advActive && currentIp == lastAdvertisedIp)) return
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
            .setConnectable(true)
            .build()

        val primaryBuilder = AdvertiseData.Builder()
            .addServiceUuid(SHORT_SERVICE_UUID)
            .setIncludeDeviceName(false)
        if (epBytes != null) {
            primaryBuilder.addManufacturerData(LEHA_MFG_ID, epBytes)
        }
        val primaryData = primaryBuilder.build()

        val scanResp = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()

        val fallbackCb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                advActive = true
                lastAdvertisedIp = ip
            }
            override fun onStartFailure(errorCode: Int) {
                advActive = false
            }
        }
        val primaryCb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                advActive = true
                lastAdvertisedIp = ip
            }
            override fun onStartFailure(errorCode: Int) {
                advActive = false
                if (errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE) {
                    val emptyResp = AdvertiseData.Builder().setIncludeDeviceName(false).build()
                    activeAdvCallback = fallbackCb
                    runCatching { adv.startAdvertising(settings, primaryData, emptyResp, fallbackCb) }
                }
            }
        }
        activeAdvCallback = primaryCb
        runCatching { adv.startAdvertising(settings, primaryData, scanResp, primaryCb) }
    }

    @SuppressLint("MissingPermission")
    fun startBleRadar(context: Context) {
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

        if (canAdv && (!advActive || LanBridgeClient.getLocalWifiIp() != lastAdvertisedIp)) {
            adapter.bluetoothLeAdvertiser?.let { adv ->
                advertiser = adv
                startAdvertisingWithEndpoint(adv, LanBridgeClient.getLocalWifiIp())
            }
        }

        if (canScan && !scanActive) {
            runCatching {
                scanner = adapter.bluetoothLeScanner
                val cb = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        val addr = result.device?.address ?: return
                        val record = result.scanRecord
                        val rawName = record?.deviceName ?: "LEHA AirLink"
                        val rssi = result.rssi
                        val mfg = record?.getManufacturerSpecificData(LEHA_MFG_ID)
                        val decoded = decodeEndpointBytes(mfg)
                        val peerIp = decoded?.first ?: ""
                        val peerPort = decoded?.second ?: PhoneFileServer.PORT_HTTP
                        val now = System.currentTimeMillis()

                        val prev = _closestBlePing.value
                        if (prev == null || (now - prev.timestampMs) > 2500L || rssi >= prev.rssi - 3 || prev.address == addr) {
                            _closestBlePing.value = BleProximityPing(addr, rawName, rssi, peerIp, peerPort, now)
                        }

                        val myIp = LanBridgeClient.getLocalWifiIp()
                        if (peerIp.isNotBlank() && peerIp != myIp) {
                            val lastP = lastProbeAt[peerIp] ?: 0L
                            val alreadyOnline = PhoneFileServer.getLiveDirectPeers().any { it.online && it.ip == peerIp }
                            val cooldown = if (alreadyOnline) 14_000L else 1_800L
                            if (now - lastP > cooldown) {
                                lastProbeAt[peerIp] = now
                                bgScope.launch {
                                    LanBridgeClient.probeAndroidPeer(appCtx, peerIp, peerPort)
                                }
                            }
                        } else if (PhoneFileServer.getLiveDirectPeers().none { it.online } && now - lastSubnetSweepAt > 10_000L) {
                            lastSubnetSweepAt = now
                            bgScope.launch {
                                LanBridgeClient.scanLanForAndroidPeers(appCtx)
                            }
                        }
                    }
                }
                scanCallback = cb
                val filters = listOf(
                    ScanFilter.Builder().setServiceUuid(SHORT_SERVICE_UUID).build(),
                    ScanFilter.Builder().setServiceUuid(LEGACY_SERVICE_UUID).build(),
                    ScanFilter.Builder().setManufacturerData(LEHA_MFG_ID, byteArrayOf()).build()
                )
                val scanSettings = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build()
                scanner?.startScan(filters, scanSettings, cb)
                scanActive = true
            }
        }
    }

    fun onMeshSnapshot(context: Context, devices: List<MeshDeviceItem>) {
        if (!scanActive || !advActive) {
            startBleRadar(context)
        } else {
            refreshAdvertisingEndpoint(context)
        }
    }
}
