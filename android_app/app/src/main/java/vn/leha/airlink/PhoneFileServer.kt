package vn.leha.airlink

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Serverless P2P Android node (TCP 53413 + UDP 53410 Tx/Rx).
 * Enables direct Android-to-Android discovery, MediaStore auto-gallery receiving,
 * full storage CRUD, direct Flow Chat synchronization, and screen casting with zero PC required.
 */

data class PhoneQuickSendItem(
    val slug: String,
    val uris: List<Uri>,
    val names: List<String>,
    val totalBytes: Long,
    val expiresAtMs: Long,
    val pin: String = "",
    val isPrivate: Boolean = false,
    val maxDownloads: Int = 0,
    val downloads: Int = 0,
    val createdAtMs: Long = System.currentTimeMillis()
)

data class PhoneDropzoneItem(
    val slug: String,
    val title: String,
    val pin: String,
    val expiresAtMs: Long,
    val receivedCount: Int = 0,
    val createdAtMs: Long = System.currentTimeMillis()
)


data class TouchBeamOffer(
    val sessionId: String,
    val senderId: String,
    val senderName: String,
    val senderIp: String,
    val senderPort: Int,
    val fileNames: List<String>,
    val fileCount: Int,
    val totalBytes: Long,
    val status: String = "pending", // pending | accepted | declined | transferring | completed
    val progress: Int = 0,
    val completedCount: Int = 0,
    val currentFile: String = "",
    val speedMbps: Double = 0.0,
    val createdAtMs: Long = System.currentTimeMillis()
)

object PhoneFileServer {
    const val PORT_HTTP = 53413
    private const val PORT_UDP = 53410
    private const val PEER_TTL_MS = 25000L

    private val running = AtomicBoolean(false)
    private val udpListening = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var udpRecvSocket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var appContext: Context? = null
    private val pool = Executors.newCachedThreadPool()

    private const val NSD_SERVICE_TYPE = "_leha-airlink._tcp."
    private val discoveredAndroidPeers = ConcurrentHashMap<String, Pair<MeshDeviceItem, Long>>()
    private val _peersFlow = MutableStateFlow<List<MeshDeviceItem>>(emptyList())
    val peersFlow: StateFlow<List<MeshDeviceItem>> = _peersFlow.asStateFlow()

    private val quickSendLinks = ConcurrentHashMap<String, PhoneQuickSendItem>()
    private val dropzones = ConcurrentHashMap<String, PhoneDropzoneItem>()

    private val touchSessions = ConcurrentHashMap<String, TouchBeamOffer>()
    private val _incomingTouchOffer = MutableStateFlow<TouchBeamOffer?>(null)
    val incomingTouchOffer: StateFlow<TouchBeamOffer?> = _incomingTouchOffer.asStateFlow()

    private var nsdManager: NsdManager? = null
    private var nsdRegListener: NsdManager.RegistrationListener? = null
    private var nsdDiscListener: NsdManager.DiscoveryListener? = null

    fun setTouchOfferDecision(sessionId: String, accepted: Boolean) {
        val cur = touchSessions[sessionId] ?: return
        val next = cur.copy(status = if (accepted) "accepted" else "declined")
        touchSessions[sessionId] = next
        _incomingTouchOffer.value = if (accepted) next else null
    }

    fun clearIncomingTouchOffer() {
        _incomingTouchOffer.value = null
    }

    fun createQuickSendLink(
        context: Context,
        uris: List<Uri>,
        ttlSeconds: Long = 3600L,
        pin: String = "",
        isPrivate: Boolean = false,
        maxDownloads: Int = 0
    ): PhoneQuickSendItem {
        appContext = context.applicationContext
        val slug = UUID.randomUUID().toString().replace("-", "").take(7)
        val names = uris.map { LanBridgeClient.resolveDisplayName(context, it) }
        val total = uris.sumOf { maxOf(0L, LanBridgeClient.resolveFileSize(context, it)) }
        val exp = if (ttlSeconds > 0L) System.currentTimeMillis() + ttlSeconds * 1000L else 0L
        val cleanPin = pin.trim().ifBlank {
            if (isPrivate) (100000 + java.security.SecureRandom().nextInt(900000)).toString() else ""
        }
        val entry = PhoneQuickSendItem(
            slug = slug,
            uris = uris,
            names = names,
            totalBytes = total,
            expiresAtMs = exp,
            pin = cleanPin,
            isPrivate = isPrivate || cleanPin.isNotBlank(),
            maxDownloads = maxOf(0, maxDownloads),
            downloads = 0
        )
        quickSendLinks[slug] = entry
        return entry
    }

    fun listQuickSendLinks(): List<PhoneQuickSendItem> =
        quickSendLinks.values.sortedByDescending { it.createdAtMs }

    fun removeQuickSendLink(slug: String) {
        quickSendLinks.remove(slug)
    }

    fun createPhoneDropzone(
        context: Context,
        title: String = "Instant Dropzone",
        ttlSeconds: Long = 3600L,
        pin: String = "",
        isPrivate: Boolean = false
    ): PhoneDropzoneItem {
        appContext = context.applicationContext
        val slug = UUID.randomUUID().toString().replace("-", "").take(7)
        val exp = if (ttlSeconds > 0L) System.currentTimeMillis() + ttlSeconds * 1000L else 0L
        val cleanPin = pin.trim().ifBlank {
            if (isPrivate) (100000 + java.security.SecureRandom().nextInt(900000)).toString() else ""
        }
        val dz = PhoneDropzoneItem(slug, title.ifBlank { "Instant Dropzone" }, cleanPin, exp, 0)
        dropzones[slug] = dz
        return dz
    }

    fun listPhoneDropzones(): List<PhoneDropzoneItem> =
        dropzones.values.sortedByDescending { it.createdAtMs }

    fun removePhoneDropzone(slug: String) {
        dropzones.remove(slug)
    }

    fun buildPhoneShareUrl(path: String): String {
        val ip = LanBridgeClient.getLocalWifiIp()
        return if (ip.isBlank()) "" else "http://$ip:$PORT_HTTP$path"
    }
    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")
    private val VIDEO_EXTS = setOf("mp4", "mov", "m4v", "mkv", "webm", "avi", "3gp")

    fun isRunning(): Boolean = running.get()
    fun isUdpListening(): Boolean = udpListening.get()

    fun start(context: Context? = null) {
        if (context != null) appContext = context.applicationContext
        if (!running.compareAndSet(false, true)) return
        acquireMulticastLock()
        pool.execute { acceptLoop() }
        pool.execute { beaconLoop() }
        pool.execute { udpListenLoop() }
        pool.execute { startNsdDiscovery() }
    }

    fun stop() {
        running.set(false)
        udpListening.set(false)
        stopNsdDiscovery()
        releaseMulticastLock()
        try { serverSocket?.close() } catch (_: Exception) {}
        try { udpRecvSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        udpRecvSocket = null
    }

    private fun startNsdDiscovery() {
        val ctx = appContext ?: return
        runCatching {
            val mgr = ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            nsdManager = mgr
            val svcInfo = NsdServiceInfo().apply {
                serviceName = "LEHA_${currentDeviceId().take(8)}"
                serviceType = NSD_SERVICE_TYPE
                port = PORT_HTTP
            }
            val regL = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) {}
                override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {}
                override fun onServiceUnregistered(info: NsdServiceInfo) {}
                override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) {}
            }
            nsdRegListener = regL
            mgr.registerService(svcInfo, NsdManager.PROTOCOL_DNS_SD, regL)

