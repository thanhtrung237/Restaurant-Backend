package com.group.restaurant.dtos.request.tableSession;

import com.group.restaurant.utils.ReservationValidation;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.LocalDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * FR-TBL-03 — Đặt bàn trước (RESERVED).
 * Chỉ Phục vụ và QL chi nhánh gọi endpoint này.
 */
@Getter
@Setter
public class TableSessionReservationRequest {

    @NotNull(message = "Table ID không được để trống")
    @Positive(message = "Bàn được chọn không hợp lệ")
    private Long tableId;

    @NotBlank(message = "Tên khách không được để trống (BR-29)")
    @Size(max = 200, message = "Tên khách không được vượt quá 200 ký tự")
    private String reservationName;

    @NotBlank(message = "Số điện thoại khách không được để trống (BR-29)")
    @Pattern(
            regexp = ReservationValidation.PHONE_PATTERN,
            message = ReservationValidation.PHONE_ERROR)
    private String reservationPhone;

    @NotNull(message = "Thời gian dự kiến đến không được để trống (BR-29)")
    private LocalDateTime reservationTime;

    @NotNull(message = "Vui lòng nhập số khách")
    @Min(value = 1, message = "Số khách phải từ 1 trở lên")
    private Integer guestCount;

    @Size(max = 500, message = "Ghi chú không được vượt quá 500 ký tự")
    private String reservationNote;
}
