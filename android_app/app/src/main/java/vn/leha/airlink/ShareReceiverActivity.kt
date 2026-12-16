package vn.leha.airlink

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Handles Android System Share Sheet intents (ACTION_SEND & ACTION_SEND_MULTIPLE)
 * with synchronized LEHA AirLink styling and 3x concurrent high-speed upload.
 */
class ShareReceiverActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val uris = extractSharedUris(intent)
        if (uris.isEmpty()) {
            Toast.makeText(this, "Không có tệp hợp lệ để gửi.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val savedUrl = LanBridgeClient.getSavedBridgeUrl(this)
        if (savedUrl.isBlank()) {
            Toast.makeText(this, "Vui lòng quét mã QR máy tính trong LEHA AirLink trước.", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }

        setContent {
            var completedCount by remember { mutableIntStateOf(0) }
            var currentProgress by remember { mutableIntStateOf(0) }
            var currentName by remember { mutableStateOf("Đang kết nối...") }

            LaunchedEffect(Unit) {
                val sem = Semaphore(3)
                val okCounter = AtomicInteger(0)
                val doneCounter = AtomicInteger(0)
                uris.map { uri ->
                    async {
                        sem.withPermit {
                            val name = LanBridgeClient.resolveDisplayName(this@ShareReceiverActivity, uri)
                            currentName = name
                            val res = LanBridgeClient.uploadUri(this@ShareReceiverActivity, savedUrl, uri) { pct ->
                                currentProgress = pct
                            }
                            if (res.isSuccess) {
                                okCounter.incrementAndGet()
                            } else {
                                val pcLabel = LanBridgeClient.getSavedPcName(this@ShareReceiverActivity).ifBlank { "PC" }
                                val queued = OfflineOutboxManager.enqueueUri(this@ShareReceiverActivity, "__pc__", pcLabel, uri)
                                if (queued.isSuccess) okCounter.incrementAndGet()
                            }
                            completedCount = doneCounter.incrementAndGet()
                        }
                    }
                }.awaitAll()

                Toast.makeText(
                    this@ShareReceiverActivity,
                    "LEHA AirLink: Đã gửi ${okCounter.get()}/${uris.size} mục sang máy tính",
                    Toast.LENGTH_LONG
                ).show()
                finish()
            }

            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = Color(0xFF0F766E),
                    surface = Color.White,
                    background = Color(0xFFF2F5F4)
                )
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = Color.White,
                    border = BorderStroke(1.dp, Color(0xFFDFE7E5)),
                    shadowElevation = 6.dp
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            "LEHA AirLink",
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp,
                            color = Color(0xFF0F172A)
                        )
                        Text(
                            "Đang gửi ($completedCount/${uris.size}): $currentName",
                            fontSize = 13.sp,
                            color = Color(0xFF475569),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        LinearProgressIndicator(
                            progress = {
                                if (uris.size > 1) {
                                    ((completedCount.toFloat() + (currentProgress / 100f)) / uris.size).coerceIn(0f, 1f)
                                } else {
                                    (currentProgress / 100f).coerceIn(0f, 1f)
                                }
                            },
                            modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(99.dp)),
                            color = Color(0xFF0D9488),
                            trackColor = Color(0xFFDFE7E5)
                        )
                        Text(
                            "${if (uris.size > 1) "$completedCount/${uris.size}" else "$currentProgress%"}",
                            fontSize = 12.sp,
                            color = Color(0xFF0F766E),
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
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
