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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog

private val QlTeal = Color(0xFF0F766E)
private val QlInk = Color(0xFF0F172A)
private val QlMuted = Color(0xFF475569)
private val QlBorder = Color(0xFFDFE7E5)

@Composable
fun AndroidQuickLinkDialog(
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var tab by remember { mutableIntStateOf(0) } // 0 = Receive Dropzone, 1 = Send Link
    var dzTitle by remember { mutableStateOf("Urgent Dropzone") }
    var dzPin by remember { mutableStateOf("") }
    var activeDropzones by remember { mutableStateOf(PhoneFileServer.listPhoneDropzones()) }
    var activeSendLinks by remember { mutableStateOf(PhoneFileServer.listQuickSendLinks()) }

    val sendPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            PhoneFileServer.start(context)
            PhoneFileServer.createQuickSendLink(context, uris, ttlSeconds = 3600L)
            activeSendLinks = PhoneFileServer.listQuickSendLinks()
            Toast.makeText(context, "Instant Send Link created!", Toast.LENGTH_SHORT).show()
        }
    }

    fun copyAndShare(url: String, label: String, openChooser: Boolean = false) {
        if (url.isBlank()) {
            Toast.makeText(context, "Connect to Wi-Fi or Hotspot first.", Toast.LENGTH_SHORT).show()
            return
        }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, url))
        Toast.makeText(context, "Link copied: $url", Toast.LENGTH_SHORT).show()
        if (openChooser) {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, label)
                putExtra(Intent.EXTRA_TEXT, url)
            }
            context.startActivity(Intent.createChooser(shareIntent, label))
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = Color.White,
            border = BorderStroke(1.dp, QlBorder),
            shadowElevation = 8.dp
        ) {
            Column(
                modifier = Modifier
                    .padding(18.dp)
                    .heightIn(max = 620.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text("Instant Share & Dropzone", fontWeight = FontWeight.Bold, fontSize = 17.sp, color = QlInk)
                        Text("Zero-app browser transfer · by LEHA", fontSize = 12.sp, color = QlMuted)
                    }
                    OutlinedButton(onClick = onDismiss, shape = RoundedCornerShape(10.dp)) {
                        Text("Close", fontSize = 12.sp)
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { tab = 0 },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (tab == 0) QlTeal else Color(0xFFF1F5F9),
                            contentColor = if (tab == 0) Color.White else QlInk
                        )
                    ) { Text("Receive Dropzone", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold) }

                    Button(
                        onClick = { tab = 1 },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (tab == 1) QlTeal else Color(0xFFF1F5F9),
                            contentColor = if (tab == 1) Color.White else QlInk
                        )
                    ) { Text("Send Link", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold) }
                }

                if (tab == 0) {
                    Text(
                        "Create a high-speed upload portal so anyone on your Wi-Fi or Hotspot can send you large photos or videos straight from their browser.",
                        fontSize = 12.5.sp,
                        color = QlMuted
                    )
                    OutlinedTextField(
                        value = dzTitle,
                        onValueChange = { dzTitle = it },
                        label = { Text("Dropzone Title") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    )
                    OutlinedTextField(
                        value = dzPin,
                        onValueChange = { dzPin = it },
                        label = { Text("Optional PIN") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    )
                    Button(
                        onClick = {
                            PhoneFileServer.start(context)
                            val dz = PhoneFileServer.createPhoneDropzone(context, dzTitle, 3600L, dzPin)
                            activeDropzones = PhoneFileServer.listPhoneDropzones()
                            val url = PhoneFileServer.buildPhoneShareUrl("/r/${dz.slug}")
                            copyAndShare(url, "LEHA AirLink Dropzone")
                        },
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = QlTeal)
                    ) {
                        Text("Create Instant Dropzone Link & QR", fontWeight = FontWeight.Bold)
                    }

                    activeDropzones.forEach { dz ->
                        val url = PhoneFileServer.buildPhoneShareUrl("/r/${dz.slug}")
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            color = Color(0xFFF8FAFC),
                            border = BorderStroke(1.dp, QlBorder)
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    "${dz.title} · ${dz.receivedCount} file(s) received",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.5.sp,
                                    color = QlInk
                                )
                                if (url.isNotBlank()) {
                                    PeerQrCodeBox(content = url, sizeDp = 148)
                                    Text(url, fontSize = 11.5.sp, color = QlTeal, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                    OutlinedButton(
                                        onClick = { copyAndShare(url, dz.title, openChooser = true) },
                                        modifier = Modifier.weight(1f),
                                        shape = RoundedCornerShape(10.dp)
                                    ) { Text("Share Link", fontSize = 12.sp) }
                                    OutlinedButton(
                                        onClick = {
                                            PhoneFileServer.removePhoneDropzone(dz.slug)
                                            activeDropzones = PhoneFileServer.listPhoneDropzones()
                                        },
                                        modifier = Modifier.weight(1f),
                                        shape = RoundedCornerShape(10.dp)
                                    ) { Text("Close", fontSize = 12.sp, color = Color(0xFFBE123C)) }
                                }
                            }
                        }
                    }
                } else {
                    Text(
                        "Pick one or multiple files to generate an instant download link and QR code hosted directly from this device.",
                        fontSize = 12.5.sp,
                        color = QlMuted
                    )
                    Button(
                        onClick = { sendPicker.launch(arrayOf("*/*")) },
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = QlTeal)
                    ) {
                        Text("Pick Files & Generate Send Link", fontWeight = FontWeight.Bold)
                    }

                    activeSendLinks.forEach { item ->
                        val url = PhoneFileServer.buildPhoneShareUrl("/s/${item.slug}")
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            color = Color(0xFFF8FAFC),
                            border = BorderStroke(1.dp, QlBorder)
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    item.names.firstOrNull().orEmpty() + if (item.names.size > 1) " (+${item.names.size - 1} more)" else "",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.5.sp,
                                    color = QlInk,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (url.isNotBlank()) {
                                    PeerQrCodeBox(content = url, sizeDp = 148)
                                    Text(url, fontSize = 11.5.sp, color = QlTeal, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                    OutlinedButton(
                                        onClick = { copyAndShare(url, "LEHA AirLink File", openChooser = true) },
                                        modifier = Modifier.weight(1f),
                                        shape = RoundedCornerShape(10.dp)
                                    ) { Text("Share Link", fontSize = 12.sp) }
                                    OutlinedButton(
                                        onClick = {
                                            PhoneFileServer.removeQuickSendLink(item.slug)
                                            activeSendLinks = PhoneFileServer.listQuickSendLinks()
                                        },
                                        modifier = Modifier.weight(1f),
                                        shape = RoundedCornerShape(10.dp)
                                    ) { Text("Revoke", fontSize = 12.sp, color = Color(0xFFBE123C)) }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
            }
        }
    }
}
