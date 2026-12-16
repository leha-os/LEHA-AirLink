package vn.leha.airlink

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class DiscoveredHost(
    val name: String,
    val ip: String,
    val mobilePort: Int = 53412
)

data class StagedFileItem(
    val id: String,
    val name: String,
    val size: Long
)

data class PcEntryItem(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val category: String
)

data class ClipboardEntryItem(
    val id: String,
    val text: String,
    val source: String
)

object LanBridgeClient {
    private const val PREF_NAME = "leha_airlink_prefs"
    private const val KEY_BRIDGE_URL = "bridge_url"
    private const val UDP_DISCOVERY_PORT = 53410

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

    suspend fun discoverHosts(timeoutMs: Int = 3200): List<DiscoveredHost> = withContext(Dispatchers.IO) {
        val found = LinkedHashMap<String, DiscoveredHost>()
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket(UDP_DISCOVERY_PORT).apply {
                reuseAddress = true
                soTimeout = 500
            }
            val buf = ByteArray(4096)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val obj = JSONObject(String(packet.data, 0, packet.length, Charsets.UTF_8))
                    if (obj.optString("proto") == "LEHA-LINK/1.0" && obj.optString("kind") == "presence") {
                        val ip = packet.address.hostAddress ?: continue
                        found[ip] = DiscoveredHost(name = obj.optString("name", ip), ip = ip)
                    }
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        } finally {
            socket?.close()
        }
        found.values.toList()
    }

    suspend fun fetchStagedFiles(bridgeUrl: String): Result<Pair<String, List<StagedFileItem>>> = withContext(Dispatchers.IO) {
        try {
            val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext Result.failure(IllegalArgumentException("Invalid URL"))
            val url = "$base/api/files?t=${URLEncoder.encode(token, "UTF-8")}"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 8000
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val obj = JSONObject(body)
            if (!obj.optBoolean("ok")) return@withContext Result.failure(RuntimeException(obj.optString("error", "Auth failed")))
            val pcName = obj.optString("pc_name", "LEHA PC")
            val arr = obj.optJSONArray("files") ?: JSONArray()
            val list = ArrayList<StagedFileItem>()
            for (i in 0 until arr.length()) {
                val it = arr.getJSONObject(i)
                list.add(StagedFileItem(it.getString("id"), it.getString("name"), it.optLong("size", 0)))
            }
            Result.success(pcName to list)
        } catch (e: Exception) {
            Result.failure(e)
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
                val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext Result.failure(IllegalArgumentException("Invalid URL"))
                val url = "$base/api/pc/list?t=${URLEncoder.encode(token, "UTF-8")}&path=${URLEncoder.encode(path, "UTF-8")}&q=${URLEncoder.encode(query, "UTF-8")}"
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 10000
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val obj = JSONObject(body)
                if (!obj.optBoolean("ok")) return@withContext Result.failure(RuntimeException(obj.optString("error", "Failed")))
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

    suspend fun sendRemoteControl(bridgeUrl: String, action: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext false to "Chưa ghép đôi máy tính"
            val url = "$base/api/remote-control?t=${URLEncoder.encode(token, "UTF-8")}"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(JSONObject().put("action", action).toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = JSONObject(stream.bufferedReader().use { it.readText() })
            conn.disconnect()
            resp.optBoolean("ok", false) to (resp.optString("message").ifBlank { resp.optString("error", "Done") })
        } catch (e: Exception) {
            false to (e.message ?: "Network error")
        }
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
        return uri.lastPathSegment?.substringAfterLast('/') ?: "shared_${System.currentTimeMillis()}.bin"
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

    suspend fun uploadUri(
        context: Context,
        bridgeUrl: String,
        uri: Uri,
        targetPcDir: String? = null,
        onProgress: (Int) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val (base, token, _) = parseEndpoint(bridgeUrl) ?: return@withContext Result.failure(IllegalArgumentException("Invalid URL"))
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
                readTimeout = 60000
                setRequestProperty("User-Agent", "LEHAAirLinkAndroid/1.0.0")
                setRequestProperty("Content-Type", "application/octet-stream")
                if (totalSize >= 0) setFixedLengthStreamingMode(totalSize) else setChunkedStreamingMode(65536)
            }

            context.contentResolver.openInputStream(uri)?.use { input ->
                BufferedOutputStream(conn.outputStream, 65536).use { out ->
                    val buffer = ByteArray(65536)
                    var sent = 0L
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        out.write(buffer, 0, read)
                        sent += read
                        if (totalSize > 0) onProgress(((sent * 100) / totalSize).toInt().coerceIn(0, 100))
                    }
                    out.flush()
                }
            } ?: return@withContext Result.failure(IllegalStateException("Cannot open stream"))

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

    suspend fun downloadToDownloads(context: Context, downloadUrl: String, fileName: String): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                val conn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 60000
                }
                val dir = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), "LEHA_AirLink")
                dir.mkdirs()
                val outFile = File(dir, fileName)
                conn.inputStream.use { inp ->
                    FileOutputStream(outFile).use { out ->
                        inp.copyTo(out, 65536)
                    }
                }
                conn.disconnect()
                Result.success(outFile.absolutePath)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
}
