# Điều tra cảnh báo bất thường

## Chạy thử trên máy local

1. Chọn schema MySQL mà backend đang sử dụng. Chạy toàn bộ [migration điều tra](../deploy/sql/anomaly-investigation.sql) một lần.
2. Trong thư mục backend, chạy `./gradlew.bat bootRun`. Trong thư mục frontend, chạy `npm run dev`.
3. Đăng nhập bằng tài khoản có quyền **Xem báo cáo** ở chi nhánh. Vào **Báo cáo → Theo thời gian**, chọn khoảng ngày có cảnh báo và bấm **Điều tra bằng AI**.
4. Màn hình hiển thị kết luận, bằng chứng, giới hạn dữ liệu và lịch sử gọi công cụ. Nếu thiếu khóa Gemini, tính năng vẫn chạy và hiện **Phân tích theo quy tắc**.

Để thử ca chiết khấu, chọn ngày có hóa đơn đã thanh toán với mức giảm tay từ 15% tiền hàng hoặc 100.000 đồng. Fixture JUnit dựng một hóa đơn 400.000 đồng có chiết khấu tay 120.000 đồng. Có thể tìm ID cảnh báo thật từ API cũ trước khi gọi API mới.

```powershell
$headers = @{ Authorization = "Bearer $env:TTPOS_ACCESS_TOKEN" }
$base = 'http://localhost:8080/api/v1/reports/anomalies'
$from = '2026-12-08T00:00:00'
$to = '2026-12-08T23:59:59'
$branch = 1
$alerts = Invoke-RestMethod "${base}?branchIds=$branch&from=$from&to=$to" -Headers $headers
$alert = $alerts.data.alerts | Where-Object type -eq 'SUSPICIOUS_DISCOUNT' | Select-Object -First 1
if (!$alert) { throw 'Chọn khoảng ngày có cảnh báo chiết khấu trước khi chạy.' }
$body = @{ branchIds = @($branch); from = $from; to = $to; alertId = $alert.id } | ConvertTo-Json
$job = Invoke-RestMethod "$base/investigate" -Method Post -Headers $headers -ContentType 'application/json' -Body $body
Invoke-RestMethod "$base/investigations/$($job.data.investigationId)" -Headers $headers
Invoke-RestMethod "$base/investigations?branchIds=$branch&from=$from&to=$to" -Headers $headers
```

Đổi chi nhánh, thời gian và cổng tùy môi trường. API POST trả HTTP 202. GET trả `RUNNING`, `DONE` hoặc `FAILED`. Trình duyệt tự cập nhật kết quả đang chạy. Một yêu cầu trùng cảnh báo, khoảng ngày và loại kích hoạt dùng lại kết quả. Nếu lượt thủ công đã lỗi, có thể thử lại.

## Cấu hình

- `GEMINI_API_KEY` và `GEMINI_MODEL` dùng cho Gemini. Client điều tra truyền khóa qua header `x-goog-api-key` và giữ toàn bộ nội dung của lượt model trước trong lịch sử function calling.
- `ANOMALY_AGENT_ENABLED=false` dùng riêng chế độ theo quy tắc. Giới hạn bước, lượt gọi công cụ, thời gian và hạn mức Gemini theo nhà hàng đặt trong `application.properties`.
- `ANOMALY_AGENT_SCHEDULER_ENABLED=true` bật quét ngày hôm trước lúc 00:10 giờ Việt Nam. Mặc định tắt. Lịch mặc định chọn tối đa 5 cảnh báo nghiêm trọng mỗi lượt.
- `DISCORD_ANOMALY_WEBHOOK_URL` mặc định trống. Khi cấu hình, chỉ gửi kết quả nghiêm trọng cần kiểm tra. Nội dung gồm mã chi nhánh, loại cảnh báo, tình trạng và tóm tắt do server dựng. URL webhook của SePay vẫn dùng cấu hình riêng.

Các công cụ chỉ đọc được triển khai bằng câu SQL cố định và tham số ràng buộc. Agent chỉ đọc chi nhánh của cảnh báo đã qua kiểm quyền, kể cả khi báo cáo đang chọn nhiều chi nhánh. Các câu mô tả bằng chứng do server dựng từ dữ liệu truy vấn. Ghi chú và lý do dạng tự do được giữ trong hệ thống để người có quyền đối chiếu trực tiếp. Công cụ trả mã lý do của dòng món nếu dữ liệu có lưu. Tỷ lệ hủy của nhân viên lấy trên các dòng thuộc đơn do nhân viên tạo và được hiển thị cùng số lượt hủy mà nhân viên thực hiện. Hai chỉ số có mẫu số khác nhau.

Endpoint báo cáo cũ giữ hành vi hiện tại. Agent có luồng dựng lại cảnh báo riêng, dùng cùng điều kiện phát hiện và bỏ qua bước viết diễn giải AI cũ. Các công cụ phục vụ điều tra không thay đổi hóa đơn, chiết khấu, đơn hàng hoặc tài khoản.

## Vị trí mã nguồn

- Backend `controllers/AnomalyInvestigationController.java` và `services/anomaly/` chứa API, luồng chạy nền, client Gemini, công cụ đọc, bảng lưu kết quả và gửi Discord.
- Backend `services/AnomalyDetectionService.java` và `services/impl/AnomalyDetectionServiceImpl.java` cung cấp bộ phát hiện cảnh báo dùng trong luồng điều tra.
- Frontend `features/shared/reports/components/` chứa nút và bảng kết quả. Hợp đồng API ở `api/reports.api.ts`, kiểu dữ liệu ở `types/models/reports.ts` và khóa cache ở `lib/query-keys.ts`.
- Fixture và kiểm thử backend nằm trong `src/test/java/com/group/restaurant/services/anomaly/`.

Tài liệu giao thức [Gemini function calling](https://ai.google.dev/gemini-api/docs/function-calling) và [GenerateContent API](https://ai.google.dev/api/generate-content).

