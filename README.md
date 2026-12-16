# LEHA AirLink v1.0.0

Hệ thống kết nối và đồng bộ đa thiết bị (Laptop Windows, điện thoại Android, máy tính bảng Android) hoạt động song song trong cùng mạng nội bộ hoặc từ xa qua đường hầm HTTPS.

- **Tác giả:** `LEHA`
- **Phiên bản:** `1.0.0`
- **Giấy phép:** `MIT License` (`Copyright (c) 2026 LEHA`)

## Tính năng chính

- **Đồng bộ đa thiết bị (Mesh 3+ máy cùng lúc):** Tự động đồng bộ danh sách thiết bị (PC, điện thoại, máy tính bảng), Clipboard hai chiều và truyền tệp trực tiếp giữa mọi máy.
- **Gửi tệp Offline (Store-and-Forward):** Gửi tệp trực tiếp tới máy đang tắt hoặc ngoại tuyến; ngay khi máy đích mở lên, tệp tự động tải về Bộ sưu tập/Thư mục nhận và hiển thị thông báo trên hệ thống.
- **Remote PC & Điều khiển Android toàn quyền:**
  - Luồng hình ảnh MJPEG độ trễ thấp tích hợp con trỏ chuột thật (Win32 BitBlt), 4 mức chất lượng (`Siêu mượt`, `Cân bằng`, `Rõ nét HD`, `Siêu nét`), đa màn hình, phóng to 400%, chạm trực tiếp/chuột ảo/kéo chọn, bàn phím tiếng Việt, chat và gửi tệp ngay trong phiên.
  - Hỗ trợ điều khiển trực tiếp giữa điện thoại và máy tính bảng qua WiFi (`MediaProjection` + `AccessibilityService`) và phản chiếu 60fps trên PC (`scrcpy`/`ADB`).
- **Màn hình phụ mở rộng (Extend Screen):** Chế độ toàn màn hình ngang chuyên dụng cho máy tính bảng (Tab S9/Z Fold) kết hợp chuyển chế độ hiển thị Windows (`Extend`/`Clone`) và trình hỗ trợ cài đặt Virtual Display Driver (`Install_Virtual_Display.bat`).
- **Wake-on-LAN (WOL):** Tự lưu địa chỉ MAC máy tính để bật nguồn từ xa ngay từ máy tính bảng hoặc điện thoại.

## Triển khai

- **Windows:** Chạy `Setup_Windows_Share.vbs` rồi mở `LEHA AirLink` (hoặc `LEHA_AirLink_Admin.vbs` khi cần điều khiển các cửa sổ chạy quyền Quản trị viên). Xuất file `.exe` bằng `BUILD_WINDOWS_EXE.bat`.
- **Android (Điện thoại & Máy tính bảng):** Mở `android_app/` trong Android Studio hoặc chạy `.github/workflows/build-release.yml` để xuất `LEHA_AirLink_v1.0.0.apk`.

---

Personal project by Le Ha
