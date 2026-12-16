# LEHA AirLink v1.0.0

**LEHA AirLink** là bộ phần mềm truyền tải tệp tốc độ cao qua LAN/WiFi, cầu nối di động qua QR, và tích hợp trực tiếp vào **Menu Chia sẻ (Share)** trên cả **Windows (.exe)** lẫn **Android (.apk)** để thay thế tốc độ chậm của Quick Share.

- **Phiên bản:** `1.0.0`
- **Chủ sở hữu:** `LEHA`
- **Giấy phép:** `MIT License` (`Copyright (c) 2026 LEHA`)
- **Giao thức:** `LEHA-LINK/1.0` (`UDP 53410` · `TCP 53411` · `Mobile HTTP 53412` · `Relay 53420`)

## 1. Cài đặt kiểu App hệ thống trên Windows (`.exe`)

- **Chạy ngay không cần build:** Nhấp đúp **`Install_System_App.bat`** để gắn vào Start Menu, tự chạy nền cùng Windows, menu chuột phải (`Gửi nhanh qua LEHA AirLink`) và mục `Send to`.
- **Đóng gói file `.exe` độc lập:**
  1. Chạy **`build_exe.bat`** → tạo ra `dist\LEHA_AirLink.exe` có nhúng sẵn icon `.ico`.
  2. Chạy **`Install_System_App.bat`** → tự sao chép vào `%LocalAppData%\LEHA_AirLink\LEHA_AirLink.exe` và đăng ký toàn bộ menu Share + Start Menu + chạy nền.
  3. Từ giờ có thể chuột phải tệp/thư mục, dùng `Send to → LEHA AirLink`, hoặc kéo thả tệp thẳng vào icon `LEHA_AirLink.exe`.

## 2. Cài đặt Direct Share trên Android (`.apk`)

- Thư mục **`android_app/`** chứa ứng dụng Android Kotlin hỗ trợ **Android Direct Share (`shortcuts.xml` + `ShortcutManagerCompat`)**:
  - Ghép đôi 1 lần duy nhất (trao đổi token sang khóa vĩnh viễn qua `/api/pair`, không bao giờ phải quét lại mã QR ngay cả khi PC đổi IP WiFi — tự dò lại qua UDP `53410`).
  - Tự đẩy máy tính của bạn lên **hàng Direct Share đầu tiên** trong menu Share của Samsung / Android.
  - Hỗ trợ gửi cùng lúc hàng chục ảnh/video gốc lẫn chia sẻ đường dẫn/văn bản từ Zalo, Chrome sang PC.
- **Cách build cả `.exe` lẫn `.apk` miễn phí không cần cài Android Studio:**
  - Tải thư mục dự án lên một repo GitHub cá nhân → vào tab **Actions** → chạy **Build LEHA AirLink v1.0.0 (Windows EXE + Android APK)** để tải ngay cả `LEHA_AirLink.exe` lẫn `app-debug.apk`.
- **Ghim cố định lên vị trí #1 trên Samsung One UI:** Khi bấm nút **Chia sẻ (Share)** trong Bộ sưu tập ảnh, nhấn giữ biểu tượng **LEHA AirLink** → chọn **Ghim (Pin)**.

---

Personal project by Le Ha
