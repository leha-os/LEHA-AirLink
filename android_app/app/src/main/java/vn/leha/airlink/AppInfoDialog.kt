package vn.leha.airlink

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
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

private val InfoBg = Color(0xFFF2F5F4)
private val InfoCard = Color(0xFFFFFFFF)
private val InfoBorder = Color(0xFFDFE7E5)
private val InfoInk = Color(0xFF0F172A)
private val InfoMuted = Color(0xFF475569)
private val InfoEmerald = Color(0xFF0F766E)
private val InfoMint = Color(0xFFE6F4F1)

private const val Apache-2.0_LICENSE_TEXT = """Apache License 2.0

Copyright © 2026 Le Ha

Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIApache-2.0ED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE."""

/** Render a crisp QR code bitmap using ZXing Core. */
fun generateQrBitmap(content: String, sizePx: Int = 512): Bitmap? {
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
            Text("Chưa có WiFi", fontSize = 12.sp, color = InfoMuted)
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
            shape = RoundedCornerShape(16.dp),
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
                // Brand Identity Lockup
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
                            text = "Phiên bản 1.4.0 (Build 5) · Android",
                            fontSize = 12.5.sp,
                            color = InfoEmerald,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                HorizontalDivider(thickness = 1.dp, color = InfoBorder)

                // Ownership & Protocol Spec Card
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
                        InfoSpecRow("Chủ sở hữu", "LEHA")
                        InfoSpecRow("Giấy phép", "Apache License 2.0 (Copyright 2026 LEHA)")
                        InfoSpecRow("Gói ứng dụng", "vn.leha.airlink")
                        InfoSpecRow("Giao thức", "LEHA-LINK/1.0 (UDP 53410 · TCP 53413)")
                    }
                }

                // Live Runtime & Network Diagnostics Card
                Text(
                    "CHẨN ĐOÁN THIẾT BỊ & DỊCH VỤ P2P",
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
                        InfoSpecRow("Tên thiết bị", deviceName)
                        InfoSpecRow("Định danh", deviceId, monospace = true)
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("LEHA IP", localIp))
                                Toast.makeText(context, "Đã sao chép IP: $localIp", Toast.LENGTH_SHORT).show()
                            },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Địa chỉ IP WiFi", fontSize = 12.5.sp, color = InfoMuted)
                            Text(
                                text = if (localIp.isNotBlank()) localIp else "Chưa kết nối WiFi",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFamily = FontFamily.Monospace,
                                color = InfoEmerald
                            )
                        }
                        InfoStatusRow("Máy chủ P2P (TCP 53413)", p2pServerActive, "Đang chạy", "Tạm dừng")
                        InfoStatusRow("Radar P2P (UDP 53410)", udpDiscoveryActive, "Đang quét ($peerCount)", "Chưa bật")
                        InfoStatusRow("Toàn quyền bộ nhớ", allFilesGranted, "Đã cấp", "Chưa cấp")
                        InfoStatusRow("Điều khiển cảm ứng", accessibilityGranted, "Đã bật", "Chưa bật")
                    }
                }

                // Apache License 2.0 expandable section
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
                        if (showFullLicense) "Ẩn nội dung giấy phép Apache-2.0" else "Xem toàn văn giấy phép Apache-2.0",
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
                            text = Apache-2.0_LICENSE_TEXT,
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
                    Text("Đóng", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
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
