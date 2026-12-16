package vn.leha.airlink

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.launch

data class UploadProgressItem(
    val name: String,
    val progress: Int,
    val done: Boolean,
    val error: String? = null
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val dark = isSystemInDarkTheme()
            val scheme = if (dark) {
                darkColorScheme(
                    primary = Color(0xFF14B8A6),
                    secondary = Color(0xFF38BDF8),
                    background = Color(0xFF090D14),
                    surface = Color(0xFF111827),
                    surfaceVariant = Color(0xFF1E293B)
                )
            } else {
                lightColorScheme(
                    primary = Color(0xFF0D9488),
                    secondary = Color(0xFF0284C7),
                    background = Color(0xFFF4F7FA),
                    surface = Color(0xFFFFFFFF),
                    surfaceVariant = Color(0xFFF1F5F9)
                )
            }
            MaterialTheme(colorScheme = scheme) {
                LehaAirLinkScreen()
            }
        }
    }
}

@Composable
fun LehaAirLinkScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var selectedTab by remember { mutableIntStateOf(0) }
    var bridgeUrl by remember { mutableStateOf(LanBridgeClient.getSavedBridgeUrl(context)) }
    var connectedPcName by remember { mutableStateOf("Chưa kết nối PC") }
    var isConnected by remember { mutableStateOf(false) }

    var uploads by remember { mutableStateOf<List<UploadProgressItem>>(emptyList()) }
    var stagedFiles by remember { mutableStateOf<List<StagedFileItem>>(emptyList()) }
    var pcPath by remember { mutableStateOf("") }
    var pcEntries by remember { mutableStateOf<List<PcEntryItem>>(emptyList()) }
    var pcSearch by remember { mutableStateOf("") }
    var clipItems by remember { mutableStateOf<List<ClipboardEntryItem>>(emptyList()) }
    var clipDraft by remember { mutableStateOf("") }
    var phoneServerOn by remember { mutableStateOf(PhoneFileServer.isRunning()) }
    var remoteFeedback by remember { mutableStateOf("") }

    fun refreshConnection(url: String) {
        if (url.isBlank()) return
        scope.launch {
            val res = LanBridgeClient.fetchStagedFiles(url)
            if (res.isSuccess) {
                val (pcName, files) = res.getOrThrow()
                connectedPcName = pcName
                stagedFiles = files
                isConnected = true
            } else {
                isConnected = false
            }
        }
    }

    LaunchedEffect(bridgeUrl) {
        if (bridgeUrl.isNotBlank()) refreshConnection(bridgeUrl)
    }

    fun startQrScan() {
        val options = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .enableAutoZoom()
            .build()
        val scanner = GmsBarcodeScanning.getClient(context, options)
        scanner.startScan()
            .addOnSuccessListener { barcode ->
                val raw = barcode.rawValue ?: return@addOnSuccessListener
                bridgeUrl = raw
                LanBridgeClient.saveBridgeUrl(context, raw)
                refreshConnection(raw)
                Toast.makeText(context, "Đã quét mã QR thành công!", Toast.LENGTH_SHORT).show()
            }
            .addOnFailureListener {
                Toast.makeText(context, "Không mở được máy quét QR, hãy dán link trực tiếp.", Toast.LENGTH_SHORT).show()
            }
    }

    fun uploadUris(uris: List<Uri>, targetPcDir: String? = null) {
        if (bridgeUrl.isBlank()) {
            Toast.makeText(context, "Hãy quét mã QR hoặc dán link PC trước.", Toast.LENGTH_LONG).show()
            return
        }
        scope.launch {
            for (uri in uris) {
                val name = LanBridgeClient.resolveDisplayName(context, uri)
                uploads = listOf(UploadProgressItem(name, 0, false)) + uploads
                val res = LanBridgeClient.uploadUri(context, bridgeUrl, uri, targetPcDir) { pct ->
                    uploads = uploads.map { if (it.name == name && !it.done) it.copy(progress = pct) else it }
                }
                uploads = uploads.map {
                    if (it.name == name && !it.done) {
                        it.copy(progress = 100, done = true, error = res.exceptionOrNull()?.message)
                    } else it
                }
            }
            if (targetPcDir != null) {
                LanBridgeClient.fetchPcDirectory(bridgeUrl, targetPcDir, pcSearch).onSuccess { pcEntries = it.second }
            }
        }
    }

    val mediaPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) uploadUris(uris, null)
    }
    val folderUploadPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty() && pcPath.isNotBlank()) uploadUris(uris, pcPath)
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0; refreshConnection(bridgeUrl) },
                    icon = { Icon(Icons.Rounded.SwapVert, contentDescription = null) },
                    label = { Text("Truyền tệp") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = {
                        selectedTab = 1
                        scope.launch {
                            LanBridgeClient.fetchPcDirectory(bridgeUrl, pcPath, pcSearch).onSuccess { pcEntries = it.second }
                        }
                    },
                    icon = { Icon(Icons.Rounded.FolderOpen, contentDescription = null) },
                    label = { Text("Duyệt PC") }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = {
                        selectedTab = 2
                        scope.launch { clipItems = LanBridgeClient.fetchClipboard(bridgeUrl) }
                    },
                    icon = { Icon(Icons.Rounded.ContentPaste, contentDescription = null) },
                    label = { Text("Tiện ích") }
                )
                NavigationBarItem(
                    selected = selectedTab == 3,
                    onClick = { selectedTab = 3 },
                    icon = { Icon(Icons.Rounded.Smartphone, contentDescription = null) },
                    label = { Text("Chia sẻ ĐT") }
                )
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(innerPadding)
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            // Pro Gradient Brand Header Card
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(
                        Brush.linearGradient(
                            colors = listOf(Color(0xFF0F172A), Color(0xFF0F3D4C), Color(0xFF0D9488))
                        )
                    )
                    .padding(16.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "LEHA AirLink Pro",
                            color = Color.White,
                            fontSize = 19.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(4.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(if (isConnected) Color(0xFF34D399) else Color(0xFFFBBF24))
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (isConnected) "Đã kết nối: $connectedPcName" else "Quét mã QR trên PC để kết nối",
                                color = Color(0xFFCCFBF1),
                                fontSize = 12.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    FilledTonalButton(
                        onClick = { startQrScan() },
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Quét QR", fontWeight = FontWeight.Bold)
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // Compact Pairing URL Input Bar
            OutlinedTextField(
                value = bridgeUrl,
                onValueChange = {
                    bridgeUrl = it
                    LanBridgeClient.saveBridgeUrl(context, it)
                },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                placeholder = { Text("http://192.168.x.x:53412/?t=... hoặc link HTTPS") },
                trailingIcon = {
                    IconButton(onClick = { refreshConnection(bridgeUrl) }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Connect")
                    }
                }
            )

            Spacer(Modifier.height(12.dp))

            when (selectedTab) {
                0 -> {
                    // TAB 1: TRANSFER
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = { mediaPicker.launch(arrayOf("image/*", "video/*")) },
                            modifier = Modifier.weight(1f).height(50.dp),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Rounded.PhotoLibrary, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Ảnh / Video", fontWeight = FontWeight.Bold)
                        }
                        FilledTonalButton(
                            onClick = { mediaPicker.launch(arrayOf("*/*")) },
                            modifier = Modifier.weight(1f).height(50.dp),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Rounded.UploadFile, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Tệp bất kỳ", fontWeight = FontWeight.Bold)
                        }
                    }

                    Spacer(Modifier.height(12.dp))

                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (uploads.isNotEmpty()) {
                            item {
                                Text("Đang gửi lên PC", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary)
                            }
                            items(uploads) { u ->
                                ElevatedCard(shape = RoundedCornerShape(14.dp)) {
                                    Column(Modifier.padding(12.dp)) {
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                            Text(u.name, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                                            Text(if (u.error != null) "Lỗi" else if (u.done) "Hoàn tất" else "${u.progress}%", fontSize = 12.sp)
                                        }
                                        Spacer(Modifier.height(6.dp))
                                        LinearProgressIndicator(progress = { u.progress / 100f }, modifier = Modifier.fillMaxWidth())
                                    }
                                }
                            }
                        }

                        item {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("Tệp để sẵn trên PC (${stagedFiles.size})", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                TextButton(onClick = { refreshConnection(bridgeUrl) }) { Text("Làm mới") }
                            }
                        }

                        items(stagedFiles) { f ->
                            ElevatedCard(shape = RoundedCornerShape(14.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(f.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text("${f.size / 1024} KB", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Button(
                                        onClick = {
                                            scope.launch {
                                                val dlUrl = LanBridgeClient.buildDownloadUrl(bridgeUrl, f.id)
                                                val r = LanBridgeClient.downloadToDownloads(context, dlUrl, f.name)
                                                Toast.makeText(
                                                    context,
                                                    if (r.isSuccess) "Đã lưu vào Downloads/LEHA_AirLink/${f.name}" else "Lỗi tải tệp",
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            }
                                        },
                                        shape = RoundedCornerShape(10.dp)
                                    ) {
                                        Text("Tải về")
                                    }
                                }
                            }
                        }
                    }
                }

                1 -> {
                    // TAB 2: BROWSE PC FOLDERS
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (pcPath.isNotEmpty()) {
                            FilledTonalIconButton(onClick = {
                                val norm = pcPath.replace("\\", "/").trimEnd('/')
                                val idx = norm.lastIndexOf('/')
                                val parent = if (idx > 2) norm.substring(0, idx) else ""
                                pcPath = parent
                                scope.launch {
                                    LanBridgeClient.fetchPcDirectory(bridgeUrl, pcPath, pcSearch).onSuccess { pcEntries = it.second }
                                }
                            }) {
                                Icon(Icons.Rounded.ArrowBack, contentDescription = "Up")
                            }
                        }
                        OutlinedTextField(
                            value = pcSearch,
                            onValueChange = {
                                pcSearch = it
                                scope.launch {
                                    LanBridgeClient.fetchPcDirectory(bridgeUrl, pcPath, pcSearch).onSuccess { res -> pcEntries = res.second }
                                }
                            },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            placeholder = { Text(if (pcPath.isEmpty()) "Chọn ổ đĩa PC..." else "Tìm trong thư mục...") }
                        )
                        if (pcPath.isNotEmpty()) {
                            FilledTonalIconButton(onClick = { folderUploadPicker.launch(arrayOf("*/*")) }) {
                                Icon(Icons.Rounded.Upload, contentDescription = "Upload here")
                            }
                        }
                    }

                    Spacer(Modifier.height(8.dp))

                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(pcEntries) { entry ->
                            ElevatedCard(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    if (entry.isDir) {
                                        pcPath = entry.path
                                        pcSearch = ""
                                        scope.launch {
                                            LanBridgeClient.fetchPcDirectory(bridgeUrl, pcPath, "").onSuccess { pcEntries = it.second }
                                        }
                                    } else {
                                        val viewUrl = LanBridgeClient.buildPcFileUrl(bridgeUrl, entry.path, inline = true)
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(viewUrl)))
                                    }
                                },
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                        Icon(
                                            if (entry.isDir) Icons.Rounded.Folder else Icons.Rounded.InsertDriveFile,
                                            contentDescription = null,
                                            tint = if (entry.isDir) Color(0xFFD97706) else MaterialTheme.colorScheme.primary
                                        )
                                        Spacer(Modifier.width(10.dp))
                                        Column {
                                            Text(entry.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(if (entry.isDir) "Thư mục" else "${entry.size / 1024} KB", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                    if (!entry.isDir) {
                                        IconButton(onClick = {
                                            scope.launch {
                                                val dl = LanBridgeClient.buildPcFileUrl(bridgeUrl, entry.path, inline = false)
                                                val r = LanBridgeClient.downloadToDownloads(context, dl, entry.name)
                                                Toast.makeText(context, if (r.isSuccess) "Đã tải ${entry.name}" else "Lỗi tải", Toast.LENGTH_SHORT).show()
                                            }
                                        }) {
                                            Icon(Icons.Rounded.Download, contentDescription = "Download")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                2 -> {
                    // TAB 3: CLIPBOARD SYNC & REMOTE PC CONTROL
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        item {
                            Text("Đồng bộ Clipboard 2 chiều", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            Spacer(Modifier.height(6.dp))
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = clipDraft,
                                    onValueChange = { clipDraft = it },
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                    shape = RoundedCornerShape(12.dp),
                                    placeholder = { Text("Gửi link / OTP sang PC...") }
                                )
                                Button(onClick = {
                                    val t = clipDraft.trim()
                                    if (t.isNotEmpty()) {
                                        clipDraft = ""
                                        scope.launch {
                                            LanBridgeClient.pushClipboard(bridgeUrl, t)
                                            clipItems = LanBridgeClient.fetchClipboard(bridgeUrl)
                                        }
                                    }
                                }) {
                                    Text("Gửi")
                                }
                            }
                        }

                        items(clipItems) { c ->
                            ElevatedCard(shape = RoundedCornerShape(12.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(c.source, fontSize = 11.sp, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                                        Text(c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                    IconButton(onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cm.setPrimaryClip(ClipData.newPlainText("LEHA AirLink", c.text))
                                        Toast.makeText(context, "Đã chép vào Clipboard!", Toast.LENGTH_SHORT).show()
                                    }) {
                                        Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy")
                                    }
                                }
                            }
                        }

                        item {
                            Spacer(Modifier.height(6.dp))
                            Text("Điều khiển PC từ xa", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            Spacer(Modifier.height(6.dp))
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = { scope.launch { remoteFeedback = LanBridgeClient.sendRemoteControl(bridgeUrl, "lock_screen").second } },
                                    modifier = Modifier.weight(1f),
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE11D48))
                                ) {
                                    Icon(Icons.Rounded.Lock, contentDescription = null)
                                    Spacer(Modifier.width(4.dp))
                                    Text("Khóa PC")
                                }
                                FilledTonalButton(
                                    onClick = { scope.launch { remoteFeedback = LanBridgeClient.sendRemoteControl(bridgeUrl, "vol_mute").second } },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Rounded.VolumeOff, contentDescription = null)
                                    Spacer(Modifier.width(4.dp))
                                    Text("Tắt tiếng")
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { scope.launch { remoteFeedback = LanBridgeClient.sendRemoteControl(bridgeUrl, "vol_down").second } },
                                    modifier = Modifier.weight(1f)
                                ) { Text("🔉 Âm -") }
                                OutlinedButton(
                                    onClick = { scope.launch { remoteFeedback = LanBridgeClient.sendRemoteControl(bridgeUrl, "media_play_pause").second } },
                                    modifier = Modifier.weight(1f)
                                ) { Text("⏯ Play/Pause") }
                                OutlinedButton(
                                    onClick = { scope.launch { remoteFeedback = LanBridgeClient.sendRemoteControl(bridgeUrl, "vol_up").second } },
                                    modifier = Modifier.weight(1f)
                                ) { Text("🔊 Âm +") }
                            }
                            if (remoteFeedback.isNotEmpty()) {
                                Spacer(Modifier.height(6.dp))
                                Text(remoteFeedback, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }

                3 -> {
                    // TAB 4: PHONE STORAGE SERVER FOR PC BROWSING
                    ElevatedCard(shape = RoundedCornerShape(16.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("Cho phép máy tính duyệt bộ nhớ điện thoại", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            Text(
                                "Khi bật, máy tính chạy LEHA AirLink cùng WiFi sẽ tự động thấy điện thoại trong mục 'Duyệt tệp ĐT' (cổng 53413) để xem ảnh, video và tải tệp bất kỳ.",
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(
                                onClick = {
                                    if (phoneServerOn) {
                                        PhoneFileServer.stop()
                                        phoneServerOn = false
                                    } else {
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
                                            context.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}")))
                                        } else {
                                            PhoneFileServer.start()
                                            phoneServerOn = true
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().height(48.dp),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text(if (phoneServerOn) "Đang mở (Bấm để tắt)" else "Bật chia sẻ bộ nhớ ĐT cho PC", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }
    }
}
