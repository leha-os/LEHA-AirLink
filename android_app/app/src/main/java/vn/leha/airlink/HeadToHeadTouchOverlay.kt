package vn.leha.airlink

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Check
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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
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
    val infinite = rememberInfiniteTransition(label = "namedrop_fluid")

    val wavePhase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "wavePhase"
    )
    val driftPhase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 4100, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "driftPhase"
    )
    val swell by animateFloatAsState(
        targetValue = maxOf(uiState.intensity, uiState.approachRatio).coerceIn(0f, 1f),
        animationSpec = spring(dampingRatio = Spring.DampingRatioLowBouncy, stiffness = Spring.StiffnessLow),
        label = "swell"
    )
    val pulseWave = remember { Animatable(0f) }

    LaunchedEffect(uiState.pulseToken) {
        if (uiState.pulseToken != 0L) {
            pulseWave.snapTo(0f)
            pulseWave.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 1150, easing = FastOutSlowInEasing)
            )
        }
    }

    val isDone = uiState.phase == TouchBeamPhase.COMPLETED
    val coreGold = if (isDone) Color(0xFFA7F3D0) else Color(0xFFFFF7D6)
    val midAqua = if (isDone) Color(0xFF10B981) else Color(0xFF38BDF8)
    val rimViolet = if (isDone) Color(0xFF0D9488) else Color(0xFF818CF8)

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(220)),
        exit = fadeOut(tween(300))
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val cx = w * 0.5f

                drawRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(Color(0xD6040914), Color(0xA6050D1C), Color(0x44030710))
                    )
                )

                fun buildLiquidCrestPath(depthPx: Float, freqA: Float, ampPx: Float, phaseShift: Float): Path {
                    val p = Path()
                    p.moveTo(0f, 0f)
                    val steps = 40
                    for (i in 0..steps) {
                        val t = i / steps.toFloat()
                        val x = t * w
                        val centerBell = sin(t * PI).toFloat()
                        val harmonic1 = sin(t * freqA * PI + wavePhase + phaseShift).toFloat()
                        val harmonic2 = sin(t * (freqA * 1.7f) * PI - driftPhase + phaseShift * 1.4f).toFloat()
                        val y = (depthPx * (0.28f + 0.72f * centerBell * centerBell)) +
                            (harmonic1 * ampPx + harmonic2 * (ampPx * 0.5f)) * (0.35f + 0.65f * centerBell)
                        p.lineTo(x, y.coerceAtLeast(0f))
                    }
                    p.lineTo(w, 0f)
                    p.close()
                    return p
                }

                val baseDepth = h * (0.20f + 0.22f * swell)

                drawPath(
                    path = buildLiquidCrestPath(baseDepth * 1.28f, 3.0f, 26f * swell, 0.0f),
                    brush = Brush.radialGradient(
                        colors = listOf(rimViolet.copy(alpha = 0.56f * swell), Color(0xFFEC4899).copy(alpha = 0.22f * swell), Color.Transparent),
                        center = Offset(cx, 0f),
                        radius = w * 0.85f
                    )
                )

                drawPath(
                    path = buildLiquidCrestPath(baseDepth * 0.96f, 4.0f, 20f * swell, 1.3f),
                    brush = Brush.radialGradient(
                        colors = listOf(midAqua.copy(alpha = 0.84f * swell), Color(0xFF14B8A6).copy(alpha = 0.50f * swell), rimViolet.copy(alpha = 0.16f * swell), Color.Transparent),
                        center = Offset(cx, 0f),
                        radius = w * 0.68f
                    )
                )

                drawPath(
                    path = buildLiquidCrestPath(baseDepth * 0.52f, 5.0f, 12f * swell, 2.5f),
                    brush = Brush.radialGradient(
                        colors = listOf(Color.White.copy(alpha = 0.96f), coreGold.copy(alpha = 0.85f * swell), midAqua.copy(alpha = 0.36f * swell), Color.Transparent),
                        center = Offset(cx, 0f),
                        radius = w * 0.42f
                    )
                )

                val edgeHeight = h * (0.34f + 0.30f * swell)
                val edgeAlpha = (0.45f * swell).coerceIn(0f, 0.55f)
                drawRect(
                    brush = Brush.horizontalGradient(colors = listOf(midAqua.copy(alpha = edgeAlpha), Color.Transparent), startX = 0f, endX = w * 0.07f),
                    topLeft = Offset(0f, 0f),
                    size = Size(w * 0.07f, edgeHeight)
                )
                drawRect(
                    brush = Brush.horizontalGradient(colors = listOf(Color.Transparent, rimViolet.copy(alpha = edgeAlpha)), startX = w * 0.93f, endX = w),
                    topLeft = Offset(w * 0.93f, 0f),
                    size = Size(w * 0.07f, edgeHeight)
                )

                val wv = pulseWave.value
                if (wv > 0.01f && wv < 0.99f) {
                    val alpha = ((1f - wv) * (1f - wv)).coerceIn(0f, 1f)
                    val radius = w * 0.12f + (h * 0.92f * wv)
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(Color.Transparent, midAqua.copy(alpha = alpha * 0.52f), Color.White.copy(alpha = alpha * 0.82f), Color.Transparent),
                            center = Offset(cx, 0f),
                            radius = radius
                        ),
                        radius = radius,
                        center = Offset(cx, 0f),
                        style = Stroke(width = (18f * alpha).coerceAtLeast(2.5f))
                    )
                }
            }

            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 34.dp, start = 20.dp, end = 20.dp)
                    .fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(modifier = Modifier.fillMaxWidth()) {
                    Surface(
                        modifier = Modifier.align(Alignment.CenterEnd),
                        shape = CircleShape,
                        color = Color(0x550F172A),
                        border = BorderStroke(1.dp, Color(0x44FFFFFF))
                    ) {
                        IconButton(onClick = onDismiss, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Outlined.Close, contentDescription = "Close", tint = Color.White, modifier = Modifier.size(18.dp))
                        }
                    }

                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(72.dp)
                            .clip(CircleShape)
                            .background(Brush.linearGradient(listOf(coreGold, midAqua, rimViolet)))
                            .padding(3.dp)
                            .clip(CircleShape)
                            .background(Color(0xEE071324)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = when {
                                isDone -> Icons.Outlined.Check
                                uiState.peer?.deviceType == "tablet" -> Icons.Outlined.TabletAndroid
                                uiState.phase == TouchBeamPhase.TRANSFERRING -> Icons.Outlined.Bolt
                                else -> Icons.Outlined.Smartphone
                            },
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(30.dp)
                        )
                    }
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = when (uiState.phase) {
                            TouchBeamPhase.INCOMING_OFFER -> uiState.peer?.name ?: "Nearby Device"
                            TouchBeamPhase.COMPLETED -> "Hoàn tất truyền tệp"
                            else -> uiState.peer?.name ?: "LEHA Touch Beam"
                        },
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 21.sp,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = uiState.statusText.ifBlank { "Đưa 2 đầu máy gần nhau để truyền" },
                        color = Color(0xFFE2E8F0),
                        fontSize = 13.5.sp,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (uiState.fileCount > 0 && uiState.phase in setOf(
                        TouchBeamPhase.INCOMING_OFFER,
                        TouchBeamPhase.WAITING_ACCEPT,
                        TouchBeamPhase.TRANSFERRING
                    )
                ) {
                    val sizeStr = formatBeamBytes(uiState.totalBytes)
                    val preview = uiState.fileNames.take(2).joinToString(", ") +
                        if (uiState.fileNames.size > 2) " +${uiState.fileNames.size - 2}" else ""
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = Color(0x99081426),
                        border = BorderStroke(1.dp, Color(0x44FFFFFF))
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 11.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Text(
                                text = "${uiState.fileCount} tệp" + if (sizeStr.isNotBlank()) " · $sizeStr" else "",
                                color = Color(0xFF7DD3FC),
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp
                            )
                            if (preview.isNotBlank()) {
                                Text(text = preview, color = Color(0xFFF1F5F9), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }

                if (uiState.phase in setOf(TouchBeamPhase.READY, TouchBeamPhase.APPROACHING)) {
                    val onlinePeers = nearbyPeers.filter { it.online && it.deviceType != "pc" && it.deviceType != "iphone" }
                    if (onlinePeers.isNotEmpty()) {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(onlinePeers, key = { it.deviceId }) { dev ->
                                val selected = uiState.peer?.deviceId == dev.deviceId
                                Surface(
                                    modifier = Modifier.clip(RoundedCornerShape(99.dp)).clickable { onSelectPeer?.invoke(dev) },
                                    shape = RoundedCornerShape(99.dp),
                                    color = if (selected) Color.White else Color(0x550F172A),
                                    border = BorderStroke(1.dp, if (selected) Color.White else Color(0x66FFFFFF))
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(
                                            if (dev.deviceType == "tablet") Icons.Outlined.TabletAndroid else Icons.Outlined.Smartphone,
                                            contentDescription = null,
                                            tint = if (selected) Color(0xFF041322) else Color.White,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Text(dev.name, color = if (selected) Color(0xFF041322) else Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                    }
                                }
                            }
                        }
                    }
                }

                if (uiState.phase == TouchBeamPhase.TRANSFERRING) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        color = Color(0xAA081426),
                        border = BorderStroke(1.dp, Color(0x5538BDF8))
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            LinearProgressIndicator(
                                progress = { (uiState.progress / 100f).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(99.dp)),
                                color = Color(0xFF2DD4BF),
                                trackColor = Color(0x33FFFFFF)
                            )
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("${uiState.completedCount}/${uiState.fileCount} tệp · ${uiState.progress}%", color = Color(0xFFE2E8F0), fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                                if (uiState.speedMbps > 0.05) {
                                    Text(String.format("%.1f MB/s", uiState.speedMbps), color = Color(0xFF5EEAD4), fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }

                when (uiState.phase) {
                    TouchBeamPhase.INCOMING_OFFER -> {
                        Row(modifier = Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedButton(
                                onClick = { onDeclineOffer?.invoke() ?: onDismiss() },
                                modifier = Modifier.weight(1f).height(48.dp),
                                shape = RoundedCornerShape(99.dp),
                                border = BorderStroke(1.2.dp, Color(0x99FDA4AF)),
                                colors = ButtonDefaults.outlinedButtonColors(containerColor = Color(0x552E0B16))
                            ) { Text("Từ chối", color = Color(0xFFFFE4E6), fontWeight = FontWeight.Bold, fontSize = 15.sp) }
                            Button(
                                onClick = { onAcceptOffer?.invoke() },
                                modifier = Modifier.weight(1f).height(48.dp),
                                shape = RoundedCornerShape(99.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color(0xFF041322))
                            ) { Text("Chấp nhận", fontWeight = FontWeight.ExtraBold, fontSize = 15.sp) }
                        }
                    }
                    TouchBeamPhase.WAITING_ACCEPT -> {
                        OutlinedButton(
                            onClick = onDismiss,
                            modifier = Modifier.height(44.dp),
                            shape = RoundedCornerShape(99.dp),
                            border = BorderStroke(1.dp, Color(0x77FFFFFF)),
                            colors = ButtonDefaults.outlinedButtonColors(containerColor = Color(0x440F172A))
                        ) { Text("Hủy yêu cầu", color = Color.White, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 16.dp)) }
                    }
                    TouchBeamPhase.COMPLETED, TouchBeamPhase.DECLINED -> {
                        Button(
                            onClick = onDismiss,
                            modifier = Modifier.height(46.dp),
                            shape = RoundedCornerShape(99.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isDone) Color(0xFF10B981) else Color(0x99334155),
                                contentColor = if (isDone) Color(0xFF041322) else Color.White
                            )
                        ) { Text(if (isDone) "Xong" else "Đóng", fontWeight = FontWeight.Bold, fontSize = 15.sp, modifier = Modifier.padding(horizontal = 24.dp)) }
                    }
                    TouchBeamPhase.READY, TouchBeamPhase.APPROACHING -> {
                        if (primaryActionLabel.isNotBlank() && onPrimaryAction != null) {
                            Button(
                                onClick = onPrimaryAction,
                                modifier = Modifier.fillMaxWidth().height(48.dp),
                                shape = RoundedCornerShape(99.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color(0xFF041322))
                            ) { Text(primaryActionLabel, fontWeight = FontWeight.ExtraBold, fontSize = 14.5.sp) }
                        }
                    }
                    else -> {}
                }
            }
        }
    }
}
