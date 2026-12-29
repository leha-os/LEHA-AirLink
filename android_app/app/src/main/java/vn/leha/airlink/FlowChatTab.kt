package vn.leha.airlink

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val FlowBg = Color(0xFFF2F5F4)
private val FlowCard = Color(0xFFFFFFFF)
private val FlowBorder = Color(0xFFDFE7E5)
private val FlowInk = Color(0xFF0F172A)
private val FlowMuted = Color(0xFF475569)
private val FlowEmerald = Color(0xFF0F766E)
private val FlowMint = Color(0xFFE6F4F1)
private val FlowDanger = Color(0xFFBE123C)

private fun fmtFlowTime(tsSec: Double): String {
    return try {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date((tsSec * 1000.0).toLong()))
    } catch (_: Exception) {
        ""
    }
}

private fun fmtFlowBytes(bytes: Long): String {
    var v = bytes.coerceAtLeast(0L).toDouble()
    val units = arrayOf("B", "KB", "MB", "GB")
    var idx = 0
    while (v >= 1024.0 && idx < units.lastIndex) {
        v /= 1024.0
        idx += 1
    }
    return if (idx == 0) "${v.toInt()} B" else String.format(Locale.US, "%.1f %s", v, units[idx])
}

@Composable
fun FlowChatTab(
    bridgeUrl: String,
    pcName: String,
    isConnected: Boolean,
    meshDevices: List<MeshDeviceItem>,
    onRequestConnect: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val myDeviceId = remember { LanBridgeClient.getLocalDeviceId(context) }

    var messages by remember { mutableStateOf(LocalFlowStore.listMessages(context)) }
    var draft by remember { mutableStateOf("") }
    var uploading by remember { mutableStateOf(false) }
    var showAddIphoneDialog by remember { mutableStateOf(false) }
    var scanningPeers by remember { mutableStateOf(false) }
    val thumbCache = remember { mutableStateMapOf<String, Bitmap>() }

    val directPeers = meshDevices.filter { it.deviceType != "pc" }
    val onlineDirectPeers = directPeers.filter { it.online && it.ip.isNotBlank() }
    val onlineAndroidPeers = onlineDirectPeers.filter { it.deviceType != "iphone" && it.agentPort > 0 }
    val usingPcHub = isConnected && bridgeUrl.isNotBlank()
    val hasAnyPeer = usingPcHub || onlineDirectPeers.isNotEmpty()
    val hasPairedPc = bridgeUrl.isNotBlank()

    fun resolveFlowFileUrl(msgId: String, inline: Boolean): String {
        return if (usingPcHub) {
            LanBridgeClient.buildFlowFileUrl(bridgeUrl, msgId, inline = inline)
        } else {
            LanBridgeClient.buildLocalFlowFileUrl(msgId)
        }
    }

    LaunchedEffect(onlineAndroidPeers.map { it.deviceId }.joinToString(",")) {
        for (peer in onlineAndroidPeers) {
            LanBridgeClient.syncFlowFromAndroidPeer(context, peer)
        }
        if (!usingPcHub) {
            messages = LocalFlowStore.listMessages(context)
        }
    }

    LaunchedEffect(bridgeUrl, usingPcHub) {
        while (isActive) {
            val latest = if (usingPcHub) {
                LanBridgeClient.fetchFlowMessages(bridgeUrl)
            } else {
                LocalFlowStore.listMessages(context)
            }
            if (latest.size != messages.size || latest.lastOrNull()?.id != messages.lastOrNull()?.id) {
                val grew = latest.size > messages.size
                messages = latest
                if (grew && latest.isNotEmpty()) {
                    listState.animateScrollToItem(latest.lastIndex)
                }
            }
            delay(1000)
        }
    }

    LaunchedEffect(messages, usingPcHub) {
        for (m in messages) {
            if (m.hasFile && m.kind == "image" && m.id !in thumbCache) {
                val url = resolveFlowFileUrl(m.id, inline = true)
                val bmp = LanBridgeClient.fetchImageThumbnail(url)
                if (bmp != null) thumbCache[m.id] = bmp
            }
        }
    }

    val attachPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val cap = draft.trim()
        draft = ""
        scope.launch {
            uploading = true
            val myName = LanBridgeClient.getLocalDeviceName(context)
            val myType = LanBridgeClient.getLocalDeviceType(context)
            for ((idx, uri) in uris.withIndex()) {
                val fName = LanBridgeClient.resolveDisplayName(context, uri)
                val fSize = LanBridgeClient.resolveFileSize(context, uri)
                val saved = context.contentResolver.openInputStream(uri)?.use { inp ->
                    LocalFlowStore.appendStreamFile(
                        context = context,
                        fileName = fName,
                        input = inp,
                        contentLength = fSize,
                        senderId = myDeviceId,
                        senderName = myName,
                        senderType = myType,
                        caption = if (idx == 0) cap else ""
                    )
                }
                if (saved != null) {
                    val att = LocalFlowStore.getAttachmentFile(context, saved.id)
                    if (att != null) {
                        for (peer in onlineAndroidPeers) {
                            LanBridgeClient.pushFlowFileToAndroidPeer(peer, saved, att.first)
                        }
                    }
                }
                if (usingPcHub) {
                    LanBridgeClient.uploadFlowFile(context, bridgeUrl, uri, if (idx == 0) cap else "")
                }
            }
            messages = if (usingPcHub) LanBridgeClient.fetchFlowMessages(bridgeUrl) else LocalFlowStore.listMessages(context)
            uploading = false
            if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(FlowBg)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = FlowCard,
            border = BorderStroke(1.dp, FlowBorder)
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "FLOW MESH",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.7.sp,
                            color = Color(0xFF64748B)
                        )
                        Text(
                            text = when {
                                usingPcHub && onlineDirectPeers.isNotEmpty() -> "PC + ${onlineDirectPeers.size} thiết bị"
                                usingPcHub -> "Đang nối PC"
                                onlineDirectPeers.isNotEmpty() -> "${onlineDirectPeers.size} máy P2P trực tiếp"
                                else -> "Sẵn sàng (Local + P2P)"
                            },
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (hasAnyPeer) FlowEmerald else FlowMuted
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    if (!scanningPeers) {
                                        scanningPeers = true
                                        scope.launch {
                                            val found = LanBridgeClient.scanLanForAndroidPeers(context)
                                            scanningPeers = false
                                            Toast.makeText(
                                                context,
                                                if (found.isNotEmpty()) "Đã nối ${found.size} thiết bị cùng Wi-Fi" else "Không thấy thêm thiết bị nào trên Wi-Fi",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                    }
                                },
                            shape = RoundedCornerShape(8.dp),
                            color = FlowBg,
                            border = BorderStroke(1.dp, FlowBorder)
                        ) {
                            Text(
                                if (scanningPeers) "Đang quét..." else "Quét nhanh",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = FlowEmerald,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { showAddIphoneDialog = true },
                            shape = RoundedCornerShape(8.dp),
                            color = FlowMint,
                            border = BorderStroke(1.dp, FlowEmerald)
                        ) {
                            Text(
                                "+ iPhone / Web",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = FlowEmerald,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(directPeers.filter { it.online }, key = { "on_${it.deviceId}" }) { dev ->
                        FlowDeviceBadge(
                            name = dev.name,
                            online = true,
                            icon = if (dev.deviceType == "tablet") Icons.Outlined.TabletAndroid else Icons.Outlined.Smartphone
                        )
                    }
                    if (isConnected) {
                        item {
                            FlowDeviceBadge(name = pcName, online = true, icon = Icons.Outlined.Laptop)
                        }
                    }
                    item {
                        FlowDeviceBadge(name = "Máy này", online = true, icon = Icons.Outlined.Smartphone)
                    }
                    items(directPeers.filter { !it.online }, key = { "off_${it.deviceId}" }) { dev ->
                        FlowDeviceBadge(
                            name = dev.name,
                            online = false,
                            icon = if (dev.deviceType == "tablet") Icons.Outlined.TabletAndroid else Icons.Outlined.Smartphone
                        )
                    }
                    if (!isConnected && hasPairedPc) {
                        item {
                            FlowDeviceBadge(name = pcName, online = false, icon = Icons.Outlined.Laptop)
                        }
                    }
                }
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (messages.isEmpty()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = FlowCard,
                    border = BorderStroke(1.dp, FlowBorder)
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            "Flow Chat Đa Thiết Bị (Android · iPhone · PC)",
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = FlowInk
                        )
                        Text(
                            "Nhắn tin, dán link hoặc gửi ảnh/tệp gốc ngay bên dưới — không cần chờ bật Laptop. Bấm '+ iPhone / Web' ở góc trên để thêm iPhone vào phòng chat ngay.",
                            fontSize = 12.5.sp,
                            color = FlowMuted,
                            lineHeight = 18.sp
                        )
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(vertical = 4.dp)
                ) {
                    items(messages, key = { it.id }) { m ->
                        val isMine = m.senderId == myDeviceId
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = if (isMine) Arrangement.End else Arrangement.Start
                        ) {
                            Surface(
                                modifier = Modifier.widthIn(max = 310.dp),
                                shape = RoundedCornerShape(
                                    topStart = 16.dp,
                                    topEnd = 16.dp,
                                    bottomStart = if (isMine) 16.dp else 4.dp,
                                    bottomEnd = if (isMine) 4.dp else 16.dp
                                ),
                                color = if (isMine) FlowEmerald else FlowCard,
                                border = if (isMine) null else BorderStroke(1.dp, FlowBorder)
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = if (isMine) "Bạn" else m.senderName,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (isMine) Color(0xFFC8EDE8) else FlowEmerald,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = fmtFlowTime(m.timestamp),
                                            fontSize = 10.5.sp,
                                            color = if (isMine) Color(0xFFC8EDE8) else FlowMuted
                                        )
                                    }

                                    if (m.hasFile) {
                                        if (m.kind == "image") {
                                            val bmp = thumbCache[m.id]
                                            if (bmp != null) {
                                                Image(
                                                    bitmap = bmp.asImageBitmap(),
                                                    contentDescription = m.fileName,
                                                    contentScale = ContentScale.Crop,
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .heightIn(min = 120.dp, max = 220.dp)
                                                        .clip(RoundedCornerShape(10.dp))
                                                        .clickable {
                                                            scope.launch {
                                                                val dl = resolveFlowFileUrl(m.id, inline = false)
                                                                val r = LanBridgeClient.downloadAndSaveToGallery(context, dl, m.fileName) {}
                                                                Toast.makeText(
                                                                    context,
                                                                    if (r.isSuccess) "Đã lưu ảnh vào Bộ sưu tập" else "Lỗi lưu ảnh",
                                                                    Toast.LENGTH_SHORT
                                                                ).show()
                                                            }
                                                        }
                                                )
                                            }
                                        }
                                        Surface(
                                            shape = RoundedCornerShape(10.dp),
                                            color = if (isMine) Color(0xFF0B5F58) else FlowBg,
                                            border = BorderStroke(1.dp, if (isMine) Color(0xFF1A847A) else FlowBorder)
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                Icon(
                                                    if (m.kind == "video") Icons.Outlined.PlayCircle else Icons.Outlined.InsertDriveFile,
                                                    contentDescription = null,
                                                    tint = if (isMine) Color.White else FlowEmerald,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        m.fileName,
                                                        fontSize = 12.5.sp,
                                                        fontWeight = FontWeight.Medium,
                                                        color = if (isMine) Color.White else FlowInk,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                    Text(
                                                        fmtFlowBytes(m.fileSize),
                                                        fontSize = 10.5.sp,
                                                        color = if (isMine) Color(0xFFC8EDE8) else FlowMuted
                                                    )
                                                }
                                                IconButton(
                                                    onClick = {
                                                        scope.launch {
                                                            val dl = resolveFlowFileUrl(m.id, inline = false)
                                                            val r = LanBridgeClient.downloadAndSaveToGallery(context, dl, m.fileName) {}
                                                            Toast.makeText(
                                                                context,
                                                                if (r.isSuccess) "Đã tải về máy" else "Lỗi tải tệp",
                                                                Toast.LENGTH_SHORT
                                                            ).show()
                                                        }
                                                    },
                                                    modifier = Modifier.size(30.dp)
                                                ) {
                                                    Icon(
                                                        Icons.Outlined.Download,
                                                        contentDescription = "Tải xuống",
                                                        tint = if (isMine) Color.White else FlowEmerald,
                                                        modifier = Modifier.size(18.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    if (m.text.isNotBlank()) {
                                        Text(
                                            text = m.text,
                                            fontSize = 13.5.sp,
                                            color = if (isMine) Color.White else FlowInk,
                                            textDecoration = if (m.isUrl) TextDecoration.Underline else TextDecoration.None,
                                            modifier = Modifier.clickable {
                                                if (m.isUrl) {
                                                    try {
                                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(m.text)))
                                                    } catch (_: Exception) {}
                                                } else {
                                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                                    cm.setPrimaryClip(ClipData.newPlainText("Flow", m.text))
                                                    Toast.makeText(context, "Đã sao chép", Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        )
                                    }

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "Xóa",
                                            fontSize = 10.5.sp,
                                            color = if (isMine) Color(0xFFC8EDE8) else FlowDanger,
                                            modifier = Modifier.clickable {
                                                scope.launch {
                                                    LocalFlowStore.deleteMessage(context, m.id)
                                                    for (peer in onlineAndroidPeers) {
                                                        LanBridgeClient.deleteFlowMessageOnAndroidPeer(peer, m.id)
                                                    }
                                                    messages = if (usingPcHub) {
                                                        LanBridgeClient.deleteFlowMessage(bridgeUrl, m.id)
                                                    } else {
                                                        LocalFlowStore.listMessages(context)
                                                    }
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = FlowCard,
            border = BorderStroke(1.dp, FlowBorder)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedIconButton(
                    onClick = { attachPicker.launch(arrayOf("*/*")) },
                    enabled = !uploading,
                    modifier = Modifier.size(44.dp),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, FlowBorder),
                    colors = IconButtonDefaults.outlinedIconButtonColors(containerColor = FlowCard, contentColor = FlowEmerald)
                ) {
                    if (uploading) {
                        CircularProgressIndicator(color = FlowEmerald, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                    } else {
                        Icon(Icons.Outlined.AttachFile, contentDescription = "Đính kèm", modifier = Modifier.size(20.dp))
                    }
                }

                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    placeholder = { Text("Nhắn tin & gửi ảnh giữa các máy...", fontSize = 13.sp, color = FlowMuted) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = FlowEmerald,
                        unfocusedBorderColor = FlowBorder,
                        focusedContainerColor = FlowBg,
                        unfocusedContainerColor = FlowBg
                    )
                )

                Button(
                    onClick = {
                        val txt = draft.trim()
                        if (txt.isNotEmpty()) {
                            draft = ""
                            scope.launch {
                                val saved = LocalFlowStore.appendText(
                                    context = context,
                                    text = txt,
                                    senderId = myDeviceId,
                                    senderName = LanBridgeClient.getLocalDeviceName(context),
                                    senderType = LanBridgeClient.getLocalDeviceType(context)
                                )
                                messages = LocalFlowStore.listMessages(context)
                                if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex)

                                if (saved != null) {
                                    for (peer in onlineAndroidPeers) {
                                        LanBridgeClient.pushFlowTextToAndroidPeer(peer, saved)
                                    }
                                }
                                if (usingPcHub) {
                                    messages = LanBridgeClient.postFlowText(context, bridgeUrl, txt)
                                    if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex)
                                }
                            }
                        }
                    },
                    modifier = Modifier.height(44.dp),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = FlowEmerald, contentColor = Color.White),
                    contentPadding = PaddingValues(horizontal = 14.dp)
                ) {
                    Icon(Icons.Outlined.Send, contentDescription = "Gửi", modifier = Modifier.size(18.dp))
                }
            }
        }
    }

    if (showAddIphoneDialog) {
        val meshUrl = remember { PhoneFileServer.buildPhoneShareUrl("/") }
        Dialog(onDismissRequest = { showAddIphoneDialog = false }) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                color = FlowCard,
                border = BorderStroke(1.dp, FlowBorder),
                shadowElevation = 8.dp
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("Thêm iPhone / Web vào Flow Mesh", fontWeight = FontWeight.Bold, fontSize = 16.5.sp, color = FlowInk)
                    Text(
                        "Mở Camera trên iPhone quét mã QR này (cùng Wi-Fi hoặc phát Hotspot). iPhone sẽ vào thẳng phòng chat Flow & truyền ảnh/tệp với cả 2 máy Android — không cần cài app.",
                        fontSize = 12.5.sp,
                        color = FlowMuted,
                        lineHeight = 18.sp
                    )
                    PeerQrCodeBox(content = meshUrl, sizeDp = 176)
                    if (meshUrl.isNotBlank()) {
                        Text(meshUrl, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = FlowEmerald, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                if (meshUrl.isNotBlank()) {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("LEHA Mesh", meshUrl))
                                    Toast.makeText(context, "Đã copy link Mesh!", Toast.LENGTH_SHORT).show()
                                }
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(11.dp)
                        ) { Text("Copy Link", fontSize = 12.5.sp) }
                        Button(
                            onClick = { showAddIphoneDialog = false },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(11.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = FlowEmerald)
                        ) { Text("Đóng", fontSize = 12.5.sp) }
                    }
                }
            }
        }
    }
}

@Composable
private fun FlowDeviceBadge(
    name: String,
    online: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (online) FlowMint else FlowBg,
        border = BorderStroke(1.dp, if (online) FlowEmerald else FlowBorder)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (online) FlowEmerald else Color(0xFFB8C4C8))
            )
            Icon(icon, contentDescription = null, tint = if (online) FlowEmerald else FlowMuted, modifier = Modifier.size(14.dp))
            Text(name, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = FlowInk, maxLines = 1)
        }
    }
}
