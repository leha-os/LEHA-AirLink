package vn.leha.airlink

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.io.File
import java.io.FileOutputStream

private val InfoBg = Color(0xFFF2F5F4)
private val InfoCard = Color(0xFFFFFFFF)
private val InfoBorder = Color(0xFFDFE7E5)
private val InfoInk = Color(0xFF0F172A)
private val InfoMuted = Color(0xFF475569)
private val InfoEmerald = Color(0xFF0F766E)
private val InfoMint = Color(0xFFE6F4F1)

private const val APACHE_LICENSE_TEXT = """Apache License
Version 2.0, January 2004
http://www.apache.org/licenses/

Copyright © 2026 Le Ha

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License."""

/** Render a crisp QR code bitmap using ZXing Core. */
fun generateQrBitmap(content: String, sizePx: Int = 640): Bitmap? {
    if (content.isBlank()) return null
    return try {
        val hints = mapOf(EncodeHintType.MARGIN to 1)
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val w = matrix.width
        val h = matrix.height
        val pixels = IntArray(w * h)
        val dark = 0xFF0F172A.toInt()
        val light = 0xFFFFFFFF.toInt()
        for (y in 0 until h) {
            val rowOffset = y * w
            for (x in 0 until w) {
                pixels[rowOffset + x] = if (matrix.get(x, y)) dark else light
            }
        }
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, w, 0, 0, w, h)
        }
    } catch (_: Exception) {
        null
    }
}

/** Render a branded high-resolution QR card and save it directly into the device Gallery (Pictures/LEHA AirLink). */
fun saveQrCardToGallery(context: Context, content: String, title: String = "LEHA AirLink"): Boolean {
    val qr = generateQrBitmap(content, 760) ?: return false
    val cardW = 1024
    val cardH = 1260
    val card = Bitmap.createBitmap(cardW, cardH, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(card)

    // Clean light background with subtle border
    canvas.drawColor(0xFFF4F8F7.toInt())
    val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFCCE3DF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }
    val rect = RectF(44f, 44f, cardW - 44f, cardH - 44f)
    canvas.drawRoundRect(rect, 48f, 48f, bgPaint)
    canvas.drawRoundRect(rect, 48f, 48f, borderPaint)

    val brandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF0F766E.toInt()
        textSize = 36f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF0F172A.toInt()
        textSize = 52f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    val urlPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF475569.toInt()
        textSize = 30f
        textAlign = Paint.Align.CENTER
    }
    val footPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF64748B.toInt()
        textSize = 26f
        textAlign = Paint.Align.CENTER
    }

    canvas.drawText("LEHA AirLink · by LEHA", cardW / 2f, 134f, brandPaint)
    val safeTitle = if (title.length > 28) title.take(27) + "…" else title
    canvas.drawText(safeTitle, cardW / 2f, 206f, titlePaint)

    // Draw QR code centered
    val qrLeft = (cardW - qr.width) / 2f
    val qrTop = 258f
    canvas.drawBitmap(qr, qrLeft, qrTop, null)

    val safeUrl = if (content.length > 48) content.take(47) + "…" else content
    canvas.drawText(safeUrl, cardW / 2f, 1086f, urlPaint)
    canvas.drawText("Scan with any phone camera · No app required", cardW / 2f, 1148f, footPaint)

    val cleanSlug = title.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(24).ifBlank { "QR" }
    val fileName = "LEHA_AirLink_${cleanSlug}_${System.currentTimeMillis() % 100000}.png"

    return try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/LEHA AirLink")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: return false
            resolver.openOutputStream(uri)?.use { out ->
                card.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.flush()
            } ?: return false
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            true
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "LEHA AirLink").apply { mkdirs() }
            val outFile = File(dir, fileName)
            FileOutputStream(outFile).use { fos ->
                card.compress(Bitmap.CompressFormat.PNG, 100, fos)
                fos.flush()
            }
            MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), arrayOf("image/png"), null)
            true
        }
    } catch (_: Exception) {
        false
    } finally {
        qr.recycle()
        card.recycle()
    }
}

@Composable
fun PeerQrCodeBox(
    content: String,
    sizeDp: Int = 168
) {
    val bmp = remember(content) { generateQrBitmap(content, 512) }
    Box(
        modifier = Modifier
            .size(sizeDp.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color.White)
            .border(1.dp, InfoBorder, RoundedCornerShape(14.dp))
            .padding(8.dp),
        contentAlignment = Alignment.Center
    ) {
        if (bmp != null) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = "P2P QR Code",
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Text("Connect Wi-Fi", fontSize = 12.sp, color = InfoMuted)
        }
    }
}

