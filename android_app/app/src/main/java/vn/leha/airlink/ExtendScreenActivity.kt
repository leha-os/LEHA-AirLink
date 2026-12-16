package vn.leha.airlink

import android.graphics.Bitmap
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Dedicated borderless landscape Extended Second Monitor mode designed for Samsung Tab S9 and Z Fold.
 * Streams Display #2 (or selected PC monitor) with direct touch and S-Pen input mapping.
 */
class ExtendScreenActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        val bridgeUrl = intent.getStringExtra(EXTRA_BRIDGE_URL) ?: LanBridgeClient.getSavedBridgeUrl(this)
        val initialMonitor = intent.getIntExtra(EXTRA_MONITOR_ID, 1)

        setContent {
            ExtendScreenSurface(
                bridgeUrl = bridgeUrl,
                initialMonitor = initialMonitor,
                onExit = { finish() }
            )
        }
    }

    companion object {
        const val EXTRA_BRIDGE_URL = "bridge_url"
        const val EXTRA_MONITOR_ID = "monitor_id"
    }
}

@Composable
private fun ExtendScreenSurface(
    bridgeUrl: String,
    initialMonitor: Int,
    onExit: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var monitors by remember { mutableStateOf<List<MonitorInfo>>(emptyList()) }
    var monitorId by remember { mutableIntStateOf(initialMonitor) }
    var preset by remember { mutableStateOf("hd") }
    var showControls by remember { mutableStateOf(false) }
    var liveBmp by remember { mutableStateOf<Bitmap?>(null) }
    var viewSize by remember { mutableStateOf(IntSize(1, 1)) }

    LaunchedEffect(bridgeUrl) {
        val (_, list) = LanBridgeClient.fetchMonitors(bridgeUrl)
        if (list.isNotEmpty()) {
            monitors = list
            if (list.none { it.id == monitorId }) {
                monitorId = if (list.any { it.id == 1 }) 1 else list.first().id
            }
        }
    }

    LaunchedEffect(bridgeUrl, monitorId, preset) {
        while (isActive) {
            LanBridgeClient.streamMjpegFrames(
                bridgeUrl = bridgeUrl,
                preset = preset,
                monitorId = monitorId,
                isActive = { isActive },
                onFrame = { bmp -> liveBmp = bmp }
            )
            delay(400)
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

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { viewSize = it }
            .pointerInput(monitorId, liveBmp) {
                detectTapGestures(
                    onTap = { pos ->
                        val bmp = liveBmp
                        val mapped = if (bmp != null) mapOffset(pos, bmp) else null
                        if (mapped != null) {
                            scope.launch {
                                LanBridgeClient.sendRemoteInput(
                                    bridgeUrl,
                                    JSONObject().put("kind", "mouse_tap_abs").put("nx", mapped.first.toDouble()).put("ny", mapped.second.toDouble()).put("button", "left").put("monitor", monitorId)
                                )
                            }
                        }
                    },
                    onDoubleTap = { pos ->
                        val bmp = liveBmp
                        val mapped = if (bmp != null) mapOffset(pos, bmp) else null
                        if (mapped != null) {
                            scope.launch {
                                LanBridgeClient.sendRemoteInput(
                                    bridgeUrl,
                                    JSONObject().put("kind", "mouse_tap_abs").put("nx", mapped.first.toDouble()).put("ny", mapped.second.toDouble()).put("button", "double").put("monitor", monitorId)
                                )
                            }
                        }
                    },
                    onLongPress = { pos ->
                        val bmp = liveBmp
                        val mapped = if (bmp != null) mapOffset(pos, bmp) else null
                        if (mapped != null) {
                            scope.launch {
                                LanBridgeClient.sendRemoteInput(
                                    bridgeUrl,
                                    JSONObject().put("kind", "mouse_tap_abs").put("nx", mapped.first.toDouble()).put("ny", mapped.second.toDouble()).put("button", "right").put("monitor", monitorId)
                                )
                            }
                        }
                    }
                )
            }
            .pointerInput(monitorId, liveBmp) {
                detectDragGestures(
                    onDragStart = { start ->
                        val bmp = liveBmp
                        val mapped = if (bmp != null) mapOffset(start, bmp) else null
                        if (mapped != null) {
                            scope.launch {
                                LanBridgeClient.sendRemoteInput(
                                    bridgeUrl,
                                    JSONObject().put("kind", "mouse_down_abs").put("nx", mapped.first.toDouble()).put("ny", mapped.second.toDouble()).put("monitor", monitorId)
                                )
                            }
                        }
                    },
                    onDragEnd = {
                        scope.launch {
                            LanBridgeClient.sendRemoteInput(bridgeUrl, JSONObject().put("kind", "left_click"))
                        }
                    },
                    onDrag = { change, _ ->
                        change.consume()
                        val bmp = liveBmp
                        val mapped = if (bmp != null) mapOffset(change.position, bmp) else null
                        if (mapped != null) {
                            scope.launch {
                                LanBridgeClient.sendRemoteInput(
                                    bridgeUrl,
                                    JSONObject().put("kind", "mouse_move_abs").put("nx", mapped.first.toDouble()).put("ny", mapped.second.toDouble()).put("monitor", monitorId)
                                )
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
                contentDescription = "Extended PC Monitor",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = Color(0xFF0F766E), strokeWidth = 2.5.dp, modifier = Modifier.size(30.dp))
                Spacer(Modifier.height(10.dp))
                Text("Đang kết nối Màn hình phụ...", color = Color(0xFFCBD5E1), fontSize = 13.sp)
            }
        }

        // Subtle collapsible corner control pill
        if (!showControls) {
            Surface(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(12.dp)
                    .clickable { showControls = true },
                shape = RoundedCornerShape(10.dp),
                color = Color.White.copy(alpha = 0.85f),
                border = BorderStroke(1.dp, Color(0xFFDFE7E5))
            ) {
                Icon(
                    Icons.Outlined.Tune,
                    contentDescription = "Cài đặt màn hình phụ",
                    tint = Color(0xFF0F766E),
                    modifier = Modifier.padding(7.dp).size(18.dp)
                )
            }
        } else {
            Surface(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(12.dp),
                shape = RoundedCornerShape(14.dp),
                color = Color.White.copy(alpha = 0.96f),
                border = BorderStroke(1.dp, Color(0xFFDFE7E5)),
                shadowElevation = 4.dp
            ) {
                LazyRow(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    items(monitors) { m ->
                        val active = monitorId == m.id
                        Surface(
                            modifier = Modifier.clip(RoundedCornerShape(9.dp)).clickable { monitorId = m.id },
                            shape = RoundedCornerShape(9.dp),
                            color = if (active) Color(0xFF0F766E) else Color.White,
                            border = BorderStroke(1.dp, if (active) Color(0xFF0F766E) else Color(0xFFDFE7E5))
                        ) {
                            Text(
                                m.name,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (active) Color.White else Color(0xFF0F172A),
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }
                    items(listOf("fast" to "Siêu mượt", "balanced" to "Cân bằng", "hd" to "HD", "ultra" to "Siêu nét")) { (k, lbl) ->
                        val active = preset == k
                        Surface(
                            modifier = Modifier.clip(RoundedCornerShape(9.dp)).clickable { preset = k },
                            shape = RoundedCornerShape(9.dp),
                            color = if (active) Color(0xFF0F766E) else Color.White,
                            border = BorderStroke(1.dp, if (active) Color(0xFF0F766E) else Color(0xFFDFE7E5))
                        ) {
                            Text(
                                lbl,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (active) Color.White else Color(0xFF0F172A),
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }
                    item {
                        OutlinedButton(
                            onClick = { showControls = false },
                            shape = RoundedCornerShape(9.dp),
                            border = BorderStroke(1.dp, Color(0xFFDFE7E5)),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                            modifier = Modifier.height(32.dp)
                        ) { Text("Ẩn", fontSize = 12.sp, color = Color(0xFF0F172A)) }
                    }
                    item {
                        OutlinedButton(
                            onClick = onExit,
                            shape = RoundedCornerShape(9.dp),
                            border = BorderStroke(1.dp, Color(0xFFDFE7E5)),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                            modifier = Modifier.height(32.dp)
                        ) { Text("Thoát", fontSize = 12.sp, color = Color(0xFFBE123C)) }
                    }
                }
            }
        }
    }
}
