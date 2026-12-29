package vn.leha.airlink

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.net.URLEncoder

data class StagedFileItem(
    val id: String,
    val name: String,
    val size: Long
)

data class PcConnectionState(
    val pcName: String,
    val pcMac: String,
    val remoteFullControl: Boolean,
    val files: List<StagedFileItem>
)

data class PcEntryItem(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val category: String
)




data class FlowMessageItem(
    val id: String,
    val kind: String, // "text" | "image" | "video" | "file"
    val senderId: String,
    val senderName: String,
    val senderType: String,
    val text: String,
    val isUrl: Boolean,
    val hasFile: Boolean,
    val fileName: String,
    val fileSize: Long,
    val timestamp: Double
)

data class MeshDeviceItem(
    val deviceId: String,
    val name: String,
    val deviceType: String, // "pc" | "phone" | "tablet"
    val ip: String,
    val agentPort: Int,
    val mac: String,
    val online: Boolean,
    val isSelf: Boolean,
    val remoteScreenActive: Boolean
)

data class OfflineInboxItem(
    val id: String,
    val senderName: String,
    val filename: String,
    val size: Long
)

data class MonitorInfo(
    val id: Int,
    val name: String,
    val width: Int,
    val height: Int
)

data class ChatMsgItem(
    val id: String,
    val senderName: String,
    val text: String,
    val incoming: Boolean
)

data class ClipboardEntryItem(
    val id: String,
    val text: String,
    val source: String
)

object LanBridgeClient {
    private const val PREF_NAME = "leha_airlink_prefs"
    private const val KEY_BRIDGE_URL = "bridge_url"
    private const val KEY_PC_MAC = "pc_mac"
    private const val KEY_PC_NAME = "pc_name"
    private const val KEY_AUTO_SAVE = "auto_save_incoming"
    private const val IO_BUFFER = 512 * 1024  // 512 KB streaming buffer for LAN saturation

    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")
    private val VIDEO_EXTS = setOf("mp4", "mov", "m4v", "mkv", "webm", "avi", "3gp")

