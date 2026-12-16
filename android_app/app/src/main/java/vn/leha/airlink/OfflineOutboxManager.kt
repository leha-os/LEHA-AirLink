package vn.leha.airlink

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

data class LocalOfflineOutboxItem(
    val id: String,
    val targetDeviceId: String,
    val targetName: String,
    val fileName: String,
    val localPath: String,
    val size: Long,
    val createdAt: Long
)

/**
 * Manages local store-and-forward offline uploads when the destination PC/Tablet is unreachable,
 * plus native Android system notifications for completed offline deliveries.
 */
object OfflineOutboxManager {
    private const val PREF_NAME = "leha_airlink_offline_outbox"
    private const val KEY_ITEMS = "items_json"
    private const val CHANNEL_ID = "leha_airlink_transfers"
    private val notifSeq = AtomicInteger(6100)

    private fun outboxDir(context: Context): File =
        File(context.filesDir, "offline_outbox").apply { mkdirs() }

    fun list(context: Context): List<LocalOfflineOutboxItem> {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getString(KEY_ITEMS, "[]") ?: "[]"
        val out = ArrayList<LocalOfflineOutboxItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val path = o.optString("localPath", "")
                if (File(path).isFile) {
                    out.add(
                        LocalOfflineOutboxItem(
                            id = o.getString("id"),
                            targetDeviceId = o.getString("targetDeviceId"),
                            targetName = o.getString("targetName"),
                            fileName = o.getString("fileName"),
                            localPath = path,
                            size = o.optLong("size", 0L),
                            createdAt = o.optLong("createdAt", 0L)
                        )
                    )
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun save(context: Context, items: List<LocalOfflineOutboxItem>) {
        val arr = JSONArray()
        for (it in items) {
            arr.put(
                JSONObject().apply {
                    put("id", it.id)
                    put("targetDeviceId", it.targetDeviceId)
                    put("targetName", it.targetName)
                    put("fileName", it.fileName)
                    put("localPath", it.localPath)
                    put("size", it.size)
                    put("createdAt", it.createdAt)
                }
            )
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ITEMS, arr.toString())
            .apply()
    }

    suspend fun enqueueUri(
        context: Context,
        targetDeviceId: String,
        targetName: String,
        uri: Uri
    ): Result<LocalOfflineOutboxItem> = withContext(Dispatchers.IO) {
        try {
            val name = LanBridgeClient.resolveDisplayName(context, uri)
            val id = UUID.randomUUID().toString().replace("-", "").take(12)
            val safeName = name.replace(Regex("[<>:\"/\\\\|?*\\x00-\\x1f]"), "_")
            val dest = File(outboxDir(context), "${id}_$safeName")
            context.contentResolver.openInputStream(uri)?.use { rawIn ->
                BufferedInputStream(rawIn, 262144).use { inp ->
                    BufferedOutputStream(FileOutputStream(dest), 262144).use { out ->
                        inp.copyTo(out, 262144)
                        out.flush()
                    }
                }
            } ?: return@withContext Result.failure(IllegalStateException("Không đọc được tệp"))

            val item = LocalOfflineOutboxItem(
                id = id,
                targetDeviceId = targetDeviceId,
                targetName = targetName,
                fileName = name,
                localPath = dest.absolutePath,
                size = dest.length(),
                createdAt = System.currentTimeMillis()
            )
            val current = list(context).toMutableList()
            current.add(0, item)
            save(context, current)
            Result.success(item)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun remove(context: Context, id: String) {
        val current = list(context).toMutableList()
        val removed = current.firstOrNull { it.id == id }
        if (removed != null) {
            try { File(removed.localPath).delete() } catch (_: Exception) {}
            current.removeAll { it.id == id }
            save(context, current)
        }
    }

    fun showTransferNotification(context: Context, title: String, message: String) {
        try {
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(CHANNEL_ID, "LEHA AirLink Truyền tải", NotificationManager.IMPORTANCE_HIGH)
                mgr.createNotificationChannel(ch)
            }
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(title)
                .setContentText(message)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            mgr.notify(notifSeq.incrementAndGet(), notif)
        } catch (_: Exception) {
        }
    }
}
