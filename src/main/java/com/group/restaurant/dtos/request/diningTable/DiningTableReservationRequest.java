package com.group.restaurant.dtos.request.diningTable;

import com.group.restaurant.utils.ReservationValidation;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.LocalDateTime;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class DiningTableReservationRequest {

    @NotNull(message = "Vui lòng chọn chi nhánh")
    private Long branchId;

    @NotBlank(message = "Tên khách hàng không được để trống")
    @Size(max = 200, message = "Tên khách không được vượt quá 200 ký tự")
    private String customerName;

    @NotBlank(message = "Số điện thoại khách hàng không được để trống")
    @Pattern(
            regexp = ReservationValidation.PHONE_PATTERN,
            message = ReservationValidation.PHONE_ERROR)
    private String customerPhone;

    @NotNull(message = "Số lượng khách không được để trống")
    @Min(value = 1, message = "Số lượng khách phải >= 1")
    private Integer guestCount;

    @NotNull(message = "Thời gian hẹn không được để trống")
    private LocalDateTime reservationTime;

    @Size(max = 500, message = "Ghi chú không được vượt quá 500 ký tự")
    private String note;
}
