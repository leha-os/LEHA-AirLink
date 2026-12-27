package vn.leha.airlink

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FileUpload
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.QrCode2
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay

private val QlTeal = Color(0xFF0F766E)
private val QlMint = Color(0xFFE6F4F1)
private val QlAmberBg = Color(0xFFFEF3C7)
private val QlAmberInk = Color(0xFF92400E)
private val QlInk = Color(0xFF0F172A)
private val QlMuted = Color(0xFF475569)
private val QlBorder = Color(0xFFDFE7E5)
private val QlDanger = Color(0xFFBE123C)

private val TTL_PRESETS = listOf(
    "15m" to 900L,
    "1h" to 3600L,
    "6h" to 21600L,
    "1 Day" to 86400L,
    "3 Days" to 259200L,
    "7 Days" to 604800L,
    "30 Days" to 2592000L,
    "No Limit" to 0L
)

private val MAX_DL_PRESETS = listOf(
    "Unlimited" to 0,
    "1× Burn" to 1,
    "3× Max" to 3,
    "5× Max" to 5
)

private fun formatExpiryShort(expiresAtMs: Long): String {
    if (expiresAtMs <= 0L) return "No limit"
    val remSec = (expiresAtMs - System.currentTimeMillis()) / 1000L
    if (remSec <= 0L) return "Expired"
    if (remSec < 3600L) return "${maxOf(1L, remSec / 60L)}m left"
    if (remSec < 86400L) return "${remSec / 3600L}h left"
    return "${remSec / 86400L}d ${(remSec % 86400L) / 3600L}h left"
}

