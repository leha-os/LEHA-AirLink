package vn.leha.airlink

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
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

    private val discoveredAndroidPeers = ConcurrentHashMap<String, Pair<MeshDeviceItem, Long>>()
    private val quickSendLinks = ConcurrentHashMap<String, PhoneQuickSendItem>()
    private val dropzones = ConcurrentHashMap<String, PhoneDropzoneItem>()
    private val _incomingTouchBeam = MutableStateFlow<MeshDeviceItem?>(null)
    val incomingTouchBeam: StateFlow<MeshDeviceItem?> = _incomingTouchBeam.asStateFlow()

    fun createQuickSendLink(context: Context, uris: List<Uri>, ttlSeconds: Long = 3600L): PhoneQuickSendItem {
        appContext = context.applicationContext
        val slug = UUID.randomUUID().toString().replace("-", "").take(7)
        val names = uris.map { LanBridgeClient.resolveDisplayName(context, it) }
        val total = uris.sumOf { maxOf(0L, LanBridgeClient.resolveFileSize(context, it)) }
        val exp = if (ttlSeconds > 0L) System.currentTimeMillis() + ttlSeconds * 1000L else 0L
        val entry = PhoneQuickSendItem(slug, uris, names, total, exp)
        quickSendLinks[slug] = entry
        return entry
    }

    fun listQuickSendLinks(): List<PhoneQuickSendItem> =
        quickSendLinks.values.sortedByDescending { it.createdAtMs }

    fun removeQuickSendLink(slug: String) {
        quickSendLinks.remove(slug)
    }

    fun createPhoneDropzone(context: Context, title: String = "Instant Dropzone", ttlSeconds: Long = 3600L, pin: String = ""): PhoneDropzoneItem {
        appContext = context.applicationContext
        val slug = UUID.randomUUID().toString().replace("-", "").take(7)
        val exp = if (ttlSeconds > 0L) System.currentTimeMillis() + ttlSeconds * 1000L else 0L
        val dz = PhoneDropzoneItem(slug, title.ifBlank { "Instant Dropzone" }, pin.trim(), exp, 0)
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
    }

    fun stop() {
        running.set(false)
        udpListening.set(false)
        releaseMulticastLock()
        try { serverSocket?.close() } catch (_: Exception) {}
        try { udpRecvSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        udpRecvSocket = null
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
                    put("version", "1.4.0")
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
                Thread.sleep(2500)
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
                    method == "GET" && path == "/api/fs/info" -> {
                        val obj = JSONObject().apply {
                            put("ok", true)
                            put("device_id", currentDeviceId())
                            put("name", deviceDisplayName())
                            put("device_type", currentDeviceType())
                            put("port", PORT_HTTP)
                            put("version", "1.4.0")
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
                            OfflineOutboxManager.showTransferNotification(ctx, "Flow từ ${item.senderName}", item.text)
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
                            OfflineOutboxManager.showTransferNotification(ctx, "Flow từ ${item.senderName}", "Đã gửi tệp: ${item.fileName}")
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
                    method == "POST" && path == "/api/touch/beam" -> {
                        val body = try { JSONObject(String(readBodyBytes(input, contentLength), Charsets.UTF_8)) } catch (_: Exception) { JSONObject() }
                        val pid = body.optString("device_id", "")
                        if (pid.isNotBlank() && pid != currentDeviceId()) {
                            val peer = MeshDeviceItem(
                                deviceId = pid,
                                name = body.optString("name", remoteIp),
                                deviceType = body.optString("device_type", "phone"),
                                ip = remoteIp,
                                agentPort = body.optInt("port", PORT_HTTP),
                                mac = "",
                                online = true,
                                isSelf = false,
                                remoteScreenActive = false
                            )
                            registerDirectPeer(peer)
                            _incomingTouchBeam.value = peer
                        }
                        sendJson(out, 200, JSONObject().put("ok", true).put("name", deviceDisplayName()))
                    }
                    method == "GET" && path.startsWith("/s/") -> handleQuickSendGet(out, path)
                    method == "GET" && path.startsWith("/r/") -> handleDropzoneGet(out, path)
                    (method == "POST" || method == "PUT") && path.startsWith("/r/") && path.endsWith("/upload") ->
                        handleDropzoneUpload(input, out, path, headerFileName, headerDropzonePin, contentLength, remoteIp)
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

    private fun sendHtml(out: OutputStream, status: Int, htmlText: String) {
        val body = htmlText.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $status OK\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(body)
        out.flush()
    }

    private fun escapeHtml(raw: String): String =
        raw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun handleQuickSendGet(out: OutputStream, path: String) {
        val parts = path.split("/").filter { it.isNotBlank() }
        if (parts.size < 2) {
            sendHtml(out, 404, "<h1>Link not found</h1>")
            return
        }
        val slug = parts[1]
        val entry = quickSendLinks[slug]
        if (entry == null || (entry.expiresAtMs > 0L && System.currentTimeMillis() > entry.expiresAtMs)) {
            sendHtml(out, 410, "<!doctype html><html><body style=\"background:#07111f;color:#f1f5f9;font-family:sans-serif;padding:32px;text-align:center\"><h2>LEHA AirLink</h2><p>This shared link has expired or been revoked.</p></body></html>")
            return
        }
        if (parts.size >= 4 && parts[2] == "file") {
            val idx = parts[3].toIntOrNull() ?: -1
            val ctx = appContext
            if (ctx == null || idx !in entry.uris.indices) {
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

        val rows = StringBuilder()
        for (i in entry.uris.indices) {
            val name = escapeHtml(entry.names.getOrElse(i) { "File ${i + 1}" })
            rows.append("<div style=\"display:flex;justify-content:space-between;align-items:center;gap:12px;padding:12px 14px;border-radius:12px;background:rgba(2,10,24,.6);border:1px solid rgba(148,163,184,.2);margin-bottom:8px\">")
            rows.append("<span style=\"font-weight:600;word-break:break-word\">$name</span>")
            rows.append("<a href=\"/s/$slug/file/$i\" style=\"background:linear-gradient(135deg,#14b8a6,#0ea5e9);color:#041322;text-decoration:none;font-weight:700;padding:9px 16px;border-radius:10px;white-space:nowrap\">Download</a></div>")
        }
        val htmlDoc = """<!doctype html>
<html lang="en"><head><meta charset="utf-8"/><meta name="viewport" content="width=device-width,initial-scale=1"/>
<title>LEHA AirLink — Instant Download</title></head>
<body style="margin:0;min-height:100vh;display:grid;place-items:center;padding:20px;font-family:system-ui,sans-serif;background:radial-gradient(circle at 50% 0%,#0f3654,#07111f 70%);color:#f1f5f9">
<main style="width:100%;max-width:620px;background:rgba(13,27,48,.94);border:1px solid rgba(148,163,184,.2);border-radius:20px;padding:24px">
<div style="font-size:12px;color:#38bdf8;font-weight:700;letter-spacing:.06em;text-transform:uppercase">by LEHA · Direct Mobile Share</div>
<h1 style="margin:4px 0 8px;font-size:26px">LEHA AirLink</h1>
<p style="margin:0 0 18px;color:#94a3b8;font-size:14px">Shared directly from ${escapeHtml(deviceDisplayName())} — tap Download on any browser.</p>
$rows
<div style="margin-top:16px;font-size:12px;color:#64748b">Copyright © 2026 Le Ha · LEHA AirLink v1.4.0</div>
</main></body></html>"""
        sendHtml(out, 200, htmlDoc)
    }

    private fun handleDropzoneGet(out: OutputStream, path: String) {
        val parts = path.split("/").filter { it.isNotBlank() }
        val slug = parts.getOrNull(1) ?: ""
        val dz = dropzones[slug]
        if (dz == null || (dz.expiresAtMs > 0L && System.currentTimeMillis() > dz.expiresAtMs)) {
            sendHtml(out, 410, "<!doctype html><html><body style=\"background:#07111f;color:#f1f5f9;font-family:sans-serif;padding:32px;text-align:center\"><h2>LEHA AirLink</h2><p>This Dropzone has expired or closed.</p></body></html>")
            return
        }
        val pinField = if (dz.pin.isNotBlank()) "<input id=\"pin\" type=\"password\" placeholder=\"Enter PIN\" style=\"width:100%;padding:10px;border-radius:10px;border:1px solid rgba(148,163,184,.25);background:#07111f;color:#f1f5f9;margin-bottom:12px\"/>" else ""
        val htmlDoc = """<!doctype html>
<html lang="en"><head><meta charset="utf-8"/><meta name="viewport" content="width=device-width,initial-scale=1"/>
<title>Send to ${escapeHtml(dz.title)} — LEHA AirLink</title></head>
<body style="margin:0;min-height:100vh;display:grid;place-items:center;padding:20px;font-family:system-ui,sans-serif;background:radial-gradient(circle at 50% 0%,#0f3654,#07111f 70%);color:#f1f5f9">
<main style="width:100%;max-width:620px;background:rgba(13,27,48,.94);border:1px solid rgba(148,163,184,.2);border-radius:20px;padding:24px">
<div style="font-size:12px;color:#38bdf8;font-weight:700;letter-spacing:.06em;text-transform:uppercase">by LEHA · Instant Dropzone</div>
<h1 style="margin:4px 0 8px;font-size:26px">${escapeHtml(dz.title)}</h1>
<p style="margin:0 0 16px;color:#94a3b8;font-size:14px">Upload files at full speed straight to ${escapeHtml(deviceDisplayName())} — no compression, no app install.</p>
$pinField
<label style="display:block;text-align:center;padding:32px 16px;border-radius:16px;border:2px dashed rgba(56,189,248,.45);background:rgba(2,10,24,.55);cursor:pointer">
<input id="files" type="file" multiple style="display:none"/>
<div style="font-size:16px;font-weight:700">Tap to choose files or photos</div>
<div style="font-size:12.5px;color:#94a3b8;margin-top:6px">Direct full-speed transfer straight into Gallery &amp; Downloads</div>
</label>
<div id="q" style="margin-top:14px;display:grid;gap:8px"></div>
<script>
const inp=document.getElementById("files"),q=document.getElementById("q");
inp.onchange=async()=>{for(const f of Array.from(inp.files||[])){await new Promise(res=>{
const row=document.createElement("div");row.style="padding:10px 12px;border-radius:10px;background:rgba(2,10,24,.65);border:1px solid rgba(148,163,184,.2);font-size:13px";
row.textContent=f.name+" — 0%";q.prepend(row);
const x=new XMLHttpRequest();const t0=performance.now();x.open("POST","/r/$slug/upload",true);
x.setRequestHeader("X-File-Name",encodeURIComponent(f.name));
const p=document.getElementById("pin");if(p&&p.value)x.setRequestHeader("X-Dropzone-Pin",p.value);
x.upload.onprogress=e=>{if(e.lengthComputable){const pct=Math.round(e.loaded*100/e.total);const mb=((e.loaded/1048576)/Math.max(.05,(performance.now()-t0)/1000)).toFixed(1);row.textContent=f.name+" — "+pct+"% ("+mb+" MB/s)";}};
x.onload=()=>{row.textContent=f.name+(x.status>=200&&x.status<300?" — Sent!":" — Failed ("+x.status+")");res();};
x.onerror=()=>{row.textContent=f.name+" — Network error";res();};x.send(f);});}inp.value="";};
</script></main></body></html>"""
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
            dropzones[slug] = dz.copy(receivedCount = dz.receivedCount + 1)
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
