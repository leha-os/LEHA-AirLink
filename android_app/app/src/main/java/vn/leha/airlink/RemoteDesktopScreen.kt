package vn.leha.airlink

import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

private val ProEmerald = Color(0xFF0F766E)
private val ProCard = Color(0xFFFFFFFF)
private val ProBg = Color(0xFFF2F5F4)
private val ProBorder = Color(0xFFDFE7E5)
private val ProInk = Color(0xFF0F172A)
private val ProMuted = Color(0xFF475569)
private val ProDanger = Color(0xFFBE123C)

private val QUALITY_OPTIONS = listOf(
    "fast" to "Siêu mượt",
    "balanced" to "Cân bằng",
    "hd" to "Rõ nét HD",
    "ultra" to "Siêu nét"
)

@Composable
fun RemoteDesktopFullscreenDialog(
    bridgeUrl: String,
    pcName: String,
    pcMac: String,
    initialPreset: String,
    initialMonitor: Int,
    onPickFilesToSend: () -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var preset by remember { mutableStateOf(initialPreset) }
    var monitorId by remember { mutableIntStateOf(initialMonitor) }
    var monitors by remember { mutableStateOf<List<MonitorInfo>>(emptyList()) }
    var isAdminPc by remember { mutableStateOf(false) }

    // Interaction modes: "touch" (direct tap/click), "mouse" (virtual touchpad), "drag" (direct drag/select on PC)
    var inputMode by remember { mutableStateOf("touch") }
    var activeDrawer by remember { mutableStateOf("none") } // none | quality | keys | chat | power
    var toolbarVisible by remember { mutableStateOf(true) }

    // Zoom & pan transform state
    var zoomScale by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }
    var canvasSize by remember { mutableStateOf(IntSize(1, 1)) }

    var liveBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var typeDraft by remember { mutableStateOf("") }
    var chatMsgs by remember { mutableStateOf<List<ChatMsgItem>>(emptyList()) }
    var chatDraft by remember { mutableStateOf("") }

    LaunchedEffect(bridgeUrl) {
        val (adm, mons) = LanBridgeClient.fetchMonitors(bridgeUrl)
        isAdminPc = adm
        if (mons.isNotEmpty()) monitors = mons
    }

    // Persistent MJPEG Stream Loop (automatically restarts when preset or monitor changes)
    LaunchedEffect(bridgeUrl, preset, monitorId) {
        while (isActive) {
            LanBridgeClient.streamMjpegFrames(
                bridgeUrl = bridgeUrl,
                preset = preset,
                monitorId = monitorId,
                isActive = { isActive },
                onFrame = { bmp -> liveBitmap = bmp }
            )
            delay(450)
        }
    }

    // Poll in-session chat while chat drawer is open
    LaunchedEffect(activeDrawer, bridgeUrl) {
        if (activeDrawer != "chat") return@LaunchedEffect
        while (isActive && activeDrawer == "chat") {
            chatMsgs = LanBridgeClient.fetchRemoteChat(bridgeUrl)
            delay(2000)
        }
    }

    /** Convert tap point on the transformed viewport to exact [0..1] normalized coordinates on the PC monitor image. */
    fun mapTapToNormalized(tap: Offset, bmp: Bitmap): Pair<Float, Float>? {
        val vw = canvasSize.width.toFloat()
        val vh = canvasSize.height.toFloat()
        if (vw <= 1f || vh <= 1f || bmp.width <= 0 || bmp.height <= 0) return null

        // Invert graphicsLayer(scaleX=zoomScale, scaleY=zoomScale, translationX=panOffset.x, translationY=panOffset.y) around center
        val cx = vw / 2f
        val cy = vh / 2f
        val unX = ((tap.x - cx - panOffset.x) / zoomScale) + cx
        val unY = ((tap.y - cy - panOffset.y) / zoomScale) + cy

        // Compute ContentScale.Fit rendered image rectangle inside (vw, vh)
        val imgAspect = bmp.width.toFloat() / bmp.height.toFloat()
        val viewAspect = vw / vh
        val drawW: Float
        val drawH: Float
        if (imgAspect > viewAspect) {
            drawW = vw
            drawH = vw / imgAspect
        } else {
            drawH = vh
            drawW = vh * imgAspect
        }
        val left = (vw - drawW) / 2f
        val top = (vh - drawH) / 2f
        val nx = ((unX - left) / drawW).coerceIn(0f, 1f)
        val ny = ((unY - top) / drawH).coerceIn(0f, 1f)
        return nx to ny
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = true, dismissOnClickOutside = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF0A0F14))
        ) {
            // 1. Live Interactive PC Screen Viewport
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .onSizeChanged { canvasSize = it }
                    .pointerInput(inputMode, zoomScale, panOffset, monitorId, liveBitmap) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val nextScale = (zoomScale * zoom).coerceIn(1f, 4f)
                            val maxPanX = (canvasSize.width * (nextScale - 1f)) / 2f
                            val maxPanY = (canvasSize.height * (nextScale - 1f)) / 2f
                            if (nextScale > 1.02f || zoom != 1f) {
                                zoomScale = nextScale
                                panOffset = Offset(
                                    (panOffset.x + pan.x).coerceIn(-maxPanX, maxPanX),
                                    (panOffset.y + pan.y).coerceIn(-maxPanY, maxPanY)
                                )
                            } else if (inputMode == "mouse") {
                                val dx = (pan.x * 1.65f).toInt()
                                val dy = (pan.y * 1.65f).toInt()
                                if (dx != 0 || dy != 0) {
                                    scope.launch {
                                        LanBridgeClient.sendRemoteInput(
                                            bridgeUrl,
                                            JSONObject().put("kind", "mouse_move").put("dx", dx).put("dy", dy)
                                        )
                                    }
                                }
                            } else if (inputMode == "drag") {
                                // Handled by drag gesture when in drag mode
                            }
                        }
                    }
                    .pointerInput(inputMode, monitorId, liveBitmap, zoomScale, panOffset) {
                        if (inputMode == "drag") {
                            detectDragGestures(
                                onDragStart = { startPos ->
                                    val bmp = liveBitmap
                                    val mapped = if (bmp != null) mapTapToNormalized(startPos, bmp) else null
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
                                    val bmp = liveBitmap
                                    val mapped = if (bmp != null) mapTapToNormalized(change.position, bmp) else null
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
                        } else {
                            detectTapGestures(
                                onTap = { pos ->
                                    if (inputMode == "mouse") {
                                        scope.launch { LanBridgeClient.sendRemoteInput(bridgeUrl, JSONObject().put("kind", "left_click")) }
                                    } else {
                                        val bmp = liveBitmap
                                        val mapped = if (bmp != null) mapTapToNormalized(pos, bmp) else null
                                        if (mapped != null) {
                                            scope.launch {
                                                LanBridgeClient.sendRemoteInput(
                                                    bridgeUrl,
                                                    JSONObject().put("kind", "mouse_tap_abs").put("nx", mapped.first.toDouble()).put("ny", mapped.second.toDouble()).put("button", "left").put("monitor", monitorId)
                                                )
                                            }
                                        }
                                    }
                                },
                                onDoubleTap = { pos ->
                                    if (inputMode == "mouse") {
                                        scope.launch { LanBridgeClient.sendRemoteInput(bridgeUrl, JSONObject().put("kind", "double_click")) }
                                    } else {
                                        val bmp = liveBitmap
                                        val mapped = if (bmp != null) mapTapToNormalized(pos, bmp) else null
                                        if (mapped != null) {
                                            scope.launch {
                                                LanBridgeClient.sendRemoteInput(
                                                    bridgeUrl,
                                                    JSONObject().put("kind", "mouse_tap_abs").put("nx", mapped.first.toDouble()).put("ny", mapped.second.toDouble()).put("button", "double").put("monitor", monitorId)
                                                )
                                            }
                                        }
                                    }
                                },
                                onLongPress = { pos ->
                                    if (inputMode == "mouse") {
                                        scope.launch { LanBridgeClient.sendRemoteInput(bridgeUrl, JSONObject().put("kind", "right_click")) }
                                    } else {
                                        val bmp = liveBitmap
                                        val mapped = if (bmp != null) mapTapToNormalized(pos, bmp) else null
                                        if (mapped != null) {
                                            scope.launch {
                                                LanBridgeClient.sendRemoteInput(
                                                    bridgeUrl,
                                                    JSONObject().put("kind", "mouse_tap_abs").put("nx", mapped.first.toDouble()).put("ny", mapped.second.toDouble()).put("button", "right").put("monitor", monitorId)
                                                )
                                            }
                                        }
                                    }
                                }
                            )
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                if (liveBitmap != null) {
                    Image(
                        bitmap = liveBitmap!!.asImageBitmap(),
                        contentDescription = "PC Screen Live",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer(
                                scaleX = zoomScale,
                                scaleY = zoomScale,
                                translationX = panOffset.x,
                                translationY = panOffset.y
                            )
                    )
                } else {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = ProEmerald, strokeWidth = 2.5.dp, modifier = Modifier.size(30.dp))
                        Spacer(Modifier.height(10.dp))
                        Text("Đang kết nối màn hình $pcName...", color = Color(0xFFCBD5E1), fontSize = 13.sp)
                    }
                }
            }

            // 2. Top Compact Floating Status & Quick Action Bar
            if (toolbarVisible) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    shape = RoundedCornerShape(14.dp),
                    color = ProCard.copy(alpha = 0.96f),
                    border = BorderStroke(1.dp, ProBorder),
                    shadowElevation = 4.dp
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f, fill = false)) {
                            Text(
                                text = pcName,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = ProInk,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = (QUALITY_OPTIONS.firstOrNull { it.first == preset }?.second ?: "Cân bằng") +
                                    " · ${(zoomScale * 100).toInt()}%" +
                                    if (isAdminPc) " · Admin" else "",
                                fontSize = 10.5.sp,
                                color = ProEmerald,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        if (zoomScale > 1.05f) {
                            ToolbarChip("100%", Icons.Outlined.ZoomOutMap, false) {
                                zoomScale = 1f
                                panOffset = Offset.Zero
                            }
                        }
                        ToolbarChip("Ẩn", Icons.Outlined.VisibilityOff, false) {
                            toolbarVisible = false
                            activeDrawer = "none"
                        }
                        ToolbarChip("Đóng", Icons.Outlined.Close, false) { onClose() }
                    }
                }
            } else {
                // Minimal restore button when toolbar is hidden
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .statusBarsPadding()
                        .padding(12.dp)
                        .clickable { toolbarVisible = true },
                    shape = RoundedCornerShape(10.dp),
                    color = ProCard.copy(alpha = 0.88f),
                    border = BorderStroke(1.dp, ProBorder)
                ) {
                    Icon(
                        Icons.Outlined.Tune,
                        contentDescription = "Hiện thanh công cụ",
                        tint = ProEmerald,
                        modifier = Modifier.padding(8.dp).size(20.dp)
                    )
                }
            }

            // 3. Bottom Pro UltraViewer/AnyDesk Toolbar + Expandable Drawers
            if (toolbarVisible) {
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(10.dp)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // Expandable Active Drawer
                    when (activeDrawer) {
                        "quality" -> {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = ProCard,
                                border = BorderStroke(1.dp, ProBorder),
                                shadowElevation = 4.dp
                            ) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text("CHẤT LƯỢNG HÌNH ẢNH (NÉT/MỜ)", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = ProMuted)
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        items(QUALITY_OPTIONS) { (key, label) ->
                                            ToolbarChip(label, null, preset == key) { preset = key }
                                        }
                                    }
                                    if (monitors.size > 1) {
                                        Text("CHỌN MÀN HÌNH HIỂN THỊ", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = ProMuted)
                                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            items(monitors) { mon ->
                                                ToolbarChip(mon.name, Icons.Outlined.Monitor, monitorId == mon.id) { monitorId = mon.id }
                                            }
                                        }
                                    }
                                    Text("CHẾ ĐỘ THAO TÁC CẢM ỨNG", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = ProMuted)
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        ToolbarChip("Chạm trực tiếp", Icons.Outlined.TouchApp, inputMode == "touch") { inputMode = "touch" }
                                        ToolbarChip("Chuột ảo", Icons.Outlined.Mouse, inputMode == "mouse") { inputMode = "mouse" }
                                        ToolbarChip("Kéo/Chọn", Icons.Outlined.OpenWith, inputMode == "drag") { inputMode = "drag" }
                                    }
                                }
                            }
                        }

                        "keys" -> {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = ProCard,
                                border = BorderStroke(1.dp, ProBorder),
                                shadowElevation = 4.dp
                            ) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        OutlinedTextField(
                                            value = typeDraft,
                                            onValueChange = { typeDraft = it },
                                            modifier = Modifier.weight(1f),
                                            singleLine = true,
                                            shape = RoundedCornerShape(10.dp),
                                            placeholder = { Text("Gõ văn bản tiếng Việt lên PC...", fontSize = 13.sp, color = ProMuted) },
                                            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = ProEmerald, unfocusedBorderColor = ProBorder)
                                        )
                                        Button(
                                            onClick = {
                                                val txt = typeDraft
                                                if (txt.isNotEmpty()) {
                                                    typeDraft = ""
                                                    scope.launch { LanBridgeClient.sendRemoteInput(bridgeUrl, JSONObject().put("kind", "type_text").put("text", txt)) }
                                                }
                                            },
                                            modifier = Modifier.height(48.dp),
                                            shape = RoundedCornerShape(10.dp),
                                            colors = ButtonDefaults.buttonColors(containerColor = ProEmerald, contentColor = Color.White)
                                        ) { Text("Gửi", fontWeight = FontWeight.SemiBold) }
                                    }
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        val shortcuts = listOf(
                                            "enter" to "Enter",
                                            "backspace" to "Xóa",
                                            "esc" to "Esc",
                                            "win" to "Win",
                                            "alt_tab" to "Alt+Tab",
                                            "ctrl_c" to "Ctrl+C",
                                            "ctrl_v" to "Ctrl+V",
                                            "ctrl_z" to "Ctrl+Z",
                                            "show_desktop" to "Desktop",
                                            "task_mgr" to "TaskMgr",
                                            "alt_f4" to "Alt+F4"
                                        )
                                        items(shortcuts) { (k, label) ->
                                            ToolbarChip(label, null, false) {
                                                scope.launch { LanBridgeClient.sendRemoteInput(bridgeUrl, JSONObject().put("kind", "key").put("key", k)) }
                                            }
                                        }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        ToolbarChip("Chuột phải", null, false) {
                                            scope.launch { LanBridgeClient.sendRemoteInput(bridgeUrl, JSONObject().put("kind", "right_click")) }
                                        }
                                        ToolbarChip("Cuộn lên", Icons.Outlined.KeyboardArrowUp, false) {
                                            scope.launch { LanBridgeClient.sendRemoteInput(bridgeUrl, JSONObject().put("kind", "scroll").put("delta", 280)) }
                                        }
                                        ToolbarChip("Cuộn xuống", Icons.Outlined.KeyboardArrowDown, false) {
                                            scope.launch { LanBridgeClient.sendRemoteInput(bridgeUrl, JSONObject().put("kind", "scroll").put("delta", -280)) }
                                        }
                                    }
                                }
                            }
                        }

                        "chat" -> {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = ProCard,
                                border = BorderStroke(1.dp, ProBorder),
                                shadowElevation = 4.dp
                            ) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("CHAT TRỰC TIẾP VỚI PC", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = ProMuted)
                                    LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(min = 80.dp, max = 160.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        if (chatMsgs.isEmpty()) {
                                            item { Text("Chưa có tin nhắn trong phiên này.", fontSize = 12.5.sp, color = ProMuted) }
                                        } else {
                                            items(chatMsgs.takeLast(20), key = { it.id }) { m ->
                                                Surface(
                                                    shape = RoundedCornerShape(10.dp),
                                                    color = ProBg,
                                                    border = BorderStroke(1.dp, ProBorder)
                                                ) {
                                                    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp)) {
                                                        Text(m.senderName, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = ProEmerald)
                                                        Text(m.text, fontSize = 13.sp, color = ProInk)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        OutlinedTextField(
                                            value = chatDraft,
                                            onValueChange = { chatDraft = it },
                                            modifier = Modifier.weight(1f),
                                            singleLine = true,
                                            shape = RoundedCornerShape(10.dp),
                                            placeholder = { Text("Nhắn tin với PC...", fontSize = 13.sp, color = ProMuted) },
                                            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = ProEmerald, unfocusedBorderColor = ProBorder)
                                        )
                                        Button(
                                            onClick = {
                                                val t = chatDraft.trim()
                                                if (t.isNotEmpty()) {
                                                    chatDraft = ""
                                                    scope.launch { chatMsgs = LanBridgeClient.sendRemoteChat(bridgeUrl, t) }
                                                }
                                            },
                                            modifier = Modifier.height(48.dp),
                                            shape = RoundedCornerShape(10.dp),
                                            colors = ButtonDefaults.buttonColors(containerColor = ProEmerald, contentColor = Color.White)
                                        ) { Text("Gửi", fontWeight = FontWeight.SemiBold) }
                                    }
                                }
                            }
                        }

                        "power" -> {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = ProCard,
                                border = BorderStroke(1.dp, ProBorder),
                                shadowElevation = 4.dp
                            ) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("NGUỒN, ÂM THANH & WAKE-ON-LAN", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = ProMuted)
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        item {
                                            ToolbarChip("Khóa PC", Icons.Outlined.Lock, false, danger = true) {
                                                scope.launch {
                                                    val (_, msg) = LanBridgeClient.sendRemotePower(bridgeUrl, "lock")
                                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        }
                                        item {
                                            ToolbarChip("Ngủ", Icons.Outlined.Bedtime, false) {
                                                scope.launch {
                                                    val (_, msg) = LanBridgeClient.sendRemotePower(bridgeUrl, "sleep")
                                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        }
                                        item {
                                            ToolbarChip("Tắt màn hình", Icons.Outlined.Monitor, false) {
                                                scope.launch {
                                                    val (_, msg) = LanBridgeClient.sendRemotePower(bridgeUrl, "monitor_off")
                                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        }
                                        item {
                                            ToolbarChip("Khởi động lại", Icons.Outlined.RestartAlt, false, danger = true) {
                                                scope.launch {
                                                    val (_, msg) = LanBridgeClient.sendRemotePower(bridgeUrl, "restart")
                                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        }
                                        item {
                                            ToolbarChip("Tắt máy", Icons.Outlined.PowerOff, false, danger = true) {
                                                scope.launch {
                                                    val (_, msg) = LanBridgeClient.sendRemotePower(bridgeUrl, "shutdown")
                                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        }
                                        if (pcMac.isNotBlank()) {
                                            item {
                                                ToolbarChip("Bật WOL", Icons.Outlined.PowerSettingsNew, true) {
                                                    scope.launch {
                                                        val (_, msg) = LanBridgeClient.sendWakeOnLan(pcMac)
                                                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Bottom Primary Action Bar (White Card, Deep Pro Emerald active accent)
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = ProCard.copy(alpha = 0.96f),
                        border = BorderStroke(1.dp, ProBorder),
                        shadowElevation = 4.dp
                    ) {
                        LazyRow(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 7.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            item {
                                ToolbarChip("Nét/Mờ", Icons.Outlined.HighQuality, activeDrawer == "quality") {
                                    activeDrawer = if (activeDrawer == "quality") "none" else "quality"
                                }
                            }
                            item {
                                ToolbarChip("Bàn phím", Icons.Outlined.Keyboard, activeDrawer == "keys") {
                                    activeDrawer = if (activeDrawer == "keys") "none" else "keys"
                                }
                            }
                            item {
                                ToolbarChip("Gửi tệp", Icons.Outlined.UploadFile, false) {
                                    onPickFilesToSend()
                                }
                            }
                            item {
                                ToolbarChip("Chat", Icons.Outlined.Chat, activeDrawer == "chat") {
                                    activeDrawer = if (activeDrawer == "chat") "none" else "chat"
                                }
                            }
                            item {
                                ToolbarChip("Nguồn", Icons.Outlined.PowerSettingsNew, activeDrawer == "power") {
                                    activeDrawer = if (activeDrawer == "power") "none" else "power"
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolbarChip(
    label: String,
    icon: ImageVector?,
    active: Boolean,
    danger: Boolean = false,
    onClick: () -> Unit
) {
    val bg = if (active) ProEmerald else ProCard
    val fg = when {
        active -> Color.White
        danger -> ProDanger
        else -> ProInk
    }
    val border = if (active) ProEmerald else ProBorder
    Surface(
        modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick),
        shape = RoundedCornerShape(10.dp),
        color = bg,
        border = BorderStroke(1.dp, border)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(16.dp))
            }
            Text(label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = fg, maxLines = 1)
        }
    }
}
