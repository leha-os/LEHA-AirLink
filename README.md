# LEHA AirLink v1.0.0

Phần mềm truyền tải tệp mạng nội bộ, quản lý thư mục hai chiều PC/Di động, điều khiển máy tính từ xa và Wake-on-LAN.

- **Tác giả:** `LEHA`
- **Phiên bản:** `1.0.0`
- **Giấy phép:** `MIT License` (`Copyright (c) 2026 LEHA`)

## Tính năng chính

- **Truyền tải tốc độ cao:** Luồng TCP 1 MB/khối (512 KB đa luồng trên Android) tối ưu `TCP_NODELAY` và bộ đệm 4 MB. Tự động tải và lưu thẳng ảnh/video vào Bộ sưu tập điện thoại (`MediaStore`).
- **Quản lý thư mục hai chiều:** Điện thoại duyệt/xem/tải ổ đĩa máy tính; máy tính duyệt, xem trước và chép tệp trực tiếp vào thư mục điện thoại.
- **Remote PC toàn quyền:** Xem màn hình PC trực tiếp, bàn di chuột, nhập văn bản tiếng Việt, phím tắt, quản lý nguồn (Khóa, Ngủ, Tắt màn hình, Khởi động lại, Tắt máy), điều khiển âm thanh/media và đồng bộ Clipboard hai chiều.
- **Wake-on-LAN:** Tự lưu địa chỉ MAC các máy trong mạng nội bộ và gửi gói đánh thức UDP từ điện thoại hoặc máy tính.
- **Điều khiển màn hình Android trên PC:** Phản chiếu và thao tác trực tiếp Android qua USB hoặc WiFi không dây (`scrcpy`/`ADB`).
- **Truy cập từ xa HTTPS:** Tạo đường hầm HTTPS và mã QR truy cập ngoài mạng LAN ngay trong giao diện.

## Triển khai & Đóng gói

- **Chạy trực tiếp trên Windows:** Chạy `Setup_Windows_Share.vbs` để tạo lối tắt Desktop và menu chuột phải Explorer, sau đó mở `LEHA AirLink`.
- **Xuất Windows `.exe`:** Chạy `BUILD_WINDOWS_EXE.bat` (`dist/LEHA_AirLink.exe`).
- **Xuất Android `.apk`:** Mở `android_app/` trong Android Studio hoặc chạy workflow `.github/workflows/build-release.yml`.

---

Personal project by Le Ha
