package vn.leha.airlink

import android.app.Activity
import android.content.ClipData
import android.media.projection.MediaProjectionManager
import androidx.core.content.ContextCompat
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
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
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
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
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject

/* Target Design Tokens Synchronized with Desktop EXE */
private val ColorBg = Color(0xFFF2F5F4)
private val ColorCard = Color(0xFFFFFFFF)
private val ColorBorder = Color(0xFFDFE7E5)
private val ColorTextPrimary = Color(0xFF0F172A)
private val ColorTextSecondary = Color(0xFF475569)
private val ColorSectionLabel = Color(0xFF64748B)
private val ColorTeal = Color(0xFF0F766E)
private val ColorMintBg = Color(0xFFE6F4F1)
private val ColorDashedTeal = Color(0xFF14857C)
private val ColorProgress = Color(0xFF0D9488)
private val ColorFolderAmber = Color(0xFFC88A3B)
private val ColorDanger = Color(0xFFBE123C)

data class TransferTaskUi(
    val id: String,
    val name: String,
    val direction: String, // "up" | "down"
    val progress: Int,
    val done: Boolean,
    val destination: String = "",
    val error: String? = null
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NearbyRadarManager.ensurePermissionsAndStart(this)
        setContent {
            val scheme = lightColorScheme(
                primary = ColorTeal,
                onPrimary = Color.White,
                primaryContainer = ColorMintBg,
                onPrimaryContainer = ColorTextPrimary,
                secondary = ColorTeal,
                onSecondary = Color.White,
                secondaryContainer = ColorMintBg,
                onSecondaryContainer = ColorTextPrimary,
                background = ColorBg,
                onBackground = ColorTextPrimary,
                surface = ColorCard,
                onSurface = ColorTextPrimary,
                surfaceVariant = ColorBg,
                onSurfaceVariant = ColorTextSecondary,
                outline = ColorBorder,
                outlineVariant = ColorBorder,
                surfaceTint = Color.Transparent
            )
            MaterialTheme(colorScheme = scheme) {
                LehaAirLinkAppRoot()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        PhoneFileServer.start(applicationContext)
        NearbyRadarManager.onPermissionsOrResume(this)
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == NearbyRadarManager.PERM_REQUEST_CODE) {
            NearbyRadarManager.onPermissionsOrResume(this)
        }
    }
}

@Composable
internal fun LehaBrandMark(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val rad = w * 0.24f
        drawRoundRect(
            brush = Brush.linearGradient(
                colors = listOf(Color(0xFF062E2B), Color(0xFF0B4F4A), Color(0xFF0F766E)),
                start = Offset(0f, 0f),
                end = Offset(w, h)
            ),
            cornerRadius = CornerRadius(rad, rad)
        )
        // Geometric L mark
        val strokeL = w * 0.14f
        drawRoundRect(
            color = Color.White,
            topLeft = Offset(w * 0.28f, h * 0.21f),
            size = Size(strokeL, h * 0.56f),
            cornerRadius = CornerRadius(w * 0.04f, w * 0.04f)
        )
        drawRoundRect(
            color = Color.White,
            topLeft = Offset(w * 0.28f, h * 0.63f),
            size = Size(w * 0.44f, strokeL),
            cornerRadius = CornerRadius(w * 0.04f, w * 0.04f)
        )
        // Wireless arcs
        val arcStroke = Stroke(width = w * 0.065f, cap = StrokeCap.Round)
        drawArc(
            color = Color(0xFF8CC0B2),
            startAngle = -90f,
            sweepAngle = 90f,
            useCenter = false,
            topLeft = Offset(w * 0.42f, h * 0.44f),
            size = Size(w * 0.22f, h * 0.22f),
            style = arcStroke
        )
        drawArc(
            color = Color(0xFF7FB0C6),
            startAngle = -90f,
            sweepAngle = 90f,
            useCenter = false,
            topLeft = Offset(w * 0.34f, h * 0.32f),
            size = Size(w * 0.40f, h * 0.40f),
            style = arcStroke
        )
        drawCircle(
            color = Color(0xFF5CB98A),
            radius = w * 0.048f,
            center = Offset(w * 0.53f, h * 0.54f)
        )
    }
}

@Composable
private fun LehaCard(
    modifier: Modifier = Modifier,
    radius: Int = 16,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .shadow(1.dp, RoundedCornerShape(radius.dp), ambientColor = Color(0x14000000), spotColor = Color(0x14000000)),
        shape = RoundedCornerShape(radius.dp),
        color = ColorCard,
        border = BorderStroke(1.dp, ColorBorder),
        shadowElevation = 0.dp
    ) {
        Column(modifier = Modifier.padding(contentPadding), content = content)
    }
}

@Composable
private fun SectionHeader(text: String, trailing: (@Composable () -> Unit)? = null) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = text.uppercase(),
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.7.sp,
            color = ColorSectionLabel
        )
        if (trailing != null) trailing()
    }
}

@Composable
private fun LehaPrimaryButton(
    text: String,
    icon: ImageVector? = null,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(48.dp),
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = ColorTeal,
            contentColor = Color.White,
            disabledContainerColor = Color(0xFFB7CFC9),
            disabledContentColor = Color.White
        ),
        elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp),
        contentPadding = PaddingValues(horizontal = 14.dp)
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(7.dp))
        }
        Text(text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun LehaSecondaryButton(
    text: String,
    icon: ImageVector? = null,
    modifier: Modifier = Modifier,
    isDanger: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val fg = if (isDanger) ColorDanger else ColorTextPrimary
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(48.dp),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, ColorBorder),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = ColorCard,
            contentColor = fg,
            disabledContainerColor = ColorBg,
            disabledContentColor = ColorTextSecondary
        ),
        contentPadding = PaddingValues(horizontal = 14.dp)
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp), tint = fg)
            Spacer(Modifier.width(7.dp))
        }
        Text(text, fontWeight = FontWeight.Medium, fontSize = 14.sp, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun LehaCompactOutlineButton(
    text: String,
    icon: ImageVector? = null,
    isDanger: Boolean = false,
    onClick: () -> Unit
) {
    val fg = if (isDanger) ColorDanger else ColorTextPrimary
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.height(38.dp),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, ColorBorder),
        colors = ButtonDefaults.outlinedButtonColors(containerColor = ColorCard, contentColor = fg),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp)
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp), tint = fg)
            Spacer(Modifier.width(6.dp))
        }
        Text(text, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = fg)
    }
}

@Composable
private fun LehaDialogFrame(
    title: String,
    subtitle: String? = null,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = ColorCard,
            border = BorderStroke(1.dp, ColorBorder),
            shadowElevation = 6.dp
        ) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(title, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = ColorTextPrimary)
                if (!subtitle.isNullOrBlank()) {
                    Text(subtitle, fontSize = 13.sp, color = ColorTextSecondary)
                }
                content()
            }
        }
    }
}

private fun formatFileSize(bytes: Long): String {
    var v = bytes.coerceAtLeast(0L).toDouble()
    val units = arrayOf("B", "KB", "MB", "GB")
    var idx = 0
    while (v >= 1024.0 && idx < units.lastIndex) {
        v /= 1024.0
        idx += 1
    }
    return if (idx == 0) "${v.toInt()} B" else String.format("%.1f %s", v, units[idx])
}

