# T&T POS Print Agent

## Kiến trúc

```mermaid
flowchart LR
    UI["Web POS · quản lý và thu ngân"] --> API["Backend Spring Boot"]
    PAY["Thanh toán đã commit · tiền mặt / SePay"] --> API
    KITCHEN["Gửi món / hủy món / chuyển bàn"] --> API
    API --> DB["MySQL · thiết bị, máy in, lệnh in"]
    AGENT["Agent .NET trên máy quầy"] -->|"HTTPS heartbeat, claim, result"| API
    AGENT --> WINDOWS["Windows spooler · USB / máy in Windows / máy tem"]
    AGENT --> LAN["IPv4 nội bộ · ESC/POS TCP"]
    AGENT --> MOCK["Mô phỏng · tệp UTF-8"]
```

Trang Máy in giữ cấu hình theo chi nhánh. Tài khoản quản trị nhà hàng hoặc
quản lý chi nhánh tạo khóa cho từng máy quầy. Khóa hiển thị khi tạo, backend
lưu SHA-256 và Agent bảo vệ khóa bằng DPAPI của tài khoản Windows. Agent chủ
động kết nối ra backend, mặc định heartbeat mỗi 15 giây và lấy lệnh mỗi 3 giây.
Agent nhận dữ liệu phiếu và loại kết nối đã định nghĩa. Việc đọc danh sách máy
Windows dùng câu lệnh cố định nằm trong Agent.

## Chuẩn bị database và bật luồng in

Chạy `docs/sql/2026-12-10-print-management.sql` trên schema của môi trường
đích trước khi phát hành backend mới. Script tạo ba bảng `pos_print_device`,
`pos_printer` và `pos_print_job`, với khóa ngoại đến chi nhánh, thiết bị,
máy in và danh mục món. Dữ liệu nghiệp vụ hiện có được giữ trong các bảng gốc.

Đặt `POS_PRINT_MANAGEMENT_ENABLED=true` trong môi trường backend để bật các
luồng in nghiệp vụ. Khi có máy hóa đơn bật tự in SePay, cửa sổ TT-POS kiosk
đọc cấu hình định tuyến và nhường luồng in tự động cho Agent. Hoàn tất cập nhật
frontend trước khi bật quy tắc này ở quầy.

## Điểm tích hợp

- Thanh toán dùng thời điểm hóa đơn chuyển sang đã thu đủ, nhận biết giao dịch
  SePay đã xác thực bằng dữ liệu thanh toán hiện có. Một khóa theo ID hóa đơn
  ngăn xếp hai lệnh in tự động cho cùng hóa đơn.
- Gửi bếp nhận các dòng vừa chuyển sang chế biến. Có thể gán danh mục hoặc mã
  khu chế biến, tách từng món, và bật phiếu hủy hoặc chuyển bàn. Khi nhiều máy
  khớp, quy tắc cụ thể hơn được ưu tiên.
- Lệnh tự động chỉ được xếp sau khi giao dịch nghiệp vụ commit. Nếu không thể
  tạo lệnh, nhật ký backend ghi lỗi kỹ thuật và thu ngân có thể gửi lại tại quầy.
- Lệnh được gán cho một máy quầy, giao bằng khóa hàng trong transaction. Lệnh
  đã được nhận mà quá thời hạn phản hồi chuyển thành **Chưa xác định**. Người
  vận hành kiểm tra giấy trước khi bấm **In lại**.
- **Đã gửi đến máy in** là phản hồi từ Windows spooler hoặc lần gửi TCP. Người
  dùng xác nhận giấy in thử nếu cần kiểm tra kết quả vật lý.

## API

Tiền tố ví dụ là `/api/v1`. Các đường dẫn quản trị bên dưới thuộc
`/print-management/{branch}`. Mọi thao tác kiểm tra chi nhánh trước khi truy xuất.

| API | Tác vụ |
| --- | --- |
| GET, POST `/devices` | Xem máy quầy và tạo khóa đăng ký |
| DELETE `/devices/{id}` | Thu hồi khóa, tắt máy đã gán |
| GET, POST `/printers` | Danh sách và thêm máy in |
| PUT, DELETE `/printers/{id}` | Sửa và xóa cấu hình |
| POST `/check`, `/test` | Xếp lệnh kiểm tra hoặc in thử |
| GET `/jobs`, POST `/jobs/{id}/reprint` | Lịch sử và in lại |
| GET `/routing` | Xem nhánh có bật định tuyến hóa đơn cho Agent |
| POST `/receipts/{invoiceId}?prebill=true` | Gửi phiếu tạm tính hoặc hóa đơn đến máy quầy |
| POST `/print-agent/heartbeat`, `/print-agent/claim`, `/print-agent/result/{id}` | Agent khai báo thiết bị, nhận việc, trả kết quả bằng khóa riêng |

