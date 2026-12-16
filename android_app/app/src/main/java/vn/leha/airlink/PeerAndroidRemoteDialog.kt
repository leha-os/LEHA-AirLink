package vn.leha.airlink

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Fullscreen direct P2P remote control dialog for controlling a paired Android Tablet or Phone
 * (e.g., Z Fold 7 controlling Samsung Tab S9 over WiFi).
 */
@Composable
fun PeerAndroidRemoteDialog(
    peer: MeshDeviceItem,
    onClose: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var liveBmp by remember { mutableStateOf<Bitmap?>(null) }
    var viewSize by remember { mutableStateOf(IntSize(1, 1)) }
    var dragStart by remember { mutableStateOf<Offset?>(null) }

    LaunchedEffect(peer.ip, peer.agentPort) {
        while (isActive) {
            LanBridgeClient.streamDirectAndroidMjpeg(
                targetIp = peer.ip,
                targetPort = peer.agentPort,
                isActive = { isActive },
                onFrame = { bmp -> liveBmp = bmp }
            )
            delay(500)
        }
    }

    fun mapOffset(pos: Offset, bmp: Bitmap): Pair<Float, Float>? {
        val vw = viewSize.width.toFloat()
        val vh = viewSize.height.toFloat()
        if (vw <= 1f || vh <= 1f || bmp.width <= 0 || bmp.height <= 0) return null
        val imgAspect = bmp.width.toFloat() / bmp.height.toFloat()
        val viewAspect = vw / vh
        val dw = if (imgAspect > viewAspect) vw else vh * imgAspect
        val dh = if (imgAspect > viewAspect) vw / imgAspect else vh
        val left = (vw - dw) / 2f
        val top = (vh - dh) / 2f
        return ((pos.x - left) / dw).coerceIn(0f, 1f) to ((pos.y - top) / dh).coerceIn(0f, 1f)
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)
    ) {
        Box(modifier = Modifier.fillMaxSize().background(Color(0xFF0A0F14))) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .onSizeChanged { viewSize = it }
                    .pointerInput(peer, liveBmp) {
                        detectTapGestures(
                            onTap = { pos ->
                                val bmp = liveBmp
                                val mapped = if (bmp != null) mapOffset(pos, bmp) else null
                                if (mapped != null) {
                                    scope.launch {
                                        LanBridgeClient.sendDirectAndroidInput(
                                            peer.ip,
                                            peer.agentPort,
                                            JSONObject().put("kind", "tap").put("nx", mapped.first.toDouble()).put("ny", mapped.second.toDouble())
                                        )
                                    }
                                }
                            }
                        )
                    }
                    .pointerInput(peer, liveBmp) {
                        detectDragGestures(
                            onDragStart = { dragStart = it },
                            onDragEnd = { dragStart = null },
                            onDrag = { change, _ ->
                                val start = dragStart
                                val bmp = liveBmp
                                if (start != null && bmp != null) {
                                    val dx = change.position.x - start.x
                                    val dy = change.position.y - start.y
                                    if (dx * dx + dy * dy > 1600f) {
                                        val p1 = mapOffset(start, bmp)
                                        val p2 = mapOffset(change.position, bmp)
                                        dragStart = null
                                        if (p1 != null && p2 != null) {
                                            scope.launch {
                                                LanBridgeClient.sendDirectAndroidInput(
                                                    peer.ip,
                                                    peer.agentPort,
                                                    JSONObject()
                                                        .put("kind", "swipe")
                                                        .put("nx1", p1.first.toDouble())
                                                        .put("ny1", p1.second.toDouble())
                                                        .put("nx2", p2.first.toDouble())
                                                        .put("ny2", p2.second.toDouble())
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        )
                    },
                contentAlignment = Alignment.Center
            ) {
                if (liveBmp != null) {
                    Image(
                        bitmap = liveBmp!!.asImageBitmap(),
                        contentDescription = peer.name,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = Color(0xFF0F766E), strokeWidth = 2.5.dp, modifier = Modifier.size(28.dp))
                        Spacer(Modifier.height(10.dp))
                        Text("Đang kết nối màn hình ${peer.name}...", color = Color(0xFFCBD5E1), fontSize = 13.sp)
                    }
                }
            }

            // Bottom Navigation Controls Bar (White Card, Deep Emerald accent)
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(12.dp),
                shape = RoundedCornerShape(14.dp),
                color = Color.White.copy(alpha = 0.96f),
                border = BorderStroke(1.dp, Color(0xFFDFE7E5)),
                shadowElevation = 4.dp
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(peer.name, fontSize = 12.5.sp, fontWeight = FontWeight.Bold, color = Color(0xFF0F172A))
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                LanBridgeClient.sendDirectAndroidInput(peer.ip, peer.agentPort, JSONObject().put("kind", "key").put("key", "back"))
                            }
                        },
                        shape = RoundedCornerShape(9.dp),
                        border = BorderStroke(1.dp, Color(0xFFDFE7E5)),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier.height(34.dp)
                    ) { Text("Quay lại", fontSize = 12.sp, color = Color(0xFF0F172A)) }

                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                LanBridgeClient.sendDirectAndroidInput(peer.ip, peer.agentPort, JSONObject().put("kind", "key").put("key", "home"))
                            }
                        },
                        shape = RoundedCornerShape(9.dp),
                        border = BorderStroke(1.dp, Color(0xFFDFE7E5)),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier.height(34.dp)
                    ) { Text("Trang chủ", fontSize = 12.sp, color = Color(0xFF0F172A)) }

                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                LanBridgeClient.sendDirectAndroidInput(peer.ip, peer.agentPort, JSONObject().put("kind", "key").put("key", "recents"))
                            }
                        },
                        shape = RoundedCornerShape(9.dp),
                        border = BorderStroke(1.dp, Color(0xFFDFE7E5)),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier.height(34.dp)
                    ) { Text("Đa nhiệm", fontSize = 12.sp, color = Color(0xFF0F172A)) }

                    OutlinedButton(
                        onClick = onClose,
                        shape = RoundedCornerShape(9.dp),
                        border = BorderStroke(1.dp, Color(0xFFDFE7E5)),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier.height(34.dp)
                    ) { Text("Đóng", fontSize = 12.sp, color = Color(0xFFBE123C)) }
                }
            }
        }
    }
}
