# Trợ lý AI cho Thực đơn và Khuyến mãi

Chạy [migration ai_pending_action](sql/2026-12-09-ai-pending-action.sql) trên schema
MySQL mà backend sử dụng. Áp dụng riêng trên local và EC2 nếu dùng hai cơ sở dữ
liệu khác nhau. Chạy thêm [migration lịch sử](sql/2026-12-09-ai-assistant-history.sql)
trước khi bật phiên bản có lịch sử. Lịch sử chỉ chủ tài khoản xem được, mặc định
lưu 90 ngày. Các cấu hình là `ai.assistant.history-retention-days`,
`ai.assistant.history-cleanup-enabled`, `ai.assistant.max-conversations-per-account`
và `ai.assistant.max-messages-per-conversation`.
Chat tự do dùng `GEMINI_API_KEY` và `AI_ASSISTANT_MODEL` của backend.
Khi biến model chưa được đặt, trợ lý dùng `gemini-3.1-flash-lite`. Đặt
`AI_ASSISTANT_ENABLED=false` trong môi trường tiến trình backend để tắt tính
năng, kể cả xác nhận và hủy.

Quản trị nhà hàng có thể đọc dữ liệu toàn nhà hàng. Quản lý chi nhánh đọc thực
đơn và khuyến mãi đang áp dụng trong các chi nhánh được phân công. Một yêu cầu
đổi giới hạn cần nêu tên, mã hoặc ID của chương trình cùng số lượt mới.

Trợ lý cho phép đổi giới hạn của các trạng thái mà màn Khuyến mãi hiện có cho
phép chỉnh sửa, kể cả chương trình hết hạn hoặc ngừng áp dụng. Giới hạn phải có
sẵn, khác giá trị cũ và đủ cho số lượt đã dùng. Thẻ hết hạn sau 5 phút mặc định.
Hệ thống đánh dấu thẻ hết hạn khi xử lý thẻ hoặc đề xuất yêu cầu mới.

`Promotion.version` là phiên bản khóa lạc quan của JPA. Câu lệnh cập nhật kiểm
tra phiên bản và giới hạn cũ, cập nhật đúng giới hạn, rồi tăng phiên bản. Số lượt
đã dùng được kiểm tra lại ngay trong câu lệnh cập nhật. Nhật ký được ghi trong
cùng giao dịch.

## Thử API

Dùng token của đúng vai trò và thay mã khuyến mãi bằng mã có trong nhà hàng.

```bash
BASE=http://localhost:8080/api/v1

CLIENT_ID=$(uuidgen)
curl -sS "$BASE/ai-assistant/chat" \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d "{\"message\":\"Có khuyến mãi nào sắp hết?\",\"clientMessageId\":\"$CLIENT_ID\"}"

# Dùng data.conversationId làm CONVERSATION_ID.
curl -sS -H "Authorization: Bearer $TOKEN" "$BASE/ai-assistant/conversations?limit=30"
curl -sS -H "Authorization: Bearer $TOKEN" "$BASE/ai-assistant/conversations/$CONVERSATION_ID/messages?limit=50"
curl -sS -X PATCH -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"title":"Khuyến mãi tuần này"}' "$BASE/ai-assistant/conversations/$CONVERSATION_ID"

CLIENT_ID=$(uuidgen)
curl -sS "$BASE/ai-assistant/chat" \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d "{\"message\":\"Đặt giới hạn khuyến mãi mã HAPPY lên 250\",\"clientMessageId\":\"$CLIENT_ID\"}"

# Lấy ACTION_ID từ data.assistantMessage.reply.pendingActions[0].id. Chọn xác nhận hoặc hủy.
curl -sS -X POST -H "Authorization: Bearer $TOKEN" "$BASE/ai-assistant/actions/$ACTION_ID/confirm"
curl -sS -X POST -H "Authorization: Bearer $TOKEN" "$BASE/ai-assistant/actions/$ACTION_ID/cancel"

# Xóa hội thoại đã chọn. Bỏ /$CONVERSATION_ID để xóa tất cả của tài khoản.
curl -sS -X DELETE -H "Authorization: Bearer $TOKEN" "$BASE/ai-assistant/conversations/$CONVERSATION_ID"
```