## Windows và thử nghiệm

Xem thư mục `Restaurant-Frontend/print-agent`. Trên máy build Windows, chạy
`powershell -File .\build-installer.ps1` với .NET SDK 9 và Inno Setup 6.
Bộ cài tạo tại `Restaurant-Frontend/public/downloads/TtPosPrintAgentSetup.exe`
để đóng gói cùng frontend. Bản publish kèm runtime cho Windows x64.
Workflow **Build Windows Print Agent** cũng xuất bộ cài dưới dạng artifact.
Nếu phát hành file từ nơi lưu trữ riêng, đặt `VITE_PRINT_AGENT_DOWNLOAD_URL`
khi build frontend thành URL HTTPS của bộ cài đã kiểm duyệt. Bộ cài hiện tại
chưa có chữ ký phát hành của T&T POS.

1. Mở **Cấu hình → Máy in → Kết nối máy quầy** trên web, đặt tên máy và lấy khóa.
2. Cài Agent, mở **T&T POS Print Agent Setup**, nhập URL HTTPS của web nhân viên
   và dán khóa. Khởi chạy Agent từ Start Menu. Có thể chạy lệnh setup với
   `--autostart --configure-only` để tự mở cùng tài khoản Windows.
3. Thêm máy in theo bốn bước. Máy USB cần driver phù hợp đã đăng ký với Windows.
   Chọn hàng đợi Windows cho máy tem. Với LAN, chọn thiết bị từ cổng in Windows
   đã biết hoặc nhập IPv4 nội bộ và cổng của máy tương thích ESC/POS raster.
4. Chạy **Kiểm tra kết nối**, **In thử** và xác nhận giấy khi kiểm tra máy thật.
5. Để mô phỏng, chạy `TtPos.PrintAgent.exe --setup --simulate` trên tài khoản
   Windows thử nghiệm và chọn **T&T POS Virtual Printer**. Phiếu được ghi
   vào `%LOCALAPPDATA%\TT-POS\PrintAgentSimulation\simulation` và trạng thái là **Mô phỏng**.
   Dùng token và chi nhánh thử nghiệm riêng.

Trạng thái của driver lấy từ hàng đợi Windows. Việc cài driver dùng bộ cài
chính hãng trực tiếp trên máy. Cần thiết bị thật để xác minh model, cắt giấy,
chiều dài tem, trạng thái hết giấy và kết quả in vật lý. Khổ tem theo chiều
dài, mẫu in tùy chỉnh và giao thức tem trực tiếp chưa có trong bản này.

- Danh sách LAN lấy từ các cổng máy in mà Windows biết. Có thể nhập IP thủ công
  cho máy mới.
- Phiếu in qua Agent dùng mẫu văn bản nội bộ. Phiếu tạm tính có VietQR hiện
  in qua nút **In tạm tính có QR** của trình duyệt.
- Mỗi cấu hình máy in trỏ đến một máy quầy. Một máy in LAN có thể nhận các lệnh
  được gửi từ nhiều thiết bị bán hàng qua một máy quầy phụ trách.

## Thay đổi mã nguồn

- Backend thêm `PrintManagementController.java`, `PrintAgentController.java`,
  `services/printing/{PrintConfiguration,PrintStore,PrintEvents}.java`,
  `PrintStoreTest.java`, `PrintEventsTest.java` và migration SQL ở trên.
- Backend cập nhật `SecurityConfig.java`, `KitchenTicketController.java`,
  `KitchenTicketServiceImpl.java`, `PaymentServiceImpl.java`,
  `TableSessionServiceImpl.java`, `application.properties`, Compose và danh
  sách file migration theo dõi trong Git.
- Frontend bổ sung `pages/printer-settings/{index,ManagedPrinters,PrinterWizard,managed-api}`
  và `lib/print-at-counter.tsx`. Các điểm tích hợp nằm ở router, cấu hình nhà hàng và
  chi nhánh, chi tiết đơn, trang hóa đơn, trang tạm tính QR và terminal SePay.
  `receipt-terminal.ts` và `open-pos-print.ps1` quản lý luồng in kiosk. Kiểm thử giao diện
  nằm trong `tests/qr/{managed-printers,invoice-print}.spec.ts`, cùng cấu hình Vite và CI.
- Thư mục `print-agent` chứa project .NET, kiểm tra driver Windows, kết nối
  LAN, bộ render ESC/POS, bảo vệ khóa và script build bộ cài.
