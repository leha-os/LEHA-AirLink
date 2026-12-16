# LEHA AirLink v1.0.0 — Bộ công cụ truyền tải & kết nối đa năng

**LEHA AirLink** là bộ phần mềm trọn vẹn cho cá nhân kết nối **Máy tính ⇄ Điện thoại ⇄ Máy tính** cả trong mạng WiFi/LAN lẫn từ xa qua Internet 4G/5G:

- **Chủ sở hữu:** `LEHA` · **Phiên bản:** `1.0.0` · **Giấy phép:** `MIT License` (`Copyright (c) 2026 LEHA`)

## Các tính năng trọn vẹn đã tích hợp sẵn

1. **Gửi & Duyệt từ xa qua Internet 4G/5G (1 chạm ngay trong app):**
   - Trong mục **Cầu nối Di động**, bật công tắc **Gửi & Duyệt từ xa qua Internet (4G/5G)** — phần mềm tự động khởi tạo đường hầm mã hóa **HTTPS** và sinh mã QR từ xa ngay trên giao diện mà không cần mở port modem hay gõ lệnh.
2. **Truyền tải nội bộ LAN tốc độ cao (`UDP 53410` / `TCP 53411`):**
   - Kéo thả, chọn tệp/thư mục, dán `Ctrl+V` hoặc chuột phải Explorer → **Gửi nhanh qua LEHA AirLink**.
3. **Trình duyệt thư mục & tệp 2 chiều (PC ⇄ Điện thoại):**
   - Điện thoại duyệt ổ đĩa máy tính, xem ảnh, phát video có tua (HTTP 206 Range), tải tệp hoặc tải ngược tệp vào đúng thư mục PC.
   - Máy tính duyệt cây thư mục điện thoại (**Duyệt tệp ĐT**), xem nhanh ảnh/video/PDF và tải về PC.
4. **Tiện ích Pro (Clipboard 2 chiều, Chụp màn hình & Điều khiển PC từ xa):**
   - Đồng bộ văn bản, đường dẫn, mã OTP hai chiều giữa PC và Điện thoại.
   - Bấm 1 nút **Chụp màn hình gửi ĐT** trên PC để chụp toàn màn hình và để sẵn cho điện thoại tải ngay.
   - Điều khiển PC từ điện thoại: **Khóa màn hình PC**, **Tắt/Bật tiếng**, **Tăng/Giảm âm lượng**, **Play/Pause/Next/Prev**.
5. **Ứng dụng Android Jetpack Compose Material 3 (`android_app/`):**
   - Giao diện hiện đại với nút **Quét QR** tích hợp sẵn, thanh điều hướng 4 tab (*Truyền tệp*, *Duyệt PC*, *Tiện ích*, *Chia sẻ ĐT*) và tích hợp sẵn vào menu **Chia sẻ (Share)** của hệ thống Android.

## Xuất file cài đặt độc lập (`.exe` và `.apk`)

- **Chạy ngay trên Windows (không cần biên dịch):** Nhấp đúp **`Setup_Windows_Share.vbs`** để tạo biểu tượng Desktop có logo `.ico` và gắn menu chuột phải, sau đó mở **LEHA AirLink** từ Desktop.
- **Xuất file `LEHA_AirLink.exe` trên Windows:** Chạy **`BUILD_WINDOWS_EXE.bat`** để xuất 1 file duy nhất `dist/LEHA_AirLink.exe` có nhúng sẵn icon LEHA.
- **Build tự động cả `.exe` lẫn `.apk` trên GitHub (không cần cài Android Studio):** Đẩy thư mục dự án lên repo GitHub cá nhân và chạy workflow **Build LEHA AirLink EXE & APK** trong `.github/workflows/build-release.yml` để tải về cả `LEHA_AirLink.exe` và `LEHA_AirLink_v1.0.0.apk`.

---

Personal project by Le Ha
