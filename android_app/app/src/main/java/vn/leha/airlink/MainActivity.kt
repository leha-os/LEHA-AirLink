package vn.leha.airlink

import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var urlInput: EditText
    private lateinit var pairedListText: TextView
    private lateinit var statusText: TextView

    private val pickFilesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) uploadBatch(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = (20 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }

        val title = TextView(this).apply {
            text = "LEHA AirLink v1.0.0"
            textSize = 22f
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        val subtitle = TextView(this).apply {
            text = "Ghép đôi 1 lần duy nhất bằng link QR từ máy tính. Sau khi ghép đôi, LEHA AirLink sẽ tự ghim lối tắt Direct Share lên hàng đầu menu Chia sẻ (Share) của điện thoại — gửi ảnh/video tức thì qua WiFi, nhanh hơn hẳn Quick Share."
            setPadding(0, 10, 0, 18)
        }

        urlInput = EditText(this).apply {
            hint = "Dán link từ tab Cầu nối Di động (vd http://192.168.0.113:53412/?t=...)"
            setSingleLine(true)
        }

        val pairBtn = Button(this).apply {
            text = "Ghép đôi vĩnh viễn & Bật Direct Share"
            setOnClickListener { pairNow() }
        }

        val scanBtn = Button(this).apply {
            text = "Quét máy tính LEHA trên WiFi"
            setOnClickListener { scanLan() }
        }

        val sendBtn = Button(this).apply {
            text = "Chọn Ảnh / Video / Tệp gửi ngay"
            setOnClickListener { pickFilesLauncher.launch(arrayOf("*/*")) }
        }

        pairedListText = TextView(this).apply {
            setPadding(0, 18, 0, 8)
        }

        val pinTip = TextView(this).apply {
            text = "Mẹo Samsung / Android: Khi bấm nút Chia sẻ (Share) trong Thư viện ảnh, nhấn giữ biểu tượng LEHA AirLink → chọn Ghim (Pin) để nó luôn nằm đầu tiên thay cho Quick Share."
            setPadding(0, 12, 0, 12)
        }

        statusText = TextView(this).apply {
            text = "Sẵn sàng."
            setPadding(0, 8, 0, 0)
        }

        root.addView(title)
        root.addView(subtitle)
        root.addView(urlInput)
        root.addView(pairBtn)
        root.addView(scanBtn)
        root.addView(sendBtn)
        root.addView(pairedListText)
        root.addView(pinTip)
        root.addView(statusText)

        setContentView(ScrollView(this).apply { addView(root) })
        LanBridgeClient.publishDirectShareShortcuts(this)
        refreshPairedView()
    }

    private fun refreshPairedView() {
        val hosts = LanBridgeClient.getPairedHosts(this)
        pairedListText.text = if (hosts.isEmpty()) {
            "Chưa có máy tính nào được ghép đôi."
        } else {
            "Máy tính đã ghép đôi (tự hiện trên Direct Share):\n" +
                hosts.joinToString("\n") { "• ${it.name} (${it.ip}:${it.mobilePort})" }
        }
    }

    private fun pairNow() {
        val raw = urlInput.text.toString().trim()
        if (raw.isBlank()) {
            Toast.makeText(this, "Vui lòng dán đường dẫn QR có kèm ?t=... từ máy tính.", Toast.LENGTH_SHORT).show()
            return
        }
        statusText.text = "Đang xác thực ghép đôi vĩnh viễn với máy tính..."
        lifecycleScope.launch {
            val res = LanBridgeClient.pairWithQrUrl(this@MainActivity, raw)
            if (res.isSuccess) {
                val host = res.getOrThrow()
                urlInput.setText("")
                refreshPairedView()
                statusText.text = "Đã ghép đôi vĩnh viễn với ${host.name}! Từ giờ bạn chỉ cần bấm Share trực tiếp từ Thư viện."
                Toast.makeText(this@MainActivity, "Ghép đôi thành công: ${host.name}", Toast.LENGTH_LONG).show()
            } else {
                statusText.text = "Lỗi ghép đôi: ${res.exceptionOrNull()?.message}"
            }
        }
    }

    private fun scanLan() {
        statusText.text = "Đang quét máy tính LEHA AirLink trong mạng WiFi (UDP 53410)..."
        lifecycleScope.launch {
            val hosts = LanBridgeClient.discoverHosts()
            statusText.text = if (hosts.isEmpty()) {
                "Chưa thấy máy tính nào. Hãy mở LEHA AirLink trên PC cùng WiFi."
            } else {
                "Đã tìm thấy:\n" + hosts.joinToString("\n") { "• ${it.name} — http://${it.ip}:${it.mobilePort}/?t=..." }
            }
        }
    }

    private fun uploadBatch(uris: List<Uri>) {
        val saved = LanBridgeClient.getPreferredHost(this)
        if (saved == null) {
            Toast.makeText(this, "Hãy ghép đôi với máy tính 1 lần trước khi gửi.", Toast.LENGTH_LONG).show()
            return
        }
        lifecycleScope.launch {
            statusText.text = "Đang kết nối tới ${saved.name}..."
            val live = LanBridgeClient.resolveLiveHost(this@MainActivity, saved)
            var ok = 0
            for ((idx, uri) in uris.withIndex()) {
                val res = LanBridgeClient.uploadUri(this@MainActivity, live, uri) { pct ->
                    runOnUiThread {
                        statusText.text = "Đang gửi ${idx + 1}/${uris.size} tới ${live.name}: $pct%"
                    }
                }
                if (res.isSuccess) ok += 1
            }
            statusText.text = "Hoàn tất gửi $ok/${uris.size} tệp tới ${live.name}!"
        }
    }
}