            val discL = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) {}
                override fun onServiceFound(service: NsdServiceInfo) {
                    if (!service.serviceType.contains("leha-airlink", ignoreCase = true)) return
                    if (service.serviceName.contains(currentDeviceId().take(8), ignoreCase = true)) return
                    @Suppress("DEPRECATION")
                    runCatching {
                        mgr.resolveService(service, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, code: Int) {}
                            override fun onServiceResolved(info: NsdServiceInfo) {
                                @Suppress("DEPRECATION")
                                val hostIp = info.host?.hostAddress ?: return
                                if (hostIp == LanBridgeClient.getLocalWifiIp() || hostIp.startsWith("127.")) return
                                val p = if (info.port > 0) info.port else PORT_HTTP
                                pool.execute {
                                    probePeerBlocking(hostIp, p)
                                }
                            }
                        })
                    }
                }
                override fun onServiceLost(service: NsdServiceInfo) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, code: Int) {
                    runCatching { mgr.stopServiceDiscovery(this) }
                }
                override fun onStopDiscoveryFailed(serviceType: String, code: Int) {}
            }
            nsdDiscListener = discL
            mgr.discoverServices(NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discL)
        }
    }

    private fun stopNsdDiscovery() {
        val mgr = nsdManager ?: return
        nsdRegListener?.let { runCatching { mgr.unregisterService(it) } }
        nsdDiscListener?.let { runCatching { mgr.stopServiceDiscovery(it) } }
        nsdRegListener = null
        nsdDiscListener = null
    }

    private fun probePeerBlocking(ip: String, port: Int) {
        val ctx = appContext ?: return
        runCatching {
            val payload = JSONObject().apply {
                put("device_id", currentDeviceId())
                put("name", deviceDisplayName())
                put("device_type", currentDeviceType())
                put("port", PORT_HTTP)
                put("remote_screen_active", AndroidScreenCaster.isCasting())
            }
            val conn = (URL("http://$ip:$port/api/peer/hello").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 900
                readTimeout = 1500
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode in 200..299) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val obj = JSONObject(body)
                val pid = obj.optString("device_id", "")
                if (pid.isNotBlank() && pid != currentDeviceId()) {
                    registerDirectPeer(
                        MeshDeviceItem(
                            deviceId = pid,
                            name = obj.optString("name", ip),
                            deviceType = obj.optString("device_type", "phone"),
                            ip = ip,
                            agentPort = obj.optInt("port", port),
                            mac = "",
                            online = true,
                            isSelf = false,
                            remoteScreenActive = obj.optBoolean("remote_screen_active", false)
                        )
                    )
                }
            }
            conn.disconnect()
        }
    }

    fun getLiveDirectPeers(): List<MeshDeviceItem> {
        val now = System.currentTimeMillis()
        val myId = currentDeviceId()
        val out = ArrayList<MeshDeviceItem>()
        for ((id, pair) in discoveredAndroidPeers.entries) {
            if (id == myId) continue
            val isOnline = (now - pair.second) <= PEER_TTL_MS
            out.add(pair.first.copy(online = isOnline))
        }
        return out
    }

    fun registerDirectPeer(peer: MeshDeviceItem) {
        if (peer.deviceId.isBlank() || peer.deviceId == currentDeviceId()) return
        discoveredAndroidPeers[peer.deviceId] = peer.copy(online = true) to System.currentTimeMillis()
        _peersFlow.value = getLiveDirectPeers()
        appContext?.let { LanBridgeClient.saveKnownAndroidPeer(it, peer) }
    }

    private fun currentDeviceId(): String = appContext?.let { LanBridgeClient.getLocalDeviceId(it) } ?: "android-node"
    private fun currentDeviceType(): String = appContext?.let { LanBridgeClient.getLocalDeviceType(it) } ?: "phone"
    private fun deviceDisplayName(): String = appContext?.let { LanBridgeClient.getLocalDeviceName(it) } ?: "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    private fun hasAllFilesPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else true
    }

    private fun acquireMulticastLock() {
        try {
            val wm = appContext?.applicationContext?.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val lock = wm?.createMulticastLock("leha-airlink-discovery")
            lock?.setReferenceCounted(false)
            lock?.acquire()
            multicastLock = lock
        } catch (_: Exception) {
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    private fun rootDir(): File = Environment.getExternalStorageDirectory()

    private fun collectBroadcastTargets(): List<InetAddress> {
        val targets = LinkedHashSet<InetAddress>()
        try { targets.add(InetAddress.getByName("255.255.255.255")) } catch (_: Exception) {}
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                for (ia in nif.interfaceAddresses) {
                    ia.broadcast?.let { targets.add(it) }
                }
            }
        } catch (_: Exception) {}
        return targets.toList()
    }

    private fun registerWithPairedPcOverHttp() {
        val ctx = appContext ?: return
        val savedUrl = LanBridgeClient.getSavedBridgeUrl(ctx).trim()
        if (savedUrl.isEmpty()) return
        try {
            val uri = Uri.parse(savedUrl)
            val scheme = uri.scheme ?: "http"
            val host = uri.host ?: return
            val authority = if (uri.port > 0) "$host:${uri.port}" else host
            val token = uri.getQueryParameter("t") ?: ""
            val endpoint = "$scheme://$authority/api/mesh/register?t=${URLEncoder.encode(token, "UTF-8")}"
            val payload = JSONObject().apply {
                put("device_id", currentDeviceId())
                put("name", deviceDisplayName())
                put("device_type", currentDeviceType())
                put("port", PORT_HTTP)
                put("agent_active", true)
                put("remote_screen_active", AndroidScreenCaster.isCasting())
            }.toString().toByteArray(Charsets.UTF_8)

            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 2500
                readTimeout = 3500
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(payload) }
            conn.responseCode
            conn.disconnect()
        } catch (_: Exception) {
        }
    }

    private fun beaconLoop() {
        val sock = DatagramSocket().apply { broadcast = true }
        try {
            var tick = 0
            while (running.get()) {
                val payload = JSONObject().apply {
                    put("proto", "LEHA-LINK/1.0")
                    put("kind", "phone_agent")
                    put("device_id", currentDeviceId())
                    put("name", deviceDisplayName())
                    put("device_type", currentDeviceType())
                    put("port", PORT_HTTP)
                    put("version", "1.5.0")
                    put("agent_active", true)
                    put("storage_ready", hasAllFilesPermission())
                    put("remote_screen_active", AndroidScreenCaster.isCasting())
                }.toString().toByteArray(Charsets.UTF_8)

                for (target in collectBroadcastTargets()) {
                    try {
                        sock.send(DatagramPacket(payload, payload.size, target, PORT_UDP))
                    } catch (_: Exception) {
                    }
                }
                if (tick % 3 == 0) {
                    registerWithPairedPcOverHttp()
                }
                tick += 1
                Thread.sleep(1000)
            }
        } catch (_: Exception) {
        } finally {
            sock.close()
        }
    }

    private fun udpListenLoop() {
        var sock: DatagramSocket? = null
        try {
            sock = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(PORT_UDP))
                soTimeout = 1500
            }
            udpRecvSocket = sock
            udpListening.set(true)
            val buf = ByteArray(8192)
            while (running.get()) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val text = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                    val obj = JSONObject(text)
                    if (obj.optString("proto") != "LEHA-LINK/1.0") continue
                    val senderId = obj.optString("device_id", "")
                    if (senderId.isBlank() || senderId == currentDeviceId()) continue
                    val kind = obj.optString("kind", "")
                    val senderIp = pkt.address.hostAddress ?: continue
                    if (kind == "phone_agent") {
                        val peerName = obj.optString("name", senderIp)
                        val dtype = obj.optString("device_type", if (peerName.lowercase().contains("tab")) "tablet" else "phone")
                        val peer = MeshDeviceItem(
                            deviceId = senderId,
                            name = peerName,
                            deviceType = dtype,
                            ip = senderIp,
                            agentPort = obj.optInt("port", PORT_HTTP),
                            mac = "",
                            online = true,
                            isSelf = false,
                            remoteScreenActive = obj.optBoolean("remote_screen_active", false)
                        )
                        registerDirectPeer(peer)
                    }
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        } finally {
            udpListening.set(false)
            try { sock?.close() } catch (_: Exception) {}
        }
    }

    private fun acceptLoop() {
        try {
            val srv = ServerSocket()
            srv.reuseAddress = true
            srv.bind(InetSocketAddress(PORT_HTTP))
            serverSocket = srv
            while (running.get()) {
                val client = srv.accept()
                pool.execute { handleClient(client) }
            }
        } catch (_: Exception) {
        }
    }

    private fun readHttpHeaderBlock(input: InputStream): String? {
        val buf = ByteArrayOutputStream(1024)
        var state = 0
        while (true) {
            val b = input.read()
            if (b == -1) return if (buf.size() > 0) buf.toString("UTF-8") else null
            buf.write(b)
            if (buf.size() > 32768) return null
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) 4 else if (b == '\r'.code) 1 else 0
                else -> 0
            }
            if (state == 4) break
        }
        return buf.toString("UTF-8")
    }

    private fun readBodyBytes(input: InputStream, contentLength: Long, maxBytes: Long = 1048576L): ByteArray {
        val len = contentLength.coerceIn(0L, maxBytes).toInt()
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val r = input.read(buf, off, len - off)
            if (r == -1) break
            off += r
        }
        return if (off == len) buf else buf.copyOf(off)
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            try {
                sock.tcpNoDelay = true
                val input = BufferedInputStream(sock.getInputStream(), 131072)
                val out = sock.getOutputStream()
                val headerBlock = readHttpHeaderBlock(input) ?: return
                val lines = headerBlock.split("\r\n")
                if (lines.isEmpty()) return
                val reqParts = lines[0].split(" ")
                if (reqParts.size < 2) return
                val method = reqParts[0].uppercase()
                val rawTarget = reqParts[1]

                var contentLength = 0L
                var headerFileName = ""
                var headerDropzonePin = ""
                for (i in 1 until lines.size) {
                    val ln = lines[i]
                    val sep = ln.indexOf(':')
                    if (sep > 0) {
                        val hk = ln.substring(0, sep).trim()
                        val hv = ln.substring(sep + 1).trim()
                        when {
                            hk.equals("Content-Length", ignoreCase = true) -> contentLength = hv.toLongOrNull() ?: 0L
                            hk.equals("X-File-Name", ignoreCase = true) -> headerFileName = runCatching { URLDecoder.decode(hv, "UTF-8") }.getOrDefault(hv)
                            hk.equals("X-Dropzone-Pin", ignoreCase = true) -> headerDropzonePin = hv
                        }
                    }
                }

                val qIdx = rawTarget.indexOf('?')
                val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
                val params = parseQuery(if (qIdx >= 0) rawTarget.substring(qIdx + 1) else "")
                val remoteIp = sock.inetAddress?.hostAddress ?: ""

                when {
                    method == "GET" && (path == "/" || path == "/mesh" || path == "/iphone") -> {
                        handleServeWebMeshClient(out)
                    }
                    method == "GET" && path == "/api/mesh/peers" -> {
                        val arr = JSONArray()
                        arr.put(JSONObject().apply {
                            put("device_id", currentDeviceId())
                            put("name", deviceDisplayName())
                            put("device_type", currentDeviceType())
                            put("ip", LanBridgeClient.getLocalWifiIp())
                            put("online", true)
                            put("is_self", true)
                        })
                        for (p in getLiveDirectPeers()) {
                            arr.put(JSONObject().apply {
                                put("device_id", p.deviceId)
                                put("name", p.name)
                                put("device_type", p.deviceType)
                                put("ip", p.ip)
                                put("online", p.online)
                                put("is_self", false)
                            })
                        }
                        sendJson(out, 200, JSONObject().put("ok", true).put("host_name", deviceDisplayName()).put("peers", arr))
                    }
                    method == "POST" && path == "/api/mesh/join" -> {
                        val body = try { JSONObject(String(readBodyBytes(input, contentLength), Charsets.UTF_8)) } catch (_: Exception) { JSONObject() }
                        val pid = body.optString("device_id", "web-$remoteIp")
                        val pName = body.optString("name", "iPhone ($remoteIp)").ifBlank { "iPhone" }
                        val pType = body.optString("device_type", "iphone")
                        if (pid.isNotBlank() && pid != currentDeviceId()) {
                            registerDirectPeer(
                                MeshDeviceItem(
                                    deviceId = pid,
                                    name = pName,
                                    deviceType = pType,
                                    ip = remoteIp,
                                    agentPort = 0,
                                    mac = "",
                                    online = true,
                                    isSelf = false,
                                    remoteScreenActive = false
                                )
                            )
                        }
                        sendJson(out, 200, JSONObject().put("ok", true).put("host_name", deviceDisplayName()).put("device_id", pid))
                    }
                    method == "GET" && path == "/api/fs/info" -> {
                        val obj = JSONObject().apply {
                            put("ok", true)
                            put("device_id", currentDeviceId())
                            put("name", deviceDisplayName())
                            put("device_type", currentDeviceType())
                            put("port", PORT_HTTP)
                            put("version", "1.5.0")
                            put("writable", hasAllFilesPermission())
                            put("storage_ready", hasAllFilesPermission())
                            put("remote_screen_active", AndroidScreenCaster.isCasting())
                        }
                        sendJson(out, 200, obj)
                    }
                    method == "POST" && path == "/api/peer/hello" -> {
                        val body = try { JSONObject(String(readBodyBytes(input, contentLength), Charsets.UTF_8)) } catch (_: Exception) { JSONObject() }
                        val pid = body.optString("device_id", "")
                        if (pid.isNotBlank() && pid != currentDeviceId()) {
                            registerDirectPeer(
                                MeshDeviceItem(
                                    deviceId = pid,
                                    name = body.optString("name", remoteIp),
                                    deviceType = body.optString("device_type", "phone"),
                                    ip = remoteIp,
                                    agentPort = body.optInt("port", PORT_HTTP),
                                    mac = "",
                                    online = true,
                                    isSelf = false,
                                    remoteScreenActive = body.optBoolean("remote_screen_active", false)
                                )
                            )
                        }
                        sendJson(
                            out,
                            200,
                            JSONObject().apply {
                                put("ok", true)
                                put("device_id", currentDeviceId())
                                put("name", deviceDisplayName())
                                put("device_type", currentDeviceType())
                                put("port", PORT_HTTP)
                                put("remote_screen_active", AndroidScreenCaster.isCasting())
                            }
                        )
                    }
                    method == "GET" && path == "/api/fs/list" -> handleList(out, params["path"] ?: "", params["q"] ?: "")
                    method == "GET" && path == "/api/fs/file" -> handleDownload(out, params["path"] ?: "")
                    (method == "PUT" || method == "POST") && path == "/api/fs/upload" ->
                        handleUpload(
                            input = input,
                            out = out,
                            dirRel = params["dir"] ?: "",
                            rawName = params["name"] ?: "file.bin",
                            contentLength = contentLength,
                            autoGallery = params["auto_gallery"] == "1",
                            senderName = params["sender_name"] ?: remoteIp
                        )
                    method == "POST" && path == "/api/fs/mkdir" ->
                        handleMkdir(out, params["dir"] ?: "", params["name"] ?: "")
                    method == "POST" && path == "/api/fs/rename" ->
                        handleRename(out, params["path"] ?: "", params["new_name"] ?: "")
                    method == "POST" && path == "/api/fs/move" ->
                        handleMove(out, params["src"] ?: "", params["dest_dir"] ?: "")
                    method == "POST" && path == "/api/fs/copy" ->
                        handleCopy(out, params["src"] ?: "", params["dest_dir"] ?: "")
                    method == "POST" && path == "/api/fs/delete" ->
                        handleDelete(out, params["path"] ?: "")
                    method == "GET" && path == "/api/flow/messages" -> {
                        val ctx = appContext
                        val arr = if (ctx != null) LocalFlowStore.listMessagesJson(ctx) else JSONArray()
                        sendJson(out, 200, JSONObject().put("ok", true).put("messages", arr))
                    }
                    method == "POST" && path == "/api/flow/text" -> {
                        val ctx = appContext
                        val body = try { JSONObject(String(readBodyBytes(input, contentLength), Charsets.UTF_8)) } catch (_: Exception) { JSONObject() }
                        val item = if (ctx != null) {
                            LocalFlowStore.appendText(
                                context = ctx,
                                text = body.optString("text", ""),
                                senderId = body.optString("sender_id", remoteIp),
                                senderName = body.optString("sender_name", remoteIp),
                                senderType = body.optString("sender_type", "phone"),
                                msgId = body.optString("id", "")
                            )
                        } else null
                        if (ctx != null && item != null && item.senderId != currentDeviceId()) {
                            OfflineOutboxManager.showTransferNotification(ctx, "Flow · ${item.senderName}", item.text)
                            if (!body.optBoolean("relayed", false)) {
                                val relayBody = JSONObject().apply {
                                    put("id", item.id)
                                    put("text", item.text)
                                    put("sender_id", item.senderId)
                                    put("sender_name", item.senderName)
                                    put("sender_type", item.senderType)
                                    put("relayed", true)
                                }.toString().toByteArray(Charsets.UTF_8)
                                for (peer in getLiveDirectPeers()) {
                                    if (!peer.online || peer.deviceType == "iphone" || peer.agentPort <= 0 || peer.ip == remoteIp) continue
                                    pool.execute {
                                        runCatching {
                                            val c = (URL("http://${peer.ip}:${peer.agentPort}/api/flow/text").openConnection() as HttpURLConnection).apply {
                                                requestMethod = "POST"; doOutput = true; connectTimeout = 1500; readTimeout = 2000
                                                setRequestProperty("Content-Type", "application/json")
                                            }
                                            c.outputStream.use { it.write(relayBody) }
                                            c.responseCode; c.disconnect()
                                        }
                                    }
                                }
                            }
                        }
                        val arr = if (ctx != null) LocalFlowStore.listMessagesJson(ctx) else JSONArray()
                        sendJson(out, if (item != null) 200 else 400, JSONObject().put("ok", item != null).put("messages", arr))
                    }
                    (method == "PUT" || method == "POST") && path == "/api/flow/upload" -> {
                        val ctx = appContext
                        val item = if (ctx != null) {
                            LocalFlowStore.appendStreamFile(
                                context = ctx,
                                fileName = params["name"] ?: "attachment.bin",
                                input = input,
                                contentLength = contentLength,
                                senderId = params["sender_id"] ?: remoteIp,
                                senderName = params["sender_name"] ?: remoteIp,
                                senderType = params["sender_type"] ?: "phone",
                                caption = params["caption"] ?: "",
                                msgId = params["id"] ?: ""
                            )
                        } else null
                        if (ctx != null && item != null && item.senderId != currentDeviceId()) {
                            OfflineOutboxManager.showTransferNotification(ctx, "Flow · ${item.senderName}", "Sent file: ${item.fileName}")
                            if (params["relayed"] != "1") {
                                val att = LocalFlowStore.getAttachmentFile(ctx, item.id)
                                if (att != null) {
                                    val srcFile = att.first
                                    for (peer in getLiveDirectPeers()) {
                                        if (!peer.online || peer.deviceType == "iphone" || peer.agentPort <= 0 || peer.ip == remoteIp) continue
                                        pool.execute {
                                            runCatching {
                                                val u = "http://${peer.ip}:${peer.agentPort}/api/flow/upload" +
                                                    "?id=${URLEncoder.encode(item.id, "UTF-8")}" +
                                                    "&sender_id=${URLEncoder.encode(item.senderId, "UTF-8")}" +
                                                    "&sender_name=${URLEncoder.encode(item.senderName, "UTF-8")}" +
                                                    "&sender_type=${URLEncoder.encode(item.senderType, "UTF-8")}" +
                                                    "&name=${URLEncoder.encode(item.fileName, "UTF-8")}" +
                                                    "&relayed=1"
                                                val c = (URL(u).openConnection() as HttpURLConnection).apply {
                                                    requestMethod = "PUT"; doOutput = true; connectTimeout = 2500; readTimeout = 30000
                                                    setFixedLengthStreamingMode(srcFile.length())
                                                    setRequestProperty("Content-Type", "application/octet-stream")
                                                }
                                                BufferedInputStream(FileInputStream(srcFile), 131072).use { fi ->
                                                    BufferedOutputStream(c.outputStream, 131072).use { fo -> fi.copyTo(fo, 131072); fo.flush() }
                                                }
                                                c.responseCode; c.disconnect()
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        sendJson(out, if (item != null) 200 else 500, JSONObject().put("ok", item != null))
                    }
                    method == "GET" && path.startsWith("/api/flow/file/") -> {
                        val ctx = appContext
                        val mid = path.substringAfterLast('/')
                        val att = if (ctx != null) LocalFlowStore.getAttachmentFile(ctx, mid) else null
                        if (att == null) {
                            sendJson(out, 404, JSONObject().put("ok", false).put("error", "Not found"))
                        } else {
                            streamFileToClient(out, att.first)
                        }
                    }
                    method == "POST" && path == "/api/flow/delete" -> {
                        val ctx = appContext
                        val body = try { JSONObject(String(readBodyBytes(input, contentLength), Charsets.UTF_8)) } catch (_: Exception) { JSONObject() }
                        val ok = ctx != null && LocalFlowStore.deleteMessage(ctx, body.optString("id", ""))
                        val arr = if (ctx != null) LocalFlowStore.listMessagesJson(ctx) else JSONArray()
                        sendJson(out, 200, JSONObject().put("ok", ok).put("messages", arr))
                    }
                    method == "GET" && path == "/api/remote/mjpeg" ->
                        handleAndroidMjpegStream(out)
                    method == "POST" && path == "/api/remote/input" ->
                        handleAndroidRemoteInput(input, out, contentLength)
                    method == "GET" && path == "/logo.png" -> handleServeLogo(out)
                    method == "POST" && (path == "/api/touch/offer" || path == "/api/touch/beam") -> {
                        val body = try { JSONObject(String(readBodyBytes(input, contentLength), Charsets.UTF_8)) } catch (_: Exception) { JSONObject() }
                        val sid = body.optString("session_id", UUID.randomUUID().toString().take(10))
                        val pid = body.optString("sender_id", body.optString("device_id", ""))
                        val sName = body.optString("sender_name", body.optString("name", remoteIp))
                        val sPort = body.optInt("sender_port", body.optInt("port", PORT_HTTP))
                        val namesArr = body.optJSONArray("file_names")
                        val fNames = ArrayList<String>()
                        if (namesArr != null) {
                            for (i in 0 until namesArr.length()) {
                                fNames.add(namesArr.optString(i, "File ${i + 1}"))
                            }
                        }
                        val fCount = body.optInt("file_count", fNames.size)
                        val totalBytes = body.optLong("total_bytes", 0L)
                        if (pid.isNotBlank() && pid != currentDeviceId()) {
                            registerDirectPeer(
                                MeshDeviceItem(
                                    deviceId = pid,
                                    name = sName,
                                    deviceType = body.optString("device_type", "phone"),
                                    ip = remoteIp,
                                    agentPort = sPort,
                                    mac = "",
                                    online = true,
                                    isSelf = false,
                                    remoteScreenActive = false
                                )
                            )
                        }
                        val offer = TouchBeamOffer(
                            sessionId = sid,
                            senderId = pid,
                            senderName = sName,
                            senderIp = remoteIp,
                            senderPort = sPort,
                            fileNames = fNames,
                            fileCount = fCount,
                            totalBytes = totalBytes,
                            status = "pending"
                        )
                        touchSessions[sid] = offer
                        _incomingTouchOffer.value = offer
                        appContext?.let { ctx ->
                            val summary = if (fCount > 0) "$fCount file(s) ready — Open LEHA AirLink to Accept" else "Tap to connect with $sName"
                            OfflineOutboxManager.showTransferNotification(ctx, "Touch Beam from $sName", summary)
                        }
                        sendJson(out, 200, JSONObject().put("ok", true).put("session_id", sid).put("name", deviceDisplayName()))
                    }
                    method == "GET" && path == "/api/touch/status" -> {
                        val sid = params["session_id"] ?: ""
                        val sess = touchSessions[sid]
                        if (sess == null) {
                            sendJson(out, 404, JSONObject().put("ok", false).put("status", "unknown"))
                        } else {
                            sendJson(
                                out,
                                200,
                                JSONObject().apply {
                                    put("ok", true)
                                    put("session_id", sess.sessionId)
                                    put("status", sess.status)
                                    put("progress", sess.progress)
                                    put("completed_count", sess.completedCount)
                                    put("total_count", sess.fileCount)
                                }
                            )
                        }
                    }
                    method == "POST" && path == "/api/touch/progress" -> {
                        val body = try { JSONObject(String(readBodyBytes(input, contentLength), Charsets.UTF_8)) } catch (_: Exception) { JSONObject() }
                        val sid = body.optString("session_id", "")
                        val cur = touchSessions[sid]
                        if (cur != null) {
                            val done = body.optBoolean("done", false)
                            val updated = cur.copy(
                                status = if (done) "completed" else "transferring",
                                progress = body.optInt("progress", cur.progress),
                                completedCount = body.optInt("completed_count", cur.completedCount),
                                currentFile = body.optString("current_file", cur.currentFile),
                                speedMbps = body.optDouble("speed_mbps", cur.speedMbps)
                            )
                            touchSessions[sid] = updated
                            _incomingTouchOffer.value = updated
                        }
                        sendJson(out, 200, JSONObject().put("ok", true))
                    }
                    method == "GET" && path.startsWith("/s/") -> handleQuickSendGet(out, path, params)
                    method == "GET" && path.startsWith("/r/") -> handleDropzoneGet(out, path)
                    (method == "POST" || method == "PUT") && path.startsWith("/r/") && path.endsWith("/upload") ->
                        handleDropzoneUpload(
                            input = input,
                            out = out,
                            path = path,
                            headerFileName = headerFileName.ifBlank { params["name"] ?: "" },
                            headerPin = headerDropzonePin.ifBlank { params["pin"] ?: "" },
                            contentLength = contentLength,
                            remoteIp = remoteIp
                        )
                    else -> sendJson(out, 404, JSONObject().put("ok", false).put("error", "Not found"))
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun resolveSafe(relPath: String): File? {
        val base = rootDir().canonicalFile
        val clean = relPath.replace("\\", "/").trimStart('/')
        val target = if (clean.isEmpty()) base else File(base, clean).canonicalFile
        return if (target == base || target.path.startsWith(base.path + File.separator)) target else null
    }

    private fun sanitizeName(raw: String): String {
        val cleaned = raw.replace("\\", "/").substringAfterLast('/').replace(Regex("[<>:\"/\\\\|?*\\x00-\\x1f]"), "_").trim()
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "file_${System.currentTimeMillis()}" else cleaned
    }

    private fun classify(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "jpg", "jpeg", "png", "webp", "gif", "bmp" -> "image"
            "mp4", "mov", "m4v", "mkv", "webm", "avi" -> "video"
            "mp3", "wav", "m4a", "flac", "ogg", "aac" -> "audio"
            "pdf" -> "pdf"
            "txt", "md", "json", "csv", "log", "xml" -> "text"
            "zip", "rar", "7z" -> "archive"
            else -> "file"
        }
    }

    private fun mimeFromExt(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "heic", "heif" -> "image/heic"
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "pdf" -> "application/pdf"
            else -> "application/octet-stream"
        }
    }

    private fun handleList(out: OutputStream, relPath: String, query: String) {
        val target = resolveSafe(relPath)
        if (target == null || !target.exists() || !target.isDirectory) {
            sendJson(out, 404, JSONObject().put("ok", false).put("error", "Directory unavailable"))
            return
        }
        val base = rootDir().canonicalFile
        val qLow = query.trim().lowercase()
        val children = target.listFiles()?.toList() ?: emptyList()
        val sorted = children.sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))

        val entries = JSONArray()
        for (f in sorted) {
            if (f.name.startsWith(".")) continue
            if (qLow.isNotEmpty() && !f.name.lowercase().contains(qLow)) continue
            val rel = f.canonicalFile.path.removePrefix(base.path).trimStart(File.separatorChar).replace(File.separatorChar, '/')
            entries.put(JSONObject().apply {
                put("name", f.name)
                put("path", rel)
                put("is_dir", f.isDirectory)
                put("size", if (f.isDirectory) 0L else f.length())
                put("mtime", f.lastModified() / 1000.0)
                put("category", if (f.isDirectory) "folder" else classify(f.name))
            })
        }

        val cleanRel = target.path.removePrefix(base.path).trimStart(File.separatorChar).replace(File.separatorChar, '/')
        val crumbs = JSONArray().put(JSONObject().put("name", "Bộ nhớ ĐT").put("path", ""))
        if (cleanRel.isNotEmpty()) {
            val acc = ArrayList<String>()
            for (seg in cleanRel.split("/")) {
                acc.add(seg)
                crumbs.put(JSONObject().put("name", seg).put("path", acc.joinToString("/")))
            }
        }

        val resp = JSONObject().apply {
            put("ok", true)
            put("writable", hasAllFilesPermission())
            put("path", cleanRel)
            put("breadcrumbs", crumbs)
            put("entries", entries)
        }
        sendJson(out, 200, resp)
    }

    private fun streamFileToClient(out: OutputStream, target: File) {
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: ${mimeFromExt(target.name)}\r\n" +
            "Content-Length: ${target.length()}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        BufferedInputStream(FileInputStream(target), 131072).use { inp ->
            val buf = ByteArray(131072)
            var n: Int
            while (inp.read(buf).also { n = it } != -1) {
                out.write(buf, 0, n)
            }
        }
        out.flush()
    }

    private fun handleDownload(out: OutputStream, relPath: String) {
        val target = resolveSafe(relPath)
        if (target == null || !target.isFile) {
            sendJson(out, 404, JSONObject().put("ok", false).put("error", "File not found"))
            return
        }
        streamFileToClient(out, target)
    }

    private fun saveIncomingToMediaStore(ctx: Context, safeName: String, input: InputStream, contentLength: Long): String {
        val ext = safeName.substringAfterLast('.', "").lowercase()
        val isImage = ext in IMAGE_EXTS
        val isVideo = ext in VIDEO_EXTS
        val mime = mimeFromExt(safeName)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = ctx.contentResolver
            val collection: Uri
            val relDir: String
            val label: String
            when {
                isImage -> {
                    collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    relDir = "${Environment.DIRECTORY_PICTURES}/LEHA AirLink"
                    label = "Bộ sưu tập/$safeName"
                }
                isVideo -> {
                    collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    relDir = "${Environment.DIRECTORY_MOVIES}/LEHA AirLink"
                    label = "Bộ sưu tập/$safeName"
                }
                else -> {
                    collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    relDir = "${Environment.DIRECTORY_DOWNLOADS}/LEHA AirLink"
                    label = "Tải xuống/$safeName"
                }
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val itemUri = resolver.insert(collection, values) ?: throw IllegalStateException("MediaStore insert failed")
            try {
                resolver.openOutputStream(itemUri)?.use { rawOut ->
                    BufferedOutputStream(rawOut, 262144).use { fos ->
                        val buf = ByteArray(262144)
                        var remaining = contentLength
                        while (remaining > 0) {
                            val r = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                            if (r == -1) break
                            fos.write(buf, 0, r)
                            remaining -= r
                        }
                        fos.flush()
                    }
                } ?: throw IllegalStateException("Cannot open MediaStore stream")
                resolver.update(itemUri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            } catch (ex: Exception) {
                resolver.delete(itemUri, null, null)
                throw ex
            }
            return label
        }

        val baseDir = when {
            isImage -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
            isVideo -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
            else -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        }
        val dir = File(baseDir, "LEHA AirLink").apply { mkdirs() }
        val dest = uniqueChild(dir, safeName)
        BufferedOutputStream(FileOutputStream(dest), 262144).use { fos ->
            val buf = ByteArray(262144)
            var remaining = contentLength
            while (remaining > 0) {
                val r = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (r == -1) break
                fos.write(buf, 0, r)
                remaining -= r
            }
            fos.flush()
        }
        if (isImage || isVideo) {
            MediaScannerConnection.scanFile(ctx, arrayOf(dest.absolutePath), arrayOf(mime), null)
            return "Bộ sưu tập/${dest.name}"
        }
        return "Tải xuống/${dest.name}"
    }

    private fun handleUpload(
        input: InputStream,
        out: OutputStream,
        dirRel: String,
        rawName: String,
        contentLength: Long,
        autoGallery: Boolean,
        senderName: String
    ) {
        val safeName = sanitizeName(rawName)
        val ctx = appContext
        if (autoGallery && ctx != null) {
            try {
                val savedLabel = saveIncomingToMediaStore(ctx, safeName, input, contentLength)
                OfflineOutboxManager.showTransferNotification(ctx, "Đã nhận từ $senderName", savedLabel)
                sendJson(out, 200, JSONObject().put("ok", true).put("saved_as", savedLabel))
            } catch (ex: Exception) {
                sendJson(out, 500, JSONObject().put("ok", false).put("error", ex.message ?: "Write failed"))
            }
            return
        }

        val targetDir = resolveSafe(dirRel)
        if (targetDir == null) {
            sendJson(out, 400, JSONObject().put("ok", false).put("error", "Invalid destination directory"))
            return
        }
        if (!targetDir.exists()) targetDir.mkdirs()

        val dest = uniqueChild(targetDir, safeName)
        val tmp = File(targetDir, dest.name + ".airlink_part")
        try {
            BufferedOutputStream(FileOutputStream(tmp), 262144).use { fos ->
                val buf = ByteArray(262144)
                var remaining = contentLength
                while (remaining > 0) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val r = input.read(buf, 0, toRead)
                    if (r == -1) break
                    fos.write(buf, 0, r)
                    remaining -= r
                }
                fos.flush()
            }
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            if (ctx != null) {
                OfflineOutboxManager.showTransferNotification(ctx, "Đã nhận tệp từ $senderName", dest.name)
            }
            sendJson(out, 200, JSONObject().put("ok", true).put("saved_as", dest.name))
        } catch (ex: Exception) {
            tmp.delete()
            sendJson(out, 500, JSONObject().put("ok", false).put("error", ex.message ?: "Write failed"))
        }
    }

    private fun handleMkdir(out: OutputStream, parentRel: String, rawName: String) {
        val parent = resolveSafe(parentRel)
        val safeName = sanitizeName(rawName)
        if (parent == null || !parent.exists()) {
            sendJson(out, 400, JSONObject().put("ok", false).put("error", "Parent folder not found"))
            return
        }
        val created = File(parent, safeName)
        if (created.exists() || created.mkdirs()) {
            sendJson(out, 200, JSONObject().put("ok", true).put("name", safeName))
        } else {
            sendJson(out, 500, JSONObject().put("ok", false).put("error", "Failed to create folder"))
        }
    }

    private fun uniqueChild(parent: File, rawName: String): File {
        val safe = sanitizeName(rawName)
        var dest = File(parent, safe)
        if (!dest.exists()) return dest
        val dot = safe.lastIndexOf('.')
        val stem = if (dot > 0) safe.substring(0, dot) else safe
        val ext = if (dot > 0) safe.substring(dot) else ""
        var idx = 2
        while (dest.exists()) {
            dest = File(parent, "$stem ($idx)$ext")
            idx += 1
        }
        return dest
    }

    private fun copyRecursive(src: File, dst: File) {
        if (src.isDirectory) {
            if (!dst.exists()) dst.mkdirs()
            val children = src.listFiles() ?: return
            for (child in children) {
                copyRecursive(child, File(dst, child.name))
            }
        } else {
            src.copyTo(dst, overwrite = true)
        }
    }

    private fun handleRename(out: OutputStream, relPath: String, newName: String) {
        val base = rootDir().canonicalFile
        val target = resolveSafe(relPath)
        if (target == null || !target.exists() || target == base) {
            sendJson(out, 400, JSONObject().put("ok", false).put("error", "Invalid item for rename"))
            return
        }
        val safe = sanitizeName(newName)
        val parent = target.parentFile
        if (parent == null) {
            sendJson(out, 400, JSONObject().put("ok", false).put("error", "Cannot resolve parent folder"))
            return
        }
        val dest = File(parent, safe)
        if (dest.exists() && dest != target) {
            sendJson(out, 409, JSONObject().put("ok", false).put("error", "Name already exists"))
            return
        }
        if (target.renameTo(dest)) {
            sendJson(out, 200, JSONObject().put("ok", true).put("name", dest.name))
        } else {
            sendJson(out, 500, JSONObject().put("ok", false).put("error", "Rename failed"))
        }
    }

    private fun handleMove(out: OutputStream, srcRel: String, destDirRel: String) {
        val base = rootDir().canonicalFile
        val src = resolveSafe(srcRel)
        val destDir = resolveSafe(destDirRel)
        if (src == null || !src.exists() || src == base) {
            sendJson(out, 400, JSONObject().put("ok", false).put("error", "Source item not found"))
            return
        }
        if (destDir == null || !destDir.isDirectory) {
            sendJson(out, 400, JSONObject().put("ok", false).put("error", "Destination directory invalid"))
            return
        }
        if (src.isDirectory && (destDir == src || destDir.path.startsWith(src.path + File.separator))) {
            sendJson(out, 400, JSONObject().put("ok", false).put("error", "Cannot move folder into itself"))
            return
        }
        val dest = uniqueChild(destDir, src.name)
        try {
            if (src.renameTo(dest)) {
                sendJson(out, 200, JSONObject().put("ok", true).put("name", dest.name))
                return
            }
            copyRecursive(src, dest)
            src.deleteRecursively()
            sendJson(out, 200, JSONObject().put("ok", true).put("name", dest.name))
        } catch (ex: Exception) {
            sendJson(out, 500, JSONObject().put("ok", false).put("error", ex.message ?: "Move failed"))
        }
    }

    private fun handleCopy(out: OutputStream, srcRel: String, destDirRel: String) {
        val src = resolveSafe(srcRel)
        val destDir = resolveSafe(destDirRel)
        if (src == null || !src.exists()) {
            sendJson(out, 400, JSONObject().put("ok", false).put("error", "Source item not found"))
            return
        }
        if (destDir == null || !destDir.isDirectory) {
            sendJson(out, 400, JSONObject().put("ok", false).put("error", "Destination directory invalid"))
            return
        }
        if (src.isDirectory && (destDir == src || destDir.path.startsWith(src.path + File.separator))) {
            sendJson(out, 400, JSONObject().put("ok", false).put("error", "Cannot copy folder into itself"))
            return
        }
        val dest = uniqueChild(destDir, src.name)
        try {
            copyRecursive(src, dest)
            sendJson(out, 200, JSONObject().put("ok", true).put("name", dest.name))
        } catch (ex: Exception) {
            sendJson(out, 500, JSONObject().put("ok", false).put("error", ex.message ?: "Copy failed"))
        }
    }

    private fun handleDelete(out: OutputStream, relPath: String) {
        val base = rootDir().canonicalFile
        val target = resolveSafe(relPath)
        if (target == null || !target.exists() || target == base) {
            sendJson(out, 400, JSONObject().put("ok", false).put("error", "Invalid item for deletion"))
            return
        }
        val deleted = if (target.isDirectory) target.deleteRecursively() else target.delete()
        if (deleted) {
            sendJson(out, 200, JSONObject().put("ok", true))
        } else {
            sendJson(out, 500, JSONObject().put("ok", false).put("error", "Delete failed"))
        }
    }

    private fun handleAndroidMjpegStream(out: OutputStream) {
        if (!AndroidScreenCaster.isCasting()) {
            sendJson(out, 503, JSONObject().put("ok", false).put("error", "Thiết bị chưa bật chia sẻ màn hình."))
            return
        }
        val hdr = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: multipart/x-mixed-replace; boundary=lehafrm\r\n" +
            "Cache-Control: no-store, no-cache\r\n" +
            "Connection: close\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.UTF_8))
        out.flush()
        try {
            while (running.get() && AndroidScreenCaster.isCasting()) {
                val frame = AndroidScreenCaster.getLatestJpeg()
                if (frame != null && frame.isNotEmpty()) {
                    val part = "--lehafrm\r\nContent-Type: image/jpeg\r\nContent-Length: ${frame.size}\r\n\r\n"
                    out.write(part.toByteArray(Charsets.UTF_8))
                    out.write(frame)
                    out.write("\r\n".toByteArray(Charsets.UTF_8))
                    out.flush()
                }
                Thread.sleep(65)
            }
        } catch (_: Exception) {
        }
    }

    private fun handleAndroidRemoteInput(input: InputStream, out: OutputStream, contentLength: Long) {
        val body = try { JSONObject(String(readBodyBytes(input, contentLength, 65536L), Charsets.UTF_8)) } catch (_: Exception) { JSONObject() }
        if (!LehaRemoteAccessibilityService.isEnabled()) {
            sendJson(out, 403, JSONObject().put("ok", false).put("error", "Chưa bật quyền Trợ năng (LEHA AirLink Remote Control) trên thiết bị."))
            return
        }
        val kind = body.optString("kind", "").lowercase()
        val ok = when (kind) {
            "tap", "mouse_tap_abs" -> LehaRemoteAccessibilityService.performTap(
                body.optDouble("nx", 0.5).toFloat(),
                body.optDouble("ny", 0.5).toFloat()
            )
            "swipe" -> LehaRemoteAccessibilityService.performSwipe(
                body.optDouble("nx1", 0.5).toFloat(),
                body.optDouble("ny1", 0.5).toFloat(),
                body.optDouble("nx2", 0.5).toFloat(),
                body.optDouble("ny2", 0.5).toFloat()
            )
            "key" -> LehaRemoteAccessibilityService.performGlobalKey(body.optString("key", ""))
            else -> false
        }
        sendJson(out, if (ok) 200 else 400, JSONObject().put("ok", ok))
    }

    private fun handleServeWebMeshClient(out: OutputStream) {
        val host = escapeHtml(deviceDisplayName())
        val htmlDoc = """<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover"/>
<meta name="apple-mobile-web-app-capable" content="yes"/>
<meta name="apple-mobile-web-app-title" content="LEHA AirLink"/>
<title>LEHA AirLink · iPhone &amp; Mesh Flow</title>
<link rel="icon" href="/logo.png"/>
<link rel="apple-touch-icon" href="/logo.png"/>
<style>
  :root{--bg:#060e1a;--card:rgba(13,25,44,.9);--panel:rgba(6,14,26,.78);--line:rgba(148,163,184,.18);--ink:#f8fafc;--muted:#94a3b8;--teal:#14b8a6;--sky:#38bdf8;}
  *{box-sizing:border-box}
  body{margin:0;min-height:100vh;display:flex;flex-direction:column;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;color:var(--ink);background:radial-gradient(800px 420px at 50% -10%,rgba(20,184,166,.26),transparent 62%),var(--bg)}
  .top{padding:max(14px,env(safe-area-inset-top)) 16px 12px;background:rgba(8,18,34,.92);border-bottom:1px solid var(--line);display:flex;align-items:center;justify-content:space-between;gap:10px;position:sticky;top:0;z-index:10;backdrop-filter:blur(16px)}
  .brand{display:flex;align-items:center;gap:10px}
  .brand img{width:36px;height:36px;border-radius:10px}
  .bt{font-weight:800;font-size:16px}.bs{font-size:11.5px;color:#5eead4;font-weight:600}
  .name-btn{background:rgba(56,189,248,.14);border:1px solid rgba(56,189,248,.34);color:#e0f2fe;border-radius:999px;padding:6px 12px;font-size:12px;font-weight:700;cursor:pointer}
  .peers{display:flex;gap:8px;overflow-x:auto;padding:10px 16px;border-bottom:1px solid var(--line);background:rgba(7,16,30,.72)}
  .pchip{display:inline-flex;align-items:center;gap:6px;padding:6px 11px;border-radius:999px;background:rgba(20,184,166,.16);border:1px solid rgba(45,212,191,.36);font-size:12px;font-weight:700;white-space:nowrap;color:#ccfbf1}
  .pchip .dot{width:7px;height:7px;border-radius:50%;background:#2dd4bf}
  .feed{flex:1;padding:14px 16px;display:flex;flex-direction:column;gap:10px;max-width:740px;width:100%;margin:0 auto}
  .msg{max-width:86%;padding:10px 13px;border-radius:16px;background:var(--card);border:1px solid var(--line);align-self:flex-start}
  .msg.me{align-self:flex-end;background:linear-gradient(135deg,rgba(15,118,110,.45),rgba(14,165,233,.32));border-color:rgba(45,212,191,.42)}
  .ms{font-size:11px;font-weight:700;color:#5eead4;margin-bottom:4px}
  .mt{font-size:14px;line-height:1.45;word-break:break-word;white-space:pre-wrap}
  .mf{margin-top:6px;display:flex;flex-direction:column;gap:6px}
  .mf img{max-width:240px;border-radius:12px;border:1px solid var(--line)}
  .dl{display:inline-block;padding:7px 12px;border-radius:10px;background:rgba(45,212,191,.2);border:1px solid rgba(45,212,191,.4);color:#99f6e4;text-decoration:none;font-size:12.5px;font-weight:700;width:fit-content}
  .bar{position:sticky;bottom:0;padding:10px 12px max(12px,env(safe-area-inset-bottom));background:rgba(8,18,34,.96);border-top:1px solid var(--line);display:flex;gap:8px;align-items:center}
  .bar-in{max-width:740px;width:100%;margin:0 auto;display:flex;gap:8px;align-items:center}
  .ico-btn{width:42px;height:42px;border-radius:12px;border:1px solid var(--line);background:var(--panel);color:#5eead4;font-size:18px;display:grid;place-items:center;cursor:pointer;flex-shrink:0}
  .txt{flex:1;padding:11px 14px;border-radius:12px;border:1px solid var(--line);background:var(--panel);color:var(--ink);font-size:14.5px;outline:none}
  .send{padding:11px 16px;border-radius:12px;border:none;background:linear-gradient(135deg,#14b8a6,#0ea5e9);color:#041322;font-weight:800;font-size:14px;cursor:pointer}
  .prog{position:fixed;left:16px;right:16px;bottom:76px;max-width:520px;margin:0 auto;background:#0d1e36;border:1px solid #2dd4bf;border-radius:12px;padding:10px 14px;font-size:13px;display:none}
</style>
</head>
<body>
<header class="top">
  <div class="brand"><img src="/logo.png" alt="LEHA"/><div><div class="bt">LEHA AirLink Mesh</div><div class="bs">Connected to $host</div></div></div>
  <button class="name-btn" id="nameBtn">iPhone</button>
</header>
<div class="peers" id="peersRow"></div>
<main class="feed" id="feed"></main>
<div class="prog" id="prog"></div>
<footer class="bar">
  <div class="bar-in">
    <label class="ico-btn" title="Send Photos/Videos"><input id="mediaIn" type="file" accept="image/*,video/*" multiple style="display:none"/>🖼</label>
    <label class="ico-btn" title="Send Any File"><input id="fileIn" type="file" multiple style="display:none"/>📎</label>
    <input class="txt" id="msgIn" placeholder="Message &amp; share across all devices..."/>
    <button class="send" id="sendBtn">Send</button>
  </div>
</footer>
<script>
(function(){
  const isIOS = /iPhone|iPad|iPod/i.test(navigator.userAgent);
  let myId = localStorage.getItem("leha_web_id") || ("web-" + Math.random().toString(36).slice(2,10));
  localStorage.setItem("leha_web_id", myId);
  let myName = localStorage.getItem("leha_web_name") || (isIOS ? "iPhone" : "Web Device");
  const myType = isIOS ? "iphone" : "phone";
  const nameBtn = document.getElementById("nameBtn");
  nameBtn.textContent = myName;
  nameBtn.onclick = () => {
    const next = prompt("Your device name on LEHA Mesh:", myName);
    if (next && next.trim()) { myName = next.trim(); localStorage.setItem("leha_web_name", myName); nameBtn.textContent = myName; joinMesh(); }
  };

  async function joinMesh() {
    try {
      await fetch("/api/mesh/join", { method:"POST", headers:{"Content-Type":"application/json"}, body:JSON.stringify({device_id:myId, name:myName, device_type:myType}) });
    } catch(_){}
  }

  let lastSig = "";
  async function syncAll() {
    try {
      const [pr, mr] = await Promise.all([fetch("/api/mesh/peers"), fetch("/api/flow/messages")]);
      const pd = await pr.json();
      const peersRow = document.getElementById("peersRow");
      peersRow.innerHTML = (pd.peers || []).filter(p => p.online).map(p =>
        '<span class="pchip"><span class="dot"></span>' + (p.name || "Device").replace(/</g,"&lt;") + '</span>'
      ).join("");
      const md = await mr.json();
      const msgs = md.messages || [];
      const sig = msgs.length + ":" + (msgs.length ? msgs[msgs.length-1].id : "");
      if (sig !== lastSig) {
        lastSig = sig;
        const feed = document.getElementById("feed");
        feed.innerHTML = msgs.map(m => {
          const mine = m.sender_id === myId;
          let media = "";
          if (m.has_file) {
            const url = "/api/flow/file/" + encodeURIComponent(m.id);
            const img = m.kind === "image" ? '<img src="'+url+'" loading="lazy"/>' : '';
            media = '<div class="mf">' + img + '<a class="dl" href="'+url+'" download="'+(m.file_name||"file").replace(/"/g,"")+'">⬇ '+(m.file_name||"Download").replace(/</g,"&lt;")+'</a></div>';
          }
          const txt = m.text ? '<div class="mt">'+m.text.replace(/</g,"&lt;")+'</div>' : '';
          return '<div class="msg'+(mine?' me':'')+'"><div class="ms">'+(m.sender_name||"Device").replace(/</g,"&lt;")+'</div>'+txt+media+'</div>';
        }).join("") || '<div style="text-align:center;color:#64748b;margin-top:40px">Connected to LEHA AirLink Mesh! Send a message, photo, or file below.</div>';
        window.scrollTo(0, document.body.scrollHeight);
      }
    } catch(_){}
  }

  async function sendText() {
    const inp = document.getElementById("msgIn");
    const text = inp.value.trim();
    if (!text) return;
    inp.value = "";
    await fetch("/api/flow/text", {
      method:"POST", headers:{"Content-Type":"application/json"},
      body:JSON.stringify({text, sender_id:myId, sender_name:myName, sender_type:myType})
    });
    syncAll();
  }

  async function sendFiles(list) {
    const arr = Array.from(list || []);
    if (!arr.length) return;
    const prog = document.getElementById("prog");
    prog.style.display = "block";
    for (let i = 0; i < arr.length; i++) {
      const f = arr[i];
      await new Promise((res) => {
        const xhr = new XMLHttpRequest();
        const t0 = performance.now();
        const url = "/api/flow/upload?name="+encodeURIComponent(f.name)+"&sender_id="+encodeURIComponent(myId)+"&sender_name="+encodeURIComponent(myName)+"&sender_type="+encodeURIComponent(myType);
        xhr.open("POST", url, true);
        xhr.setRequestHeader("Content-Type", "application/octet-stream");
        xhr.upload.onprogress = (e) => {
          if (!e.lengthComputable) return;
          const pct = Math.round(e.loaded * 100 / e.total);
          const mb = ((e.loaded / 1048576) / Math.max(0.05, (performance.now() - t0)/1000)).toFixed(1);
          prog.textContent = "Sending ("+(i+1)+"/"+arr.length+"): "+f.name+" · "+pct+"% ("+mb+" MB/s)";
        };
        xhr.onload = xhr.onerror = () => res();
        xhr.send(f);
      });
      syncAll();
    }
    prog.style.display = "none";
  }

  document.getElementById("sendBtn").onclick = sendText;
  document.getElementById("msgIn").addEventListener("keydown", (e) => { if (e.key === "Enter") sendText(); });
  document.getElementById("mediaIn").onchange = (e) => { sendFiles(e.target.files); e.target.value = ""; };
  document.getElementById("fileIn").onchange = (e) => { sendFiles(e.target.files); e.target.value = ""; };

  joinMesh();
  syncAll();
  setInterval(joinMesh, 12000);
  setInterval(syncAll, 1400);
})();
</script>
</body>
</html>"""
        sendHtml(out, 200, htmlDoc)
    }

    private fun handleServeLogo(out: OutputStream) {
        val ctx = appContext ?: return
        runCatching {
            val bytes = ctx.resources.openRawResource(R.raw.leha_brand_logo).use { it.readBytes() }
            val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: image/png\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Cache-Control: public, max-age=86400\r\n" +
                "Connection: close\r\n\r\n"
            out.write(header.toByteArray(Charsets.UTF_8))
            out.write(bytes)
            out.flush()
        }
    }

    private fun sendHtml(out: OutputStream, status: Int, htmlText: String) {
        val body = htmlText.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $status OK\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(body)
        out.flush()
    }

    private fun escapeHtml(raw: String): String =
        raw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun fmtBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format("%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format("%.1f MB", mb)
        return String.format("%.2f GB", mb / 1024.0)
    }

    private fun portalShell(pageTitle: String, badge: String, heading: String, subtitle: String, innerHtml: String): String {
        return """<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover"/>
<title>${escapeHtml(pageTitle)}</title>
<link rel="icon" href="/logo.png"/>
<style>
  :root{
    --bg:#060d18;
    --card:rgba(13,24,42,.86);
    --panel:rgba(7,15,29,.72);
    --line:rgba(148,163,184,.16);
    --line-hi:rgba(45,212,191,.42);
    --ink:#f8fafc;
    --muted:#94a3b8;
    --teal:#14b8a6;
    --sky:#38bdf8;
    --ok:#10b981;
    --err:#fb7185;
  }
  *{box-sizing:border-box}
  body{
    margin:0;min-height:100vh;padding:max(20px,4vh) 14px 36px;
    font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,Inter,sans-serif;
    color:var(--ink);
    background:
      radial-gradient(900px 480px at 50% -10%,rgba(20,184,166,.26),transparent 60%),
      radial-gradient(700px 420px at 90% 10%,rgba(56,189,248,.18),transparent 55%),
      linear-gradient(180deg,#081526 0%,var(--bg) 100%);
  }
  .wrap{width:100%;max-width:640px;margin:0 auto}
  .card{
    background:var(--card);border:1px solid var(--line);border-radius:26px;
    padding:22px 20px;backdrop-filter:blur(18px);-webkit-backdrop-filter:blur(18px);
    box-shadow:0 28px 70px rgba(0,0,0,.52),inset 0 1px 0 rgba(255,255,255,.06);
  }
  .brand{display:flex;align-items:center;gap:14px}
  .logo{
    width:52px;height:52px;border-radius:15px;object-fit:contain;padding:5px;
    background:linear-gradient(145deg,rgba(20,184,166,.18),rgba(56,189,248,.1));
    border:1px solid var(--line);flex-shrink:0;
  }
  .pill{
    display:inline-flex;align-items:center;gap:6px;padding:4px 10px;border-radius:999px;
    background:rgba(20,184,166,.14);border:1px solid rgba(45,212,191,.28);
    font-size:11px;font-weight:700;letter-spacing:.06em;text-transform:uppercase;color:#5eead4;
  }
  .dot{width:7px;height:7px;border-radius:50%;background:#2dd4bf;box-shadow:0 0 8px #2dd4bf}
  h1{margin:6px 0 0;font-size:24px;line-height:1.18;letter-spacing:-.02em}
  .sub{margin:12px 0 18px;font-size:13.5px;line-height:1.5;color:var(--muted)}
  .hero-btn{
    display:flex;align-items:center;justify-content:center;gap:8px;width:100%;
    padding:13px 18px;border-radius:14px;border:none;text-decoration:none;cursor:pointer;
    background:linear-gradient(135deg,#14b8a6,#0ea5e9);color:#041322;
    font-weight:800;font-size:14.5px;margin-bottom:14px;
    box-shadow:0 10px 26px rgba(14,165,233,.28);
  }
  .hero-btn:active{transform:scale(.99)}
  .file-row{
    display:flex;align-items:center;gap:12px;padding:11px 12px;border-radius:16px;
    background:var(--panel);border:1px solid var(--line);margin-bottom:10px;
  }
  .thumb{
    width:46px;height:46px;border-radius:11px;object-fit:cover;flex-shrink:0;
    border:1px solid var(--line);background:#0a1628;
  }
  .badge-ico{
    width:46px;height:46px;border-radius:11px;display:grid;place-items:center;flex-shrink:0;
    font-size:11px;font-weight:800;letter-spacing:.04em;color:#e0f2fe;
    background:linear-gradient(145deg,rgba(56,189,248,.22),rgba(20,184,166,.16));
    border:1px solid rgba(56,189,248,.24);
  }
  .fmeta{flex:1;min-width:0}
  .fname{font-size:13.8px;font-weight:650;word-break:break-word;line-height:1.3}
  .fsize{font-size:12px;color:var(--muted);margin-top:3px}
  .dl-btn{
    padding:9px 14px;border-radius:11px;text-decoration:none;white-space:nowrap;flex-shrink:0;
    background:rgba(45,212,191,.16);border:1px solid rgba(45,212,191,.36);
    color:#99f6e4;font-weight:700;font-size:12.5px;
  }
  .dl-btn:hover{background:rgba(45,212,191,.26)}
  .picker-grid{display:grid;grid-template-columns:1fr 1fr;gap:10px;margin-bottom:12px}
  .pick-tile{
    display:flex;flex-direction:column;align-items:center;justify-content:center;text-align:center;
    padding:20px 12px;border-radius:18px;border:1.5px dashed rgba(56,189,248,.42);
    background:linear-gradient(160deg,rgba(14,165,233,.11),rgba(20,184,166,.08));
    cursor:pointer;transition:all .16s ease;user-select:none;
  }
  .pick-tile:hover,.pick-tile.over{border-color:#2dd4bf;background:rgba(20,184,166,.18);transform:translateY(-1px)}
  .pick-ico{
    width:42px;height:42px;border-radius:13px;display:grid;place-items:center;margin-bottom:9px;
    background:linear-gradient(135deg,#14b8a6,#0ea5e9);color:#041322;font-size:18px;font-weight:900;
  }
  .pick-t{font-size:13.5px;font-weight:750;color:#f8fafc}
  .pick-s{font-size:11.5px;color:var(--muted);margin-top:3px}
  .folder-btn{
    display:none;width:100%;padding:10px 14px;border-radius:12px;margin-bottom:12px;
    border:1px solid var(--line);background:rgba(255,255,255,.04);color:#cbd5e1;
    font-size:12.5px;font-weight:650;cursor:pointer;text-align:center;
  }
  .pin-in{
    width:100%;padding:11px 14px;border-radius:12px;margin-bottom:12px;
    border:1px solid var(--line);background:var(--panel);color:var(--ink);font-size:14px;
  }
  .summary-bar{
    display:none;align-items:center;justify-content:space-between;gap:10px;
    padding:10px 13px;border-radius:12px;margin-bottom:10px;
    background:rgba(16,185,129,.12);border:1px solid rgba(16,185,129,.3);font-size:12.5px;font-weight:650;color:#a7f3d0;
  }
  .q-list{display:grid;gap:8px}
  .q-item{background:var(--panel);border:1px solid var(--line);border-radius:14px;padding:10px 12px}
  .q-top{display:flex;justify-content:space-between;align-items:center;gap:8px;font-size:13px;margin-bottom:6px}
  .q-name{font-weight:600;word-break:break-word}
  .q-stat{font-size:12px;font-weight:700;color:#38bdf8;white-space:nowrap}
  .bar{height:6px;border-radius:999px;background:rgba(148,163,184,.18);overflow:hidden}
  .fill{height:100%;width:0%;background:linear-gradient(90deg,#14b8a6,#38bdf8);transition:width .12s}
  .retry-btn{
    margin-top:6px;padding:5px 10px;border-radius:8px;border:1px solid rgba(251,113,133,.4);
    background:rgba(251,113,133,.14);color:#fecdd3;font-size:11.5px;font-weight:700;cursor:pointer;
  }
  .foot{
    margin-top:20px;padding-top:14px;border-top:1px solid var(--line);
    display:flex;flex-wrap:wrap;justify-content:space-between;gap:8px;font-size:12px;color:#64748b;
  }
  .foot a{color:#94a3b8;text-decoration:none}
</style>
</head>
<body>
<div class="wrap">
  <main class="card">
    <div class="brand">
      <img class="logo" src="/logo.png" alt="LEHA AirLink"/>
      <div>
        <span class="pill"><span class="dot"></span>${escapeHtml(badge)}</span>
        <h1>${escapeHtml(heading)}</h1>
      </div>
    </div>
    <p class="sub">${escapeHtml(subtitle)}</p>
    $innerHtml
    <footer class="foot">
      <span>LEHA AirLink v1.5.0 · by LEHA</span>
      <span>Copyright © 2026 Le Ha</span>
    </footer>
  </main>
</div>
</body>
</html>"""
    }

    private fun formatRemainingMs(expiresAtMs: Long): String {
        if (expiresAtMs <= 0L) return "No expiration"
        val remSec = (expiresAtMs - System.currentTimeMillis()) / 1000L
        if (remSec <= 0L) return "Expired"
        if (remSec < 3600L) return "${maxOf(1L, remSec / 60L)}m left"
        if (remSec < 86400L) return "${remSec / 3600L}h ${(remSec % 3600L) / 60L}m left"
        return "${remSec / 86400L}d ${(remSec % 86400L) / 3600L}h left"
    }

    private fun handleQuickSendGet(out: OutputStream, path: String, params: Map<String, String>) {
        val parts = path.split("/").filter { it.isNotBlank() }
        if (parts.size < 2) {
            sendHtml(out, 404, portalShell("Not Found — LEHA AirLink", "Link Unavailable", "Link Not Found", "This link does not exist.", ""))
            return
        }
        val slug = parts[1]
        val entry = quickSendLinks[slug]
        val isBurned = entry != null && entry.maxDownloads > 0 && entry.downloads >= entry.maxDownloads
        if (entry == null || isBurned || (entry.expiresAtMs > 0L && System.currentTimeMillis() > entry.expiresAtMs)) {
            val msg = if (isBurned) "This one-time / limited link has reached its download limit." else "This shared link has expired or been revoked by the sender."
            sendHtml(out, 410, portalShell("Link Unavailable — LEHA AirLink", "Closed", if (isBurned) "Limit Reached" else "Link Expired", msg, ""))
            return
        }
        val ctx = appContext ?: return
        val suppliedPin = (params["pin"] ?: "").trim()
        val pinValid = entry.pin.isBlank() || suppliedPin == entry.pin
        val pinQuery = if (entry.pin.isNotBlank()) "?pin=${URLEncoder.encode(entry.pin, "UTF-8")}" else ""

        // Enforce Private Lock Screen before exposing ANY file, thumbnail, or filename!
        if (!pinValid) {
            if (parts.size >= 3) {
                sendJson(out, 403, JSONObject().put("ok", false).put("error", "Private passcode required"))
                return
            }
            val errHint = if (suppliedPin.isNotBlank()) """<div style="color:#fda4af;font-size:12.5px;margin-top:8px;font-weight:700">Incorrect passcode. Try again.</div>""" else ""
            val quotaTxt = if (entry.maxDownloads > 0) " · ${maxOf(0, entry.maxDownloads - entry.downloads)}/${entry.maxDownloads} DL left" else ""
            val lockHtml = """<form method="GET" action="/s/$slug">
              <input class="pin-in" type="password" name="pin" placeholder="Enter private passcode / PIN" required/>
              <button class="hero-btn" type="submit">Unlock Private Share</button>
              $errHint
            </form>"""
            sendHtml(
                out,
                200,
                portalShell(
                    pageTitle = "Private Share — LEHA AirLink",
                    badge = "🔒 Private · ${formatRemainingMs(entry.expiresAtMs)}$quotaTxt",
                    heading = "Private Share Locked",
                    subtitle = "Filenames and contents are hidden by the sender. Enter the passcode to unlock.",
                    innerHtml = lockHtml
                )
            )
            return
        }

        // Serve single file download: /s/<slug>/file/<i>
        if (parts.size >= 4 && parts[2] == "file") {
            val idx = parts[3].toIntOrNull() ?: -1
            if (idx !in entry.uris.indices) {
                sendJson(out, 404, JSONObject().put("ok", false).put("error", "File not found"))
                return
            }
            val uri = entry.uris[idx]
            val fname = entry.names.getOrElse(idx) { "file.bin" }
            val size = LanBridgeClient.resolveFileSize(ctx, uri)
            val safeAscii = fname.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val encName = URLEncoder.encode(fname, "UTF-8").replace("+", "%20")
            val hdr = StringBuilder()
                .append("HTTP/1.1 200 OK\r\n")
                .append("Content-Type: ${mimeFromExt(fname)}\r\n")
                .append("Content-Disposition: attachment; filename=\"$safeAscii\"; filename*=UTF-8''$encName\r\n")
            if (size >= 0L) hdr.append("Content-Length: $size\r\n")
            hdr.append("Connection: close\r\n\r\n")
            synchronized(quickSendLinks) { quickSendLinks[slug]?.let { quickSendLinks[slug] = it.copy(downloads = it.downloads + 1) } }
            out.write(hdr.toString().toByteArray(Charsets.UTF_8))
            ctx.contentResolver.openInputStream(uri)?.use { rawIn ->
                BufferedInputStream(rawIn, 262144).use { inp ->
                    val buf = ByteArray(262144)
                    var n: Int
                    while (inp.read(buf).also { n = it } != -1) {
                        out.write(buf, 0, n)
                    }
                }
            }
            out.flush()
            return
        }

        // Serve fast JPEG thumbnail for shared images: /s/<slug>/thumb/<i>
        if (parts.size >= 4 && parts[2] == "thumb") {
            val idx = parts[3].toIntOrNull() ?: -1
            if (idx !in entry.uris.indices) {
                sendJson(out, 404, JSONObject().put("ok", false))
                return
            }
            runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                ctx.contentResolver.openInputStream(entry.uris[idx])?.use { BitmapFactory.decodeStream(it, null, bounds) }
                var sample = 1
                while (bounds.outWidth / sample > 240 || bounds.outHeight / sample > 240) sample *= 2
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                val bmp = ctx.contentResolver.openInputStream(entry.uris[idx])?.use { BitmapFactory.decodeStream(it, null, opts) }
                if (bmp != null) {
                    val baos = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, 78, baos)
                    bmp.recycle()
                    val bytes = baos.toByteArray()
                    val hdr = "HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: ${bytes.size}\r\nCache-Control: public, max-age=3600\r\nConnection: close\r\n\r\n"
                    out.write(hdr.toByteArray(Charsets.UTF_8))
                    out.write(bytes)
                    out.flush()
                    return
                }
            }
            sendJson(out, 404, JSONObject().put("ok", false))
            return
        }

        // Stream all files as a single ZIP archive: /s/<slug>/download-all
        if (parts.size >= 3 && parts[2] == "download-all") {
            val tmpZip = File(ctx.cacheDir, "leha_bundle_${slug}_${System.currentTimeMillis()}.zip")
            try {
                ZipOutputStream(BufferedOutputStream(FileOutputStream(tmpZip), 262144)).use { zos ->
                    zos.setLevel(0) // Zero-compression ultra-fast bundling
                    val usedNames = HashSet<String>()
                    for (i in entry.uris.indices) {
                        val rawName = sanitizeName(entry.names.getOrElse(i) { "file_${i + 1}" })
                        var unique = rawName
                        var c = 2
                        while (!usedNames.add(unique)) {
                            val dot = rawName.lastIndexOf('.')
                            unique = if (dot > 0) "${rawName.substring(0, dot)} ($c)${rawName.substring(dot)}" else "$rawName ($c)"
                            c++
                        }
                        zos.putNextEntry(ZipEntry(unique))
                        ctx.contentResolver.openInputStream(entry.uris[i])?.use { rawIn ->
                            val buf = ByteArray(262144)
                            var n: Int
                            while (rawIn.read(buf).also { n = it } != -1) {
                                zos.write(buf, 0, n)
                            }
                        }
                        zos.closeEntry()
                    }
                }
                val zipName = "LEHA_AirLink_${entry.uris.size}_files.zip"
                val hdr = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: application/zip\r\n" +
                    "Content-Length: ${tmpZip.length()}\r\n" +
                    "Content-Disposition: attachment; filename=\"$zipName\"\r\n" +
                    "Connection: close\r\n\r\n"
                synchronized(quickSendLinks) { quickSendLinks[slug]?.let { quickSendLinks[slug] = it.copy(downloads = it.downloads + 1) } }
                out.write(hdr.toByteArray(Charsets.UTF_8))
                BufferedInputStream(FileInputStream(tmpZip), 262144).use { inp ->
                    val buf = ByteArray(262144)
                    var n: Int
                    while (inp.read(buf).also { n = it } != -1) {
                        out.write(buf, 0, n)
                    }
                }
                out.flush()
            } finally {
                runCatching { tmpZip.delete() }
            }
            return
        }

        val inner = StringBuilder()
        if (entry.uris.size > 1) {
            inner.append("""<a class="hero-btn" href="/s/$slug/download-all$pinQuery">Download All ${entry.uris.size} Files (${fmtBytes(entry.totalBytes)})</a>""")
        }
        for (i in entry.uris.indices) {
            val rawName = entry.names.getOrElse(i) { "File ${i + 1}" }
            val safeName = escapeHtml(rawName)
            val ext = rawName.substringAfterLast('.', "").lowercase()
            val fSize = maxOf(0L, LanBridgeClient.resolveFileSize(ctx, entry.uris[i]))
            val visual = if (ext in IMAGE_EXTS) {
                """<img class="thumb" src="/s/$slug/thumb/$i$pinQuery" alt=""/>"""
            } else {
                val badgeTxt = when (classify(rawName)) {
                    "video" -> "VID"
                    "audio" -> "AUD"
                    "pdf" -> "PDF"
                    "archive" -> "ZIP"
                    else -> ext.uppercase().take(4).ifBlank { "FILE" }
                }
                """<div class="badge-ico">${escapeHtml(badgeTxt)}</div>"""
            }
            inner.append(
                """<div class="file-row">
                  $visual
                  <div class="fmeta">
                    <div class="fname">$safeName</div>
                    <div class="fsize">${fmtBytes(fSize)} · ${escapeHtml(ext.uppercase().ifBlank { "FILE" })}</div>
                  </div>
                  <a class="dl-btn" href="/s/$slug/file/$i$pinQuery">Download</a>
                </div>"""
            )
        }
        val val htmlDoc = portalShell(
            pageTitle = "LEHA AirLink — Instant Download",
            badge = "${if (entry.isPrivate) "🔓 Private · " else "Direct Share · "}${entry.uris.size} file(s) · ${formatRemainingMs(entry.expiresAtMs)}",
            heading = "LEHA AirLink",
            subtitle = "Shared from ${deviceDisplayName()} (${fmtBytes(entry.totalBytes)}) — full original quality, direct browser download.",
            innerHtml = inner.toString()
        )
        sendHtml(out, 200, htmlDoc)
    }

    private fun handleDropzoneGet(out: OutputStream, path: String) {
        val parts = path.split("/").filter { it.isNotBlank() }
        val slug = parts.getOrNull(1) ?: ""
        val dz = dropzones[slug]
        if (dz == null || (dz.expiresAtMs > 0L && System.currentTimeMillis() > dz.expiresAtMs)) {
            sendHtml(out, 410, portalShell("Dropzone Expired — LEHA AirLink", "Expired", "Dropzone Closed", "This upload dropzone has expired or been closed.", ""))
            return
        }
        val pinField = if (dz.pin.isNotBlank()) {
            """<input id="pin" class="pin-in" type="password" placeholder="Enter PIN required by recipient"/>"""
        } else ""

        val inner = """$pinField
<div id="dropZoneWrap">
  <div class="picker-grid">
    <label class="pick-tile" id="tileMedia">
      <input id="inpMedia" type="file" accept="image/*,video/*" multiple style="display:none"/>
      <div class="pick-ico">🖼</div>
      <div class="pick-t">Photos &amp; Videos</div>
      <div class="pick-s">Original quality · Multi-select</div>
    </label>
    <label class="pick-tile" id="tileAny">
      <input id="inpAny" type="file" multiple style="display:none"/>
      <div class="pick-ico">📁</div>
      <div class="pick-t">All Files &amp; Docs</div>
      <div class="pick-s">PDF, ZIP, APK, Audio, Any type</div>
    </label>
  </div>
  <label class="folder-btn" id="folderLabel">
    <input id="inpFolder" type="file" webkitdirectory directory multiple style="display:none"/>
    + Upload Entire Folder
  </label>
</div>
<div class="summary-bar" id="sumBar">
  <span id="sumTxt">Ready</span>
  <span id="sumSpd"></span>
</div>
<div class="q-list" id="qList"></div>
<script>
(function(){
  const qList = document.getElementById("qList");
  const sumBar = document.getElementById("sumBar");
  const sumTxt = document.getElementById("sumTxt");
  const sumSpd = document.getElementById("sumSpd");
  const folderLabel = document.getElementById("folderLabel");
  const inpFolder = document.getElementById("inpFolder");
  if ("webkitdirectory" in inpFolder && !/Android|iPhone|iPad/i.test(navigator.userAgent)) {
    folderLabel.style.display = "block";
  }

  let totalQueued = 0, totalDone = 0, totalFailed = 0, activeCount = 0;
  const pending = [];
  const MAX_PARALLEL = 3;

  function fmt(b){
    const u=["B","KB","MB","GB"]; let v=b,i=0;
    while(v>=1024&&i<u.length-1){v/=1024;i++;}
    return (i?v.toFixed(1):v)+" "+u[i];
  }
  function updateSummary(lastMb){
    sumBar.style.display = "flex";
    sumTxt.textContent = "Sent " + totalDone + " / " + totalQueued + " file(s)" + (totalFailed ? " · " + totalFailed + " failed" : "");
    if (lastMb) sumSpd.textContent = lastMb + " MB/s";
  }
  function enqueueFiles(fileList){
    const arr = Array.from(fileList || []);
    if (!arr.length) return;
    for (const file of arr) {
      totalQueued++;
      const row = document.createElement("div");
      row.className = "q-item";
      row.innerHTML = '<div class="q-top"><span class="q-name"></span><span class="q-stat">Queued</span></div><div class="bar"><div class="fill"></div></div>';
      row.querySelector(".q-name").textContent = file.name + " (" + fmt(file.size) + ")";
      qList.prepend(row);
      pending.push({ file, row });
    }
    updateSummary("");
    pump();
  }
  function pump(){
    while (activeCount < MAX_PARALLEL && pending.length > 0) {
      const job = pending.shift();
      activeCount++;
      runUpload(job).finally(() => { activeCount--; pump(); });
    }
  }
  function runUpload(job){
    return new Promise((resolve) => {
      const { file, row } = job;
      const stat = row.querySelector(".q-stat");
      const fill = row.querySelector(".fill");
      const oldRetry = row.querySelector(".retry-btn");
      if (oldRetry) oldRetry.remove();

      const pinEl = document.getElementById("pin");
      const pinVal = pinEl ? pinEl.value.trim() : "";
      const url = "/r/$slug/upload?name=" + encodeURIComponent(file.name) + (pinVal ? "&pin=" + encodeURIComponent(pinVal) : "");
      const xhr = new XMLHttpRequest();
      const t0 = performance.now();
      xhr.open("POST", url, true);
      xhr.setRequestHeader("Content-Type", "application/octet-stream");
      xhr.setRequestHeader("X-File-Name", encodeURIComponent(file.name));
      if (pinVal) xhr.setRequestHeader("X-Dropzone-Pin", pinVal);

      xhr.upload.onprogress = (e) => {
        if (!e.lengthComputable) return;
        const pct = Math.min(100, Math.round((e.loaded * 100) / e.total));
        const sec = Math.max(0.05, (performance.now() - t0) / 1000);
        const mb = ((e.loaded / 1048576) / sec).toFixed(1);
        fill.style.width = pct + "%";
        stat.textContent = pct + "% · " + mb + " MB/s";
        updateSummary(mb);
      };
      const onFail = (msg) => {
        totalFailed++;
        fill.style.background = "#fb7185";
        stat.style.color = "#fda4af";
        stat.textContent = msg;
        const rb = document.createElement("button");
        rb.className = "retry-btn";
        rb.textContent = "Retry";
        rb.onclick = () => { totalFailed = Math.max(0, totalFailed - 1); fill.style.width = "0%"; fill.style.background = ""; stat.style.color = ""; pending.push(job); pump(); };
        row.appendChild(rb);
        updateSummary("");
        resolve();
      };
      xhr.onload = () => {
        if (xhr.status >= 200 && xhr.status < 300) {
          totalDone++;
          fill.style.width = "100%";
          fill.style.background = "#10b981";
          stat.style.color = "#6ee7b7";
          stat.textContent = "Sent ✓";
          updateSummary("");
          resolve();
        } else {
          let m = "Failed (" + xhr.status + ")";
          try { m = JSON.parse(xhr.responseText).error || m; } catch (_) {}
          onFail(m);
        }
      };
      xhr.onerror = () => onFail("Network error");
      xhr.send(file);
    });
  }

  ["inpMedia","inpAny","inpFolder"].forEach((id) => {
    const el = document.getElementById(id);
    if (el) el.addEventListener("change", () => { enqueueFiles(el.files); el.value = ""; });
  });
  const dzWrap = document.getElementById("dropZoneWrap");
  ["dragenter","dragover"].forEach((ev) => dzWrap.addEventListener(ev, (e) => { e.preventDefault(); document.getElementById("tileAny").classList.add("over"); }));
  ["dragleave","drop"].forEach((ev) => dzWrap.addEventListener(ev, (e) => { e.preventDefault(); document.getElementById("tileAny").classList.remove("over"); }));
  dzWrap.addEventListener("drop", (e) => { enqueueFiles(e.dataTransfer.files); });
})();
</script>"""

        val htmlDoc = portalShell(
            pageTitle = "Send to ${dz.title} — LEHA AirLink",
            badge = "Instant Dropzone · Multi-File",
            heading = dz.title,
            subtitle = "Send unlimited photos, videos, PDFs, ZIPs, or any files straight to ${deviceDisplayName()} at full LAN speed — zero compression.",
            innerHtml = inner
        )
        sendHtml(out, 200, htmlDoc)
    }

    private fun handleDropzoneUpload(
        input: InputStream,
        out: OutputStream,
        path: String,
        headerFileName: String,
        headerPin: String,
        contentLength: Long,
        remoteIp: String
    ) {
        val parts = path.split("/").filter { it.isNotBlank() }
        val slug = parts.getOrNull(1) ?: ""
        val dz = dropzones[slug]
        val ctx = appContext
        if (dz == null || ctx == null || (dz.expiresAtMs > 0L && System.currentTimeMillis() > dz.expiresAtMs)) {
            sendJson(out, 410, JSONObject().put("ok", false).put("error", "Dropzone expired"))
            return
        }
        if (dz.pin.isNotBlank() && dz.pin != headerPin.trim()) {
            sendJson(out, 403, JSONObject().put("ok", false).put("error", "Invalid PIN"))
            return
        }
        val safeName = sanitizeName(headerFileName.ifBlank { "dropzone_${System.currentTimeMillis()}.bin" })
        try {
            val savedLabel = saveIncomingToMediaStore(ctx, safeName, input, contentLength)
            synchronized(dropzones) {
                val live = dropzones[slug]
                if (live != null) dropzones[slug] = live.copy(receivedCount = live.receivedCount + 1)
            }
            OfflineOutboxManager.showTransferNotification(ctx, "Dropzone: ${dz.title}", "Saved $savedLabel from $remoteIp")
            sendJson(out, 200, JSONObject().put("ok", true).put("saved_as", savedLabel))
        } catch (ex: Exception) {
            sendJson(out, 500, JSONObject().put("ok", false).put("error", ex.message ?: "Write failed"))
        }
    }

    private fun sendJson(out: OutputStream, status: Int, obj: JSONObject) {
        val body = obj.toString().toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $status OK\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(body)
        out.flush()
    }

    private fun parseQuery(qs: String): Map<String, String> {
        if (qs.isEmpty()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in qs.split("&")) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }
}
