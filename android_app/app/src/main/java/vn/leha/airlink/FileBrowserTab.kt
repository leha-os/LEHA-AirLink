package vn.leha.airlink

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.launch
import java.util.Locale

private val FbBg = Color(0xFFF2F5F4)
private val FbCard = Color(0xFFFFFFFF)
private val FbBorder = Color(0xFFDFE7E5)
private val FbInk = Color(0xFF0F172A)
private val FbMuted = Color(0xFF475569)
private val FbEmerald = Color(0xFF0F766E)
private val FbMint = Color(0xFFE6F4F1)
private val FbAmber = Color(0xFFC88A3B)
private val FbDanger = Color(0xFFBE123C)

private data class FsClipboardOp(
    val targetKey: String,
    val mode: String, // "move" | "copy"
    val srcPath: String,
    val name: String
)

private fun fmtBrowserSize(bytes: Long): String {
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
fun FileBrowserTab(
    bridgeUrl: String,
    pcName: String,
    isConnected: Boolean,
    meshDevices: List<MeshDeviceItem>
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // "__pc__" or peer deviceId (e.g. Samsung Tab S9 / Galaxy Z Fold 7)
    var selectedTargetKey by remember { mutableStateOf("__pc__") }
    var currentPath by remember { mutableStateOf("") }
    var searchQuery by remember { mutableStateOf("") }
    var entries by remember { mutableStateOf<List<PcEntryItem>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf("") }

    var clipboardOp by remember { mutableStateOf<FsClipboardOp?>(null) }
    var actionEntry by remember { mutableStateOf<PcEntryItem?>(null) }
    var renameTarget by remember { mutableStateOf<PcEntryItem?>(null) }
    var renameDraft by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<PcEntryItem?>(null) }
    var showMkdirModal by remember { mutableStateOf(false) }
    var mkdirDraft by remember { mutableStateOf("") }

    val androidPeers = meshDevices.filter { it.deviceType != "pc" }
    val activePeer = androidPeers.firstOrNull { it.deviceId == selectedTargetKey }
    val browsingPc = selectedTargetKey == "__pc__" || activePeer == null

    fun refreshListing(path: String = currentPath, query: String = searchQuery) {
        scope.launch {
            loading = true
            errorMsg = ""
            if (browsingPc) {
                if (bridgeUrl.isBlank()) {
                    entries = emptyList()
                    loading = false
                    return@launch
                }
                val res = LanBridgeClient.fetchPcDirectory(bridgeUrl, path, query)
                if (res.isSuccess) {
                    entries = res.getOrThrow().second
                } else {
                    entries = emptyList()
                    errorMsg = res.exceptionOrNull()?.message ?: "Không thể tải thư mục PC."
                }
            } else {
                val peer = activePeer!!
                if (!peer.online || peer.ip.isBlank()) {
                    entries = emptyList()
                    errorMsg = "${peer.name} đang ngoại tuyến hoặc chưa bật chia sẻ bộ nhớ (cổng 53413)."
                    loading = false
                    return@launch
                }
                val res = LanBridgeClient.fetchAndroidPeerDirectory(peer.ip, peer.agentPort, path, query)
                if (res.isSuccess) {
                    entries = res.getOrThrow()
                } else {
                    entries = emptyList()
                    errorMsg = res.exceptionOrNull()?.message ?: "Không thể kết nối bộ nhớ ${peer.name}."
                }
            }
            loading = false
        }
    }

    // Auto-switch to an online Android peer (e.g. Tab S9 / Z Fold 7) when Laptop is offline
    LaunchedEffect(isConnected, meshDevices) {
        if (!isConnected && selectedTargetKey == "__pc__") {
            val onlinePeer = meshDevices.firstOrNull { it.deviceType != "pc" && it.online && it.ip.isNotBlank() }
            if (onlinePeer != null) {
                selectedTargetKey = onlinePeer.deviceId
            }
        }
    }

    LaunchedEffect(selectedTargetKey, bridgeUrl, isConnected) {
        currentPath = ""
        searchQuery = ""
        refreshListing("", "")
    }

    val uploadHerePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            var okCount = 0
            for (uri in uris) {
                val ok = if (browsingPc) {
                    if (currentPath.isNotBlank()) {
                        LanBridgeClient.uploadUri(context, bridgeUrl, uri, currentPath) {}.isSuccess
                    } else false
                } else {
                    val peer = activePeer!!
                    LanBridgeClient.uploadToAndroidPeerDir(context, peer.ip, peer.agentPort, currentPath, uri).isSuccess
                }
                if (ok) okCount += 1
            }
            Toast.makeText(context, "Đã tải lên $okCount/${uris.size} tệp", Toast.LENGTH_SHORT).show()
            refreshListing()
        }
    }

    val canWriteInCurrentDir = if (browsingPc) currentPath.isNotBlank() else (activePeer?.online == true)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(FbBg)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Multi-Device Target Selector (PC + Z Fold 7 + Tab S9)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                val active = browsingPc
                Surface(
                    modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable { selectedTargetKey = "__pc__" },
                    shape = RoundedCornerShape(10.dp),
                    color = if (active) FbEmerald else FbCard,
                    border = BorderStroke(1.dp, if (active) FbEmerald else FbBorder)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(Icons.Outlined.Laptop, contentDescription = null, tint = if (active) Color.White else FbEmerald, modifier = Modifier.size(16.dp))
                        Text(pcName, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = if (active) Color.White else FbInk)
                    }
                }
            }
            items(androidPeers, key = { it.deviceId }) { peer ->
                val active = selectedTargetKey == peer.deviceId
                Surface(
                    modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable { selectedTargetKey = peer.deviceId },
                    shape = RoundedCornerShape(10.dp),
                    color = if (active) FbEmerald else FbCard,
                    border = BorderStroke(1.dp, if (active) FbEmerald else FbBorder)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            if (peer.deviceType == "tablet") Icons.Outlined.TabletAndroid else Icons.Outlined.Smartphone,
                            contentDescription = null,
                            tint = if (active) Color.White else FbEmerald,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(peer.name, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = if (active) Color.White else FbInk)
                    }
                }
            }
        }

        // Toolbar Card: Up + Search + New Folder + Upload
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            color = FbCard,
            border = BorderStroke(1.dp, FbBorder)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (currentPath.isNotEmpty()) {
                    OutlinedIconButton(
                        onClick = {
                            val norm = currentPath.replace("\\", "/").trimEnd('/')
                            val idx = norm.lastIndexOf('/')
                            val nextPath = if (browsingPc) {
                                if (idx > 2) norm.substring(0, idx) else ""
                            } else {
                                if (idx > 0) norm.substring(0, idx) else ""
                            }
                            currentPath = nextPath
                            searchQuery = ""
                            refreshListing(nextPath, "")
                        },
                        modifier = Modifier.size(40.dp),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, FbBorder),
                        colors = IconButtonDefaults.outlinedIconButtonColors(containerColor = FbCard, contentColor = FbInk)
                    ) {
                        Icon(Icons.Outlined.ArrowBack, contentDescription = "Lên", modifier = Modifier.size(18.dp))
                    }
                }

                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = {
                        searchQuery = it
                        refreshListing(currentPath, it)
                    },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    placeholder = {
                        Text(
                            if (currentPath.isEmpty()) "Tìm trong thư mục gốc..." else "Tìm tệp...",
                            fontSize = 13.sp,
                            color = FbMuted
                        )
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = FbEmerald,
                        unfocusedBorderColor = FbBorder,
                        focusedContainerColor = FbBg,
                        unfocusedContainerColor = FbBg
                    )
                )

                if (canWriteInCurrentDir) {
                    OutlinedIconButton(
                        onClick = {
                            mkdirDraft = ""
                            showMkdirModal = true
                        },
                        modifier = Modifier.size(40.dp),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, FbBorder),
                        colors = IconButtonDefaults.outlinedIconButtonColors(containerColor = FbCard, contentColor = FbEmerald)
                    ) {
                        Icon(Icons.Outlined.CreateNewFolder, contentDescription = "Thư mục mới", modifier = Modifier.size(18.dp))
                    }

                    OutlinedIconButton(
                        onClick = { uploadHerePicker.launch(arrayOf("*/*")) },
                        modifier = Modifier.size(40.dp),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, FbBorder),
                        colors = IconButtonDefaults.outlinedIconButtonColors(containerColor = FbCard, contentColor = FbEmerald)
                    ) {
                        Icon(Icons.Outlined.UploadFile, contentDescription = "Tải lên", modifier = Modifier.size(18.dp))
                    }
                }
            }
        }

        // Sticky Cut/Copy Paste Bar
        clipboardOp?.takeIf { it.targetKey == selectedTargetKey && canWriteInCurrentDir }?.let { op ->
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = FbMint,
                border = BorderStroke(1.dp, FbEmerald)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (op.mode == "move") "Di chuyển (Cắt)" else "Sao chép",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = FbEmerald
                        )
                        Text(op.name, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = FbInk, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(
                            onClick = {
                                scope.launch {
                                    val (ok, msg) = if (browsingPc) {
                                        if (op.mode == "move") LanBridgeClient.movePcEntry(bridgeUrl, op.srcPath, currentPath)
                                        else LanBridgeClient.copyPcEntry(bridgeUrl, op.srcPath, currentPath)
                                    } else {
                                        val peer = activePeer!!
                                        if (op.mode == "move") LanBridgeClient.moveAndroidPeerEntry(peer.ip, peer.agentPort, op.srcPath, currentPath)
                                        else LanBridgeClient.copyAndroidPeerEntry(peer.ip, peer.agentPort, op.srcPath, currentPath)
                                    }
                                    Toast.makeText(context, if (ok) "Đã dán thành công" else msg, Toast.LENGTH_SHORT).show()
                                    if (ok) {
                                        if (op.mode == "move") clipboardOp = null
                                        refreshListing()
                                    }
                                }
                            },
                            modifier = Modifier.height(36.dp),
                            shape = RoundedCornerShape(9.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = FbEmerald, contentColor = Color.White),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp)
                        ) { Text("Dán đây", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }

                        OutlinedButton(
                            onClick = { clipboardOp = null },
                            modifier = Modifier.height(36.dp),
                            shape = RoundedCornerShape(9.dp),
                            border = BorderStroke(1.dp, FbBorder),
                            colors = ButtonDefaults.outlinedButtonColors(containerColor = FbCard, contentColor = FbInk),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                        ) { Text("Hủy", fontSize = 12.sp) }
                    }
                }
            }
        }

        // Directory Entries List
        if (loading) {
            Box(modifier = Modifier.fillMaxWidth().padding(28.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = FbEmerald, strokeWidth = 2.dp, modifier = Modifier.size(26.dp))
            }
        } else if (errorMsg.isNotBlank()) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = FbCard,
                border = BorderStroke(1.dp, FbBorder)
            ) {
                Text(errorMsg, fontSize = 13.sp, color = FbMuted, modifier = Modifier.padding(16.dp))
            }
        } else if (entries.isEmpty()) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = FbCard,
                border = BorderStroke(1.dp, FbBorder)
            ) {
                Text(
                    if (isConnected || !browsingPc) "Thư mục trống." else "Chưa kết nối máy tính.",
                    fontSize = 13.sp,
                    color = FbMuted,
                    modifier = Modifier.padding(16.dp)
                )
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(entries, key = { it.path }) { entry ->
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                if (entry.isDir) {
                                    currentPath = entry.path
                                    searchQuery = ""
                                    refreshListing(entry.path, "")
                                } else {
                                    val viewUrl = if (browsingPc) {
                                        LanBridgeClient.buildPcFileUrl(bridgeUrl, entry.path, inline = true)
                                    } else {
                                        LanBridgeClient.buildAndroidPeerFileUrl(activePeer!!.ip, activePeer.agentPort, entry.path)
                                    }
                                    try {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(viewUrl)))
                                    } catch (_: Exception) {
                                        Toast.makeText(context, "Không tìm thấy ứng dụng mở tệp này.", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                        shape = RoundedCornerShape(12.dp),
                        color = FbCard,
                        border = BorderStroke(1.dp, FbBorder)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                Icon(
                                    imageVector = if (entry.isDir) Icons.Outlined.Folder else Icons.Outlined.Description,
                                    contentDescription = null,
                                    tint = if (entry.isDir) FbAmber else FbEmerald,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        entry.name,
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = FbInk,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        if (entry.isDir) "Thư mục" else fmtBrowserSize(entry.size),
                                        fontSize = 11.5.sp,
                                        color = FbMuted
                                    )
                                }
                            }
                            if (canWriteInCurrentDir || !entry.isDir) {
                                IconButton(
                                    onClick = { actionEntry = entry },
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(Icons.Outlined.MoreVert, contentDescription = "Tùy chọn", tint = FbMuted, modifier = Modifier.size(19.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /* ==================== SYNCHRONIZED FILE ACTION MODALS ==================== */

    // 1. Item Action Sheet Modal
    actionEntry?.let { entry ->
        Dialog(onDismissRequest = { actionEntry = null }) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = FbCard,
                border = BorderStroke(1.dp, FbBorder),
                shadowElevation = 6.dp
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(entry.name, fontSize = 15.5.sp, fontWeight = FontWeight.Bold, color = FbInk, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(if (entry.isDir) "Thư mục" else fmtBrowserSize(entry.size), fontSize = 12.sp, color = FbMuted)
                    Spacer(Modifier.height(4.dp))

                    if (!entry.isDir) {
                        ModalActionRow("Tải về máy này", Icons.Outlined.Download, FbEmerald) {
                            actionEntry = null
                            val dlUrl = if (browsingPc) {
                                LanBridgeClient.buildPcFileUrl(bridgeUrl, entry.path, inline = false)
                            } else {
                                LanBridgeClient.buildAndroidPeerFileUrl(activePeer!!.ip, activePeer.agentPort, entry.path)
                            }
                            scope.launch {
                                val r = LanBridgeClient.downloadAndSaveToGallery(context, dlUrl, entry.name)
                                Toast.makeText(context, if (r.isSuccess) "Đã lưu: ${r.getOrDefault(entry.name)}" else "Lỗi tải tệp", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }

                    if (canWriteInCurrentDir) {
                        ModalActionRow("Đổi tên", Icons.Outlined.Edit, FbInk) {
                            actionEntry = null
                            renameDraft = entry.name
                            renameTarget = entry
                        }
                        ModalActionRow("Di chuyển (Cắt)", Icons.Outlined.ContentCut, FbInk) {
                            actionEntry = null
                            clipboardOp = FsClipboardOp(selectedTargetKey, "move", entry.path, entry.name)
                            Toast.makeText(context, "Mở thư mục đích và bấm Dán đây", Toast.LENGTH_SHORT).show()
                        }
                        ModalActionRow("Sao chép", Icons.Outlined.ContentCopy, FbInk) {
                            actionEntry = null
                            clipboardOp = FsClipboardOp(selectedTargetKey, "copy", entry.path, entry.name)
                            Toast.makeText(context, "Mở thư mục đích và bấm Dán đây", Toast.LENGTH_SHORT).show()
                        }
                        ModalActionRow("Xóa", Icons.Outlined.Delete, FbDanger) {
                            actionEntry = null
                            deleteTarget = entry
                        }
                    }
                }
            }
        }
    }

    // 2. Rename Modal
    renameTarget?.let { entry ->
        Dialog(onDismissRequest = { renameTarget = null }) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = FbCard,
                border = BorderStroke(1.dp, FbBorder),
                shadowElevation = 6.dp
            ) {
                Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Đổi tên", fontSize = 16.5.sp, fontWeight = FontWeight.Bold, color = FbInk)
                    OutlinedTextField(
                        value = renameDraft,
                        onValueChange = { renameDraft = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = FbEmerald, unfocusedBorderColor = FbBorder)
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(
                            onClick = { renameTarget = null },
                            modifier = Modifier.weight(1f).height(46.dp),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, FbBorder)
                        ) { Text("Hủy", color = FbInk) }
                        Button(
                            onClick = {
                                val next = renameDraft.trim()
                                if (next.isEmpty() || next == entry.name) {
                                    renameTarget = null
                                } else {
                                    renameTarget = null
                                    scope.launch {
                                        val (ok, msg) = if (browsingPc) {
                                            LanBridgeClient.renamePcEntry(bridgeUrl, entry.path, next)
                                        } else {
                                            val peer = activePeer
                                            if (peer != null) {
                                                LanBridgeClient.renameAndroidPeerEntry(peer.ip, peer.agentPort, entry.path, next)
                                            } else {
                                                false to "Thiết bị không trực tuyến"
                                            }
                                        }
                                        Toast.makeText(context, if (ok) "Đã đổi tên" else msg, Toast.LENGTH_SHORT).show()
                                        if (ok) refreshListing()
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f).height(46.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = FbEmerald, contentColor = Color.White)
                        ) { Text("Lưu", fontWeight = FontWeight.SemiBold) }
                    }
                }
            }
        }
    }

    // 3. Create New Folder Modal
    if (showMkdirModal) {
        Dialog(onDismissRequest = { showMkdirModal = false }) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = FbCard,
                border = BorderStroke(1.dp, FbBorder),
                shadowElevation = 6.dp
            ) {
                Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Tạo thư mục mới", fontSize = 16.5.sp, fontWeight = FontWeight.Bold, color = FbInk)
                    OutlinedTextField(
                        value = mkdirDraft,
                        onValueChange = { mkdirDraft = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        placeholder = { Text("Nhập tên thư mục...", fontSize = 13.sp, color = FbMuted) },
                        colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = FbEmerald, unfocusedBorderColor = FbBorder)
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(
                            onClick = { showMkdirModal = false },
                            modifier = Modifier.weight(1f).height(46.dp),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, FbBorder)
                        ) { Text("Hủy", color = FbInk) }
                        Button(
                            onClick = {
                                val name = mkdirDraft.trim()
                                showMkdirModal = false
                                if (name.isNotEmpty()) {
                                    scope.launch {
                                        val (ok, msg) = if (browsingPc) {
                                            LanBridgeClient.createPcFolder(bridgeUrl, currentPath, name)
                                        } else {
                                            LanBridgeClient.createAndroidPeerFolder(activePeer!!.ip, activePeer.agentPort, currentPath, name)
                                        }
                                        Toast.makeText(context, if (ok) "Đã tạo thư mục" else msg, Toast.LENGTH_SHORT).show()
                                        if (ok) refreshListing()
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f).height(46.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = FbEmerald, contentColor = Color.White)
                        ) { Text("Tạo", fontWeight = FontWeight.SemiBold) }
                    }
                }
            }
        }
    }

    // 4. Delete Confirmation Modal
    deleteTarget?.let { entry ->
        Dialog(onDismissRequest = { deleteTarget = null }) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = FbCard,
                border = BorderStroke(1.dp, FbBorder),
                shadowElevation = 6.dp
            ) {
                Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Xác nhận xóa", fontSize = 16.5.sp, fontWeight = FontWeight.Bold, color = FbInk)
                    Text(
                        if (browsingPc) "Chuyển \"${entry.name}\" vào Thùng rác máy tính?"
                        else "Xóa \"${entry.name}\" khỏi bộ nhớ thiết bị?",
                        fontSize = 13.5.sp,
                        color = FbMuted
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(
                            onClick = { deleteTarget = null },
                            modifier = Modifier.weight(1f).height(46.dp),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, FbBorder)
                        ) { Text("Hủy", color = FbInk) }
                        OutlinedButton(
                            onClick = {
                                deleteTarget = null
                                scope.launch {
                                    val (ok, msg) = if (browsingPc) {
                                        LanBridgeClient.deletePcEntry(bridgeUrl, entry.path)
                                    } else {
                                        LanBridgeClient.deleteAndroidPeerEntry(activePeer!!.ip, activePeer.agentPort, entry.path)
                                    }
                                    Toast.makeText(context, if (ok) "Đã xóa" else msg, Toast.LENGTH_SHORT).show()
                                    if (ok) refreshListing()
                                }
                            },
                            modifier = Modifier.weight(1f).height(46.dp),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, FbDanger),
                            colors = ButtonDefaults.outlinedButtonColors(containerColor = FbCard, contentColor = FbDanger)
                        ) { Text("Xóa", fontWeight = FontWeight.SemiBold, color = FbDanger) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModalActionRow(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tint: Color,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick),
        shape = RoundedCornerShape(10.dp),
        color = FbBg,
        border = BorderStroke(1.dp, FbBorder)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(19.dp))
            Text(label, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = tint)
        }
    }
}
