package vn.leha.airlink

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Laptop
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.TabletAndroid
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Samsung Quick Share-inspired instant Share Sheet for Android.
 * Supports:
 * 1) Direct 1-tap send to paired PC or nearby Android devices (auto-discovered via BLE+mDNS+UDP+LAN sweep)
 * 2) 1-tap Instant Link & Saveable QR Code
 * 3) Real Head-to-Head Touch Beam (Offer -> Receiver taps Accept -> Live progress beam!)
 */
class ShareReceiverActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val uris = extractSharedUris(intent)
        if (uris.isEmpty()) {
            Toast.makeText(this, "No valid files selected to share.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        PhoneFileServer.start(applicationContext)
        NearbyRadarManager.startBleRadar(applicationContext)

        setContent {
            val scope = rememberCoroutineScope()
            val savedPcUrl = remember { LanBridgeClient.getSavedBridgeUrl(this) }
            val savedPcName = remember { LanBridgeClient.getSavedPcName(this).ifBlank { "Paired PC" } }
            val livePeers by PhoneFileServer.peersFlow.collectAsState()

            var peers by remember { mutableStateOf(PhoneFileServer.getLiveDirectPeers()) }
            var sending by remember { mutableStateOf(false) }
            var targetLabel by remember { mutableStateOf("") }
            var completedCount by remember { mutableIntStateOf(0) }
            var currentProgress by remember { mutableIntStateOf(0) }
            var currentName by remember { mutableStateOf("") }
            var quickLinkUrl by remember { mutableStateOf("") }

            LaunchedEffect(livePeers) {
                peers = (livePeers + LanBridgeClient.getKnownAndroidPeers(this@ShareReceiverActivity))
                    .distinctBy { it.deviceId }
            }

            // Auto-sweep /24 if no Android peer discovered after 1.5s
            LaunchedEffect(Unit) {
                delay(1500)
                if (PhoneFileServer.getLiveDirectPeers().none { it.online }) {
                    LanBridgeClient.scanLanForAndroidPeers(this@ShareReceiverActivity)
                }
            }

            fun sendToPc() {
                if (sending) return
                if (savedPcUrl.isBlank()) {
                    Toast.makeText(this@ShareReceiverActivity, "Scan your PC QR code once in LEHA AirLink.", Toast.LENGTH_LONG).show()
                    startActivity(Intent(this@ShareReceiverActivity, MainActivity::class.java))
                    return
                }
                sending = true
                targetLabel = savedPcName
                scope.launch {
                    val sem = Semaphore(3)
                    val okCounter = AtomicInteger(0)
                    val doneCounter = AtomicInteger(0)
                    uris.map { uri ->
                        async {
                            sem.withPermit {
                                val name = LanBridgeClient.resolveDisplayName(this@ShareReceiverActivity, uri)
                                currentName = name
                                val res = LanBridgeClient.uploadUri(this@ShareReceiverActivity, savedPcUrl, uri) { pct ->
                                    currentProgress = pct
                                }
                                if (res.isSuccess) {
                                    okCounter.incrementAndGet()
                                } else {
                                    val queued = OfflineOutboxManager.enqueueUri(this@ShareReceiverActivity, "__pc__", savedPcName, uri)
                                    if (queued.isSuccess) okCounter.incrementAndGet()
                                }
                                completedCount = doneCounter.incrementAndGet()
                            }
                        }
                    }.awaitAll()
                    Toast.makeText(
                        this@ShareReceiverActivity,
                        "LEHA AirLink: Sent ${okCounter.get()}/${uris.size} item(s) to $savedPcName",
                        Toast.LENGTH_LONG
                    ).show()
                    finish()
                }
            }

            val touchEngine = remember {
                ProximityTouchEngine(
                    activity = this@ShareReceiverActivity,
                    scope = scope,
                    peersProvider = { peers },
                    stagedUrisProvider = { uris }
                )
            }
            val touchState by touchEngine.state.collectAsState()

            DisposableEffect(Unit) {
                touchEngine.start()
                onDispose { touchEngine.stop() }
            }

            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = Color(0xFF0F766E),
                    surface = Color.White,
                    background = Color(0xFFF2F5F4)
                )
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    Surface(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .padding(12.dp),
                        shape = RoundedCornerShape(24.dp),
                        color = Color.White,
                        border = BorderStroke(1.dp, Color(0xFFDFE7E5)),
                        shadowElevation = 10.dp
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp).fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                    Text("LEHA Quick Share", fontWeight = FontWeight.Bold, fontSize = 17.sp, color = Color(0xFF0F172A))
                                    Text("${uris.size} item(s) ready · Tap device or hold phones head-to-head", fontSize = 12.sp, color = Color(0xFF475569))
                                }
                                Surface(shape = CircleShape, color = Color(0xFFF1F5F9), border = BorderStroke(1.dp, Color(0xFFDFE7E5))) {
                                    IconButton(onClick = { finish() }, modifier = Modifier.size(34.dp)) {
                                        Icon(Icons.Outlined.Close, contentDescription = "Close", tint = Color(0xFF0F172A), modifier = Modifier.size(18.dp))
                                    }
                                }
                            }

                            if (sending) {
                                Text(
                                    "Sending to $targetLabel ($completedCount/${uris.size}): $currentName",
                                    fontSize = 13.sp,
                                    color = Color(0xFF0F172A),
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
                                    modifier = Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(99.dp)),
                                    color = Color(0xFF0D9488),
                                    trackColor = Color(0xFFDFE7E5)
                                )
                            } else {
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    if (savedPcUrl.isNotBlank()) {
                                        item {
                                            QuickTargetChip(
                                                title = savedPcName,
                                                subtitle = "PC · Instant",
                                                isPc = true,
                                                isTablet = false,
                                                online = true,
                                                onClick = { sendToPc() }
                                            )
                                        }
                                    }
                                    items(peers.filter { it.deviceType != "pc" }, key = { it.deviceId }) { peer ->
                                        QuickTargetChip(
                                            title = peer.name,
                                            subtitle = if (peer.online) "Nearby · Wi-Fi" else "Offline",
                                            isPc = false,
                                            isTablet = peer.deviceType == "tablet",
                                            online = peer.online,
                                            onClick = {
                                                if (peer.online) touchEngine.sendOfferAndBeam(peer, uris)
                                                else Toast.makeText(this@ShareReceiverActivity, "${peer.name} is offline.", Toast.LENGTH_SHORT).show()
                                            }
                                        )
                                    }
                                }

                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = {
                                            val entry = PhoneFileServer.createQuickSendLink(this@ShareReceiverActivity, uris, 3600L)
                                            val url = PhoneFileServer.buildPhoneShareUrl("/s/${entry.slug}")
                                            quickLinkUrl = url
                                            if (url.isNotBlank()) {
                                                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                                cm.setPrimaryClip(ClipData.newPlainText("LEHA AirLink", url))
                                                Toast.makeText(this@ShareReceiverActivity, "Instant link copied!", Toast.LENGTH_SHORT).show()
                                            }
                                        },
                                        modifier = Modifier.weight(1f).height(44.dp),
                                        shape = RoundedCornerShape(12.dp),
                                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0F766E))
                                    ) {
                                        Icon(Icons.Outlined.Link, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Instant Link & QR", fontSize = 12.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                                    }

                                    OutlinedButton(
                                        onClick = { touchEngine.openTouchBeamPanel() },
                                        modifier = Modifier.weight(1f).height(44.dp),
                                        shape = RoundedCornerShape(12.dp)
                                    ) {
                                        Icon(Icons.Outlined.Bolt, contentDescription = null, modifier = Modifier.size(16.dp), tint = Color(0xFF0F766E))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Touch Beam", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF0F766E), maxLines = 1)
                                    }
                                }

                                if (quickLinkUrl.isNotBlank()) {
                                    Surface(
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(16.dp),
                                        color = Color(0xFFF8FAFC),
                                        border = BorderStroke(1.dp, Color(0xFFDFE7E5))
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(12.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            PeerQrCodeBox(content = quickLinkUrl, sizeDp = 148)
                                            Text(quickLinkUrl, fontSize = 11.5.sp, color = Color(0xFF0F766E), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                OutlinedButton(
                                                    onClick = {
                                                        val ok = saveQrCardToGallery(this@ShareReceiverActivity, quickLinkUrl, "Quick Share (${uris.size} files)")
                                                        Toast.makeText(
                                                            this@ShareReceiverActivity,
                                                            if (ok) "Saved QR to Gallery!" else "Failed to save QR",
                                                            Toast.LENGTH_SHORT
                                                        ).show()
                                                    },
                                                    modifier = Modifier.weight(1f).height(38.dp),
                                                    shape = RoundedCornerShape(10.dp),
                                                    contentPadding = PaddingValues(horizontal = 8.dp)
                                                ) {
                                                    Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                                                    Spacer(Modifier.width(4.dp))
                                                    Text("Save QR", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                                }
                                                Button(
                                                    onClick = {
                                                        val si = Intent(Intent.ACTION_SEND).apply {
                                                            type = "text/plain"
                                                            putExtra(Intent.EXTRA_TEXT, quickLinkUrl)
                                                        }
                                                        startActivity(Intent.createChooser(si, "Share LEHA AirLink"))
                                                    },
                                                    modifier = Modifier.weight(1f).height(38.dp),
                                                    shape = RoundedCornerShape(10.dp),
                                                    contentPadding = PaddingValues(horizontal = 8.dp),
                                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0F766E))
                                                ) {
                                                    Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(15.dp))
                                                    Spacer(Modifier.width(4.dp))
                                                    Text("Share Link", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    HeadToHeadTouchOverlay(
                        uiState = touchState,
                        nearbyPeers = peers,
                        onSelectPeer = { touchEngine.selectPeer(it) },
                        primaryActionLabel = if (touchState.peer != null) "Beam ${uris.size} item(s) to ${touchState.peer?.name}" else "",
                        onPrimaryAction = {
                            touchState.peer?.let { touchEngine.sendOfferAndBeam(it, uris) }
                        },
                        onAcceptOffer = { touchEngine.acceptIncomingOffer() },
                        onDeclineOffer = { touchEngine.declineIncomingOffer() },
                        onDismiss = { touchEngine.dismiss() }
                    )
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

@Composable
private fun QuickTargetChip(
    title: String,
    subtitle: String,
    isPc: Boolean,
    isTablet: Boolean,
    online: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .width(126.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = if (online) Color(0xFFE6F4F1) else Color(0xFFF1F5F9),
        border = BorderStroke(1.dp, if (online) Color(0xFF0D9488) else Color(0xFFDFE7E5))
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(if (online) Color(0xFF0F766E) else Color(0xFF94A3B8)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = when {
                        isPc -> Icons.Outlined.Laptop
                        isTablet -> Icons.Outlined.TabletAndroid
                        else -> Icons.Outlined.Smartphone
                    },
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(20.dp)
                )
            }
            Text(title, fontWeight = FontWeight.Bold, fontSize = 12.5.sp, color = Color(0xFF0F172A), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, fontSize = 10.5.sp, color = if (online) Color(0xFF0F766E) else Color(0xFF64748B), maxLines = 1)
        }
    }
}