@Composable
fun AppInfoAndLicenseDialog(
    localIp: String,
    deviceName: String,
    deviceId: String,
    p2pServerActive: Boolean,
    udpDiscoveryActive: Boolean,
    peerCount: Int,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var showFullLicense by remember { mutableStateOf(false) }
    val allFilesGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else true
    val accessibilityGranted = LehaRemoteAccessibilityService.isEnabled()

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = InfoCard,
            border = BorderStroke(1.dp, InfoBorder),
            shadowElevation = 6.dp
        ) {
            Column(
                modifier = Modifier
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    LehaBrandMark(modifier = Modifier.size(48.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "LEHA AirLink",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            color = InfoInk
                        )
                        Text(
                            text = "Version 1.5.0 (Build 150) · by LEHA",
                            fontSize = 12.5.sp,
                            color = InfoEmerald,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                HorizontalDivider(thickness = 1.dp, color = InfoBorder)

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = InfoBg,
                    border = BorderStroke(1.dp, InfoBorder)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        InfoSpecRow("Publisher", "LEHA (Copyright © 2026 Le Ha)")
                        InfoSpecRow("License", "Apache License 2.0")
                        InfoSpecRow("Package", "vn.leha.airlink")
                        InfoSpecRow("Protocol", "LEHA-LINK/1.0 (UDP 53410 · TCP 53413 · BLE · mDNS)")
                    }
                }

                Text(
                    "DEVICE & P2P RADAR DIAGNOSTICS",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.7.sp,
                    color = Color(0xFF64748B)
                )

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = InfoBg,
                    border = BorderStroke(1.dp, InfoBorder)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        InfoSpecRow("Device Name", deviceName)
                        InfoSpecRow("Device ID", deviceId, monospace = true)
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("LEHA IP", localIp))
                                Toast.makeText(context, "Copied IP: $localIp", Toast.LENGTH_SHORT).show()
                            },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Wi-Fi IP Address", fontSize = 12.5.sp, color = InfoMuted)
                            Text(
                                text = if (localIp.isNotBlank()) localIp else "Not connected",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFamily = FontFamily.Monospace,
                                color = InfoEmerald
                            )
                        }
                        InfoStatusRow("P2P Server (TCP 53413)", p2pServerActive, "Running", "Stopped")
                        InfoStatusRow("P2P Radar (UDP + BLE + mDNS)", udpDiscoveryActive, "Active ($peerCount)", "Inactive")
                        InfoStatusRow("All Files Access", allFilesGranted, "Granted", "Required")
                        InfoStatusRow("Remote Touch Control", accessibilityGranted, "Enabled", "Off")
                    }
                }

                OutlinedButton(
                    onClick = { showFullLicense = !showFullLicense },
                    modifier = Modifier.fillMaxWidth().height(42.dp),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, InfoBorder),
                    colors = ButtonDefaults.outlinedButtonColors(containerColor = InfoCard, contentColor = InfoInk)
                ) {
                    Icon(Icons.Outlined.Gavel, contentDescription = null, modifier = Modifier.size(16.dp), tint = InfoEmerald)
                    Spacer(Modifier.width(7.dp))
                    Text(
                        if (showFullLicense) "Hide Apache-2.0 License" else "View Apache-2.0 License",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }

                if (showFullLicense) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = InfoBg,
                        border = BorderStroke(1.dp, InfoBorder)
                    ) {
                        Text(
                            text = APACHE_LICENSE_TEXT,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            color = InfoMuted,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }

                Button(
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = InfoEmerald, contentColor = Color.White),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp)
                ) {
                    Text("Close", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                }
            }
        }
    }
}

@Composable
private fun InfoSpecRow(label: String, value: String, monospace: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 12.5.sp, color = InfoMuted)
        Spacer(Modifier.width(8.dp))
        Text(
            text = value,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
            color = InfoInk
        )
    }
}

@Composable
private fun InfoStatusRow(label: String, ok: Boolean, okText: String, offText: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 12.5.sp, color = InfoMuted)
        Surface(
            shape = RoundedCornerShape(99.dp),
            color = if (ok) InfoMint else Color(0xFFE9EEEC)
        ) {
            Text(
                text = if (ok) okText else offText,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (ok) InfoEmerald else InfoMuted,
                modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
            )
        }
    }
}
