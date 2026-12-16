package vn.leha.airlink

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class DiscoveredHost(
    val deviceId: String,
    val name: String,
    val ip: String,
    val mobilePort: Int = 53412
)

data class PairedHost(
    val deviceId: String,
    val name: String,
    val ip: String,
    val mobilePort: Int,
    val pairedKey: String
)

object LanBridgeClient {
    private const val PREF_NAME = "leha_airlink_prefs"
    private const val KEY_PAIRED_HOSTS = "paired_hosts_json"
    private const val KEY_ACTIVE_DEVICE_ID = "active_device_id"
    private const val UDP_DISCOVERY_PORT = 53410
    const val SHARE_CATEGORY = "vn.leha.airlink.category.SHARE_TARGET"
    const val EXTRA_DEVICE_ID = "leha_target_device_id"

    fun getPairedHosts(context: Context): List<PairedHost> {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PAIRED_HOSTS, "[]") ?: "[]"
        val out = mutableListOf<PairedHost>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    PairedHost(
                        deviceId = o.optString("deviceId"),
                        name = o.optString("name"),
                        ip = o.optString("ip"),
                        mobilePort = o.optInt("mobilePort", 53412),
                        pairedKey = o.optString("pairedKey")
                    )
                )
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return out
    }

    fun savePairedHost(context: Context, host: PairedHost) {
        val current = getPairedHosts(context).filter { it.deviceId != host.deviceId }.toMutableList()
        current.add(0, host)
        val arr = JSONArray()
        for (h in current) {
            arr.put(
                JSONObject().apply {
                    put("deviceId", h.deviceId)
                    put("name", h.name)
                    put("ip", h.ip)
                    put("mobilePort", h.mobilePort)
                    put("pairedKey", h.pairedKey)
                }
            )
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PAIRED_HOSTS, arr.toString())
            .putString(KEY_ACTIVE_DEVICE_ID, host.deviceId)
            .apply()
        publishDirectShareShortcuts(context)
    }

    fun getPreferredHost(context: Context, requestedDeviceId: String? = null): PairedHost? {
        val hosts = getPairedHosts(context)
        if (hosts.isEmpty()) return null
        if (!requestedDeviceId.isNullOrBlank()) {
            hosts.firstOrNull { it.deviceId == requestedDeviceId }?.let { return it }
        }
        val activeId = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_DEVICE_ID, null)
        return hosts.firstOrNull { it.deviceId == activeId } ?: hosts.first()
    }

    /** Publish paired PCs into Android's Direct Share top row for instant 1-tap sending. */
    fun publishDirectShareShortcuts(context: Context) {
        val hosts = getPairedHosts(context).take(4)
        val icon = IconCompat.createWithResource(context, R.mipmap.ic_launcher)
        val categories = setOf(SHARE_CATEGORY)

        for ((rank, host) in hosts.withIndex()) {
            val shortcutIntent = Intent(context, ShareReceiverActivity::class.java).apply {
                action = Intent.ACTION_SEND
                putExtra(EXTRA_DEVICE_ID, host.deviceId)
            }
            val shortcut = ShortcutInfoCompat.Builder(context, "pc_${host.deviceId}")
                .setShortLabel(host.name)
                .setLongLabel("Gửi nhanh → ${host.name}")
                .setIcon(icon)
                .setIntent(shortcutIntent)
                .setCategories(categories)
                .setLongLived(true)
                .setRank(rank)
                .build()
            try {
                ShortcutManagerCompat.pushDynamicShortcut(context, shortcut)
            } catch (_: Exception) {
                // Ignore shortcut quota limits on older ROMs
            }
        }
    }

    /** Exchange an active QR link (http://ip:53412/?t=token) or manual IP+token for a permanent key. */
    suspend fun pairWithPc(context: Context, ip: String, port: Int, qrToken: String): Result<PairedHost> =
        withContext(Dispatchers.IO) {
            try {
                val url = URL("http://$ip:$port/api/pair?t=${URLEncoder.encode(qrToken.trim(), "UTF-8")}")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 4000
                    readTimeout = 4000
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("User-Agent", "LEHAAirLinkAndroid/1.0.0")
                }
                conn.outputStream.use { it.write(JSONObject().put("token", qrToken.trim()).toString().toByteArray()) }
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText() ?: "{}"
                conn.disconnect()

                val json = JSONObject(body)
                if (code !in 200..299 || !json.optBoolean("ok", false)) {
                    return@withContext Result.failure(RuntimeException(json.optString("error", "Pairing failed (HTTP $code)")))
                }
                val host = PairedHost(
                    deviceId = json.optString("device_id", ip),
                    name = json.optString("pc_name", ip),
                    ip = ip,
                    mobilePort = json.optInt("mobile_port", port),
                    pairedKey = json.optString("paired_key", "")
                )
                savePairedHost(context, host)
                Result.success(host)
            } catch (ex: Exception) {
                Result.failure(ex)
            }
        }

    suspend fun pairWithQrUrl(context: Context, rawUrl: String): Result<PairedHost> {
        val parsed = Uri.parse(rawUrl.trim())
        val host = parsed.host ?: return Result.failure(IllegalArgumentException("Đường dẫn QR không hợp lệ"))
        val port = if (parsed.port > 0) parsed.port else 53412
        val token = parsed.getQueryParameter("t") ?: ""
        if (token.isBlank()) {
            return Result.failure(IllegalArgumentException("Thiếu mã ghép đôi (?t=...) trong đường dẫn"))
        }
        return pairWithPc(context, host, port, token)
    }

    /** Listen briefly for LEHA AirLink desktop UDP presence beacons on port 53410. */
    suspend fun discoverHosts(timeoutMs: Int = 2200): List<DiscoveredHost> = withContext(Dispatchers.IO) {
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
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val obj = JSONObject(text)
                    if (obj.optString("proto") == "LEHA-LINK/1.0" && obj.optString("kind") == "presence") {
                        val ip = packet.address.hostAddress ?: continue
                        val did = obj.optString("device_id", ip)
                        val name = obj.optString("name", ip)
                        val mport = obj.optInt("mobile_port", 53412)
                        found[did] = DiscoveredHost(deviceId = did, name = name, ip = ip, mobilePort = mport)
                    }
                } catch (_: Exception) {
                    // Continue scanning within window
                }
            }
        } catch (_: Exception) {
            // Ignore socket bind issues
        } finally {
            socket?.close()
        }
        found.values.toList()
    }

    /** Ultra-fast connectivity check (~20-50ms on WiFi); falls back to UDP discovery if PC IP changed. */
    suspend fun resolveLiveHost(context: Context, host: PairedHost): PairedHost = withContext(Dispatchers.IO) {
        if (pingHost(host.ip, host.mobilePort)) {
            return@withContext host
        }
        val scanned = discoverHosts(timeoutMs = 2600)
        val matched = scanned.firstOrNull { it.deviceId == host.deviceId }
            ?: scanned.firstOrNull { it.name.equals(host.name, ignoreCase = true) }
        if (matched != null) {
            val refreshed = host.copy(ip = matched.ip, mobilePort = matched.mobilePort, name = matched.name)
            savePairedHost(context, refreshed)
            return@withContext refreshed
        }
        host
    }

    private fun pingHost(ip: String, port: Int): Boolean {
        return try {
            val conn = (URL("http://$ip:$port/api/info").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 650
                readTimeout = 650
            }
            val ok = conn.responseCode == 200
            conn.disconnect()
            ok
        } catch (_: Exception) {
            false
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

    /** Stream a content URI directly to a paired PC at full LAN speed. */
    suspend fun uploadUri(
        context: Context,
        host: PairedHost,
        uri: Uri,
        onProgress: (Int) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val name = resolveDisplayName(context, uri)
            val totalSize = resolveFileSize(context, uri)
            val encodedName = URLEncoder.encode(name, "UTF-8")
            val encodedKey = URLEncoder.encode(host.pairedKey, "UTF-8")
            val targetUrl = "http://${host.ip}:${host.mobilePort}/api/upload?k=$encodedKey&name=$encodedName&mode=media"

            val conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                doOutput = true
                connectTimeout = 6000
                readTimeout = 60000
                setRequestProperty("User-Agent", "LEHAAirLinkAndroid/1.0.0")
                setRequestProperty("X-LEHA-Key", host.pairedKey)
                setRequestProperty("Content-Type", "application/octet-stream")
                if (totalSize >= 0) {
                    setFixedLengthStreamingMode(totalSize)
                } else {
                    setChunkedStreamingMode(131072)
                }
            }

            context.contentResolver.openInputStream(uri)?.use { input ->
                BufferedOutputStream(conn.outputStream, 131072).use { out ->
                    val buffer = ByteArray(131072)
                    var sent = 0L
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        out.write(buffer, 0, read)
                        sent += read
                        if (totalSize > 0) {
                            onProgress(((sent * 100) / totalSize).toInt().coerceIn(0, 100))
                        }
                    }
                    out.flush()
                }
            } ?: return@withContext Result.failure(IllegalStateException("Unable to read shared file stream"))

            val code = conn.responseCode
            conn.disconnect()
            if (code in 200..299) {
                onProgress(100)
                Result.success(name)
            } else {
                Result.failure(RuntimeException("PC rejected transfer (HTTP $code)."))
            }
        } catch (ex: Exception) {
            Result.failure(ex)
        }
    }

    /** Send shared text or URLs directly to the paired PC's LAN chat channel. */
    suspend fun uploadText(host: PairedHost, text: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val encodedKey = URLEncoder.encode(host.pairedKey, "UTF-8")
            val conn = (URL("http://${host.ip}:${host.mobilePort}/api/share-text?k=$encodedKey").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("User-Agent", "LEHAAirLinkAndroid/1.0.0")
                setRequestProperty("X-LEHA-Key", host.pairedKey)
            }
            val payload = JSONObject()
                .put("sender", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                .put("text", text)
                .toString()
                .toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            conn.disconnect()
            if (code in 200..299) Result.success(Unit)
            else Result.failure(RuntimeException("HTTP $code"))
        } catch (ex: Exception) {
            Result.failure(ex)
        }
    }
}