@Composable
fun AndroidQuickLinkDialog(
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var tab by remember { mutableIntStateOf(0) } // 0 = Receive Dropzone, 1 = Send Link

    // Dropzone form state
    var dzTitle by remember { mutableStateOf("Urgent Dropzone") }
    var dzTtlSec by remember { mutableLongStateOf(86400L) }
    var dzPrivate by remember { mutableStateOf(false) }
    var dzPin by remember { mutableStateOf("") }

    // Send Link form state
    var sendTtlSec by remember { mutableLongStateOf(86400L) }
    var sendPrivate by remember { mutableStateOf(false) }
    var sendPin by remember { mutableStateOf("") }
    var sendMaxDownloads by remember { mutableIntStateOf(0) }

    var activeDropzones by remember { mutableStateOf(PhoneFileServer.listPhoneDropzones()) }
    var activeSendLinks by remember { mutableStateOf(PhoneFileServer.listQuickSendLinks()) }

    LaunchedEffect(Unit) {
        while (true) {
            activeDropzones = PhoneFileServer.listPhoneDropzones()
            activeSendLinks = PhoneFileServer.listQuickSendLinks()
            delay(1500)
        }
    }

    fun copyAndShare(url: String, pin: String, label: String, openChooser: Boolean = false) {
        if (url.isBlank()) {
            Toast.makeText(context, "Connect to Wi-Fi or Hotspot first.", Toast.LENGTH_SHORT).show()
            return
        }
        val shareText = if (pin.isNotBlank()) "$url\nPrivate PIN: $pin" else url
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, shareText))
        Toast.makeText(context, if (pin.isNotBlank()) "Link + PIN ($pin) copied!" else "Link copied!", Toast.LENGTH_SHORT).show()
        if (openChooser) {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, label)
                putExtra(Intent.EXTRA_TEXT, shareText)
            }
            context.startActivity(Intent.createChooser(shareIntent, label))
        }
    }

    val sendPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            PhoneFileServer.start(context)
            val created = PhoneFileServer.createQuickSendLink(
                context = context,
                uris = uris,
                ttlSeconds = sendTtlSec,
                pin = if (sendPrivate) sendPin else "",
                isPrivate = sendPrivate,
                maxDownloads = sendMaxDownloads
            )
            activeSendLinks = PhoneFileServer.listQuickSendLinks()
            val url = PhoneFileServer.buildPhoneShareUrl("/s/${created.slug}")
            copyAndShare(url, created.pin, "LEHA AirLink Share")
        }
    }

    fun saveQr(url: String, label: String) {
        if (url.isBlank()) {
            Toast.makeText(context, "Connect to Wi-Fi or Hotspot first.", Toast.LENGTH_SHORT).show()
            return
        }
        val ok = saveQrCardToGallery(context, url, label)
        Toast.makeText(
            context,
            if (ok) "Saved QR to Pictures/LEHA AirLink" else "Failed to save QR image",
            Toast.LENGTH_SHORT
        ).show()
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            shape = RoundedCornerShape(24.dp),
            color = Color.White,
            border = BorderStroke(1.dp, QlBorder),
            shadowElevation = 10.dp
        ) {
            Column(
                modifier = Modifier
                    .padding(18.dp)
                    .heightIn(max = 670.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(11.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(
                            text = "Instant & Private Share",
                            fontWeight = FontWeight.Bold,
                            fontSize = 17.5.sp,
                            color = QlInk,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "Timed links · Private PIN · by LEHA",
                            fontSize = 12.sp,
                            color = QlMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Surface(
                        shape = CircleShape,
                        color = Color(0xFFF1F5F9),
                        border = BorderStroke(1.dp, QlBorder)
                    ) {
                        IconButton(onClick = onDismiss, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Outlined.Close, contentDescription = "Close", tint = QlInk, modifier = Modifier.size(18.dp))
                        }
                    }
                }

                // Segmented pill tabs
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = Color(0xFFF1F5F9),
                    border = BorderStroke(1.dp, QlBorder)
                ) {
                    Row(
                        modifier = Modifier.padding(4.dp).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        listOf(
                            Triple(0, "Receive", Icons.Outlined.Download),
                            Triple(1, "Send Link", Icons.Outlined.FileUpload)
                        ).forEach { (idx, label, icon) ->
                            val selected = tab == idx
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (selected) QlTeal else Color.Transparent)
                                    .clickable { tab = idx }
                                    .padding(vertical = 10.dp, horizontal = 8.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(icon, contentDescription = null, tint = if (selected) Color.White else QlMuted, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(label, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = if (selected) Color.White else QlInk, maxLines = 1)
                            }
                        }
                    }
                }

                if (tab == 0) {
                    OutlinedTextField(
                        value = dzTitle,
                        onValueChange = { dzTitle = it },
                        label = { Text("Dropzone Title") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    )
                    Text("Expiration (Time / Days)", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = QlInk)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(TTL_PRESETS) { (label, secs) ->
                            val sel = dzTtlSec == secs
                            Surface(
                                modifier = Modifier.clip(RoundedCornerShape(99.dp)).clickable { dzTtlSec = secs },
                                shape = RoundedCornerShape(99.dp),
                                color = if (sel) QlTeal else Color(0xFFF1F5F9),
                                border = BorderStroke(1.dp, if (sel) QlTeal else QlBorder)
                            ) {
                                Text(
                                    label,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (sel) Color.White else QlInk,
                                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = if (dzPrivate) QlAmberBg else Color(0xFFF8FAFC),
                        border = BorderStroke(1.dp, if (dzPrivate) Color(0xFFF59E0B) else QlBorder)
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Icon(Icons.Outlined.Lock, contentDescription = null, tint = if (dzPrivate) QlAmberInk else QlMuted, modifier = Modifier.size(16.dp))
                                    Text("Private Dropzone (PIN)", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = if (dzPrivate) QlAmberInk else QlInk)
                                }
                                Switch(checked = dzPrivate, onCheckedChange = { dzPrivate = it })
                            }
                            if (dzPrivate) {
                                OutlinedTextField(
                                    value = dzPin,
                                    onValueChange = { dzPin = it },
                                    label = { Text("Passcode (blank = auto 6-digit PIN)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(10.dp)
                                )
                            }
                        }
                    }
                    Button(
                        onClick = {
                            PhoneFileServer.start(context)
                            val dz = PhoneFileServer.createPhoneDropzone(
                                context = context,
                                title = dzTitle,
                                ttlSeconds = dzTtlSec,
                                pin = if (dzPrivate) dzPin else "",
                                isPrivate = dzPrivate
                            )
                            activeDropzones = PhoneFileServer.listPhoneDropzones()
                            val url = PhoneFileServer.buildPhoneShareUrl("/r/${dz.slug}")
                            copyAndShare(url, dz.pin, "LEHA AirLink Dropzone")
                        },
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = QlTeal)
                    ) {
                        Icon(Icons.Outlined.QrCode2, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Create Dropzone Link & QR", fontWeight = FontWeight.Bold, fontSize = 13.5.sp)
                    }

                    activeDropzones.forEach { dz ->
                        val url = PhoneFileServer.buildPhoneShareUrl("/r/${dz.slug}")
                        val meta = buildString {
                            if (dz.pin.isNotBlank()) append("🔒 PIN: ${dz.pin} · ")
                            append("${dz.receivedCount} files · ${formatExpiryShort(dz.expiresAtMs)}")
                        }
                        QrPortalCard(
                            title = dz.title,
                            badge = meta,
                            url = url,
                            isPrivate = dz.pin.isNotBlank(),
                            onSaveQr = { saveQr(url, dz.title) },
                            onShare = { copyAndShare(url, dz.pin, dz.title, openChooser = true) },
                            onDelete = {
                                PhoneFileServer.removePhoneDropzone(dz.slug)
                                activeDropzones = PhoneFileServer.listPhoneDropzones()
                            }
                        )
                    }
                } else {
                    Text("Expiration (Time / Days)", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = QlInk)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(TTL_PRESETS) { (label, secs) ->
                            val sel = sendTtlSec == secs
                            Surface(
                                modifier = Modifier.clip(RoundedCornerShape(99.dp)).clickable { sendTtlSec = secs },
                                shape = RoundedCornerShape(99.dp),
                                color = if (sel) QlTeal else Color(0xFFF1F5F9),
                                border = BorderStroke(1.dp, if (sel) QlTeal else QlBorder)
                            ) {
                                Text(
                                    label,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (sel) Color.White else QlInk,
                                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }

                    Text("Download Quota (Burn After Read)", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = QlInk)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(MAX_DL_PRESETS) { (label, limit) ->
                            val sel = sendMaxDownloads == limit
                            Surface(
                                modifier = Modifier.clip(RoundedCornerShape(99.dp)).clickable { sendMaxDownloads = limit },
                                shape = RoundedCornerShape(99.dp),
                                color = if (sel) QlTeal else Color(0xFFF1F5F9),
                                border = BorderStroke(1.dp, if (sel) QlTeal else QlBorder)
                            ) {
                                Text(
                                    label,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (sel) Color.White else QlInk,
                                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }

                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = if (sendPrivate) QlAmberBg else Color(0xFFF8FAFC),
                        border = BorderStroke(1.dp, if (sendPrivate) Color(0xFFF59E0B) else QlBorder)
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Icon(Icons.Outlined.Lock, contentDescription = null, tint = if (sendPrivate) QlAmberInk else QlMuted, modifier = Modifier.size(16.dp))
                                    Text("Private Share (Hide files + PIN)", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = if (sendPrivate) QlAmberInk else QlInk)
                                }
                                Switch(checked = sendPrivate, onCheckedChange = { sendPrivate = it })
                            }
                            if (sendPrivate) {
                                OutlinedTextField(
                                    value = sendPin,
                                    onValueChange = { sendPin = it },
                                    label = { Text("Passcode (blank = auto 6-digit PIN)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(10.dp)
                                )
                            }
                        }
                    }

                    Button(
                        onClick = { sendPicker.launch(arrayOf("*/*")) },
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = QlTeal)
                    ) {
                        Icon(Icons.Outlined.FileUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Pick Files & Generate Share Link", fontWeight = FontWeight.Bold, fontSize = 13.5.sp)
                    }

                    activeSendLinks.forEach { item ->
                        val url = PhoneFileServer.buildPhoneShareUrl("/s/${item.slug}")
                        val label = item.names.firstOrNull().orEmpty() +
                            if (item.names.size > 1) " (+${item.names.size - 1} more)" else ""
                        val meta = buildString {
                            if (item.isPrivate) append("🔒 PIN: ${item.pin} · ")
                            if (item.maxDownloads > 0) append("${item.downloads}/${item.maxDownloads} DL · ")
                            append(formatExpiryShort(item.expiresAtMs))
                        }
                        QrPortalCard(
                            title = label,
                            badge = meta,
                            url = url,
                            isPrivate = item.isPrivate,
                            onSaveQr = { saveQr(url, "Share_${item.slug}") },
                            onShare = { copyAndShare(url, item.pin, "LEHA AirLink File", openChooser = true) },
                            onDelete = {
                                PhoneFileServer.removeQuickSendLink(item.slug)
                                activeSendLinks = PhoneFileServer.listQuickSendLinks()
                            }
                        )
                    }
                }
                Spacer(Modifier.height(2.dp))
            }
        }
    }
}

@Composable
private fun QrPortalCard(
    title: String,
    badge: String,
    url: String,
    isPrivate: Boolean,
    onSaveQr: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = Color(0xFFF8FAFC),
        border = BorderStroke(1.dp, if (isPrivate) Color(0xFFF59E0B) else QlBorder)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 6.dp)) {
                    Text(title, fontWeight = FontWeight.Bold, fontSize = 14.sp, color = QlInk, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(badge, fontSize = 11.5.sp, color = if (isPrivate) QlAmberInk else QlTeal, fontWeight = FontWeight.SemiBold)
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "Remove", tint = QlDanger, modifier = Modifier.size(19.dp))
                }
            }

            if (url.isNotBlank()) {
                PeerQrCodeBox(content = url, sizeDp = 158)
                Text(url, fontSize = 11.5.sp, color = QlTeal, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = onSaveQr,
                    modifier = Modifier.weight(1f).height(40.dp),
                    shape = RoundedCornerShape(11.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                    border = BorderStroke(1.dp, QlTeal)
                ) {
                    Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(15.dp), tint = QlTeal)
                    Spacer(Modifier.width(5.dp))
                    Text("Save QR", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = QlTeal, maxLines = 1)
                }
                Button(
                    onClick = onShare,
                    modifier = Modifier.weight(1f).height(40.dp),
                    shape = RoundedCornerShape(11.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = QlTeal, contentColor = Color.White)
                ) {
                    Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(if (isPrivate) "Share + PIN" else "Share Link", fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                }
            }
        }
    }
}
