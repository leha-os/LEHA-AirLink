package vn.leha.airlink

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/**
 * Instant Android System Share & Direct Share receiver.
 * Connects directly to cached PC IP (~30ms on LAN), auto-recovers via UDP 53410 if IP changed,
 * streams photos/videos/files or shared links, and closes automatically upon completion.
 */
class ShareReceiverActivity : AppCompatActivity() {

    private lateinit var statusView: TextView
    private lateinit var progressBar: ProgressBar

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = (22 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val header = TextView(this).apply {
            text = "LEHA AirLink — Gửi tức thì"
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        statusView = TextView(this).apply {
            text = "Đang kết nối máy tính..."
            setPadding(0, 14, 0, 14)
        }
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }

        box.addView(header)
        box.addView(statusView)
        box.addView(progressBar)
        setContentView(box)

        val targetId = resolveTargetDeviceId(intent)
        val pairedHost = LanBridgeClient.getPreferredHost(this, targetId)
        if (pairedHost == null) {
            Toast.makeText(
                this,
                "Mở LEHA AirLink và ghép đôi máy tính 1 lần trước khi dùng menu Chia sẻ.",
                Toast.LENGTH_LONG
            ).show()
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }

        val uris = extractSharedUris(intent)
        val sharedText = intent?.getStringExtra(Intent.EXTRA_TEXT)?.trim()

        if (uris.isEmpty() && sharedText.isNullOrBlank()) {
            Toast.makeText(this, "Không có dữ liệu hợp lệ để chia sẻ.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        lifecycleScope.launch {
            val liveHost = LanBridgeClient.resolveLiveHost(this@ShareReceiverActivity, pairedHost)

            if (uris.isNotEmpty()) {
                var success = 0
                for ((index, uri) in uris.withIndex()) {
                    val res = LanBridgeClient.uploadUri(this@ShareReceiverActivity, liveHost, uri) { pct ->
                        runOnUiThread {
                            progressBar.progress = pct
                            statusView.text = "→ ${liveHost.name}: tệp ${index + 1}/${uris.size} ($pct%)"
                        }
                    }
                    if (res.isSuccess) success += 1
                }
                Toast.makeText(
                    this@ShareReceiverActivity,
                    "LEHA AirLink: Đã gửi xong $success/${uris.size} mục tới ${liveHost.name}",
                    Toast.LENGTH_LONG
                ).show()
            } else if (!sharedText.isNullOrBlank()) {
                progressBar.isIndeterminate = true
                statusView.text = "Đang gửi liên kết / văn bản tới ${liveHost.name}..."
                val res = LanBridgeClient.uploadText(liveHost, sharedText)
                val msg = if (res.isSuccess) {
                    "LEHA AirLink: Đã gửi liên kết sang ${liveHost.name}"
                } else {
                    "Không kết nối được ${liveHost.name} (${res.exceptionOrNull()?.message})"
                }
                Toast.makeText(this@ShareReceiverActivity, msg, Toast.LENGTH_LONG).show()
            }

            finish()
        }
    }

    private fun resolveTargetDeviceId(intent: Intent?): String? {
        if (intent == null) return null
        intent.getStringExtra(LanBridgeClient.EXTRA_DEVICE_ID)?.let { if (it.isNotBlank()) return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val shortcutId = intent.getStringExtra(Intent.EXTRA_SHORTCUT_ID)
            if (!shortcutId.isNullOrBlank() && shortcutId.startsWith("pc_")) {
                return shortcutId.removePrefix("pc_")
            }
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun extractSharedUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                val u = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                listOfNotNull(u)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) ?: emptyList()
                } else {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM) ?: emptyList()
                }
            }
            else -> emptyList()
        }
    }
}
