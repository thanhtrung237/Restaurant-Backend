package com.group.restaurant.utils;

import com.group.restaurant.exceptions.InvalidParamException;
import com.group.restaurant.models.DiningTable;
import java.time.LocalDateTime;
import java.time.ZoneId;

public final class ReservationValidation {
    public static final String PHONE_PATTERN = "\\s*(?:0[0-9]{9,10}|\\+[1-9][0-9]{7,14})\\s*";
    public static final String PHONE_ERROR =
            "Nhập số điện thoại bắt đầu bằng 0 (10–11 chữ số) hoặc có mã quốc tế (dấu +).";
    private static final ZoneId VIETNAM_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    private ReservationValidation() {}

    public static void validate(DiningTable table, LocalDateTime reservationTime, int guestCount) {
        LocalDateTime now = LocalDateTime.now(VIETNAM_ZONE);
        if (!reservationTime.toLocalDate().equals(now.toLocalDate())) {
            throw new InvalidParamException("Chỉ có thể đặt bàn trong ngày hôm nay.");
        }
        if (!reservationTime.isAfter(now)) {
            throw new InvalidParamException("Giờ hẹn phải ở tương lai.");
        }
        Integer capacity = table.getCapacity();
        if (capacity != null && capacity > 0 && guestCount > capacity) {
            throw new InvalidParamException(
                    "Số khách vượt quá sức chứa của bàn (" + capacity + " chỗ).");
        }
    }
}
