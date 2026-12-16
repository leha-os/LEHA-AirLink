package vn.leha.airlink

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Captures this Android device's screen into an in-memory JPEG buffer for zero-cable remote viewing
 * by paired PCs, tablets, or foldables over LAN.
 */
object AndroidScreenCaster {
    private val casting = AtomicBoolean(false)
    private val latestFrame = AtomicReference<ByteArray?>(null)
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var workerThread: HandlerThread? = null
    @Volatile var streamWidth: Int = 720
    @Volatile var streamHeight: Int = 1280

    fun isCasting(): Boolean = casting.get()
    fun getLatestJpeg(): ByteArray? = latestFrame.get()

    internal fun startWithProjection(context: Context, resultCode: Int, data: Intent) {
        stop()
        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mgr.getMediaProjection(resultCode, data) ?: return
        projection = mp

        val dm = context.resources.displayMetrics
        val maxDim = 960
        val scale = if (maxOf(dm.widthPixels, dm.heightPixels) > maxDim) {
            maxDim.toFloat() / maxOf(dm.widthPixels, dm.heightPixels).toFloat()
        } else 1f
        val w = (dm.widthPixels * scale).toInt().coerceAtLeast(320) and 0xFFFE
        val h = (dm.heightPixels * scale).toInt().coerceAtLeast(320) and 0xFFFE
        streamWidth = w
        streamHeight = h

        val ht = HandlerThread("leha-screen-cast").apply { start() }
        workerThread = ht
        val handler = Handler(ht.looper)

        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        var lastEncodeMs = 0L

        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage()
            if (img != null) {
                try {
                    val now = System.currentTimeMillis()
                    if (now - lastEncodeMs >= 55L) {
                        lastEncodeMs = now
                        val plane = img.planes[0]
                        val buf = plane.buffer
                        val pixelStride = plane.pixelStride
                        val rowStride = plane.rowStride
                        val rowPadding = rowStride - pixelStride * w
                        val paddedW = w + rowPadding / pixelStride
                        val fullBmp = Bitmap.createBitmap(paddedW, h, Bitmap.Config.ARGB_8888)
                        fullBmp.copyPixelsFromBuffer(buf)
                        val cropped = if (paddedW != w) Bitmap.createBitmap(fullBmp, 0, 0, w, h) else fullBmp
                        val out = ByteArrayOutputStream(64 * 1024)
                        cropped.compress(Bitmap.CompressFormat.JPEG, 60, out)
                        latestFrame.set(out.toByteArray())
                        if (cropped !== fullBmp) cropped.recycle()
                        fullBmp.recycle()
                    }
                } catch (_: Exception) {
                } finally {
                    img.close()
                }
            }
        }, handler)

        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stop()
            }
        }, handler)

        virtualDisplay = mp.createVirtualDisplay(
            "LEHA_AirLink_Cast",
            w,
            h,
            dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
        casting.set(true)
    }

    fun stop() {
        casting.set(false)
        latestFrame.set(null)
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        try { workerThread?.quitSafely() } catch (_: Exception) {}
        virtualDisplay = null
        imageReader = null
        projection = null
        workerThread = null
    }
}

class ScreenCaptureService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            AndroidScreenCaster.stop()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        val resultCode = intent?.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            intent?.getParcelableExtra(EXTRA_DATA)
        }
        if (resultCode == Activity.RESULT_OK && data != null) {
            PhoneFileServer.start(applicationContext)
            AndroidScreenCaster.startWithProjection(applicationContext, resultCode, data)
        } else {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        AndroidScreenCaster.stop()
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "LEHA AirLink Screen Share", NotificationManager.IMPORTANCE_LOW)
            mgr.createNotificationChannel(ch)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("LEHA AirLink")
            .setContentText("Đang chia sẻ màn hình thiết bị qua mạng nội bộ")
            .setOngoing(true)
            .build()
    }

    companion object {
        const val ACTION_START = "vn.leha.airlink.CAST_START"
        const val ACTION_STOP = "vn.leha.airlink.CAST_STOP"
        const val EXTRA_CODE = "result_code"
        const val EXTRA_DATA = "result_data"
        private const val CHANNEL_ID = "leha_cast_channel"
        private const val NOTIF_ID = 5341
    }
}
