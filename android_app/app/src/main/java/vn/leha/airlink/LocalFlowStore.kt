package vn.leha.airlink

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID

/**
 * Local persistent Flow Chat store on Android enabling direct peer-to-peer Flow messaging
 * and media sharing between Android devices even when no PC/laptop is present.
 */
object LocalFlowStore {
    private const val MAX_ITEMS = 200
    private val lock = Any()
    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")
    private val VIDEO_EXTS = setOf("mp4", "mov", "m4v", "mkv", "webm", "avi")

    private fun baseDir(context: Context): File = File(context.filesDir, "leha_local_flow").apply { mkdirs() }
    private fun mediaDir(context: Context): File = File(baseDir(context), "media").apply { mkdirs() }
    private fun historyFile(context: Context): File = File(baseDir(context), "history.json")

    private fun classifyKind(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when {
            ext in IMAGE_EXTS -> "image"
            ext in VIDEO_EXTS -> "video"
            else -> "file"
        }
    }

    private fun loadRawLocked(context: Context): MutableList<JSONObject> {
        val f = historyFile(context)
        val out = ArrayList<JSONObject>()
        if (!f.isFile) return out
        try {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                if (obj.optBoolean("has_file", false)) {
                    val p = obj.optString("local_path", "")
                    if (p.isEmpty() || !File(p).isFile) continue
                }
                out.add(obj)
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun saveRawLocked(context: Context, list: List<JSONObject>) {
        val arr = JSONArray()
        for (o in list) arr.put(o)
        try {
            val f = historyFile(context)
            val tmp = File(baseDir(context), "history.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                tmp.copyTo(f, overwrite = true)
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    private fun toPublicItem(o: JSONObject): FlowMessageItem = FlowMessageItem(
        id = o.optString("id"),
        kind = o.optString("kind", "text"),
        senderId = o.optString("sender_id", ""),
        senderName = o.optString("sender_name", "Device"),
        senderType = o.optString("sender_type", "phone"),
        text = o.optString("text", ""),
        isUrl = o.optBoolean("is_url", false),
        hasFile = o.optBoolean("has_file", false),
        fileName = o.optString("file_name", ""),
        fileSize = o.optLong("file_size", 0L),
        timestamp = o.optDouble("timestamp", 0.0)
    )

    private fun toPublicJson(o: JSONObject): JSONObject = JSONObject().apply {
        put("id", o.optString("id"))
        put("kind", o.optString("kind", "text"))
        put("sender_id", o.optString("sender_id", ""))
        put("sender_name", o.optString("sender_name", "Device"))
        put("sender_type", o.optString("sender_type", "phone"))
        put("text", o.optString("text", ""))
        put("is_url", o.optBoolean("is_url", false))
        put("has_file", o.optBoolean("has_file", false))
        put("file_name", o.optString("file_name", ""))
        put("file_size", o.optLong("file_size", 0L))
        put("timestamp", o.optDouble("timestamp", 0.0))
    }

    fun listMessages(context: Context): List<FlowMessageItem> = synchronized(lock) {
        loadRawLocked(context).map { toPublicItem(it) }
    }

    fun listMessagesJson(context: Context): JSONArray = synchronized(lock) {
        val arr = JSONArray()
        for (o in loadRawLocked(context)) arr.put(toPublicJson(o))
        arr
    }

    fun appendText(
        context: Context,
        text: String,
        senderId: String,
        senderName: String,
        senderType: String,
        msgId: String = ""
    ): FlowMessageItem? = synchronized(lock) {
        val clean = text.trim()
        if (clean.isEmpty()) return null
        val list = loadRawLocked(context)
        val finalId = msgId.ifBlank { UUID.randomUUID().toString().replace("-", "").take(12) }
        if (list.any { it.optString("id") == finalId }) {
            return list.firstOrNull { it.optString("id") == finalId }?.let { toPublicItem(it) }
        }
        val obj = JSONObject().apply {
            put("id", finalId)
            put("kind", "text")
            put("sender_id", senderId)
            put("sender_name", senderName)
            put("sender_type", senderType)
            put("text", clean.take(16384))
            put("is_url", (clean.startsWith("http://") || clean.startsWith("https://")) && !clean.contains(" "))
            put("has_file", false)
            put("file_name", "")
            put("file_size", 0L)
            put("local_path", "")
            put("timestamp", System.currentTimeMillis() / 1000.0)
        }
        list.add(obj)
        trimLocked(list)
        saveRawLocked(context, list)
        toPublicItem(obj)
    }

    fun appendStreamFile(
        context: Context,
        fileName: String,
        input: InputStream,
        contentLength: Long,
        senderId: String,
        senderName: String,
        senderType: String,
        caption: String = "",
        msgId: String = ""
    ): FlowMessageItem? = synchronized(lock) {
        val safeName = fileName.replace(Regex("[<>:\"/\\\\|?*\\x00-\\x1f]"), "_").trim().ifEmpty { "attachment.bin" }
        val finalId = msgId.ifBlank { UUID.randomUUID().toString().replace("-", "").take(12) }
        val list = loadRawLocked(context)
        if (list.any { it.optString("id") == finalId }) {
            return list.firstOrNull { it.optString("id") == finalId }?.let { toPublicItem(it) }
        }

        val dest = File(mediaDir(context), "${finalId}_$safeName")
        try {
            BufferedOutputStream(FileOutputStream(dest), 131072).use { out ->
                val buf = ByteArray(131072)
                if (contentLength > 0) {
                    var rem = contentLength
                    while (rem > 0) {
                        val r = input.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                        if (r == -1) break
                        out.write(buf, 0, r)
                        rem -= r
                    }
                } else {
                    var r: Int
                    while (input.read(buf).also { r = it } != -1) {
                        out.write(buf, 0, r)
                    }
                }
                out.flush()
            }
        } catch (_: Exception) {
            dest.delete()
            return null
        }

        val obj = JSONObject().apply {
            put("id", finalId)
            put("kind", classifyKind(safeName))
            put("sender_id", senderId)
            put("sender_name", senderName)
            put("sender_type", senderType)
            put("text", caption.trim())
            put("is_url", false)
            put("has_file", true)
            put("file_name", safeName)
            put("file_size", dest.length())
            put("local_path", dest.absolutePath)
            put("timestamp", System.currentTimeMillis() / 1000.0)
        }
        list.add(obj)
        trimLocked(list)
        saveRawLocked(context, list)
        toPublicItem(obj)
    }

    fun getAttachmentFile(context: Context, msgId: String): Pair<File, String>? = synchronized(lock) {
        val found = loadRawLocked(context).firstOrNull { it.optString("id") == msgId && it.optBoolean("has_file", false) }
            ?: return null
        val f = File(found.optString("local_path", ""))
        if (!f.isFile) return null
        f to found.optString("file_name", f.name)
    }

    fun deleteMessage(context: Context, msgId: String): Boolean = synchronized(lock) {
        val list = loadRawLocked(context)
        val idx = list.indexOfFirst { it.optString("id") == msgId }
        if (idx < 0) return false
        val removed = list.removeAt(idx)
        val lp = removed.optString("local_path", "")
        if (lp.isNotEmpty()) {
            try { File(lp).delete() } catch (_: Exception) {}
        }
        saveRawLocked(context, list)
        true
    }

    private fun trimLocked(list: MutableList<JSONObject>) {
        while (list.size > MAX_ITEMS) {
            val old = list.removeAt(0)
            val lp = old.optString("local_path", "")
            if (lp.isNotEmpty()) {
                try { File(lp).delete() } catch (_: Exception) {}
            }
        }
    }
}
