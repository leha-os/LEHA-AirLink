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

    var messages by remember { mutableStateOf<List<FlowMessageItem>>(emptyList()) }
    var draft by remember { mutableStateOf("") }
    var uploading by remember { mutableStateOf(false) }
    val thumbCache = remember { mutableStateMapOf<String, Bitmap>() }

    val onlineAndroidPeers = meshDevices.filter { it.deviceType != "pc" && it.online && it.ip.isNotBlank() }
    val usingPcHub = isConnected && bridgeUrl.isNotBlank()
    val hasAnyPeer = usingPcHub || onlineAndroidPeers.isNotEmpty()

    fun resolveFlowFileUrl(msgId: String, inline: Boolean): String {
        return if (usingPcHub) {
            LanBridgeClient.buildFlowFileUrl(bridgeUrl, msgId, inline = inline)
        } else {
            LanBridgeClient.buildLocalFlowFileUrl(msgId)
        }
    }

    // Hybrid sync loop: PC Hub when laptop is online, LocalFlowStore P2P when laptop is offline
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
            delay(1800)
        }
    }

    // Load inline image previews asynchronously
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
        if (!hasAnyPeer) {
            onRequestConnect()
            return@rememberLauncherForActivityResult
        }
        val cap = draft.trim()
        draft = ""
        scope.launch {
            uploading = true
            if (usingPcHub) {
                for ((idx, uri) in uris.withIndex()) {
                    LanBridgeClient.uploadFlowFile(context, bridgeUrl, uri, if (idx == 0) cap else "")
                }
                messages = LanBridgeClient.fetchFlowMessages(bridgeUrl)
            } else {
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
                }
                messages = LocalFlowStore.listMessages(context)
            }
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
        // Connected Multi-Device Flow Roster Bar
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
                    Text(
                        "FLOW ĐA THIẾT BỊ",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.7.sp,
                        color = Color(0xFF64748B)
                    )
                    Text(
                        text = when {
                            usingPcHub -> "3 chiều (Qua PC)"
                            onlineAndroidPeers.isNotEmpty() -> "P2P Trực tiếp (Không cần PC)"
                            else -> "Chờ kết nối"
                        },
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (hasAnyPeer) FlowEmerald else FlowMuted
                    )
                }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        FlowDeviceBadge(name = pcName, online = isConnected, icon = Icons.Outlined.Laptop)
                    }
                    item {
                        FlowDeviceBadge(name = "Máy này", online = true, icon = Icons.Outlined.Smartphone)
                    }
                    items(meshDevices.filter { it.deviceType != "pc" }, key = { it.deviceId }) { dev ->
                        FlowDeviceBadge(
                            name = dev.name,
                            online = dev.online,
                            icon = if (dev.deviceType == "tablet") Icons.Outlined.TabletAndroid else Icons.Outlined.Smartphone
                        )
                    }
                }
            }
        }

        // Chronological Flow Timeline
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
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text("Dòng thời gian Flow chung", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = FlowInk)
                        Text(
                            when {
                                usingPcHub -> "Gửi tin nhắn, liên kết, ảnh hoặc tệp — đồng bộ trực tiếp giữa Laptop, điện thoại và máy tính bảng."
                                onlineAndroidPeers.isNotEmpty() -> "Đang liên kết P2P trực tiếp với ${onlineAndroidPeers.joinToString(", ") { it.name }} (không cần laptop)."
                                else -> "Mở LEHA AirLink trên thiết bị kia cùng WiFi hoặc quét mã QR trong mục Thiết bị để kết nối trực tiếp."
                            },
                            fontSize = 12.5.sp,
                            color = FlowMuted
                        )
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(messages, key = { it.id }) { m ->
                        val mine = m.senderId == myDeviceId
                        val bubbleBg = if (mine) FlowEmerald else FlowCard
                        val bubbleFg = if (mine) Color.White else FlowInk
                        val bubbleSub = if (mine) Color(0xFFD9F2EE) else FlowMuted
                        val bubbleBorder = if (mine) FlowEmerald else FlowBorder

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start
                        ) {
                            Surface(
                                modifier = Modifier.widthIn(max = 310.dp),
                                shape = RoundedCornerShape(14.dp),
                                color = bubbleBg,
                                border = BorderStroke(1.dp, bubbleBorder)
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
                                            text = if (mine) "Bạn" else m.senderName,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = bubbleSub,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(fmtFlowTime(m.timestamp), fontSize = 10.5.sp, color = bubbleSub)
                                    }

                                    if (m.text.isNotBlank()) {
                                        Text(
                                            text = m.text,
                                            fontSize = 13.5.sp,
                                            color = bubbleFg,
                                            textDecoration = if (m.isUrl) TextDecoration.Underline else TextDecoration.None,
                                            modifier = if (m.isUrl) {
                                                Modifier.clickable {
                                                    try {
                                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(m.text)))
                                                    } catch (_: Exception) {
                                                    }
                                                }
                                            } else Modifier
                                        )
                                    }

                                    if (m.hasFile) {
                                        val bmp = thumbCache[m.id]
                                        if (m.kind == "image" && bmp != null) {
                                            Image(
                                                bitmap = bmp.asImageBitmap(),
                                                contentDescription = m.fileName,
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .heightIn(min = 120.dp, max = 210.dp)
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .clickable {
                                                        val viewUrl = resolveFlowFileUrl(m.id, inline = true)
                                                        try {
                                                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(viewUrl)))
                                                        } catch (_: Exception) {
                                                        }
                                                    }
                                            )
                                        }

                                        Surface(
                                            shape = RoundedCornerShape(10.dp),
                                            color = FlowCard,
                                            border = BorderStroke(1.dp, FlowBorder)
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.SpaceBetween
                                            ) {
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        m.fileName,
                                                        fontSize = 12.5.sp,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = FlowInk,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                    Text(fmtFlowBytes(m.fileSize), fontSize = 11.sp, color = FlowMuted)
                                                }
                                                IconButton(
                                                    onClick = {
                                                        val dlUrl = resolveFlowFileUrl(m.id, inline = false)
                                                        scope.launch {
                                                            val r = LanBridgeClient.downloadAndSaveToGallery(context, dlUrl, m.fileName)
                                                            Toast.makeText(
                                                                context,
                                                                if (r.isSuccess) "Đã lưu: ${r.getOrDefault(m.fileName)}" else "Lỗi tải tệp",
                                                                Toast.LENGTH_SHORT
                                                            ).show()
                                                        }
                                                    },
                                                    modifier = Modifier.size(34.dp)
                                                ) {
                                                    Icon(Icons.Outlined.Download, contentDescription = "Lưu", tint = FlowEmerald, modifier = Modifier.size(18.dp))
                                                }
                                            }
                                        }
                                    }

                                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        if (m.text.isNotBlank()) {
                                            Text(
                                                "Sao chép",
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = bubbleSub,
                                                modifier = Modifier.clickable {
                                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                                    cm.setPrimaryClip(ClipData.newPlainText("LEHA Flow", m.text))
                                                    Toast.makeText(context, "Đã sao chép", Toast.LENGTH_SHORT).show()
                                                }
                                            )
                                        }
                                        Text(
                                            "Xóa",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (mine) Color(0xFFFDE68A) else FlowDanger,
                                            modifier = Modifier.clickable {
                                                scope.launch {
                                                    if (usingPcHub) {
                                                        messages = LanBridgeClient.deleteFlowMessage(bridgeUrl, m.id)
                                                    } else {
                                                        LocalFlowStore.deleteMessage(context, m.id)
                                                        for (peer in onlineAndroidPeers) {
                                                            LanBridgeClient.deleteFlowMessageOnAndroidPeer(peer, m.id)
                                                        }
                                                        messages = LocalFlowStore.listMessages(context)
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

        // Bottom Composer Bar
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
                    placeholder = { Text("Nhắn tin chung các thiết bị...", fontSize = 13.sp, color = FlowMuted) },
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
                            if (!hasAnyPeer) {
                                onRequestConnect()
                            } else {
                                draft = ""
                                scope.launch {
                                    if (usingPcHub) {
                                        messages = LanBridgeClient.postFlowText(context, bridgeUrl, txt)
                                    } else {
                                        val saved = LocalFlowStore.appendText(
                                            context = context,
                                            text = txt,
                                            senderId = myDeviceId,
                                            senderName = LanBridgeClient.getLocalDeviceName(context),
                                            senderType = LanBridgeClient.getLocalDeviceType(context)
                                        )
                                        if (saved != null) {
                                            for (peer in onlineAndroidPeers) {
                                                LanBridgeClient.pushFlowTextToAndroidPeer(peer, saved)
                                            }
                                        }
                                        messages = LocalFlowStore.listMessages(context)
                                    }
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
