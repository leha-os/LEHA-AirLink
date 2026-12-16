package vn.leha.airlink

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * Handles Android System Share Sheet intents (ACTION_SEND & ACTION_SEND_MULTIPLE)
 * with a sleek Material 3 progress card.
 */
class ShareReceiverActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val uris = extractSharedUris(intent)
        if (uris.isEmpty()) {
            Toast.makeText(this, "Không có tệp hợp lệ để chia sẻ.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val savedUrl = LanBridgeClient.getSavedBridgeUrl(this)
        if (savedUrl.isBlank()) {
            Toast.makeText(this, "Hãy mở LEHA AirLink và quét mã QR máy tính một lần trước khi Share.", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }

        setContent {
            var currentIndex by remember { mutableIntStateOf(1) }
            var progress by remember { mutableIntStateOf(0) }
            var currentName by remember { mutableStateOf("Đang chuẩn bị...") }

            LaunchedEffect(Unit) {
                launch {
                    var okCount = 0
                    for ((idx, uri) in uris.withIndex()) {
                        currentIndex = idx + 1
                        currentName = LanBridgeClient.resolveDisplayName(this@ShareReceiverActivity, uri)
                        val res = LanBridgeClient.uploadUri(this@ShareReceiverActivity, savedUrl, uri) { pct ->
                            progress = pct
                        }
                        if (res.isSuccess) okCount += 1
                    }
                    Toast.makeText(
                        this@ShareReceiverActivity,
                        "LEHA AirLink: Đã gửi $okCount/${uris.size} mục sang máy tính!",
                        Toast.LENGTH_LONG
                    ).show()
                    finish()
                }
            }

            MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF0D9488))) {
                Surface(shape = RoundedCornerShape(20.dp), tonalElevation = 6.dp) {
                    Column(modifier = Modifier.padding(22.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("LEHA AirLink — Chia sẻ sang PC", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        Text("Đang gửi ($currentIndex/${uris.size}): $currentName", fontSize = 13.sp, maxLines = 1)
                        LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
                        Text("$progress%", fontSize = 12.sp, color = Color(0xFF0D9488), fontWeight = FontWeight.Bold)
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