    fun saveBridgeUrl(context: Context, rawUrl: String) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_BRIDGE_URL, rawUrl.trim())
            .apply()
    }

    fun getSavedBridgeUrl(context: Context): String {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_BRIDGE_URL, "") ?: ""
    }

    fun savePcIdentity(context: Context, name: String, mac: String) {
        val editor = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
        if (name.isNotBlank()) editor.putString(KEY_PC_NAME, name.trim())
        if (mac.isNotBlank()) editor.putString(KEY_PC_MAC, mac.trim().uppercase())
        editor.apply()
    }

    fun getSavedPcName(context: Context): String {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PC_NAME, "") ?: ""
    }

    fun getSavedPcMac(context: Context): String {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PC_MAC, "") ?: ""
    }

    fun setAutoSaveEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_SAVE, enabled)
            .apply()
    }

    fun isAutoSaveEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_SAVE, true)
    }

    private fun parseEndpoint(bridgeUrl: String): Triple<String, String, String>? {
        val clean = bridgeUrl.trim()
        if (clean.isEmpty()) return null
        val uri = Uri.parse(clean)
        val scheme = uri.scheme ?: "http"
        val host = uri.host ?: return null
        val authority = if (uri.port > 0) "$host:${uri.port}" else host
        val token = uri.getQueryParameter("t") ?: ""
        return Triple("$scheme://$authority", token, clean)
    }

    private fun mimeFromName(fileName: String): String {
        return when (fileName.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "heic", "heif" -> "image/heic"
            "bmp" -> "image/bmp"
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            else -> "application/octet-stream"
        }
    }

    suspend fun fetchPcState(bridgeUrl: String): Result<PcConnectionState> = withContext(Dispatchers.IO) {
        try {
            val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext Result.failure(IllegalArgumentException("Chưa cấu hình kết nối"))
            val url = "$base/api/files?t=${URLEncoder.encode(token, "UTF-8")}"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 6000
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val obj = JSONObject(body)
            if (!obj.optBoolean("ok")) return@withContext Result.failure(RuntimeException(obj.optString("error", "Từ chối truy cập")))
            val pcName = obj.optString("pc_name", "LEHA PC")
            val pcMac = obj.optString("mac", "")
            val fullRemote = obj.optBoolean("remote_full_control", true)
            val arr = obj.optJSONArray("files") ?: JSONArray()
            val list = ArrayList<StagedFileItem>()
            for (i in 0 until arr.length()) {
                val it = arr.getJSONObject(i)
                list.add(StagedFileItem(it.getString("id"), it.getString("name"), it.optLong("size", 0)))
            }
            Result.success(PcConnectionState(pcName, pcMac, fullRemote, list))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun ackStagedDownload(bridgeUrl: String, fileId: String) = withContext(Dispatchers.IO) {
        try {
            val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext
            val url = "$base/api/mobile/ack-download?t=${URLEncoder.encode(token, "UTF-8")}"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 3000
                readTimeout = 4000
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(JSONObject().put("file_id", fileId).toString().toByteArray(Charsets.UTF_8)) }
            conn.responseCode
            conn.disconnect()
        } catch (_: Exception) {
        }
    }

    fun buildDownloadUrl(bridgeUrl: String, fileId: String): String {
        val (base, token, _) = parseEndpoint(bridgeUrl) ?: return ""
        return "$base/api/download/${URLEncoder.encode(fileId, "UTF-8")}?t=${URLEncoder.encode(token, "UTF-8")}"
    }

    fun buildPcFileUrl(bridgeUrl: String, remotePath: String, inline: Boolean): String {
        val (base, token, _) = parseEndpoint(bridgeUrl) ?: return ""
        return "$base/api/pc/file?t=${URLEncoder.encode(token, "UTF-8")}&path=${URLEncoder.encode(remotePath, "UTF-8")}&inline=${if (inline) "1" else "0"}"
    }

    suspend fun fetchPcDirectory(bridgeUrl: String, path: String = "", query: String = ""): Result<Pair<Boolean, List<PcEntryItem>>> =
        withContext(Dispatchers.IO) {
            try {
                val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext Result.failure(IllegalArgumentException("Chưa kết nối"))
                val url = "$base/api/pc/list?t=${URLEncoder.encode(token, "UTF-8")}&path=${URLEncoder.encode(path, "UTF-8")}&q=${URLEncoder.encode(query, "UTF-8")}"
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 10000
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val obj = JSONObject(body)
                if (!obj.optBoolean("ok")) return@withContext Result.failure(RuntimeException(obj.optString("error", "Không thể đọc thư mục")))
                val atRoots = obj.optBoolean("at_roots", false)
                val out = ArrayList<PcEntryItem>()
                if (atRoots) {
                    val roots = obj.optJSONObject("roots") ?: JSONObject()
                    for (key in listOf("quick", "drives")) {
                        val arr = roots.optJSONArray(key) ?: JSONArray()
                        for (i in 0 until arr.length()) {
                            val r = arr.getJSONObject(i)
                            out.add(PcEntryItem(r.getString("name"), r.getString("path"), true, 0L, "folder"))
                        }
                    }
                } else {
                    val arr = obj.optJSONArray("entries") ?: JSONArray()
                    for (i in 0 until arr.length()) {
                        val e = arr.getJSONObject(i)
                        out.add(
                            PcEntryItem(
                                e.getString("name"),
                                e.getString("path"),
                                e.optBoolean("is_dir", false),
                                e.optLong("size", 0L),
                                e.optString("category", "file")
                            )
                        )
                    }
                }
                Result.success(atRoots to out)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    /** High-speed streamed download that automatically saves photos/videos directly into the phone Gallery (MediaStore). */
    suspend fun downloadAndSaveToGallery(
        context: Context,
        downloadUrl: String,
        fileName: String,
        onProgress: (Int) -> Unit = {}
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val conn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 90000
                setRequestProperty("User-Agent", "LEHAAirLinkAndroid/1.5.0")
            }
            val totalLen = conn.contentLengthLong
            val ext = fileName.substringAfterLast('.', "").lowercase()
            val isImage = ext in IMAGE_EXTS
            val isVideo = ext in VIDEO_EXTS
            val mime = mimeFromName(fileName)

            val savedLabel: String
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val collection: Uri
                val relDir: String
                when {
                    isImage -> {
                        collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                        relDir = "${Environment.DIRECTORY_PICTURES}/LEHA AirLink"
                        savedLabel = "Bộ sưu tập/$fileName"
                    }
                    isVideo -> {
                        collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                        relDir = "${Environment.DIRECTORY_MOVIES}/LEHA AirLink"
                        savedLabel = "Bộ sưu tập/$fileName"
                    }
                    else -> {
                        collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                        relDir = "${Environment.DIRECTORY_DOWNLOADS}/LEHA AirLink"
                        savedLabel = "Tải xuống/$fileName"
                    }
                }

                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val itemUri = resolver.insert(collection, values)
                    ?: return@withContext Result.failure(IllegalStateException("Không tạo được tệp đích trên bộ nhớ"))

                try {
                    BufferedInputStream(conn.inputStream, IO_BUFFER).use { inp ->
                        resolver.openOutputStream(itemUri)?.use { rawOut ->
                            BufferedOutputStream(rawOut, IO_BUFFER).use { out ->
                                val buf = ByteArray(IO_BUFFER)
                                var done = 0L
                                var n: Int
                                while (inp.read(buf).also { n = it } != -1) {
                                    out.write(buf, 0, n)
                                    done += n
                                    if (totalLen > 0) onProgress(((done * 100) / totalLen).toInt().coerceIn(0, 100))
                                }
                                out.flush()
                            }
                        } ?: throw IllegalStateException("Không mở được luồng ghi tệp")
                    }
                    val finishVals = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    resolver.update(itemUri, finishVals, null, null)
                } catch (e: Exception) {
                    resolver.delete(itemUri, null, null)
                    throw e
                }
            } else {
                val baseDir = when {
                    isImage -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
                    isVideo -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
                    else -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                }
                val dir = File(baseDir, "LEHA AirLink").apply { mkdirs() }
                val outFile = File(dir, fileName)
                BufferedInputStream(conn.inputStream, IO_BUFFER).use { inp ->
                    BufferedOutputStream(FileOutputStream(outFile), IO_BUFFER).use { out ->
                        val buf = ByteArray(IO_BUFFER)
                        var done = 0L
                        var n: Int
                        while (inp.read(buf).also { n = it } != -1) {
                            out.write(buf, 0, n)
                            done += n
                            if (totalLen > 0) onProgress(((done * 100) / totalLen).toInt().coerceIn(0, 100))
                        }
                        out.flush()
                    }
                }
                if (isImage || isVideo) {
                    MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), arrayOf(mime), null)
                    savedLabel = "Bộ sưu tập/$fileName"
                } else {
                    savedLabel = "Tải xuống/$fileName"
                }
            }
            conn.disconnect()
            onProgress(100)
            Result.success(savedLabel)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun fetchClipboard(bridgeUrl: String): List<ClipboardEntryItem> = withContext(Dispatchers.IO) {
        try {
            val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext emptyList()
            val url = "$base/api/clipboard?t=${URLEncoder.encode(token, "UTF-8")}"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply { connectTimeout = 4000; readTimeout = 6000 }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val arr = JSONObject(body).optJSONArray("items") ?: JSONArray()
            val list = ArrayList<ClipboardEntryItem>()
            for (i in 0 until arr.length()) {
                val it = arr.getJSONObject(i)
                list.add(ClipboardEntryItem(it.optString("id"), it.getString("text"), it.optString("source", "PC")))
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun pushClipboard(bridgeUrl: String, text: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext false
            val url = "$base/api/clipboard?t=${URLEncoder.encode(token, "UTF-8")}"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(JSONObject().put("text", text).toString().toByteArray(Charsets.UTF_8)) }
            val ok = conn.responseCode in 200..299
            conn.disconnect()
            ok
        } catch (_: Exception) {
            false
        }
    }

    suspend fun fetchPcScreenBitmap(bridgeUrl: String, width: Int = 960, quality: Int = 52): Bitmap? =
        withContext(Dispatchers.IO) {
            try {
                val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext null
                val url = "$base/api/remote/screen?t=${URLEncoder.encode(token, "UTF-8")}&w=$width&q=$quality&ts=${System.currentTimeMillis()}"
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 3000
                    readTimeout = 5000
                }
                if (conn.responseCode !in 200..299) {
                    conn.disconnect()
                    return@withContext null
                }
                val bytes = conn.inputStream.use { it.readBytes() }
                conn.disconnect()
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            } catch (_: Exception) {
                null
            }
        }

    suspend fun sendRemoteInput(bridgeUrl: String, payload: JSONObject): Boolean = withContext(Dispatchers.IO) {
        try {
            val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext false
            val url = "$base/api/remote/input?t=${URLEncoder.encode(token, "UTF-8")}"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 2500
                readTimeout = 3500
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val ok = conn.responseCode in 200..299
            conn.disconnect()
            ok
        } catch (_: Exception) {
            false
        }
    }

    suspend fun sendRemotePower(bridgeUrl: String, action: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        postSimpleAction(bridgeUrl, "/api/remote/power", JSONObject().put("action", action))
    }

    suspend fun sendRemoteControl(bridgeUrl: String, action: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        postSimpleAction(bridgeUrl, "/api/remote-control", JSONObject().put("action", action))
    }

    suspend fun sendRemoteApp(bridgeUrl: String, action: String, target: String = ""): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        postSimpleAction(bridgeUrl, "/api/remote/app", JSONObject().put("action", action).put("target", target))
    }

    private fun postSimpleAction(bridgeUrl: String, route: String, body: JSONObject): Pair<Boolean, String> {
        return try {
            val (base, token, _) = parseEndpoint(bridgeUrl) ?: return false to "Chưa kết nối máy tính"
            val url = "$base$route?t=${URLEncoder.encode(token, "UTF-8")}"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 4000
                readTimeout = 6000
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = JSONObject(stream.bufferedReader().use { it.readText() })
            conn.disconnect()
            resp.optBoolean("ok", false) to (resp.optString("message").ifBlank { resp.optString("error", "Đã thực hiện") })
        } catch (e: Exception) {
            false to (e.message ?: "Lỗi kết nối")
        }
    }

    /** Native Android Wake-on-LAN UDP Magic Packet sender (works even while the target PC is completely powered off). */
    suspend fun sendWakeOnLan(macRaw: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val hex = macRaw.replace(Regex("[^0-9A-Fa-f]"), "").uppercase()
        if (hex.length != 12) {
            return@withContext false to "Địa chỉ MAC không hợp lệ (AA:BB:CC:DD:EE:FF)"
        }
        val macBytes = ByteArray(6) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        val packetBytes = ByteArray(102)
        for (i in 0 until 6) packetBytes[i] = 0xFF.toByte()
        for (i in 0 until 16) {
            System.arraycopy(macBytes, 0, packetBytes, 6 + i * 6, 6)
        }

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

        var sent = false
        val sock = DatagramSocket().apply { broadcast = true }
        try {
            for (addr in targets) {
                for (port in intArrayOf(9, 7)) {
                    try {
                        sock.send(DatagramPacket(packetBytes, packetBytes.size, addr, port))
                        sent = true
                    } catch (_: Exception) {}
                }
            }
        } finally {
            sock.close()
        }
        val formatted = (0 until 6).joinToString(":") { hex.substring(it * 2, it * 2 + 2) }
        if (sent) true to "Đã gửi lệnh bật máy (WOL) tới $formatted"
        else false to "Không thể phát gói Wake-on-LAN qua WiFi"
    }

    fun resolveDisplayName(context: Context, uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    val v = c.getString(idx)
                    if (!v.isNullOrBlank()) return v
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "file_${System.currentTimeMillis()}.bin"
    }

    fun resolveFileSize(context: Context, uri: Uri): Long {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0) return c.getLong(idx)
            }
        }
        return -1L
    }

    /** High-speed 512 KB chunked streaming upload from Android to PC. */
    suspend fun uploadUri(
        context: Context,
        bridgeUrl: String,
        uri: Uri,
        targetPcDir: String? = null,
        onProgress: (Int) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext Result.failure(IllegalArgumentException("Chưa kết nối máy tính"))
            val name = resolveDisplayName(context, uri)
            val totalSize = resolveFileSize(context, uri)
            val encodedName = URLEncoder.encode(name, "UTF-8")
            val targetUrl = if (!targetPcDir.isNullOrBlank()) {
                "$base/api/pc/upload?t=${URLEncoder.encode(token, "UTF-8")}&dir=${URLEncoder.encode(targetPcDir, "UTF-8")}&name=$encodedName"
            } else {
                "$base/api/upload?t=${URLEncoder.encode(token, "UTF-8")}&name=$encodedName&mode=media"
            }

            val conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                doOutput = true
                connectTimeout = 8000
                readTimeout = 90000
                setRequestProperty("User-Agent", "LEHAAirLinkAndroid/1.5.0")
                setRequestProperty("Content-Type", "application/octet-stream")
                if (totalSize >= 0) setFixedLengthStreamingMode(totalSize) else setChunkedStreamingMode(IO_BUFFER)
            }

            context.contentResolver.openInputStream(uri)?.use { rawIn ->
                BufferedInputStream(rawIn, IO_BUFFER).use { input ->
                    BufferedOutputStream(conn.outputStream, IO_BUFFER).use { out ->
                        val buffer = ByteArray(IO_BUFFER)
                        var sent = 0L
                        var lastPct = -1
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            out.write(buffer, 0, read)
                            sent += read
                            if (totalSize > 0) {
                                val pct = ((sent * 100) / totalSize).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                        out.flush()
                    }
                }
            } ?: return@withContext Result.failure(IllegalStateException("Không đọc được dữ liệu tệp"))

            val code = conn.responseCode
            conn.disconnect()
            if (code in 200..299) {
                onProgress(100)
                Result.success(name)
            } else {
                Result.failure(RuntimeException("HTTP $code"))
            }
        } catch (ex: Exception) {
            Result.failure(ex)
        }
    }

    suspend fun fetchMonitors(bridgeUrl: String): Pair<Boolean, List<MonitorInfo>> = withContext(Dispatchers.IO) {
        try {
            val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext false to emptyList()
            val url = "$base/api/remote/monitors?t=${URLEncoder.encode(token, "UTF-8")}"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 6000
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val obj = JSONObject(body)
            val isAdmin = obj.optBoolean("is_admin", false)
            val arr = obj.optJSONArray("monitors") ?: JSONArray()
            val list = ArrayList<MonitorInfo>()
            for (i in 0 until arr.length()) {
                val m = arr.getJSONObject(i)
                list.add(MonitorInfo(m.optInt("id", 0), m.optString("name", "Màn hình ${i + 1}"), m.optInt("width", 1920), m.optInt("height", 1080)))
            }
            isAdmin to list
        } catch (_: Exception) {
            false to emptyList()
        }
    }

    /**
     * Persistent MJPEG stream reader over a single HTTP connection for low-latency 15-25 FPS remote desktop.
     */
    suspend fun streamMjpegFrames(
        bridgeUrl: String,
        preset: String,
        monitorId: Int,
        isActive: () -> Boolean,
        onFrame: (Bitmap) -> Unit
    ) = withContext(Dispatchers.IO) {
        val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext
        val url = "$base/api/remote/mjpeg?t=${URLEncoder.encode(token, "UTF-8")}&preset=${URLEncoder.encode(preset, "UTF-8")}&monitor=$monitorId&cursor=1"
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 10000
                useCaches = false
                setRequestProperty("User-Agent", "LEHAAirLinkAndroid/1.5.0")
            }
            if (conn.responseCode !in 200..299) return@withContext
            val inp = BufferedInputStream(conn.inputStream, 256 * 1024)
            val decodeOpts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.RGB_565
            }

            fun readAsciiLine(): String? {
                val sb = StringBuilder(64)
                while (true) {
                    val b = inp.read()
                    if (b == -1) return if (sb.isNotEmpty()) sb.toString() else null
                    if (b == '\n'.code) {
                        if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
                        return sb.toString()
                    }
                    sb.append(b.toChar())
                    if (sb.length > 4096) return sb.toString()
                }
            }

            while (isActive()) {
                // Find Content-Length header in multipart boundary section
                var contentLen = -1
                while (isActive()) {
                    val line = readAsciiLine() ?: return@withContext
                    if (line.isEmpty() && contentLen > 0) break
                    if (line.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLen = line.substringAfter(':').trim().toIntOrNull() ?: -1
                    }
                }
                if (contentLen <= 0 || contentLen > 12 * 1024 * 1024) continue
                val frameBytes = ByteArray(contentLen)
                var offset = 0
                while (offset < contentLen && isActive()) {
                    val r = inp.read(frameBytes, offset, contentLen - offset)
                    if (r == -1) return@withContext
                    offset += r
                }
                if (offset == contentLen) {
                    val bmp = BitmapFactory.decodeByteArray(frameBytes, 0, contentLen, decodeOpts)
                    if (bmp != null) onFrame(bmp)
                }
            }
        } catch (_: Exception) {
            // Reconnect handled by caller loop
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    suspend fun fetchRemoteChat(bridgeUrl: String): List<ChatMsgItem> = withContext(Dispatchers.IO) {
        try {
            val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext emptyList()
            val url = "$base/api/chat?t=${URLEncoder.encode(token, "UTF-8")}"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply { connectTimeout = 4000; readTimeout = 6000 }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val arr = JSONObject(body).optJSONArray("messages") ?: JSONArray()
            val list = ArrayList<ChatMsgItem>()
            for (i in 0 until arr.length()) {
                val m = arr.getJSONObject(i)
                list.add(
                    ChatMsgItem(
                        id = m.optString("id", "$i"),
                        senderName = m.optString("sender_name", "PC"),
                        text = m.optString("text", ""),
                        incoming = m.optBoolean("incoming", false)
                    )
                )
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun sendRemoteChat(bridgeUrl: String, text: String): List<ChatMsgItem> = withContext(Dispatchers.IO) {
        try {
            val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext emptyList()
            val url = "$base/api/chat?t=${URLEncoder.encode(token, "UTF-8")}"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 4000
                readTimeout = 6000
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(JSONObject().put("text", text).toString().toByteArray(Charsets.UTF_8)) }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val arr = JSONObject(body).optJSONArray("messages") ?: JSONArray()
            val list = ArrayList<ChatMsgItem>()
            for (i in 0 until arr.length()) {
                val m = arr.getJSONObject(i)
                list.add(
                    ChatMsgItem(
                        id = m.optString("id", "$i"),
                        senderName = m.optString("sender_name", "PC"),
                        text = m.optString("text", ""),
                        incoming = m.optBoolean("incoming", false)
                    )
                )
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }


    fun getLocalDeviceId(context: Context): String {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString("local_device_id", "") ?: ""
        if (existing.isNotBlank()) return existing
        val modelTag = Build.MODEL.replace(Regex("[^A-Za-z0-9]"), "").lowercase().take(10)
        val fresh = "and_${modelTag}_${java.util.UUID.randomUUID().toString().replace("-", "").take(6)}"
        prefs.edit().putString("local_device_id", fresh).apply()
        return fresh
    }

    fun getLocalDeviceName(context: Context? = null): String {
        if (context != null) {
            val saved = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getString("local_device_name", "") ?: ""
            if (saved.isNotBlank()) return saved
        }
        return "${Build.MANUFACTURER} ${Build.MODEL}".trim()
    }

    fun saveLocalDeviceName(context: Context, name: String) {
        val clean = name.trim()
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString("local_device_name", clean)
            .apply()
    }

    fun getLocalDeviceType(context: Context): String {
        val modelLow = Build.MODEL.lowercase()
        if (modelLow.contains("tab") || modelLow.contains("pad")) return "tablet"
        if (modelLow.contains("fold")) return "phone"
        return if (context.resources.configuration.smallestScreenWidthDp >= 600) "tablet" else "phone"
    }

    /** Register this device into the 3-device Mesh Hub and retrieve all synced devices + pending Offline Inbox. */
    suspend fun syncMeshAndInbox(
        context: Context,
        bridgeUrl: String,
        agentActive: Boolean,
        screenActive: Boolean
    ): Result<Pair<List<MeshDeviceItem>, List<OfflineInboxItem>>> = withContext(Dispatchers.IO) {
        try {
            val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext Result.failure(IllegalArgumentException("Chưa kết nối"))
            val url = "$base/api/mesh/register?t=${URLEncoder.encode(token, "UTF-8")}"
            val payload = JSONObject().apply {
                put("device_id", getLocalDeviceId(context))
                put("name", getLocalDeviceName(context))
                put("device_type", getLocalDeviceType(context))
                put("os", "Android ${Build.VERSION.RELEASE}")
                put("port", PhoneFileServer.PORT_HTTP)
                put("agent_active", agentActive)
                put("remote_screen_active", screenActive)
            }
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 4000
                readTimeout = 6000
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val obj = JSONObject(body)
            if (!obj.optBoolean("ok")) return@withContext Result.failure(RuntimeException("Mesh sync rejected"))

            val myId = getLocalDeviceId(context)
            val devArr = obj.optJSONArray("devices") ?: JSONArray()
            val devs = ArrayList<MeshDeviceItem>()
            for (i in 0 until devArr.length()) {
                val d = devArr.getJSONObject(i)
                val did = d.optString("device_id")
                if (did == myId) continue
                devs.add(
                    MeshDeviceItem(
                        deviceId = did,
                        name = d.optString("name", did),
                        deviceType = d.optString("device_type", "pc"),
                        ip = d.optString("ip", ""),
                        agentPort = d.optInt("agent_port", PhoneFileServer.PORT_HTTP),
                        mac = d.optString("mac", ""),
                        online = d.optBoolean("online", false),
                        isSelf = false,
                        remoteScreenActive = d.optBoolean("remote_screen_active", false)
                    )
                )
            }

            val inArr = obj.optJSONArray("inbox") ?: JSONArray()
            val inbox = ArrayList<OfflineInboxItem>()
            for (i in 0 until inArr.length()) {
                val it = inArr.getJSONObject(i)
                inbox.add(
                    OfflineInboxItem(
                        id = it.getString("id"),
                        senderName = it.optString("sender_name", "LEHA"),
                        filename = it.optString("filename", "file.bin"),
                        size = it.optLong("size", 0L)
                    )
                )
            }
            Result.success(devs to inbox)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun buildOfflineDownloadUrl(bridgeUrl: String, itemId: String): String {
        val (base, token, _) = parseEndpoint(bridgeUrl) ?: return ""
        return "$base/api/offline/download/${URLEncoder.encode(itemId, "UTF-8")}?t=${URLEncoder.encode(token, "UTF-8")}"
    }

    suspend fun ackOfflineItem(bridgeUrl: String, itemId: String) = withContext(Dispatchers.IO) {
        try {
            val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext
            val url = "$base/api/offline/ack?t=${URLEncoder.encode(token, "UTF-8")}"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 3000
                readTimeout = 4000
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(JSONObject().put("id", itemId).toString().toByteArray(Charsets.UTF_8)) }
            conn.responseCode
            conn.disconnect()
        } catch (_: Exception) {
        }
    }

    /** Enqueue a file via the PC Hub's Offline Queue for another mesh device (e.g. Fold 7 -> Tab S9). */
    suspend fun enqueueOfflineUriToHub(
        context: Context,
        bridgeUrl: String,
        targetDeviceId: String,
        targetName: String,
        uri: Uri,
        onProgress: (Int) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext Result.failure(IllegalArgumentException("Hub offline"))
            val name = resolveDisplayName(context, uri)
            val totalSize = resolveFileSize(context, uri)
            val url = "$base/api/offline/enqueue?t=${URLEncoder.encode(token, "UTF-8")}" +
                "&target_id=${URLEncoder.encode(targetDeviceId, "UTF-8")}" +
                "&target_name=${URLEncoder.encode(targetName, "UTF-8")}" +
                "&sender_id=${URLEncoder.encode(getLocalDeviceId(context), "UTF-8")}" +
                "&sender_name=${URLEncoder.encode(getLocalDeviceName(context), "UTF-8")}" +
                "&name=${URLEncoder.encode(name, "UTF-8")}"

            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                doOutput = true
                connectTimeout = 8000
                readTimeout = 90000
                setRequestProperty("Content-Type", "application/octet-stream")
                if (totalSize >= 0) setFixedLengthStreamingMode(totalSize) else setChunkedStreamingMode(IO_BUFFER)
            }
            context.contentResolver.openInputStream(uri)?.use { rawIn ->
                BufferedInputStream(rawIn, IO_BUFFER).use { inp ->
                    BufferedOutputStream(conn.outputStream, IO_BUFFER).use { out ->
                        val buf = ByteArray(IO_BUFFER)
                        var sent = 0L
                        var n: Int
                        while (inp.read(buf).also { n = it } != -1) {
                            out.write(buf, 0, n)
                            sent += n
                            if (totalSize > 0) onProgress(((sent * 100) / totalSize).toInt().coerceIn(0, 100))
                        }
                        out.flush()
                    }
                }
            } ?: return@withContext Result.failure(IllegalStateException("Không đọc được tệp"))
            val code = conn.responseCode
            conn.disconnect()
            if (code in 200..299) {
                onProgress(100)
                Result.success(name)
            } else {
                Result.failure(RuntimeException("HTTP $code"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** Flush a locally saved Android offline outbox File to the PC once the PC comes online. */
    suspend fun uploadLocalFileToHub(
        context: Context,
        bridgeUrl: String,
        item: LocalOfflineOutboxItem
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val file = File(item.localPath)
            if (!file.isFile) return@withContext false
            val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext false
            val isPcTarget = item.targetDeviceId == "__pc__" || item.targetDeviceId.startsWith("pc_")
            val url = if (isPcTarget) {
                "$base/api/upload?t=${URLEncoder.encode(token, "UTF-8")}&name=${URLEncoder.encode(item.fileName, "UTF-8")}&mode=media"
            } else {
                "$base/api/offline/enqueue?t=${URLEncoder.encode(token, "UTF-8")}" +
                    "&target_id=${URLEncoder.encode(item.targetDeviceId, "UTF-8")}" +
                    "&target_name=${URLEncoder.encode(item.targetName, "UTF-8")}" +
                    "&sender_id=${URLEncoder.encode(getLocalDeviceId(context), "UTF-8")}" +
                    "&sender_name=${URLEncoder.encode(getLocalDeviceName(context), "UTF-8")}" +
                    "&name=${URLEncoder.encode(item.fileName, "UTF-8")}"
            }
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                doOutput = true
                connectTimeout = 8000
                readTimeout = 90000
                setFixedLengthStreamingMode(file.length())
                setRequestProperty("Content-Type", "application/octet-stream")
            }
            BufferedInputStream(java.io.FileInputStream(file), IO_BUFFER).use { inp ->
                BufferedOutputStream(conn.outputStream, IO_BUFFER).use { out ->
                    inp.copyTo(out, IO_BUFFER)
                    out.flush()
                }
            }
            val ok = conn.responseCode in 200..299
            conn.disconnect()
            ok
        } catch (_: Exception) {
            false
        }
    }

    /** Direct P2P upload from Z Fold 7 to Samsung Tab S9 (or vice versa) on port 53413. */
    suspend fun uploadDirectToAndroidPeer(
        context: Context,
        targetIp: String,
        targetPort: Int,
        uri: Uri,
        onProgress: (Int) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val name = resolveDisplayName(context, uri)
            val totalSize = resolveFileSize(context, uri)
            val url = "http://$targetIp:$targetPort/api/fs/upload?auto_gallery=1&sender_name=${URLEncoder.encode(getLocalDeviceName(context), "UTF-8")}&name=${URLEncoder.encode(name, "UTF-8")}"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                doOutput = true
                connectTimeout = 5000
                readTimeout = 90000
                setRequestProperty("Content-Type", "application/octet-stream")
                if (totalSize >= 0) setFixedLengthStreamingMode(totalSize) else setChunkedStreamingMode(IO_BUFFER)
            }
            context.contentResolver.openInputStream(uri)?.use { rawIn ->
                BufferedInputStream(rawIn, IO_BUFFER).use { inp ->
                    BufferedOutputStream(conn.outputStream, IO_BUFFER).use { out ->
                        val buf = ByteArray(IO_BUFFER)
                        var sent = 0L
                        var n: Int
                        while (inp.read(buf).also { n = it } != -1) {
                            out.write(buf, 0, n)
                            sent += n
                            if (totalSize > 0) onProgress(((sent * 100) / totalSize).toInt().coerceIn(0, 100))
                        }
                        out.flush()
                    }
                }
            } ?: return@withContext Result.failure(IllegalStateException("Không đọc được tệp"))
            val ok = conn.responseCode in 200..299
            conn.disconnect()
            if (ok) { onProgress(100); Result.success(name) } else Result.failure(RuntimeException("Peer rejected"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** Direct P2P MJPEG stream viewer for Phone <-> Tablet remote control (port 53413). */
    suspend fun streamDirectAndroidMjpeg(
        targetIp: String,
        targetPort: Int,
        isActive: () -> Boolean,
        onFrame: (Bitmap) -> Unit
    ) = withContext(Dispatchers.IO) {
        val url = "http://$targetIp:$targetPort/api/remote/mjpeg"
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 9000
                useCaches = false
            }
            if (conn.responseCode !in 200..299) return@withContext
            val inp = BufferedInputStream(conn.inputStream, 256 * 1024)
            val decodeOpts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }

            fun readAsciiLine(): String? {
                val sb = StringBuilder(64)
                while (true) {
                    val b = inp.read()
                    if (b == -1) return if (sb.isNotEmpty()) sb.toString() else null
                    if (b == '\n'.code) {
                        if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
                        return sb.toString()
                    }
                    sb.append(b.toChar())
                    if (sb.length > 4096) return sb.toString()
                }
            }

            while (isActive()) {
                var contentLen = -1
                while (isActive()) {
                    val line = readAsciiLine() ?: return@withContext
                    if (line.isEmpty() && contentLen > 0) break
                    if (line.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLen = line.substringAfter(':').trim().toIntOrNull() ?: -1
                    }
                }
                if (contentLen <= 0 || contentLen > 10 * 1024 * 1024) continue
                val frameBytes = ByteArray(contentLen)
                var offset = 0
                while (offset < contentLen && isActive()) {
                    val r = inp.read(frameBytes, offset, contentLen - offset)
                    if (r == -1) return@withContext
                    offset += r
                }
                if (offset == contentLen) {
                    val bmp = BitmapFactory.decodeByteArray(frameBytes, 0, contentLen, decodeOpts)
                    if (bmp != null) onFrame(bmp)
                }
            }
        } catch (_: Exception) {
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    suspend fun sendDirectAndroidInput(targetIp: String, targetPort: Int, payload: JSONObject): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val conn = (URL("http://$targetIp:$targetPort/api/remote/input").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 2500
                    readTimeout = 3500
                    setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                val ok = conn.responseCode in 200..299
                conn.disconnect()
                ok
            } catch (_: Exception) {
                false
            }
        }


    /* ==================== SAMSUNG FLOW-STYLE 3-DEVICE CHAT API ==================== */

    private fun parseFlowList(arr: JSONArray?): List<FlowMessageItem> {
        if (arr == null) return emptyList()
        val list = ArrayList<FlowMessageItem>(arr.length())
        for (i in 0 until arr.length()) {
            val m = arr.getJSONObject(i)
            list.add(
                FlowMessageItem(
                    id = m.optString("id", "$i"),
                    kind = m.optString("kind", "text"),
                    senderId = m.optString("sender_id", ""),
                    senderName = m.optString("sender_name", "Device"),
                    senderType = m.optString("sender_type", "pc"),
                    text = m.optString("text", ""),
                    isUrl = m.optBoolean("is_url", false),
                    hasFile = m.optBoolean("has_file", false),
                    fileName = m.optString("file_name", ""),
                    fileSize = m.optLong("file_size", 0L),
                    timestamp = m.optDouble("timestamp", 0.0)
                )
            )
        }
        return list
    }

    suspend fun fetchFlowMessages(bridgeUrl: String): List<FlowMessageItem> = withContext(Dispatchers.IO) {
        try {
            val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext emptyList()
            val url = "$base/api/flow/messages?t=${URLEncoder.encode(token, "UTF-8")}"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 6000
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            parseFlowList(JSONObject(body).optJSONArray("messages"))
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun postFlowText(context: Context, bridgeUrl: String, text: String): List<FlowMessageItem> =
        withContext(Dispatchers.IO) {
            try {
                val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext emptyList()
                val url = "$base/api/flow/text?t=${URLEncoder.encode(token, "UTF-8")}"
                val payload = JSONObject().apply {
                    put("text", text)
                    put("sender_id", getLocalDeviceId(context))
                    put("sender_name", getLocalDeviceName(context))
                    put("sender_type", getLocalDeviceType(context))
                }
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 4000
                    readTimeout = 6000
                    setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                parseFlowList(JSONObject(body).optJSONArray("messages"))
            } catch (_: Exception) {
                emptyList()
            }
        }

    suspend fun uploadFlowFile(
        context: Context,
        bridgeUrl: String,
        uri: Uri,
        caption: String = ""
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext Result.failure(IllegalArgumentException("Chưa kết nối"))
            val name = resolveDisplayName(context, uri)
            val totalSize = resolveFileSize(context, uri)
            val url = "$base/api/flow/upload?t=${URLEncoder.encode(token, "UTF-8")}" +
                "&sender_id=${URLEncoder.encode(getLocalDeviceId(context), "UTF-8")}" +
                "&sender_name=${URLEncoder.encode(getLocalDeviceName(context), "UTF-8")}" +
                "&sender_type=${URLEncoder.encode(getLocalDeviceType(context), "UTF-8")}" +
                "&name=${URLEncoder.encode(name, "UTF-8")}" +
                "&caption=${URLEncoder.encode(caption, "UTF-8")}"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                doOutput = true
                connectTimeout = 8000
                readTimeout = 90000
                setRequestProperty("Content-Type", "application/octet-stream")
                if (totalSize >= 0) setFixedLengthStreamingMode(totalSize) else setChunkedStreamingMode(IO_BUFFER)
            }
            context.contentResolver.openInputStream(uri)?.use { rawIn ->
                BufferedInputStream(rawIn, IO_BUFFER).use { inp ->
                    BufferedOutputStream(conn.outputStream, IO_BUFFER).use { out ->
                        inp.copyTo(out, IO_BUFFER)
                        out.flush()
                    }
                }
            } ?: return@withContext Result.failure(IllegalStateException("Không đọc được tệp"))
            val ok = conn.responseCode in 200..299
            conn.disconnect()
            if (ok) Result.success(true) else Result.failure(RuntimeException("HTTP error"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteFlowMessage(bridgeUrl: String, msgId: String): List<FlowMessageItem> =
        withContext(Dispatchers.IO) {
            try {
                val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext emptyList()
                val url = "$base/api/flow/delete?t=${URLEncoder.encode(token, "UTF-8")}"
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 4000
                    readTimeout = 6000
                    setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use { it.write(JSONObject().put("id", msgId).toString().toByteArray(Charsets.UTF_8)) }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                parseFlowList(JSONObject(body).optJSONArray("messages"))
            } catch (_: Exception) {
                emptyList()
            }
        }

    fun buildFlowFileUrl(bridgeUrl: String, msgId: String, inline: Boolean): String {
        val (base, token, _) = parseEndpoint(bridgeUrl) ?: return ""
        return "$base/api/flow/file/${URLEncoder.encode(msgId, "UTF-8")}?t=${URLEncoder.encode(token, "UTF-8")}&inline=${if (inline) "1" else "0"}"
    }

    suspend fun fetchImageThumbnail(imageUrl: String): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val conn = (URL(imageUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 8000
            }
            if (conn.responseCode !in 200..299) {
                conn.disconnect()
                return@withContext null
            }
            val bytes = conn.inputStream.use { it.readBytes() }
            conn.disconnect()
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / sample > 640 || bounds.outHeight / sample > 640) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Exception) {
            null
        }
    }

    /* ==================== PC FILE MANAGER CRUD ==================== */

    suspend fun createPcFolder(bridgeUrl: String, parentDir: String, name: String): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            postSimpleAction(bridgeUrl, "/api/pc/mkdir", JSONObject().put("dir", parentDir).put("name", name))
        }

    suspend fun renamePcEntry(bridgeUrl: String, path: String, newName: String): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            postSimpleAction(bridgeUrl, "/api/pc/rename", JSONObject().put("path", path).put("new_name", newName))
        }

    suspend fun movePcEntry(bridgeUrl: String, src: String, destDir: String): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            postSimpleAction(bridgeUrl, "/api/pc/move", JSONObject().put("src", src).put("dest_dir", destDir))
        }

    suspend fun copyPcEntry(bridgeUrl: String, src: String, destDir: String): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            postSimpleAction(bridgeUrl, "/api/pc/copy", JSONObject().put("src", src).put("dest_dir", destDir))
        }

    suspend fun deletePcEntry(bridgeUrl: String, path: String): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            postSimpleAction(bridgeUrl, "/api/pc/delete", JSONObject().put("path", path).put("use_trash", true))
        }

    /* ==================== DIRECT ANDROID PEER FILE MANAGER CRUD (PORT 53413) ==================== */

    suspend fun fetchAndroidPeerDirectory(
        targetIp: String,
        targetPort: Int,
        path: String = "",
        query: String = ""
    ): Result<List<PcEntryItem>> = withContext(Dispatchers.IO) {
        try {
            val url = "http://$targetIp:$targetPort/api/fs/list?path=${URLEncoder.encode(path, "UTF-8")}&q=${URLEncoder.encode(query, "UTF-8")}"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 8000
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val obj = JSONObject(body)
            if (!obj.optBoolean("ok")) return@withContext Result.failure(RuntimeException(obj.optString("error", "Không thể đọc thư mục")))
            val arr = obj.optJSONArray("entries") ?: JSONArray()
            val list = ArrayList<PcEntryItem>(arr.length())
            for (i in 0 until arr.length()) {
                val e = arr.getJSONObject(i)
                list.add(
                    PcEntryItem(
                        name = e.getString("name"),
                        path = e.getString("path"),
                        isDir = e.optBoolean("is_dir", false),
                        size = e.optLong("size", 0L),
                        category = e.optString("category", "file")
                    )
                )
            }
            Result.success(list)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun buildAndroidPeerFileUrl(targetIp: String, targetPort: Int, relPath: String): String =
        "http://$targetIp:$targetPort/api/fs/file?path=${URLEncoder.encode(relPath, "UTF-8")}"

    private suspend fun postAndroidPeerFsAction(
        targetIp: String,
        targetPort: Int,
        route: String,
        params: Map<String, String>
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            val qs = params.entries.joinToString("&") {
                "${URLEncoder.encode(it.key, "UTF-8")}=${URLEncoder.encode(it.value, "UTF-8")}"
            }
            val conn = (URL("http://$targetIp:$targetPort$route?$qs").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 4000
                readTimeout = 20000
            }
            conn.outputStream.use { it.write(ByteArray(0)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = JSONObject(stream.bufferedReader().use { it.readText() })
            conn.disconnect()
            resp.optBoolean("ok", false) to (resp.optString("name").ifBlank { resp.optString("error", "Hoàn tất") })
        } catch (e: Exception) {
            false to (e.message ?: "Lỗi kết nối thiết bị")
        }
    }

    suspend fun createAndroidPeerFolder(ip: String, port: Int, parentDir: String, name: String) =
        postAndroidPeerFsAction(ip, port, "/api/fs/mkdir", mapOf("dir" to parentDir, "name" to name))

    suspend fun renameAndroidPeerEntry(ip: String, port: Int, path: String, newName: String) =
        postAndroidPeerFsAction(ip, port, "/api/fs/rename", mapOf("path" to path, "new_name" to newName))

    suspend fun moveAndroidPeerEntry(ip: String, port: Int, src: String, destDir: String) =
        postAndroidPeerFsAction(ip, port, "/api/fs/move", mapOf("src" to src, "dest_dir" to destDir))

    suspend fun copyAndroidPeerEntry(ip: String, port: Int, src: String, destDir: String) =
        postAndroidPeerFsAction(ip, port, "/api/fs/copy", mapOf("src" to src, "dest_dir" to destDir))

    suspend fun deleteAndroidPeerEntry(ip: String, port: Int, path: String) =
        postAndroidPeerFsAction(ip, port, "/api/fs/delete", mapOf("path" to path))

    suspend fun uploadToAndroidPeerDir(
        context: Context,
        targetIp: String,
        targetPort: Int,
        targetDir: String,
        uri: Uri,
        onProgress: (Int) -> Unit = {}
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val name = resolveDisplayName(context, uri)
            val totalSize = resolveFileSize(context, uri)
            val url = "http://$targetIp:$targetPort/api/fs/upload?dir=${URLEncoder.encode(targetDir, "UTF-8")}&name=${URLEncoder.encode(name, "UTF-8")}"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                doOutput = true
                connectTimeout = 5000
                readTimeout = 90000
                setRequestProperty("Content-Type", "application/octet-stream")
                if (totalSize >= 0) setFixedLengthStreamingMode(totalSize) else setChunkedStreamingMode(IO_BUFFER)
            }
            context.contentResolver.openInputStream(uri)?.use { rawIn ->
                BufferedInputStream(rawIn, IO_BUFFER).use { inp ->
                    BufferedOutputStream(conn.outputStream, IO_BUFFER).use { out ->
                        val buf = ByteArray(IO_BUFFER)
                        var sent = 0L
                        var n: Int
                        while (inp.read(buf).also { n = it } != -1) {
                            out.write(buf, 0, n)
                            sent += n
                            if (totalSize > 0) onProgress(((sent * 100) / totalSize).toInt().coerceIn(0, 100))
                        }
                        out.flush()
                    }
                }
            } ?: return@withContext Result.failure(IllegalStateException("Không đọc được tệp"))
            val ok = conn.responseCode in 200..299
            conn.disconnect()
            if (ok) { onProgress(100); Result.success(name) } else Result.failure(RuntimeException("Từ chối ghi tệp"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }


    /* ==================== SERVERLESS ANDROID-TO-ANDROID P2P HELPERS ==================== */

    fun getLocalWifiIp(): String {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            var fallback = ""
            while (ifaces != null && ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    val ip = addr.hostAddress ?: continue
                    if (ip.contains(":") || ip.startsWith("127.") || ip.startsWith("169.254.")) continue
                    if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) return ip
                    if (fallback.isEmpty()) fallback = ip
                }
            }
            return fallback
        } catch (_: Exception) {
            return ""
        }
    }

    fun buildLocalPeerQrUri(context: Context): String {
        val ip = getLocalWifiIp()
        if (ip.isBlank()) return ""
        val id = URLEncoder.encode(getLocalDeviceId(context), "UTF-8")
        val name = URLEncoder.encode(getLocalDeviceName(context), "UTF-8")
        val dtype = URLEncoder.encode(getLocalDeviceType(context), "UTF-8")
        return "leha-peer://$ip:${PhoneFileServer.PORT_HTTP}?id=$id&name=$name&type=$dtype"
    }

    fun parsePeerQrUri(raw: String): MeshDeviceItem? {
        val clean = raw.trim()
        if (!clean.startsWith("leha-peer://")) return null
        val uri = Uri.parse(clean)
        val ip = uri.host ?: return null
        val port = if (uri.port > 0) uri.port else PhoneFileServer.PORT_HTTP
        val id = uri.getQueryParameter("id") ?: "android-$ip"
        val name = uri.getQueryParameter("name") ?: "Android ($ip)"
        val dtype = uri.getQueryParameter("type") ?: if (name.lowercase().contains("tab")) "tablet" else "phone"
        return MeshDeviceItem(
            deviceId = id,
            name = name,
            deviceType = dtype,
            ip = ip,
            agentPort = port,
            mac = "",
            online = true,
            isSelf = false,
            remoteScreenActive = false
        )
    }

    fun saveKnownAndroidPeer(context: Context, peer: MeshDeviceItem) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val existing = getKnownAndroidPeers(context).filter { it.deviceId != peer.deviceId && it.ip != peer.ip }.toMutableList()
        existing.add(0, peer)
        val arr = JSONArray()
        for (p in existing.take(12)) {
            arr.put(
                JSONObject().apply {
                    put("deviceId", p.deviceId)
                    put("name", p.name)
                    put("deviceType", p.deviceType)
                    put("ip", p.ip)
                    put("agentPort", p.agentPort)
                }
            )
        }
        prefs.edit().putString("known_android_peers", arr.toString()).apply()
    }

    fun getKnownAndroidPeers(context: Context): List<MeshDeviceItem> {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getString("known_android_peers", "[]") ?: "[]"
        val out = ArrayList<MeshDeviceItem>()
        val myId = getLocalDeviceId(context)
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = o.optString("deviceId", "")
                if (id.isBlank() || id == myId) continue
                out.add(
                    MeshDeviceItem(
                        deviceId = id,
                        name = o.optString("name", "Android"),
                        deviceType = o.optString("deviceType", "phone"),
                        ip = o.optString("ip", ""),
                        agentPort = o.optInt("agentPort", PhoneFileServer.PORT_HTTP),
                        mac = "",
                        online = false,
                        isSelf = false,
                        remoteScreenActive = false
                    )
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    /** Probe a direct Android peer on TCP 53413 and exchange mutual hello identity. */
    suspend fun probeAndroidPeer(context: Context, ip: String, port: Int = PhoneFileServer.PORT_HTTP): MeshDeviceItem? =
        withContext(Dispatchers.IO) {
            val cleanIp = ip.trim()
            if (cleanIp.isEmpty()) return@withContext null
            try {
                val payload = JSONObject().apply {
                    put("device_id", getLocalDeviceId(context))
                    put("name", getLocalDeviceName(context))
                    put("device_type", getLocalDeviceType(context))
                    put("port", PhoneFileServer.PORT_HTTP)
                    put("remote_screen_active", AndroidScreenCaster.isCasting())
                }
                val conn = (URL("http://$cleanIp:$port/api/peer/hello").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 900
                    readTimeout = 1500
                    setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                if (conn.responseCode !in 200..299) {
                    conn.disconnect()
                    return@withContext null
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val obj = JSONObject(body)
                val pid = obj.optString("device_id", "")
                if (pid.isBlank() || pid == getLocalDeviceId(context)) return@withContext null
                val peer = MeshDeviceItem(
                    deviceId = pid,
                    name = obj.optString("name", cleanIp),
                    deviceType = obj.optString("device_type", "phone"),
                    ip = cleanIp,
                    agentPort = obj.optInt("port", port),
                    mac = "",
                    online = true,
                    isSelf = false,
                    remoteScreenActive = obj.optBoolean("remote_screen_active", false)
                )
                PhoneFileServer.registerDirectPeer(peer)
                peer
            } catch (_: Exception) {
                null
            }
        }

    /** Active parallel /24 subnet scan on TCP 53413 with mutual hello so BOTH devices discover each other instantly. */
    suspend fun scanLanForAndroidPeers(context: Context): List<MeshDeviceItem> = withContext(Dispatchers.IO) {
        val localIp = getLocalWifiIp()
        val parts = localIp.split(".")
        if (parts.size != 4) return@withContext PhoneFileServer.getLiveDirectPeers()
        val prefix = "${parts[0]}.${parts[1]}.${parts[2]}"
        val myId = getLocalDeviceId(context)
        val myName = getLocalDeviceName(context)
        val myType = getLocalDeviceType(context)
        val helloBytes = JSONObject().apply {
            put("device_id", myId)
            put("name", myName)
            put("device_type", myType)
            put("port", PhoneFileServer.PORT_HTTP)
            put("remote_screen_active", AndroidScreenCaster.isCasting())
        }.toString().toByteArray(Charsets.UTF_8)

        val pool = java.util.concurrent.Executors.newFixedThreadPool(64)
        val futures = ArrayList<java.util.concurrent.Future<MeshDeviceItem?>>()
        try {
            for (i in 1..254) {
                val candidate = "$prefix.$i"
                if (candidate == localIp) continue
                futures.add(pool.submit<MeshDeviceItem?> {
                    try {
                        val s = java.net.Socket()
                        s.connect(java.net.InetSocketAddress(candidate, PhoneFileServer.PORT_HTTP), 450)
                        s.close()
                        val conn = (URL("http://$candidate:${PhoneFileServer.PORT_HTTP}/api/peer/hello").openConnection() as HttpURLConnection).apply {
                            requestMethod = "POST"
                            doOutput = true
                            connectTimeout = 900
                            readTimeout = 1200
                            setRequestProperty("Content-Type", "application/json")
                        }
                        conn.outputStream.use { it.write(helloBytes) }
                        if (conn.responseCode !in 200..299) {
                            conn.disconnect()
                            return@submit null
                        }
                        val obj = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                        conn.disconnect()
                        val pid = obj.optString("device_id", "")
                        if (pid.isBlank() || pid == myId) return@submit null
                        val peer = MeshDeviceItem(
                            deviceId = pid,
                            name = obj.optString("name", candidate),
                            deviceType = obj.optString("device_type", "phone"),
                            ip = candidate,
                            agentPort = obj.optInt("port", PhoneFileServer.PORT_HTTP),
                            mac = "",
                            online = true,
                            isSelf = false,
                            remoteScreenActive = obj.optBoolean("remote_screen_active", false)
                        )
                        PhoneFileServer.registerDirectPeer(peer)
                        peer
                    } catch (_: Exception) {
                        null
                    }
                })
            }
            for (f in futures) {
                try { f.get() } catch (_: Exception) {}
            }
        } finally {
            pool.shutdownNow()
        }
        PhoneFileServer.getLiveDirectPeers()
    }

    /** Push a Flow text message directly to an Android peer (Zero-Laptop Direct P2P Flow). */
    suspend fun pushFlowTextToAndroidPeer(
        peer: MeshDeviceItem,
        item: FlowMessageItem
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("id", item.id)
                put("text", item.text)
                put("sender_id", item.senderId)
                put("sender_name", item.senderName)
                put("sender_type", item.senderType)
            }
            val conn = (URL("http://${peer.ip}:${peer.agentPort}/api/flow/text").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 3000
                readTimeout = 4000
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val ok = conn.responseCode in 200..299
            conn.disconnect()
            ok
        } catch (_: Exception) {
            false
        }
    }

    /** Push a Flow attachment directly to an Android peer (Zero-Laptop Direct P2P Flow). */
    suspend fun pushFlowFileToAndroidPeer(
        peer: MeshDeviceItem,
        item: FlowMessageItem,
        file: File
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val url = "http://${peer.ip}:${peer.agentPort}/api/flow/upload" +
                "?id=${URLEncoder.encode(item.id, "UTF-8")}" +
                "&sender_id=${URLEncoder.encode(item.senderId, "UTF-8")}" +
                "&sender_name=${URLEncoder.encode(item.senderName, "UTF-8")}" +
                "&sender_type=${URLEncoder.encode(item.senderType, "UTF-8")}" +
                "&name=${URLEncoder.encode(item.fileName, "UTF-8")}" +
                "&caption=${URLEncoder.encode(item.text, "UTF-8")}"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                doOutput = true
                connectTimeout = 5000
                readTimeout = 60000
                setFixedLengthStreamingMode(file.length())
                setRequestProperty("Content-Type", "application/octet-stream")
            }
            BufferedInputStream(java.io.FileInputStream(file), IO_BUFFER).use { inp ->
                BufferedOutputStream(conn.outputStream, IO_BUFFER).use { out ->
                    inp.copyTo(out, IO_BUFFER)
                    out.flush()
                }
            }
            val ok = conn.responseCode in 200..299
            conn.disconnect()
            ok
        } catch (_: Exception) {
            false
        }
    }

    suspend fun deleteFlowMessageOnAndroidPeer(peer: MeshDeviceItem, msgId: String) = withContext(Dispatchers.IO) {
        try {
            val conn = (URL("http://${peer.ip}:${peer.agentPort}/api/flow/delete").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 2500
                readTimeout = 3500
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(JSONObject().put("id", msgId).toString().toByteArray(Charsets.UTF_8)) }
            conn.responseCode
            conn.disconnect()
        } catch (_: Exception) {
        }
    }

    /** Fetch Flow messages from an online Android peer and merge into LocalFlowStore for seamless sync. */
    suspend fun syncFlowFromAndroidPeer(context: Context, peer: MeshDeviceItem): Int = withContext(Dispatchers.IO) {
        if (peer.ip.isBlank() || peer.deviceType == "iphone") return@withContext 0
        try {
            val conn = (URL("http://${peer.ip}:${peer.agentPort}/api/flow/messages").openConnection() as HttpURLConnection).apply {
                connectTimeout = 1500
                readTimeout = 2500
            }
            if (conn.responseCode !in 200..299) {
                conn.disconnect()
                return@withContext 0
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val arr = JSONObject(body).optJSONArray("messages") ?: return@withContext 0
            val existingIds = LocalFlowStore.listMessages(context).map { it.id }.toHashSet()
            var added = 0
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = o.optString("id", "")
                if (id.isBlank() || id in existingIds) continue
                val hasFile = o.optBoolean("has_file", false)
                if (!hasFile) {
                    val txt = o.optString("text", "")
                    if (txt.isNotBlank()) {
                        LocalFlowStore.appendText(
                            context = context,
                            text = txt,
                            senderId = o.optString("sender_id", peer.deviceId),
                            senderName = o.optString("sender_name", peer.name),
                            senderType = o.optString("sender_type", peer.deviceType),
                            msgId = id
                        )
                        added++
                    }
                }
            }
            added
        } catch (_: Exception) {
            0
        }
    }

    fun buildLocalFlowFileUrl(msgId: String): String =
        "http://127.0.0.1:${PhoneFileServer.PORT_HTTP}/api/flow/file/${URLEncoder.encode(msgId, "UTF-8")}"

}
