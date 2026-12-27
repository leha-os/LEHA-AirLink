package vn.leha.airlink

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.TabletAndroid
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private fun formatBeamBytes(bytes: Long): String {
    if (bytes <= 0L) return ""
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format("%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format("%.1f MB", mb)
    return String.format("%.2f GB", mb / 1024.0)
}

/**
 * Interactive full-screen NameDrop/AirDrop-inspired luminous top-edge plasma overlay.
 * Supports:
 * - READY: Live nearby peer pills + "Choose Files to Beam"
 * - INCOMING_OFFER: Real Accept & Decline buttons with sender & file preview
 * - WAITING_ACCEPT: Pulsing top-edge aura waiting for receiver
 * - TRANSFERRING: Synchronized live progress bar + MB/s on both devices
 * - COMPLETED: Emerald burst + Done button
 */
@Composable
fun HeadToHeadTouchOverlay(
    uiState: TouchBeamUiState,
    nearbyPeers: List<MeshDeviceItem> = emptyList(),
    onSelectPeer: ((MeshDeviceItem) -> Unit)? = null,
    primaryActionLabel: String = "",
    onPrimaryAction: (() -> Unit)? = null,
    onAcceptOffer: (() -> Unit)? = null,
    onDeclineOffer: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val visible = uiState.phase != TouchBeamPhase.IDLE
    val infinite = rememberInfiniteTransition(label = "leha_plasma")
    val shimmer by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1500, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "shimmer"
    )
    val breathe by infinite.animateFloat(
        initialValue = 0.92f,
        targetValue = 1.09f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "breathe"
    )
    val smoothIntensity by animateFloatAsState(
        targetValue = uiState.intensity.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 360, easing = FastOutSlowInEasing),
        label = "intensity"
    )
    val shockwave = remember { Animatable(0f) }

    LaunchedEffect(uiState.pulseToken) {
        if (uiState.pulseToken != 0L) {
            shockwave.snapTo(0f)
            shockwave.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 920, easing = FastOutSlowInEasing)
            )
        }
    }

    val isDone = uiState.phase == TouchBeamPhase.COMPLETED
    val primaryGlow = if (isDone) Color(0xFF10B981) else Color(0xFF38BDF8)
    val secondaryGlow = if (isDone) Color(0xFF34D399) else Color(0xFF14B8A6)

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(200)),
        exit = fadeOut(tween(260))
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val origin = Offset(w * 0.5f, 0f)
                val baseRadius = (w * 0.54f + h * 0.25f * smoothIntensity) * breathe

                drawRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(Color(0xC8030A18), Color(0x66041022), Color.Transparent),
                        startY = 0f,
                        endY = h * 0.62f
                    )
                )

                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            primaryGlow.copy(alpha = 0.82f),
                            secondaryGlow.copy(alpha = 0.58f),
                            Color(0x556366F1),
                            Color.Transparent
                        ),
                        center = origin,
                        radius = baseRadius * 1.28f
                    ),
                    radius = baseRadius * 1.28f,
                    center = origin
                )

                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Color(0xF5FFFFFF),
                            primaryGlow.copy(alpha = 0.78f),
                            secondaryGlow.copy(alpha = 0.4f),
                            Color.Transparent
                        ),
                        center = origin,
                        radius = baseRadius * 0.46f
                    ),
                    radius = baseRadius * 0.46f,
                    center = origin
                )

                val particleCount = 18
                for (i in 0 until particleCount) {
                    val phase = (shimmer + i / particleCount.toFloat()) % 1f
                    val angle = (PI * 0.14 + (PI * 0.72) * (i.toFloat() / (particleCount - 1)))
                    val distFrac = if (uiState.incoming) phase else (1f - phase)
                    val dist = distFrac * baseRadius * 0.96f
                    val px = origin.x + (cos(angle) * dist).toFloat()
                    val py = origin.y + (sin(angle) * dist).toFloat()
                    val alpha = (sin(phase * PI).toFloat() * smoothIntensity).coerceIn(0f, 1f)
                    val r = 3.5f + (1f - distFrac) * 6.5f
                    drawCircle(
                        color = if (i % 2 == 0) primaryGlow.copy(alpha = alpha) else Color(0xFFA7F3D0).copy(alpha = alpha),
                        radius = r,
                        center = Offset(px, py)
                    )
                }

                val wave = shockwave.value
                if (wave > 0.01f && wave < 0.99f) {
                    val waveAlpha = (1f - wave).coerceIn(0f, 1f)
                    val ringRadius = w * 0.16f + (h * 0.68f * wave)
                    drawCircle(
                        color = primaryGlow.copy(alpha = waveAlpha * 0.88f),
                        radius = ringRadius,
                        center = origin,
                        style = Stroke(width = (10f * waveAlpha).coerceAtLeast(2f))
                    )
                    drawCircle(
                        color = Color.White.copy(alpha = waveAlpha * 0.62f),
                        radius = ringRadius * 0.78f,
                        center = origin,
                        style = Stroke(width = (5f * waveAlpha).coerceAtLeast(1.5f))
                    )
                }
            }

            Surface(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 24.dp, start = 16.dp, end = 16.dp)
                    .fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = Color(0xF008162A),
                border = BorderStroke(1.2.dp, primaryGlow.copy(alpha = 0.65f)),
                shadowElevation = 16.dp
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Box(
                                modifier = Modifier
                                    .size(42.dp)
                                    .clip(CircleShape)
                                    .background(Brush.linearGradient(listOf(secondaryGlow, primaryGlow))),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = when (uiState.phase) {
                                        TouchBeamPhase.COMPLETED -> Icons.Outlined.CheckCircle
                                        TouchBeamPhase.TRANSFERRING, TouchBeamPhase.WAITING_ACCEPT -> Icons.Outlined.Bolt
                                        else -> Icons.Outlined.Smartphone
                                    },
                                    contentDescription = null,
                                    tint = Color(0xFF041322),
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = when (uiState.phase) {
                                        TouchBeamPhase.INCOMING_OFFER -> "Touch Beam from ${uiState.peer?.name ?: "Nearby Device"}"
                                        TouchBeamPhase.COMPLETED -> "Transfer Complete"
                                        else -> uiState.peer?.name ?: "LEHA Touch Beam"
                                    },
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 15.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = uiState.statusText.ifBlank { "Hold phones top-to-top to transfer" },
                                    color = Color(0xFFCBD5E1),
                                    fontSize = 12.5.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        IconButton(onClick = onDismiss, modifier = Modifier.size(34.dp)) {
                            Icon(Icons.Outlined.Close, contentDescription = "Close", tint = Color(0xFF94A3B8))
                        }
                    }

                    // File preview summary for offers / transfers
                    if (uiState.fileCount > 0 && uiState.phase in setOf(
                            TouchBeamPhase.INCOMING_OFFER,
                            TouchBeamPhase.WAITING_ACCEPT,
                            TouchBeamPhase.TRANSFERRING
                        )
                    ) {
                        val sizeStr = formatBeamBytes(uiState.totalBytes)
                        val preview = uiState.fileNames.take(3).joinToString(", ") +
                            if (uiState.fileNames.size > 3) " +${uiState.fileNames.size - 3} more" else ""
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = Color(0x99020A18),
                            border = BorderStroke(1.dp, Color(0x3394A3B8))
                        ) {
                            Column(modifier = Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    text = "${uiState.fileCount} file(s)" + if (sizeStr.isNotBlank()) " · $sizeStr" else "",
                                    color = Color(0xFF67E8F9),
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 12.5.sp
                                )
                                if (preview.isNotBlank()) {
                                    Text(
                                        text = preview,
                                        color = Color(0xFFE2E8F0),
                                        fontSize = 12.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }

                    // READY state: show live nearby peer pills so user can tap target directly if desired
                    if (uiState.phase == TouchBeamPhase.READY && nearbyPeers.isNotEmpty()) {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(nearbyPeers.filter { it.online && it.deviceType != "pc" }, key = { it.deviceId }) { dev ->
                                val selected = uiState.peer?.deviceId == dev.deviceId
                                Surface(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable { onSelectPeer?.invoke(dev) },
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (selected) Color(0xFF14B8A6) else Color(0x4438BDF8),
                                    border = BorderStroke(1.dp, if (selected) Color.White else Color(0x5538BDF8))
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(
                                            if (dev.deviceType == "tablet") Icons.Outlined.TabletAndroid else Icons.Outlined.Smartphone,
                                            contentDescription = null,
                                            tint = if (selected) Color(0xFF041322) else Color.White,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Text(
                                            text = dev.name,
                                            color = if (selected) Color(0xFF041322) else Color.White,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 12.5.sp,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Live progress bar during TRANSFERRING
                    if (uiState.phase == TouchBeamPhase.TRANSFERRING) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            LinearProgressIndicator(
                                progress = { (uiState.progress / 100f).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(99.dp)),
                                color = Color(0xFF14B8A6),
                                trackColor = Color(0x3394A3B8)
                            )
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(
                                    text = "${uiState.completedCount}/${uiState.fileCount} files · ${uiState.progress}%",
                                    color = Color(0xFF94A3B8),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                if (uiState.speedMbps > 0.05) {
                                    Text(
                                        text = String.format("%.1f MB/s", uiState.speedMbps),
                                        color = Color(0xFF5EEAD4),
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }
                    }

                    // Action buttons per phase
                    when (uiState.phase) {
                        TouchBeamPhase.INCOMING_OFFER -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                OutlinedButton(
                                    onClick = { onDeclineOffer?.invoke() ?: onDismiss() },
                                    modifier = Modifier.weight(1f).height(44.dp),
                                    shape = RoundedCornerShape(13.dp),
                                    border = BorderStroke(1.dp, Color(0x66FB7185))
                                ) {
                                    Text("Decline", color = Color(0xFFFDA4AF), fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                }
                                Button(
                                    onClick = { onAcceptOffer?.invoke() },
                                    modifier = Modifier.weight(1f).height(44.dp),
                                    shape = RoundedCornerShape(13.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Color(0xFF14B8A6),
                                        contentColor = Color(0xFF041322)
                                    )
                                ) {
                                    Text("Accept", fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)
                                }
                            }
                        }
                        TouchBeamPhase.WAITING_ACCEPT -> {
                            OutlinedButton(
                                onClick = onDismiss,
                                modifier = Modifier.fillMaxWidth().height(42.dp),
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.dp, Color(0x5594A3B8))
                            ) {
                                Text("Cancel", color = Color(0xFFE2E8F0), fontWeight = FontWeight.SemiBold)
                            }
                        }
                        TouchBeamPhase.COMPLETED, TouchBeamPhase.DECLINED -> {
                            Button(
                                onClick = onDismiss,
                                modifier = Modifier.fillMaxWidth().height(44.dp),
                                shape = RoundedCornerShape(13.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (isDone) Color(0xFF10B981) else Color(0xFF334155),
                                    contentColor = if (isDone) Color(0xFF041322) else Color.White
                                )
                            ) {
                                Text(if (isDone) "Done" else "Close", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            }
                        }
                        TouchBeamPhase.READY -> {
                            if (primaryActionLabel.isNotBlank() && onPrimaryAction != null) {
                                Button(
                                    onClick = onPrimaryAction,
                                    modifier = Modifier.fillMaxWidth().height(44.dp),
                                    shape = RoundedCornerShape(13.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Color(0xFF14B8A6),
                                        contentColor = Color(0xFF041322)
                                    )
                                ) {
                                    Text(primaryActionLabel, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                }
                            }
                        }
                        else -> {}
                    }
                }
            }
        }
    }
}
