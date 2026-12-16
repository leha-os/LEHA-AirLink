package vn.leha.airlink

import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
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
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full 2-way embedded HTTP storage server (TCP 53413) with UDP subnet discovery (UDP 53410)
 * and direct HTTP registration to paired PCs. Supports browse, download, upload-to-folder, and mkdir.
 */
object PhoneFileServer {
    const val PORT_HTTP = 53413
    private const val PORT_UDP = 53410
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var appContext: Context? = null
    private val pool = Executors.newCachedThreadPool()
    private fun currentDeviceId(): String = appContext?.let { LanBridgeClient.getLocalDeviceId(it) } ?: "android-node"
    private fun currentDeviceType(): String = appContext?.let { LanBridgeClient.getLocalDeviceType(it) } ?: "phone"

    fun isRunning(): Boolean = running.get()

    fun start(context: Context? = null) {
        if (context != null) appContext = context.applicationContext
        if (!running.compareAndSet(false, true)) return
        acquireMulticastLock()
        pool.execute { acceptLoop() }
        pool.execute { beaconLoop() }
    }

    fun stop() {
        running.set(false)
        releaseMulticastLock()
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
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

    private fun deviceDisplayName(): String = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    private fun collectBroadcastTargets(): List<InetAddress> {
        val targets = LinkedHashSet<InetAddress>()
        try {
            targets.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                for (ia in nif.interfaceAddresses) {
                    ia.broadcast?.let { targets.add(it) }
                }
            }
        } catch (_: Exception) {
        }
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
                connectTimeout = 3000
                readTimeout = 4000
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
            val payload = JSONObject().apply {
                put("proto", "LEHA-LINK/1.0")
                put("kind", "phone_agent")
                put("device_id", currentDeviceId())
                put("name", deviceDisplayName())
                put("device_type", currentDeviceType())
                put("port", PORT_HTTP)
                put("agent_active", true)
                put("remote_screen_active", AndroidScreenCaster.isCasting())
            }.toString().toByteArray(Charsets.UTF_8)

            var tick = 0
            while (running.get()) {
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

    private fun acceptLoop() {
        try {
            val srv = ServerSocket(PORT_HTTP)
            serverSocket = srv
            while (running.get()) {
                val client = srv.accept()
                pool.execute { handleClient(client) }
            }
        } catch (_: Exception) {
        }
    }

    /** Read raw HTTP header block without consuming binary body bytes from the socket stream. */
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

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            try {
                val input = BufferedInputStream(sock.getInputStream(), 65536)
                val out = sock.getOutputStream()
                val headerBlock = readHttpHeaderBlock(input) ?: return
                val lines = headerBlock.split("\r\n")
                if (lines.isEmpty()) return
                val reqParts = lines[0].split(" ")
                if (reqParts.size < 2) return
                val method = reqParts[0].uppercase()
                val rawTarget = reqParts[1]

                var contentLength = 0L
                for (i in 1 until lines.size) {
                    val ln = lines[i]
                    val sep = ln.indexOf(':')
                    if (sep > 0 && ln.substring(0, sep).trim().equals("Content-Length", ignoreCase = true)) {
                        contentLength = ln.substring(sep + 1).trim().toLongOrNull() ?: 0L
                    }
                }

                val qIdx = rawTarget.indexOf('?')
                val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
                val params = parseQuery(if (qIdx >= 0) rawTarget.substring(qIdx + 1) else "")

                when {
                    method == "GET" && path == "/api/fs/info" -> {
                        val obj = JSONObject().apply {
                            put("ok", true)
                            put("device_id", currentDeviceId())
                            put("name", deviceDisplayName())
                            put("port", PORT_HTTP)
                            put("writable", true)
                        }
                        sendJson(out, 200, obj)
                    }
                    method == "GET" && path == "/api/fs/list" -> handleList(out, params["path"] ?: "", params["q"] ?: "")
                    method == "GET" && path == "/api/fs/file" -> handleDownload(out, params["path"] ?: "")
                    (method == "PUT" || method == "POST") && path == "/api/fs/upload" ->
                        handleUpload(input, out, params["dir"] ?: "", params["name"] ?: "file.bin", contentLength)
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
                    method == "GET" && path == "/api/remote/mjpeg" ->
                        handleAndroidMjpegStream(out)
                    method == "POST" && path == "/api/remote/input" ->
                        handleAndroidRemoteInput(input, out, contentLength)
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
            put("writable", true)
            put("path", cleanRel)
            put("breadcrumbs", crumbs)
            put("entries", entries)
        }
        sendJson(out, 200, resp)
    }

    private fun handleDownload(out: OutputStream, relPath: String) {
        val target = resolveSafe(relPath)
        if (target == null || !target.isFile) {
            sendJson(out, 404, JSONObject().put("ok", false).put("error", "File not found"))
            return
        }
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Content-Length: ${target.length()}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        BufferedInputStream(FileInputStream(target), 65536).use { inp ->
            val buf = ByteArray(65536)
            var n: Int
            while (inp.read(buf).also { n = it } != -1) {
                out.write(buf, 0, n)
            }
        }
        out.flush()
    }

    private fun handleUpload(input: InputStream, out: OutputStream, dirRel: String, rawName: String, contentLength: Long) {
        val targetDir = resolveSafe(dirRel)
        if (targetDir == null) {
            sendJson(out, 400, JSONObject().put("ok", false).put("error", "Invalid destination directory"))
            return
        }
        if (!targetDir.exists()) targetDir.mkdirs()

        val safeName = sanitizeName(rawName)
        var dest = File(targetDir, safeName)
        if (dest.exists()) {
            val dot = safeName.lastIndexOf('.')
            val stem = if (dot > 0) safeName.substring(0, dot) else safeName
            val ext = if (dot > 0) safeName.substring(dot) else ""
            var idx = 2
            while (dest.exists()) {
                dest = File(targetDir, "$stem ($idx)$ext")
                idx += 1
            }
        }

        val tmp = File(targetDir, dest.name + ".airlink_part")
        try {
            BufferedOutputStream(FileOutputStream(tmp), 65536).use { fos ->
                val buf = ByteArray(65536)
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
        val len = contentLength.coerceIn(0L, 65536L).toInt()
        val buf = ByteArray(len)
        var readTotal = 0
        while (readTotal < len) {
            val r = input.read(buf, readTotal, len - readTotal)
            if (r == -1) break
            readTotal += r
        }
        val body = try { JSONObject(String(buf, 0, readTotal, Charsets.UTF_8)) } catch (_: Exception) { JSONObject() }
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

}