@Composable
fun LehaAirLinkAppRoot() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var selectedTab by remember { mutableIntStateOf(0) }
    var bridgeUrl by remember { mutableStateOf(LanBridgeClient.getSavedBridgeUrl(context)) }
    var pcName by remember { mutableStateOf(LanBridgeClient.getSavedPcName(context).ifBlank { "Laptop PC" }) }
    var pcMac by remember { mutableStateOf(LanBridgeClient.getSavedPcMac(context)) }
    var isConnected by remember { mutableStateOf(false) }
    var autoSaveEnabled by remember { mutableStateOf(LanBridgeClient.isAutoSaveEnabled(context)) }

    var tasks by remember { mutableStateOf<List<TransferTaskUi>>(emptyList()) }
    var pendingConfirmBatch by remember { mutableStateOf<List<StagedFileItem>>(emptyList()) }
    val processedFileIds = remember { HashSet<String>() }

    // Browse PC state
    var pcPath by remember { mutableStateOf("") }
    var pcEntries by remember { mutableStateOf<List<PcEntryItem>>(emptyList()) }
    var pcSearch by remember { mutableStateOf("") }
    var pcLoading by remember { mutableStateOf(false) }

    // Remote PC + Clipboard + WOL state
    var liveScreenEnabled by remember { mutableStateOf(false) }
    var showFullscreenRemote by remember { mutableStateOf(false) }
    var remotePreset by remember { mutableStateOf("balanced") }
    var remoteMonitor by remember { mutableIntStateOf(0) }
    var screenBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var screenViewSize by remember { mutableStateOf(IntSize(1, 1)) }
    var remoteTypeDraft by remember { mutableStateOf("") }
    var clipItems by remember { mutableStateOf<List<ClipboardEntryItem>>(emptyList()) }
    var clipDraft by remember { mutableStateOf("") }
    var remoteStatusMsg by remember { mutableStateOf("") }

    // Phone Storage Server state
    var phoneServerOn by remember { mutableStateOf(PhoneFileServer.isRunning()) }
    var screenCastingOn by remember { mutableStateOf(AndroidScreenCaster.isCasting()) }
    var accessibilityOn by remember { mutableStateOf(LehaRemoteAccessibilityService.isEnabled()) }
    var meshDevices by remember { mutableStateOf<List<MeshDeviceItem>>(emptyList()) }
    var selectedTargetId by remember { mutableStateOf("__pc__") }
    var localOfflineOutbox by remember { mutableStateOf(OfflineOutboxManager.list(context)) }
    var activePeerRemote by remember { mutableStateOf<MeshDeviceItem?>(null) }
    val processedOfflineIds = remember { HashSet<String>() }

    // Modals (Synchronized White Card Style)
    var showConnectModal by remember { mutableStateOf(false) }
    var manualUrlDraft by remember { mutableStateOf(bridgeUrl) }
    var showWolModal by remember { mutableStateOf(false) }
    var manualMacDraft by remember { mutableStateOf(pcMac) }
    var confirmPowerAction by remember { mutableStateOf<Pair<String, String>?>(null) }
    var showAppInfoModal by remember { mutableStateOf(false) }
    var showQuickLinksModal by remember { mutableStateOf((context as? Activity)?.intent?.getBooleanExtra("open_quick_links", false) == true) }
    var localDeviceName by remember { mutableStateOf(LanBridgeClient.getLocalDeviceName(context)) }
    var localWifiIp by remember { mutableStateOf(LanBridgeClient.getLocalWifiIp()) }
    var showRenameDeviceModal by remember { mutableStateOf(false) }
    var deviceNameDraft by remember { mutableStateOf(localDeviceName) }
    var manualPeerIpDraft by remember { mutableStateOf("") }
    var scanningP2p by remember { mutableStateOf(false) }

    fun autoDownloadBatch(items: List<StagedFileItem>) {
        if (items.isEmpty() || bridgeUrl.isBlank()) return
        val sem = Semaphore(3)
        items.forEach { f ->
            if (processedFileIds.add(f.id)) {
                val uiTask = TransferTaskUi(f.id, f.name, "down", 0, false)
                tasks = listOf(uiTask) + tasks
                scope.launch {
                    sem.withPermit {
                        val dlUrl = LanBridgeClient.buildDownloadUrl(bridgeUrl, f.id)
                        val res = LanBridgeClient.downloadAndSaveToGallery(context, dlUrl, f.name) { pct ->
                            tasks = tasks.map { if (it.id == f.id) it.copy(progress = pct) else it }
                        }
                        if (res.isSuccess) {
                            LanBridgeClient.ackStagedDownload(bridgeUrl, f.id)
                            tasks = tasks.map {
                                if (it.id == f.id) it.copy(progress = 100, done = true, destination = res.getOrDefault("")) else it
                            }
                        } else {
                            tasks = tasks.map {
                                if (it.id == f.id) it.copy(done = true, error = res.exceptionOrNull()?.message ?: "Lỗi tải") else it
                            }
                        }
                    }
                }
            }
        }
    }

    fun downloadOfflineInboxBatch(items: List<OfflineInboxItem>) {
        if (items.isEmpty() || bridgeUrl.isBlank()) return
        val sem = Semaphore(3)
        items.forEach { item ->
            if (processedOfflineIds.add(item.id)) {
                val uiTask = TransferTaskUi("off_${item.id}", item.filename, "down", 0, false)
                tasks = listOf(uiTask) + tasks
                scope.launch {
                    sem.withPermit {
                        val dlUrl = LanBridgeClient.buildOfflineDownloadUrl(bridgeUrl, item.id)
                        val res = LanBridgeClient.downloadAndSaveToGallery(context, dlUrl, item.filename) { pct ->
                            tasks = tasks.map { if (it.id == "off_${item.id}") it.copy(progress = pct) else it }
                        }
                        if (res.isSuccess) {
                            LanBridgeClient.ackOfflineItem(bridgeUrl, item.id)
                            val savedDest = res.getOrDefault(item.filename)
                            tasks = tasks.map {
                                if (it.id == "off_${item.id}") it.copy(progress = 100, done = true, destination = savedDest) else it
                            }
                            OfflineOutboxManager.showTransferNotification(
                                context,
                                "Đã tự động nhận tệp từ ${item.senderName}",
                                "${item.filename} (${savedDest})"
                            )
                        } else {
                            processedOfflineIds.remove(item.id)
                            tasks = tasks.map {
                                if (it.id == "off_${item.id}") it.copy(done = true, error = res.exceptionOrNull()?.message ?: "Lỗi tải") else it
                            }
                        }
                    }
                }
            }
        }
    }

    suspend fun flushLocalOutbox(url: String) {
        val pending = OfflineOutboxManager.list(context)
        localOfflineOutbox = pending
        if (pending.isEmpty() || url.isBlank()) return
        var sentCount = 0
        for (item in pending) {
            val ok = LanBridgeClient.uploadLocalFileToHub(context, url, item)
            if (ok) {
                OfflineOutboxManager.remove(context, item.id)
                sentCount += 1
            }
        }
        if (sentCount > 0) {
            localOfflineOutbox = OfflineOutboxManager.list(context)
            OfflineOutboxManager.showTransferNotification(
                context,
                "Đã tự động gửi tệp Offline",
                "Hoàn tất chuyển $sentCount tệp đang chờ."
            )
        }
    }

    fun mergeMeshDevices(hubDevices: List<MeshDeviceItem>) {
        val merged = LinkedHashMap<String, MeshDeviceItem>()
        // 1. Saved Android peers (keeps Tab S9 / Z Fold 7 visible across restarts)
        for (saved in LanBridgeClient.getKnownAndroidPeers(context)) {
            merged[saved.deviceId] = saved
        }
        // 2. Hub-reported devices (when laptop is online)
        for (d in hubDevices) {
            merged[d.deviceId] = d
        }
        // 3. Direct UDP / P2P-probed Android peers (works with zero laptop!)
        for (direct in PhoneFileServer.getLiveDirectPeers()) {
            val prev = merged[direct.deviceId]
            merged[direct.deviceId] = if (prev != null && !direct.online && prev.online) prev else direct
        }
        val sorted = merged.values.sortedWith(compareBy<MeshDeviceItem>({ !it.online }, { it.name.lowercase() }))
        meshDevices = sorted
        NearbyRadarManager.onMeshSnapshot(context, sorted)

        // If laptop is offline and user is still on "__pc__", auto-select first online Android peer for instant P2P send
        if (!isConnected && selectedTargetId == "__pc__") {
            val onlinePeer = sorted.firstOrNull { it.deviceType != "pc" && it.online }
            if (onlinePeer != null) {
                selectedTargetId = onlinePeer.deviceId
            }
        }
    }

    suspend fun pollPcOnce(url: String) {
        accessibilityOn = LehaRemoteAccessibilityService.isEnabled()
        screenCastingOn = AndroidScreenCaster.isCasting()
        phoneServerOn = PhoneFileServer.isRunning()
        localWifiIp = LanBridgeClient.getLocalWifiIp()

        var hubDevs: List<MeshDeviceItem> = emptyList()
        if (url.isNotBlank()) {
            val res = LanBridgeClient.fetchPcState(url)
            if (res.isSuccess) {
                val st = res.getOrThrow()
                isConnected = true
                pcName = st.pcName
                if (st.pcMac.isNotBlank()) pcMac = st.pcMac
                LanBridgeClient.savePcIdentity(context, st.pcName, st.pcMac)

                val fresh = st.files.filter { it.id !in processedFileIds }
                if (fresh.isNotEmpty()) {
                    if (autoSaveEnabled) {
                        autoDownloadBatch(fresh)
                    } else if (pendingConfirmBatch.isEmpty()) {
                        pendingConfirmBatch = fresh
                    }
                }

                LanBridgeClient.syncMeshAndInbox(context, url, phoneServerOn, screenCastingOn).onSuccess { (devs, inbox) ->
                    hubDevs = devs
                    if (inbox.isNotEmpty()) {
                        downloadOfflineInboxBatch(inbox)
                    }
                }
                flushLocalOutbox(url)
            } else {
                isConnected = false
            }
        } else {
            isConnected = false
        }

        // Probe saved Android peers directly when no live UDP beacon heard yet
        if (PhoneFileServer.getLiveDirectPeers().none { it.online }) {
            for (saved in LanBridgeClient.getKnownAndroidPeers(context).take(3)) {
                if (saved.ip.isNotBlank()) {
                    LanBridgeClient.probeAndroidPeer(context, saved.ip, saved.agentPort)
                }
            }
        }
        mergeMeshDevices(hubDevs)
    }

    // Auto-start embedded Serverless P2P node on app launch so Z Fold & Tab S9 connect automatically without Laptop
    LaunchedEffect(Unit) {
        PhoneFileServer.start(context)
        NearbyRadarManager.startBleRadar(context)
        phoneServerOn = PhoneFileServer.isRunning()
        mergeMeshDevices(emptyList())
        // Silent continuous Zero-Laptop discovery (if router blocks UDP/mDNS, sweeps /24 silently until a peer connects)
        var sweepTick = 0
        while (true) {
            delay(if (sweepTick == 0) 1200L else 15000L)
            if (PhoneFileServer.getLiveDirectPeers().none { it.online } && LanBridgeClient.getLocalWifiIp().isNotBlank()) {
                LanBridgeClient.scanLanForAndroidPeers(context)
                mergeMeshDevices(emptyList())
            }
            sweepTick++
        }
    }

    // Reactive instant UI update whenever BLE / mDNS / UDP / LAN scan discovers a peer
    val liveDirectPeers by PhoneFileServer.peersFlow.collectAsState()
    LaunchedEffect(liveDirectPeers) {
        if (liveDirectPeers.isNotEmpty()) {
            mergeMeshDevices(emptyList())
        }
    }

    // Continuous discovery & sync loop (runs even when bridgeUrl is empty for Serverless Android-to-Android P2P!)
    LaunchedEffect(bridgeUrl, autoSaveEnabled) {
        while (true) {
            pollPcOnce(bridgeUrl)
            delay(2200)
        }
    }

    // Persistent MJPEG preview stream when active inline on Remote PC tab (pauses when fullscreen modal is open)
    LaunchedEffect(liveScreenEnabled, showFullscreenRemote, selectedTab, bridgeUrl, remotePreset, remoteMonitor) {
        if (!liveScreenEnabled || showFullscreenRemote || selectedTab != 3 || bridgeUrl.isBlank()) return@LaunchedEffect
        while (liveScreenEnabled && !showFullscreenRemote && selectedTab == 3) {
            LanBridgeClient.streamMjpegFrames(
                bridgeUrl = bridgeUrl,
                preset = remotePreset,
                monitorId = remoteMonitor,
                isActive = { liveScreenEnabled && !showFullscreenRemote && selectedTab == 3 },
                onFrame = { bmp -> screenBitmap = bmp }
            )
            delay(500)
        }
    }

    fun startQrScan() {
        val options = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .enableAutoZoom()
            .build()
        GmsBarcodeScanning.getClient(context, options)
            .startScan()
            .addOnSuccessListener { barcode ->
                val raw = barcode.rawValue ?: return@addOnSuccessListener
                val p2pPeer = LanBridgeClient.parsePeerQrUri(raw)
                if (p2pPeer != null) {
                    scope.launch {
                        val probed = LanBridgeClient.probeAndroidPeer(context, p2pPeer.ip, p2pPeer.agentPort) ?: p2pPeer
                        PhoneFileServer.registerDirectPeer(probed)
                        selectedTargetId = probed.deviceId
                        mergeMeshDevices(emptyList())
                        Toast.makeText(context, "Đã kết nối P2P trực tiếp với ${probed.name}", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    bridgeUrl = raw
                    manualUrlDraft = raw
                    LanBridgeClient.saveBridgeUrl(context, raw)
                    scope.launch { pollPcOnce(raw) }
                    Toast.makeText(context, "Đã liên kết máy tính", Toast.LENGTH_SHORT).show()
                }
            }
            .addOnFailureListener {
                manualUrlDraft = bridgeUrl
                showConnectModal = true
            }
    }

    fun uploadUrisFast(uris: List<Uri>, targetPcDir: String? = null) {
        val targetMesh = meshDevices.firstOrNull { it.deviceId == selectedTargetId }
        val sendingToPeer = targetPcDir == null && targetMesh != null && targetMesh.deviceType != "pc"

        if (!sendingToPeer && bridgeUrl.isBlank()) {
            showConnectModal = true
            return
        }

        val sem = Semaphore(3)
        scope.launch {
            uris.map { uri ->
                async {
                    sem.withPermit {
                        val tid = "up_${System.nanoTime()}"
                        val name = LanBridgeClient.resolveDisplayName(context, uri)
                        tasks = listOf(TransferTaskUi(tid, name, "up", 0, false)) + tasks

                        // Case A: Sending to another Android device in 3-device Mesh (e.g. Fold 7 -> Tab S9)
                        if (sendingToPeer && targetMesh != null) {
                            if (targetMesh.online && targetMesh.ip.isNotBlank()) {
                                val directRes = LanBridgeClient.uploadDirectToAndroidPeer(context, targetMesh.ip, targetMesh.agentPort, uri) { pct ->
                                    tasks = tasks.map { if (it.id == tid) it.copy(progress = pct) else it }
                                }
                                if (directRes.isSuccess) {
                                    tasks = tasks.map { if (it.id == tid) it.copy(progress = 100, done = true, destination = targetMesh.name) else it }
                                    return@withPermit
                                }
                            }
                            // Target Android is Offline or unreachable directly -> queue via PC Hub Offline Queue (or Local Outbox if PC is also off)
                            if (isConnected && bridgeUrl.isNotBlank()) {
                                val qRes = LanBridgeClient.enqueueOfflineUriToHub(context, bridgeUrl, targetMesh.deviceId, targetMesh.name, uri) { pct ->
                                    tasks = tasks.map { if (it.id == tid) it.copy(progress = pct) else it }
                                }
                                tasks = tasks.map {
                                    if (it.id == tid) it.copy(
                                        progress = 100,
                                        done = true,
                                        destination = "Hàng đợi Offline -> ${targetMesh.name}",
                                        error = qRes.exceptionOrNull()?.message
                                    ) else it
                                }
                            } else {
                                val localRes = OfflineOutboxManager.enqueueUri(context, targetMesh.deviceId, targetMesh.name, uri)
                                localOfflineOutbox = OfflineOutboxManager.list(context)
                                tasks = tasks.map {
                                    if (it.id == tid) it.copy(
                                        progress = 100,
                                        done = true,
                                        destination = "Chờ gửi Offline -> ${targetMesh.name}",
                                        error = localRes.exceptionOrNull()?.message
                                    ) else it
                                }
                            }
                            return@withPermit
                        }

                        // Case B: Sending to PC while PC is currently OFFLINE -> save into Local Android Outbox (auto-sends when PC boots up!)
                        if (!isConnected && targetPcDir == null) {
                            val localRes = OfflineOutboxManager.enqueueUri(context, "__pc__", pcName, uri)
                            localOfflineOutbox = OfflineOutboxManager.list(context)
                            tasks = tasks.map {
                                if (it.id == tid) it.copy(
                                    progress = 100,
                                    done = true,
                                    destination = "Chờ PC bật (tự gửi)",
                                    error = localRes.exceptionOrNull()?.message
                                ) else it
                            }
                            return@withPermit
                        }

                        // Case C: PC is Online -> direct high-speed upload
                        val res = LanBridgeClient.uploadUri(context, bridgeUrl, uri, targetPcDir) { pct ->
                            tasks = tasks.map { if (it.id == tid) it.copy(progress = pct) else it }
                        }
                        if (res.isSuccess) {
                            tasks = tasks.map {
                                if (it.id == tid) it.copy(progress = 100, done = true, destination = pcName) else it
                            }
                        } else if (targetPcDir == null) {
                            // Connection dropped mid-send -> automatically queue to Local Offline Outbox!
                            val localRes = OfflineOutboxManager.enqueueUri(context, "__pc__", pcName, uri)
                            localOfflineOutbox = OfflineOutboxManager.list(context)
                            tasks = tasks.map {
                                if (it.id == tid) it.copy(
                                    progress = 100,
                                    done = true,
                                    destination = "Chờ PC bật (tự gửi)",
                                    error = localRes.exceptionOrNull()?.message
                                ) else it
                            }
                        } else {
                            tasks = tasks.map {
                                if (it.id == tid) it.copy(progress = 100, done = true, error = res.exceptionOrNull()?.message) else it
                            }
                        }
                    }
                }
            }.awaitAll()
            if (targetPcDir != null) {
                LanBridgeClient.fetchPcDirectory(bridgeUrl, targetPcDir, pcSearch).onSuccess { pcEntries = it.second }
            }
        }
    }

    val mediaPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) uploadUrisFast(uris, null)
    }
    var pendingTouchPeer by remember { mutableStateOf<MeshDeviceItem?>(null) }
    val touchEngine = remember(context) {
        val act = context as? Activity
        if (act != null) {
            ProximityTouchEngine(
                activity = act,
                scope = scope,
                peersProvider = { meshDevices }
            )
        } else null
    }
    val touchBeamPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val peer = pendingTouchPeer ?: touchEngine?.state?.value?.peer
        if (uris.isNotEmpty() && peer != null) {
            selectedTargetId = peer.deviceId
            touchEngine?.sendOfferAndBeam(peer, uris)
        } else if (uris.isNotEmpty()) {
            Toast.makeText(context, "Select an online nearby phone/tablet first.", Toast.LENGTH_SHORT).show()
        }
    }
    val touchBeamState = touchEngine?.state?.collectAsState()?.value ?: TouchBeamUiState()
    DisposableEffect(touchEngine) {
        touchEngine?.start()
        onDispose { touchEngine?.stop() }
    }

    val anyFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) uploadUrisFast(uris, null)
    }
    val pcFolderUploadPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty() && pcPath.isNotBlank()) uploadUrisFast(uris, pcPath)
    }
    val screenCastLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            val svcIntent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_START
                putExtra(ScreenCaptureService.EXTRA_CODE, res.resultCode)
                putExtra(ScreenCaptureService.EXTRA_DATA, res.data)
            }
            ContextCompat.startForegroundService(context, svcIntent)
            screenCastingOn = true
            phoneServerOn = true
            Toast.makeText(context, "Đang chia sẻ màn hình thiết bị này", Toast.LENGTH_SHORT).show()
        }
    }

    Scaffold(
        containerColor = ColorBg,
        topBar = {
            // White Header matching Desktop EXE (NO dark gradient, NO URL bar)
            Column(modifier = Modifier.fillMaxWidth().background(ColorCard)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable {
                                manualUrlDraft = bridgeUrl
                                showConnectModal = true
                            }
                            .padding(vertical = 2.dp)
                    ) {
                        LehaBrandMark(modifier = Modifier.size(36.dp))
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            val directPeersOnline = meshDevices.filter { it.deviceType != "pc" && it.online }
                            val anyOnline = isConnected || directPeersOnline.isNotEmpty()
                            val statusLine = when {
                                isConnected && directPeersOnline.isNotEmpty() -> "Đã kết nối: $pcName (+${directPeersOnline.size})"
                                isConnected -> "Đã kết nối: $pcName"
                                directPeersOnline.isNotEmpty() -> "P2P Trực tiếp: ${directPeersOnline.first().name}"
                                else -> "Sẵn sàng kết nối (LAN/P2P)"
                            }
                            Text(
                                text = "LEHA AirLink",
                                fontSize = 15.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = ColorTextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(if (anyOnline) ColorProgress else Color(0xFFB8C4C8))
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = statusLine,
                                    fontSize = 12.sp,
                                    color = ColorTextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    OutlinedIconButton(
                        onClick = { showQuickLinksModal = true },
                        modifier = Modifier.size(38.dp),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, ColorBorder),
                        colors = IconButtonDefaults.outlinedIconButtonColors(containerColor = ColorMintBg, contentColor = ColorTeal)
                    ) {
                        Icon(Icons.Outlined.Link, contentDescription = "Instant Share & Dropzone", modifier = Modifier.size(18.dp))
                    }
                    Spacer(Modifier.width(6.dp))
                    OutlinedIconButton(
                        onClick = { touchEngine?.openTouchBeamPanel() },
                        modifier = Modifier.size(38.dp),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, ColorBorder),
                        colors = IconButtonDefaults.outlinedIconButtonColors(containerColor = ColorCard, contentColor = ColorTeal)
                    ) {
                        Icon(Icons.Outlined.Bolt, contentDescription = "Head-to-Head Touch Beam", modifier = Modifier.size(18.dp))
                    }
                    Spacer(Modifier.width(6.dp))
                    OutlinedIconButton(
                        onClick = { showAppInfoModal = true },
                        modifier = Modifier.size(38.dp),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, ColorBorder),
                        colors = IconButtonDefaults.outlinedIconButtonColors(containerColor = ColorCard, contentColor = ColorTextPrimary)
                    ) {
                        Icon(Icons.Outlined.Info, contentDescription = "Thông tin ứng dụng", modifier = Modifier.size(18.dp))
                    }
                    Spacer(Modifier.width(6.dp))
                    LehaCompactOutlineButton(
                        text = "Quét QR",
                        icon = Icons.Outlined.QrCodeScanner,
                        onClick = { startQrScan() }
                    )
                }
                HorizontalDivider(thickness = 1.dp, color = ColorBorder)
            }
        },
        bottomBar = {
            // Pure White Bottom Navigation with thin top border and NO lavender/pill background
            Column(modifier = Modifier.fillMaxWidth().background(ColorCard)) {
                HorizontalDivider(thickness = 1.dp, color = ColorBorder)
                NavigationBar(
                    containerColor = ColorCard,
                    tonalElevation = 0.dp
                ) {
                    val navItems = listOf(
                        Triple(0, "Flow", Icons.Outlined.Forum),
                        Triple(1, "Truyền tệp", Icons.Outlined.SwapVert),
                        Triple(2, "Duyệt tệp", Icons.Outlined.FolderOpen),
                        Triple(3, "Remote", Icons.Outlined.Devices),
                        Triple(4, "Thiết bị", Icons.Outlined.Smartphone)
                    )
                    navItems.forEach { (idx, label, icon) ->
                        val active = selectedTab == idx
                        NavigationBarItem(
                            selected = active,
                            onClick = {
                                selectedTab = idx
                                if (idx == 3 && bridgeUrl.isNotBlank()) {
                                    scope.launch { clipItems = LanBridgeClient.fetchClipboard(bridgeUrl) }
                                }
                            },
                            icon = { Icon(icon, contentDescription = label, modifier = Modifier.size(22.dp)) },
                            label = {
                                Text(
                                    label,
                                    fontSize = 11.5.sp,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1
                                )
                            },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = ColorTeal,
                                selectedTextColor = ColorTeal,
                                unselectedIconColor = ColorTextSecondary,
                                unselectedTextColor = ColorTextSecondary,
                                indicatorColor = Color.Transparent
                            )
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(ColorBg)
                .padding(innerPadding)
        ) {
            when (selectedTab) {
                /* ==================== TAB 0: SAMSUNG FLOW 3-DEVICE CHAT ==================== */
                0 -> {
                    FlowChatTab(
                        bridgeUrl = bridgeUrl,
                        pcName = pcName,
                        isConnected = isConnected,
                        meshDevices = meshDevices,
                        onRequestConnect = {
                            manualUrlDraft = bridgeUrl
                            showConnectModal = true
                        }
                    )
                }

                /* ==================== TAB 1: TRANSFERS ==================== */
                1 -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        item {
                            LehaCard {
                                SectionHeader("Thiết bị đồng bộ (chọn đích gửi)")
                                Spacer(Modifier.height(10.dp))
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (isConnected) {
                                        item {
                                            val sel = selectedTargetId == "__pc__"
                                            Surface(
                                                modifier = Modifier.clip(RoundedCornerShape(12.dp)).clickable { selectedTargetId = "__pc__" },
                                                shape = RoundedCornerShape(12.dp),
                                                color = if (sel) ColorTeal else ColorCard,
                                                border = BorderStroke(1.dp, if (sel) ColorTeal else ColorBorder)
                                            ) {
                                                Row(
                                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                ) {
                                                    Icon(Icons.Outlined.Laptop, contentDescription = null, tint = if (sel) Color.White else ColorTeal, modifier = Modifier.size(16.dp))
                                                    Column {
                                                        Text(pcName, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = if (sel) Color.White else ColorTextPrimary, maxLines = 1)
                                                        Text("PC · Online", fontSize = 10.5.sp, color = if (sel) Color(0xFFD9F2EE) else ColorTeal)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    items(meshDevices.filter { it.deviceType != "pc" }, key = { it.deviceId }) { dev ->
                                        val sel = selectedTargetId == dev.deviceId
                                        Surface(
                                            modifier = Modifier.clip(RoundedCornerShape(12.dp)).clickable { selectedTargetId = dev.deviceId },
                                            shape = RoundedCornerShape(12.dp),
                                            color = if (sel) ColorTeal else ColorCard,
                                            border = BorderStroke(1.dp, if (sel) ColorTeal else ColorBorder)
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                Icon(
                                                    if (dev.deviceType == "tablet") Icons.Outlined.TabletAndroid else Icons.Outlined.Smartphone,
                                                    contentDescription = null,
                                                    tint = if (sel) Color.White else ColorTeal,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                                Column {
                                                    Text(dev.name, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = if (sel) Color.White else ColorTextPrimary, maxLines = 1)
                                                    Text(if (dev.online) "Online" else "Offline (tự gửi)", fontSize = 10.5.sp, color = if (sel) Color(0xFFD9F2EE) else ColorTextSecondary)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (localOfflineOutbox.isNotEmpty()) {
                            item {
                                LehaCard {
                                    SectionHeader("Hàng đợi Offline (${localOfflineOutbox.size} tệp đang chờ máy bật)")
                                    Spacer(Modifier.height(8.dp))
                                    localOfflineOutbox.forEach { it ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(it.fileName, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = ColorTextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                Text("Đích: ${it.targetName} · ${formatFileSize(it.size)}", fontSize = 11.5.sp, color = ColorTextSecondary)
                                            }
                                            Text(
                                                "Hủy",
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = ColorDanger,
                                                modifier = Modifier.clickable {
                                                    OfflineOutboxManager.remove(context, it.id)
                                                    localOfflineOutbox = OfflineOutboxManager.list(context)
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        item {
                            LehaCard {
                                SectionHeader("Gửi dữ liệu nhanh")
                                Spacer(Modifier.height(12.dp))
                                // Mint dashed drop/pick zone matching Desktop EXE
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(ColorMintBg)
                                        .clickable { mediaPicker.launch(arrayOf("image/*", "video/*")) }
                                        .padding(vertical = 20.dp, horizontal = 16.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Canvas(modifier = Modifier.matchParentSize()) {
                                        drawRoundRect(
                                            color = ColorDashedTeal,
                                            style = Stroke(
                                                width = 1.5.dp.toPx(),
                                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 10f), 0f)
                                            ),
                                            cornerRadius = CornerRadius(14.dp.toPx(), 14.dp.toPx())
                                        )
                                    }
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Icon(
                                            Icons.Outlined.CloudUpload,
                                            contentDescription = null,
                                            tint = ColorTeal,
                                            modifier = Modifier.size(30.dp)
                                        )
                                        Spacer(Modifier.height(6.dp))
                                        Text(
                                            "Chọn ảnh, video hoặc tệp để gửi nhanh",
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = ColorTextPrimary
                                        )
                                        Text(
                                            "Truyền đa luồng tốc độ cao qua mạng nội bộ",
                                            fontSize = 12.sp,
                                            color = ColorTextSecondary
                                        )
                                    }
                                }
                                Spacer(Modifier.height(12.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    LehaPrimaryButton(
                                        text = "Ảnh/Video",
                                        icon = Icons.Outlined.PhotoLibrary,
                                        modifier = Modifier.weight(1f),
                                        onClick = { mediaPicker.launch(arrayOf("image/*", "video/*")) }
                                    )
                                    LehaSecondaryButton(
                                        text = "Tệp bất kỳ",
                                        icon = Icons.Outlined.InsertDriveFile,
                                        modifier = Modifier.weight(1f),
                                        onClick = { anyFilePicker.launch(arrayOf("*/*")) }
                                    )
                                }
                            }
                        }

                        item {
                            LehaCard {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            "Tự động nhận và lưu vào Bộ sưu tập",
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = ColorTextPrimary
                                        )
                                        Text(
                                            "Ảnh/Video từ PC tự tải về Bộ sưu tập ngay lập tức",
                                            fontSize = 12.sp,
                                            color = ColorTextSecondary
                                        )
                                    }
                                    Switch(
                                        checked = autoSaveEnabled,
                                        onCheckedChange = {
                                            autoSaveEnabled = it
                                            LanBridgeClient.setAutoSaveEnabled(context, it)
                                        },
                                        colors = SwitchDefaults.colors(
                                            checkedThumbColor = Color.White,
                                            checkedTrackColor = ColorTeal,
                                            uncheckedThumbColor = Color.White,
                                            uncheckedTrackColor = Color(0xFFD2DBDA),
                                            uncheckedBorderColor = Color.Transparent
                                        )
                                    )
                                }
                            }
                        }

                        item {
                            SectionHeader(
                                text = "Hoạt động truyền tải",
                                trailing = {
                                    if (tasks.isNotEmpty()) {
                                        Text(
                                            text = "Xóa xong",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = ColorTeal,
                                            modifier = Modifier.clickable { tasks = tasks.filter { !it.done } }
                                        )
                                    }
                                }
                            )
                        }

                        if (tasks.isEmpty()) {
                            item {
                                LehaCard {
                                    Text(
                                        text = if (isConnected) "Sẵn sàng trao đổi dữ liệu với $pcName." else "Quét mã QR trên máy tính để bắt đầu.",
                                        fontSize = 13.sp,
                                        color = ColorTextSecondary
                                    )
                                }
                            }
                        } else {
                            items(tasks, key = { it.id }) { t ->
                                LehaCard(radius = 12, contentPadding = PaddingValues(13.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                            Icon(
                                                if (t.direction == "up") Icons.Outlined.ArrowUpward else Icons.Outlined.ArrowDownward,
                                                contentDescription = null,
                                                tint = ColorTeal,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Spacer(Modifier.width(8.dp))
                                            Column {
                                                Text(
                                                    t.name,
                                                    fontSize = 13.5.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = ColorTextPrimary,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                val sub = when {
                                                    t.error != null -> t.error
                                                    t.done && t.destination.isNotBlank() -> "Đã lưu: ${t.destination}"
                                                    t.done -> "Hoàn tất"
                                                    else -> "Đang truyền ${t.progress}%"
                                                }
                                                Text(sub, fontSize = 12.sp, color = if (t.error != null) ColorDanger else ColorTextSecondary)
                                            }
                                        }
                                        Text(
                                            text = if (t.error != null) "Lỗi" else if (t.done) "100%" else "${t.progress}%",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (t.error != null) ColorDanger else ColorTeal
                                        )
                                    }
                                    Spacer(Modifier.height(8.dp))
                                    LinearProgressIndicator(
                                        progress = { (t.progress / 100f).coerceIn(0f, 1f) },
                                        modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(99.dp)),
                                        color = if (t.error != null) ColorDanger else ColorProgress,
                                        trackColor = ColorBorder
                                    )
                                }
                            }
                        }
                    }
                }

                /* ==================== TAB 2: MULTI-DEVICE FILE MANAGER ==================== */
                2 -> {
                    FileBrowserTab(
                        bridgeUrl = bridgeUrl,
                        pcName = pcName,
                        isConnected = isConnected,
                        meshDevices = meshDevices
                    )
                }

                /* ==================== TAB 3: REMOTE PC FULL + WOL + CLIPBOARD ==================== */
                3 -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        // 1. Live PC Screen Viewer & Touchpad
                        item {
                            LehaCard {
                                SectionHeader(
                                    text = "Điều khiển màn hình PC",
                                    trailing = {
                                        LehaCompactOutlineButton(
                                            text = if (liveScreenEnabled) "Tắt xem trước" else "Xem nhanh",
                                            icon = if (liveScreenEnabled) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                            onClick = { liveScreenEnabled = !liveScreenEnabled }
                                        )
                                    }
                                )
                                Spacer(Modifier.height(12.dp))
                                LehaPrimaryButton(
                                    text = "Phóng to toàn màn hình (Cảm ứng & Chat)",
                                    icon = Icons.Outlined.Fullscreen,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        if (bridgeUrl.isBlank()) showConnectModal = true
                                        else showFullscreenRemote = true
                                    }
                                )
                                Spacer(Modifier.height(8.dp))
                                LehaSecondaryButton(
                                    text = "Màn hình phụ (Extend Screen cho Tab/Fold)",
                                    icon = Icons.Outlined.Monitor,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        if (bridgeUrl.isBlank()) {
                                            showConnectModal = true
                                        } else {
                                            val extIntent = Intent(context, ExtendScreenActivity::class.java).apply {
                                                putExtra(ExtendScreenActivity.EXTRA_BRIDGE_URL, bridgeUrl)
                                                putExtra(ExtendScreenActivity.EXTRA_MONITOR_ID, 1)
                                            }
                                            context.startActivity(extIntent)
                                        }
                                    }
                                )
                                Spacer(Modifier.height(10.dp))
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    listOf("fast" to "Siêu mượt", "balanced" to "Cân bằng", "hd" to "Rõ nét", "ultra" to "Siêu nét").forEach { (k, lbl) ->
                                        val sel = remotePreset == k
                                        Surface(
                                            modifier = Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).clickable { remotePreset = k },
                                            shape = RoundedCornerShape(10.dp),
                                            color = if (sel) ColorTeal else ColorCard,
                                            border = BorderStroke(1.dp, if (sel) ColorTeal else ColorBorder)
                                        ) {
                                            Box(Modifier.padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                                                Text(lbl, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = if (sel) Color.White else ColorTextPrimary, maxLines = 1)
                                            }
                                        }
                                    }
                                }
                                Spacer(Modifier.height(10.dp))

                                if (liveScreenEnabled && screenBitmap != null) {
                                    Image(
                                        bitmap = screenBitmap!!.asImageBitmap(),
                                        contentDescription = "PC Screen",
                                        contentScale = ContentScale.FillWidth,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .border(1.dp, ColorBorder, RoundedCornerShape(12.dp))
                                            .onSizeChanged { screenViewSize = it }
                                            .pointerInput(bridgeUrl) {
                                                detectTapGestures(
                                                    onTap = { pos ->
                                                        val nx = (pos.x / screenViewSize.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                                        val ny = (pos.y / screenViewSize.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                                                        scope.launch {
                                                            LanBridgeClient.sendRemoteInput(
                                                                bridgeUrl,
                                                                JSONObject().put("kind", "mouse_tap_abs").put("nx", nx.toDouble()).put("ny", ny.toDouble()).put("button", "left")
                                                            )
                                                        }
                                                    },
                                                    onDoubleTap = { pos ->
                                                        val nx = (pos.x / screenViewSize.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                                        val ny = (pos.y / screenViewSize.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                                                        scope.launch {
                                                            LanBridgeClient.sendRemoteInput(
                                                                bridgeUrl,
                                                                JSONObject().put("kind", "mouse_tap_abs").put("nx", nx.toDouble()).put("ny", ny.toDouble()).put("button", "double")
                                                            )
                                                        }
                                                    }
                                                )
                                            }
                                    )
                                    Spacer(Modifier.height(10.dp))
                                }

                                // Interactive Trackpad Surface
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(126.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(ColorMintBg)
                                        .border(1.dp, ColorDashedTeal, RoundedCornerShape(12.dp))
                                        .pointerInput(bridgeUrl) {
                                            detectTapGestures(
                                                onTap = {
                                                    scope.launch { LanBridgeClient.sendRemoteInput(bridgeUrl, JSONObject().put("kind", "left_click")) }
                                                },
                                                onDoubleTap = {
                                                    scope.launch { LanBridgeClient.sendRemoteInput(bridgeUrl, JSONObject().put("kind", "double_click")) }
                                                }
                                            )
                                        }
                                        .pointerInput(bridgeUrl) {
                                            detectDragGestures { change, dragAmount ->
                                                change.consume()
                                                val dx = (dragAmount.x * 1.6f).toInt()
                                                val dy = (dragAmount.y * 1.6f).toInt()
                                                if (dx != 0 || dy != 0) {
                                                    scope.launch {
                                                        LanBridgeClient.sendRemoteInput(
                                                            bridgeUrl,
                                                            JSONObject().put("kind", "mouse_move").put("dx", dx).put("dy", dy)
                                                        )
                                                    }
                                                }
                                            }
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Icon(Icons.Outlined.TouchApp, contentDescription = null, tint = ColorTeal, modifier = Modifier.size(22.dp))
                                        Spacer(Modifier.height(4.dp))
                                        Text("Bàn di chuột (kéo để di chuyển, chạm để nhấn)", fontSize = 12.sp, color = ColorTextSecondary)
                                    }
                                }

                                Spacer(Modifier.height(10.dp))
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    LehaSecondaryButton("Chuột trái", modifier = Modifier.weight(1f)) {
                                        scope.launch { LanBridgeClient.sendRemoteInput(bridgeUrl, JSONObject().put("kind", "left_click")) }
                                    }
                                    LehaSecondaryButton("Chuột phải", modifier = Modifier.weight(1f)) {
                                        scope.launch { LanBridgeClient.sendRemoteInput(bridgeUrl, JSONObject().put("kind", "right_click")) }
                                    }
                                }
                                Spacer(Modifier.height(8.dp))
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    LehaSecondaryButton("Cuộn lên", Icons.Outlined.KeyboardArrowUp, modifier = Modifier.weight(1f)) {
                                        scope.launch { LanBridgeClient.sendRemoteInput(bridgeUrl, JSONObject().put("kind", "scroll").put("delta", 240)) }
                                    }
                                    LehaSecondaryButton("Cuộn xuống", Icons.Outlined.KeyboardArrowDown, modifier = Modifier.weight(1f)) {
                                        scope.launch { LanBridgeClient.sendRemoteInput(bridgeUrl, JSONObject().put("kind", "scroll").put("delta", -240)) }
                                    }
                                }
                            }
                        }

                        // 2. Keyboard & Shortcuts Card
                        item {
                            LehaCard {
                                SectionHeader("Bàn phím & Phím tắt PC")
                                Spacer(Modifier.height(10.dp))
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    OutlinedTextField(
                                        value = remoteTypeDraft,
                                        onValueChange = { remoteTypeDraft = it },
                                        modifier = Modifier.weight(1f),
                                        singleLine = true,
                                        shape = RoundedCornerShape(12.dp),
                                        placeholder = { Text("Gõ chữ trực tiếp vào PC...", fontSize = 13.sp, color = ColorTextSecondary) },
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedBorderColor = ColorTeal,
                                            unfocusedBorderColor = ColorBorder
                                        )
                                    )
                                    LehaPrimaryButton("Gửi") {
                                        val txt = remoteTypeDraft
                                        if (txt.isNotEmpty()) {
                                            remoteTypeDraft = ""
                                            scope.launch {
                                                LanBridgeClient.sendRemoteInput(bridgeUrl, JSONObject().put("kind", "type_text").put("text", txt))
                                            }
                                        }
                                    }
                                }
                                Spacer(Modifier.height(10.dp))
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    LehaSecondaryButton("Enter", modifier = Modifier.weight(1f)) {
                                        scope.launch { LanBridgeClient.sendRemoteInput(bridgeUrl, JSONObject().put("kind", "key").put("key", "enter")) }
                                    }
                                    LehaSecondaryButton("Xóa", modifier = Modifier.weight(1f)) {
                                        scope.launch { LanBridgeClient.sendRemoteInput(bridgeUrl, JSONObject().put("kind", "key").put("key", "backspace")) }
                                    }
                                    LehaSecondaryButton("Esc", modifier = Modifier.weight(1f)) {
                                        scope.launch { LanBridgeClient.sendRemoteInput(bridgeUrl, JSONObject().put("kind", "key").put("key", "esc")) }
                                    }
                                }
                                Spacer(Modifier.height(8.dp))
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    LehaSecondaryButton("Alt+Tab", modifier = Modifier.weight(1f)) {
                                        scope.launch { LanBridgeClient.sendRemoteInput(bridgeUrl, JSONObject().put("kind", "key").put("key", "alt_tab")) }
                                    }
                                    LehaSecondaryButton("Ctrl+C", modifier = Modifier.weight(1f)) {
                                        scope.launch { LanBridgeClient.sendRemoteInput(bridgeUrl, JSONObject().put("kind", "key").put("key", "ctrl_c")) }
                                    }
                                    LehaSecondaryButton("Ctrl+V", modifier = Modifier.weight(1f)) {
                                        scope.launch { LanBridgeClient.sendRemoteInput(bridgeUrl, JSONObject().put("kind", "key").put("key", "ctrl_v")) }
                                    }
                                }
                            }
                        }

                        // 2B. Direct Remote Control for Paired Tab S9 / Z Fold 7
                        if (meshDevices.any { it.deviceType != "pc" }) {
                            item {
                                LehaCard {
                                    SectionHeader("Điều khiển thiết bị Android khác (Tab/Fold)")
                                    Spacer(Modifier.height(10.dp))
                                    meshDevices.filter { it.deviceType != "pc" }.forEach { peer ->
                                        Surface(
                                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                            shape = RoundedCornerShape(12.dp),
                                            color = ColorBg,
                                            border = BorderStroke(1.dp, ColorBorder)
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.SpaceBetween
                                            ) {
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(peer.name, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = ColorTextPrimary)
                                                    Text(
                                                        when {
                                                            !peer.online -> "Đang ngoại tuyến"
                                                            peer.remoteScreenActive -> "Đang chia sẻ màn hình"
                                                            else -> "Online (bật Chia sẻ màn hình trên máy kia để xem)"
                                                        },
                                                        fontSize = 11.5.sp,
                                                        color = if (peer.remoteScreenActive) ColorTeal else ColorTextSecondary
                                                    )
                                                }
                                                LehaCompactOutlineButton(
                                                    text = "Điều khiển",
                                                    icon = Icons.Outlined.CastConnected,
                                                    onClick = {
                                                        if (peer.online && peer.ip.isNotBlank()) {
                                                            activePeerRemote = peer
                                                        } else {
                                                            Toast.makeText(context, "${peer.name} chưa trực tuyến.", Toast.LENGTH_SHORT).show()
                                                        }
                                                    }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // 3. Power & Wake-on-LAN Card (NO bright red solid buttons, all unified white outline + teal primary WOL)
                        item {
                            LehaCard {
                                SectionHeader(
                                    text = "Nguồn & Wake-on-LAN",
                                    trailing = {
                                        Text(
                                            text = if (pcMac.isNotBlank()) pcMac else "Nhập MAC",
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = ColorTeal,
                                            modifier = Modifier.clickable {
                                                manualMacDraft = pcMac
                                                showWolModal = true
                                            }
                                        )
                                    }
                                )
                                Spacer(Modifier.height(12.dp))
                                LehaPrimaryButton(
                                    text = "Bật máy từ xa (Wake-on-LAN)",
                                    icon = Icons.Outlined.PowerSettingsNew,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        if (pcMac.isBlank()) {
                                            manualMacDraft = ""
                                            showWolModal = true
                                        } else {
                                            scope.launch {
                                                val (_, msg) = LanBridgeClient.sendWakeOnLan(pcMac)
                                                remoteStatusMsg = msg
                                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    }
                                )
                                Spacer(Modifier.height(10.dp))
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    LehaSecondaryButton("Khóa PC", Icons.Outlined.Lock, modifier = Modifier.weight(1f), isDanger = true) {
                                        scope.launch { remoteStatusMsg = LanBridgeClient.sendRemotePower(bridgeUrl, "lock").second }
                                    }
                                    LehaSecondaryButton("Ngủ (Sleep)", Icons.Outlined.Bedtime, modifier = Modifier.weight(1f)) {
                                        confirmPowerAction = "sleep" to "Đưa máy tính vào chế độ Ngủ?"
                                    }
                                }
                                Spacer(Modifier.height(8.dp))
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    LehaSecondaryButton("Tắt màn hình", Icons.Outlined.Monitor, modifier = Modifier.weight(1f)) {
                                        scope.launch { remoteStatusMsg = LanBridgeClient.sendRemotePower(bridgeUrl, "monitor_off").second }
                                    }
                                    LehaSecondaryButton("Khởi động lại", Icons.Outlined.RestartAlt, modifier = Modifier.weight(1f), isDanger = true) {
                                        confirmPowerAction = "restart" to "Khởi động lại máy tính sau 5 giây?"
                                    }
                                }
                                Spacer(Modifier.height(8.dp))
                                LehaSecondaryButton(
                                    text = "Tắt máy tính",
                                    icon = Icons.Outlined.PowerOff,
                                    modifier = Modifier.fillMaxWidth(),
                                    isDanger = true
                                ) {
                                    confirmPowerAction = "shutdown" to "Tắt nguồn máy tính sau 5 giây?"
                                }
                                if (remoteStatusMsg.isNotBlank()) {
                                    Spacer(Modifier.height(8.dp))
                                    Text(remoteStatusMsg, fontSize = 12.sp, color = ColorTeal)
                                }
                            }
                        }

                        // 4. Media & Volume Card (NO emojis, NO lavender)
                        item {
                            LehaCard {
                                SectionHeader("Âm thanh & Media")
                                Spacer(Modifier.height(12.dp))
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    LehaSecondaryButton("Giảm", Icons.Outlined.VolumeDown, modifier = Modifier.weight(1f)) {
                                        scope.launch { remoteStatusMsg = LanBridgeClient.sendRemoteControl(bridgeUrl, "vol_down").second }
                                    }
                                    LehaSecondaryButton("Tắt tiếng", Icons.Outlined.VolumeOff, modifier = Modifier.weight(1f)) {
                                        scope.launch { remoteStatusMsg = LanBridgeClient.sendRemoteControl(bridgeUrl, "vol_mute").second }
                                    }
                                    LehaSecondaryButton("Tăng", Icons.Outlined.VolumeUp, modifier = Modifier.weight(1f)) {
                                        scope.launch { remoteStatusMsg = LanBridgeClient.sendRemoteControl(bridgeUrl, "vol_up").second }
                                    }
                                }
                                Spacer(Modifier.height(8.dp))
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    LehaSecondaryButton("Trước", Icons.Outlined.SkipPrevious, modifier = Modifier.weight(1f)) {
                                        scope.launch { remoteStatusMsg = LanBridgeClient.sendRemoteControl(bridgeUrl, "media_prev").second }
                                    }
                                    LehaSecondaryButton("Phát/Dừng", Icons.Outlined.PlayArrow, modifier = Modifier.weight(1f)) {
                                        scope.launch { remoteStatusMsg = LanBridgeClient.sendRemoteControl(bridgeUrl, "media_play_pause").second }
                                    }
                                    LehaSecondaryButton("Tiếp", Icons.Outlined.SkipNext, modifier = Modifier.weight(1f)) {
                                        scope.launch { remoteStatusMsg = LanBridgeClient.sendRemoteControl(bridgeUrl, "media_next").second }
                                    }
                                }
                            }
                        }

                        // 5. Clipboard Sync Card
                        item {
                            LehaCard {
                                SectionHeader(
                                    text = "Clipboard hai chiều",
                                    trailing = {
                                        Text(
                                            "Làm mới",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = ColorTeal,
                                            modifier = Modifier.clickable {
                                                scope.launch { clipItems = LanBridgeClient.fetchClipboard(bridgeUrl) }
                                            }
                                        )
                                    }
                                )
                                Spacer(Modifier.height(10.dp))
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    OutlinedTextField(
                                        value = clipDraft,
                                        onValueChange = { clipDraft = it },
                                        modifier = Modifier.weight(1f),
                                        singleLine = true,
                                        shape = RoundedCornerShape(12.dp),
                                        placeholder = { Text("Gửi liên kết/văn bản sang PC...", fontSize = 13.sp, color = ColorTextSecondary) },
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedBorderColor = ColorTeal,
                                            unfocusedBorderColor = ColorBorder
                                        )
                                    )
                                    LehaPrimaryButton("Gửi") {
                                        val txt = clipDraft.trim()
                                        if (txt.isNotEmpty()) {
                                            clipDraft = ""
                                            scope.launch {
                                                LanBridgeClient.pushClipboard(bridgeUrl, txt)
                                                clipItems = LanBridgeClient.fetchClipboard(bridgeUrl)
                                            }
                                        }
                                    }
                                }
                                if (clipItems.isNotEmpty()) {
                                    Spacer(Modifier.height(10.dp))
                                    clipItems.take(6).forEach { c ->
                                        Surface(
                                            modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                                            shape = RoundedCornerShape(10.dp),
                                            color = ColorBg,
                                            border = BorderStroke(1.dp, ColorBorder)
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.SpaceBetween
                                            ) {
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(c.source, fontSize = 11.sp, color = ColorTeal, fontWeight = FontWeight.SemiBold)
                                                    Text(c.text, fontSize = 13.sp, color = ColorTextPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                                }
                                                IconButton(
                                                    onClick = {
                                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                                        cm.setPrimaryClip(ClipData.newPlainText("LEHA AirLink", c.text))
                                                        Toast.makeText(context, "Đã sao chép", Toast.LENGTH_SHORT).show()
                                                    },
                                                    modifier = Modifier.size(34.dp)
                                                ) {
                                                    Icon(Icons.Outlined.ContentCopy, contentDescription = "Chép", tint = ColorTextSecondary, modifier = Modifier.size(18.dp))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                /* ==================== TAB 4: DEVICES, P2P & APP INFO ==================== */
                4 -> {
                    val myPeerQr = remember(localWifiIp, localDeviceName) { LanBridgeClient.buildLocalPeerQrUri(context) }
                    val allFilesOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager() else true

                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        // 1. Direct Android-to-Android P2P Connection (Zero Laptop Needed!)
                        item {
                            LehaCard {
                                SectionHeader(
                                    text = "Kết nối P2P không cần Laptop",
                                    trailing = {
                                        Text(
                                            text = if (phoneServerOn) "Đang bật" else "Tắt",
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (phoneServerOn) ColorTeal else ColorTextSecondary
                                        )
                                    }
                                )
                                Spacer(Modifier.height(10.dp))
                                Text(
                                    "Dùng máy Android khác bấm Quét QR mã bên dưới (hoặc bấm Quét WiFi P2P) để truyền tệp, nhắn Flow và duyệt bộ nhớ trực tiếp không cần PC.",
                                    fontSize = 12.5.sp,
                                    color = ColorTextSecondary
                                )
                                Spacer(Modifier.height(12.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        PeerQrCodeBox(content = myPeerQr, sizeDp = 136)
                                        OutlinedButton(
                                            onClick = {
                                                val ok = saveQrCardToGallery(context, myPeerQr, localDeviceName)
                                                Toast.makeText(
                                                    context,
                                                    if (ok) "Saved QR to Pictures/LEHA AirLink" else "Connect Wi-Fi first",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            },
                                            modifier = Modifier.width(136.dp).height(34.dp),
                                            shape = RoundedCornerShape(9.dp),
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                            border = BorderStroke(1.dp, ColorTeal)
                                        ) {
                                            Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(14.dp), tint = ColorTeal)
                                            Spacer(Modifier.width(4.dp))
                                            Text("Save QR", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = ColorTeal)
                                        }
                                    }
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(localDeviceName, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = ColorTextPrimary)
                                        Text(
                                            if (localWifiIp.isNotBlank()) "$localWifiIp:53413" else "Hãy kết nối WiFi/Hotspot",
                                            fontSize = 12.sp,
                                            color = ColorTeal,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        LehaPrimaryButton(
                                            text = if (scanningP2p) "Đang quét..." else "Quét WiFi P2P",
                                            icon = Icons.Outlined.Search,
                                            enabled = !scanningP2p,
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            scanningP2p = true
                                            scope.launch {
                                                val found = LanBridgeClient.scanLanForAndroidPeers(context)
                                                mergeMeshDevices(emptyList())
                                                scanningP2p = false
                                                Toast.makeText(
                                                    context,
                                                    if (found.isNotEmpty()) "Đã tìm thấy ${found.size} thiết bị Android" else "Chưa thấy máy Android nào khác trên WiFi",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            }
                                        }
                                    }
                                }
                                Spacer(Modifier.height(12.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    OutlinedTextField(
                                        value = manualPeerIpDraft,
                                        onValueChange = { manualPeerIpDraft = it },
                                        modifier = Modifier.weight(1f),
                                        singleLine = true,
                                        shape = RoundedCornerShape(12.dp),
                                        placeholder = { Text("IP máy Android kia (vd 192.168.0.108)", fontSize = 12.5.sp, color = ColorTextSecondary) },
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedBorderColor = ColorTeal,
                                            unfocusedBorderColor = ColorBorder
                                        )
                                    )
                                    LehaSecondaryButton("Kết nối") {
                                        val ip = manualPeerIpDraft.trim()
                                        if (ip.isNotEmpty()) {
                                            scope.launch {
                                                val peer = LanBridgeClient.probeAndroidPeer(context, ip)
                                                if (peer != null) {
                                                    manualPeerIpDraft = ""
                                                    selectedTargetId = peer.deviceId
                                                    mergeMeshDevices(emptyList())
                                                    Toast.makeText(context, "Đã kết nối trực tiếp: ${peer.name}", Toast.LENGTH_SHORT).show()
                                                } else {
                                                    Toast.makeText(context, "Không kết nối được tới $ip:53413", Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // 2. Full Storage & Screen Share Permissions
                        item {
                            LehaCard {
                                SectionHeader("Quyền bộ nhớ & Chia sẻ màn hình")
                                Spacer(Modifier.height(10.dp))
                                LehaSecondaryButton(
                                    text = if (allFilesOk) "Toàn quyền duyệt bộ nhớ: Đã cấp" else "Cấp quyền duyệt toàn bộ bộ nhớ",
                                    icon = Icons.Outlined.FolderShared,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                        context.startActivity(
                                            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}"))
                                        )
                                    } else {
                                        Toast.makeText(context, "Đã sẵn sàng quyền bộ nhớ", Toast.LENGTH_SHORT).show()
                                    }
                                }
                                Spacer(Modifier.height(8.dp))
                                if (screenCastingOn) {
                                    LehaSecondaryButton(
                                        text = "Đang chia sẻ màn hình (Nhấn để tắt)",
                                        icon = Icons.Outlined.StopScreenShare,
                                        modifier = Modifier.fillMaxWidth(),
                                        isDanger = true
                                    ) {
                                        context.startService(Intent(context, ScreenCaptureService::class.java).apply { action = ScreenCaptureService.ACTION_STOP })
                                        AndroidScreenCaster.stop()
                                        screenCastingOn = false
                                    }
                                } else {
                                    LehaPrimaryButton(
                                        text = "Bật chia sẻ màn hình thiết bị",
                                        icon = Icons.Outlined.ScreenShare,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                                        screenCastLauncher.launch(mgr.createScreenCaptureIntent())
                                    }
                                }
                                Spacer(Modifier.height(8.dp))
                                LehaSecondaryButton(
                                    text = if (accessibilityOn) "Quyền chạm điều khiển từ xa: Đã bật" else "Bật quyền chạm điều khiển (Trợ năng)",
                                    icon = Icons.Outlined.TouchApp,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                }
                            }
                        }

                        // 3. Pair with PC & Device Identity + Professional About/License
                        item {
                            LehaCard {
                                SectionHeader("Hồ sơ thiết bị & Thông tin ứng dụng")
                                Spacer(Modifier.height(10.dp))
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    LehaSecondaryButton("Đổi tên máy", Icons.Outlined.Edit, modifier = Modifier.weight(1f)) {
                                        deviceNameDraft = localDeviceName
                                        showRenameDeviceModal = true
                                    }
                                    LehaSecondaryButton("Link PC", Icons.Outlined.Link, modifier = Modifier.weight(1f)) {
                                        manualUrlDraft = bridgeUrl
                                        showConnectModal = true
                                    }
                                }
                                Spacer(Modifier.height(10.dp))
                                LehaSecondaryButton(
                                    text = "Thông tin ứng dụng, Chẩn đoán & Giấy phép MIT",
                                    icon = Icons.Outlined.Info,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    showAppInfoModal = true
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    activePeerRemote?.let { peer ->
        PeerAndroidRemoteDialog(
            peer = peer,
            onClose = { activePeerRemote = null }
        )
    }

    if (showFullscreenRemote && bridgeUrl.isNotBlank()) {
        RemoteDesktopFullscreenDialog(
            bridgeUrl = bridgeUrl,
            pcName = pcName,
            pcMac = pcMac,
            initialPreset = remotePreset,
            initialMonitor = remoteMonitor,
            onPickFilesToSend = { anyFilePicker.launch(arrayOf("*/*")) },
            onClose = { showFullscreenRemote = false }
        )
    }

    /* ==================== SYNCHRONIZED WHITE POPUPS ==================== */

    // 1. Incoming Batch Approval Popup (only shown when Auto-Save is OFF; approving saves all immediately to Gallery)
    if (pendingConfirmBatch.isNotEmpty()) {
        val batch = pendingConfirmBatch
        LehaDialogFrame(
            title = "Nhận ${batch.size} tệp từ $pcName",
            subtitle = "Ảnh và video sẽ tự lưu vào Bộ sưu tập, tệp khác vào Tải xuống.",
            onDismiss = { pendingConfirmBatch = emptyList() }
        ) {
            batch.take(4).forEach { f ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(f.name, fontSize = 13.sp, color = ColorTextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    Text(formatFileSize(f.size), fontSize = 12.sp, color = ColorTextSecondary)
                }
            }
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LehaSecondaryButton("Từ chối", modifier = Modifier.weight(1f)) {
                    batch.forEach { processedFileIds.add(it.id) }
                    pendingConfirmBatch = emptyList()
                }
                LehaPrimaryButton("Đồng ý lưu", modifier = Modifier.weight(1f)) {
                    pendingConfirmBatch = emptyList()
                    autoDownloadBatch(batch)
                }
            }
        }
    }

    // 2. Manual Connection Popup (keeps URL input completely out of main screens!)
    if (showConnectModal) {
        LehaDialogFrame(
            title = "Kết nối máy tính",
            subtitle = "Dán liên kết từ mục Cầu nối Di động trên LEHA AirLink PC hoặc quét mã QR.",
            onDismiss = { showConnectModal = false }
        ) {
            OutlinedTextField(
                value = manualUrlDraft,
                onValueChange = { manualUrlDraft = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                placeholder = { Text("http://192.168.x.x:53412/?t=...", fontSize = 13.sp, color = ColorTextSecondary) },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = ColorTeal,
                    unfocusedBorderColor = ColorBorder
                )
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LehaSecondaryButton("Hủy", modifier = Modifier.weight(1f)) { showConnectModal = false }
                LehaPrimaryButton("Kết nối", modifier = Modifier.weight(1f)) {
                    bridgeUrl = manualUrlDraft.trim()
                    LanBridgeClient.saveBridgeUrl(context, bridgeUrl)
                    showConnectModal = false
                    scope.launch { pollPcOnce(bridgeUrl) }
                }
            }
        }
    }

    // 3. Wake-on-LAN MAC Editor Popup
    if (showWolModal) {
        LehaDialogFrame(
            title = "Địa chỉ MAC Wake-on-LAN",
            subtitle = "Lưu địa chỉ MAC của máy tính để bật nguồn từ xa ngay cả khi máy đang tắt.",
            onDismiss = { showWolModal = false }
        ) {
            OutlinedTextField(
                value = manualMacDraft,
                onValueChange = { manualMacDraft = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                placeholder = { Text("AA:BB:CC:DD:EE:FF", fontSize = 13.sp, color = ColorTextSecondary) },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = ColorTeal,
                    unfocusedBorderColor = ColorBorder
                )
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LehaSecondaryButton("Đóng", modifier = Modifier.weight(1f)) { showWolModal = false }
                LehaPrimaryButton("Lưu & Bật máy", modifier = Modifier.weight(1f)) {
                    pcMac = manualMacDraft.trim().uppercase()
                    LanBridgeClient.savePcIdentity(context, pcName, pcMac)
                    showWolModal = false
                    scope.launch {
                        val (_, msg) = LanBridgeClient.sendWakeOnLan(pcMac)
                        remoteStatusMsg = msg
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    // 3B. App Info, Diagnostics & Apache-2.0 License Modal
    if (showQuickLinksModal) {
        AndroidQuickLinkDialog(onDismiss = { showQuickLinksModal = false })
    }

    HeadToHeadTouchOverlay(
        uiState = touchBeamState,
        nearbyPeers = meshDevices,
        onSelectPeer = { touchEngine?.selectPeer(it) },
        primaryActionLabel = if (touchBeamState.peer != null && !touchBeamState.incoming) {
            "Choose Files to Beam to ${touchBeamState.peer?.name}"
        } else {
            ""
        },
        onPrimaryAction = {
            pendingTouchPeer = touchBeamState.peer
            touchBeamPicker.launch(arrayOf("*/*"))
        },
        onAcceptOffer = { touchEngine?.acceptIncomingOffer() },
        onDeclineOffer = { touchEngine?.declineIncomingOffer() },
        onDismiss = { touchEngine?.dismiss() }
    )

    if (showAppInfoModal) {
        AppInfoAndLicenseDialog(
            localIp = localWifiIp,
            deviceName = localDeviceName,
            deviceId = LanBridgeClient.getLocalDeviceId(context),
            p2pServerActive = phoneServerOn,
            udpDiscoveryActive = PhoneFileServer.isUdpListening(),
            peerCount = meshDevices.count { it.online },
            onDismiss = { showAppInfoModal = false }
        )
    }

    // 3C. Edit Local Device Name Modal
    if (showRenameDeviceModal) {
        LehaDialogFrame(
            title = "Đổi tên thiết bị",
            subtitle = "Tên hiển thị với các thiết bị khác trong mạng LAN và Flow.",
            onDismiss = { showRenameDeviceModal = false }
        ) {
            OutlinedTextField(
                value = deviceNameDraft,
                onValueChange = { deviceNameDraft = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                placeholder = { Text("Ví dụ: Galaxy Z Fold 7", fontSize = 13.sp, color = ColorTextSecondary) },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = ColorTeal,
                    unfocusedBorderColor = ColorBorder
                )
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LehaSecondaryButton("Hủy", modifier = Modifier.weight(1f)) { showRenameDeviceModal = false }
                LehaPrimaryButton("Lưu tên", modifier = Modifier.weight(1f)) {
                    val clean = deviceNameDraft.trim()
                    if (clean.isNotEmpty()) {
                        LanBridgeClient.saveLocalDeviceName(context, clean)
                        localDeviceName = clean
                    }
                    showRenameDeviceModal = false
                }
            }
        }
    }

    // 4. Power Action Confirmation Popup
    confirmPowerAction?.let { (actionKey, message) ->
        LehaDialogFrame(
            title = "Xác nhận nguồn máy tính",
            subtitle = message,
            onDismiss = { confirmPowerAction = null }
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LehaSecondaryButton("Hủy", modifier = Modifier.weight(1f)) { confirmPowerAction = null }
                LehaPrimaryButton("Xác nhận", modifier = Modifier.weight(1f)) {
                    confirmPowerAction = null
                    scope.launch {
                        val (_, msg) = LanBridgeClient.sendRemotePower(bridgeUrl, actionKey)
                        remoteStatusMsg = msg
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }
}
