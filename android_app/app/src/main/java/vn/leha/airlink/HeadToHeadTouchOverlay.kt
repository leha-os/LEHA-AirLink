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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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

/**
 * Full-screen luminous top-edge plasma aura + ripple shockwave overlay inspired by iPhone NameDrop.
 * Anchors glow at the top center bezel where two phones touch head-to-head.
 */
@Composable
fun HeadToHeadTouchOverlay(
    uiState: TouchBeamUiState,
    actionLabel: String = "",
    onActionClick: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val visible = uiState.phase != TouchBeamPhase.IDLE
    val infinite = rememberInfiniteTransition(label = "leha_plasma")
    val shimmer by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "shimmer"
    )
    val breathe by infinite.animateFloat(
        initialValue = 0.92f,
        targetValue = 1.08f,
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

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(200)),
        exit = fadeOut(tween(260))
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            // Luminous plasma glow + shockwave + converging particles from top bezel
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val origin = Offset(w * 0.5f, 0f)
                val baseRadius = (w * 0.52f + h * 0.24f * smoothIntensity) * breathe

                // Dim top vignette so neon glow pops cleanly
                drawRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            Color(0xB8030A18),
                            Color(0x55041022),
                            Color.Transparent
                        ),
                        startY = 0f,
                        endY = h * 0.55f
                    )
                )

                // Outer indigo/cyan aurora bloom
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Color(0xCC38BDF8),
                            Color(0x9914B8A6),
                            Color(0x556366F1),
                            Color.Transparent
                        ),
                        center = origin,
                        radius = baseRadius * 1.25f
                    ),
                    radius = baseRadius * 1.25f,
                    center = origin
                )

                // Bright white-cyan core right at the touching top bezel
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Color(0xF5FFFFFF),
                            Color(0xCC67E8F9),
                            Color(0x662DD4BF),
                            Color.Transparent
                        ),
                        center = origin,
                        radius = baseRadius * 0.48f
                    ),
                    radius = baseRadius * 0.48f,
                    center = origin
                )

                // Converging / radiating luminous energy particles
                val particleCount = 18
                for (i in 0 until particleCount) {
                    val phase = (shimmer + i / particleCount.toFloat()) % 1f
                    val angle = (PI * 0.14 + (PI * 0.72) * (i.toFloat() / (particleCount - 1)))
                    val distFrac = if (uiState.incoming) phase else (1f - phase)
                    val dist = distFrac * baseRadius * 0.95f
                    val px = origin.x + (cos(angle) * dist).toFloat()
                    val py = origin.y + (sin(angle) * dist).toFloat()
                    val alpha = (sin(phase * PI).toFloat() * smoothIntensity).coerceIn(0f, 1f)
                    val r = (3.5f + (1f - distFrac) * 6.5f)
                    drawCircle(
                        color = if (i % 2 == 0) Color(0xFF67E8F9).copy(alpha = alpha) else Color(0xFFA7F3D0).copy(alpha = alpha),
                        radius = r,
                        center = Offset(px, py)
                    )
                }

                // Concentric shockwave ripples expanding downward upon lock/beam
                val wave = shockwave.value
                if (wave > 0.01f && wave < 0.99f) {
                    val waveAlpha = (1f - wave).coerceIn(0f, 1f)
                    val ringRadius = w * 0.18f + (h * 0.65f * wave)
                    drawCircle(
                        color = Color(0xFF67E8F9).copy(alpha = waveAlpha * 0.85f),
                        radius = ringRadius,
                        center = origin,
                        style = Stroke(width = (10f * waveAlpha).coerceAtLeast(2f))
                    )
                    drawCircle(
                        color = Color(0xFFFFFFFF).copy(alpha = waveAlpha * 0.6f),
                        radius = ringRadius * 0.78f,
                        center = origin,
                        style = Stroke(width = (5f * waveAlpha).coerceAtLeast(1.5f))
                    )
                }
            }

            // Floating NameDrop-style glass status pill near top edge
            Surface(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 26.dp, start = 18.dp, end = 18.dp)
                    .fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                color = Color(0xE80A192F),
                border = BorderStroke(1.2.dp, Color(0x8838BDF8)),
                shadowElevation = 14.dp
            ) {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(
                                        Brush.linearGradient(
                                            listOf(Color(0xFF14B8A6), Color(0xFF0EA5E9))
                                        )
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = when (uiState.phase) {
                                        TouchBeamPhase.COMPLETED -> Icons.Outlined.CheckCircle
                                        TouchBeamPhase.BEAMING, TouchBeamPhase.LOCKING -> Icons.Outlined.Bolt
                                        else -> Icons.Outlined.Smartphone
                                    },
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = uiState.peer?.name ?: "LEHA Touch Beam",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 15.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = uiState.statusText.ifBlank { "Head-to-head wireless transfer ready" },
                                    color = Color(0xFF94A3B8),
                                    fontSize = 12.5.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Outlined.Close, contentDescription = "Close", tint = Color(0xFF94A3B8))
                        }
                    }

                    if (actionLabel.isNotBlank() && onActionClick != null && uiState.phase != TouchBeamPhase.COMPLETED) {
                        Spacer(Modifier.height(10.dp))
                        Button(
                            onClick = onActionClick,
                            modifier = Modifier.fillMaxWidth().height(42.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF14B8A6),
                                contentColor = Color(0xFF041322)
                            )
                        ) {
                            Text(actionLabel, fontWeight = FontWeight.Bold, fontSize = 13.5.sp)
                        }
                    }
                }
            }
        }
    }
}
