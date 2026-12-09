package com.group.restaurant;

import static org.assertj.core.api.Assertions.assertThat;

import com.group.restaurant.enums.DiscountType;
import com.group.restaurant.enums.OrderDetailStatus;
import com.group.restaurant.enums.TableSessionStatus;
import com.group.restaurant.models.Branch;
import com.group.restaurant.models.DiningTable;
import com.group.restaurant.models.Invoice;
import com.group.restaurant.models.ManualDiscount;
import com.group.restaurant.models.OrderDetail;
import com.group.restaurant.models.StaffNotification;
import com.group.restaurant.models.TableSession;
import com.group.restaurant.services.billing.BillBreakdown;
import com.group.restaurant.services.billing.BillCalculator;
import com.group.restaurant.services.billing.BillCalculator.PromotionSelection;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ReportBusinessUnitTest {
    private static final PromotionSelection NO_PROMOTION =
            PromotionSelection.locked(null, null, null);

    // The locked-promotion path uses only the in-memory inputs below.
    private final BillCalculator calculator = new BillCalculator(null, null, null);
    private final Branch branch = new Branch();
    private final TableSession session = TableSession.builder().branch(branch).build();

    @Test
    @DisplayName("TC01 Cộng tiền nhiều dòng món")
    void addsMultipleLines() {
        assertTotal(calculate(List.of(line(45000), line(55000))), 100000);
    }

    @Test
    @DisplayName("TC02 Khôi phục tiền hàng gốc từ giá sau khuyến mãi món")
    void tracksItemPromotion() {
        var detail = line(45000);
        detail.setPromotionDiscountAmount(money(5000));
        var bill = calculate(List.of(detail));
        assertThat(bill.getGrossSubTotal()).isEqualByComparingTo(money(50000));
        assertThat(bill.getItemPromotionDiscount()).isEqualByComparingTo(money(5000));
        assertTotal(bill, 45000);
    }

    @Test
    @DisplayName("TC03 Tính lại từ đơn giá khi chưa có tổng dòng")
    void usesQuantityWhenLinePriceIsMissing() {
        var detail = OrderDetail.builder().priceAtOrderTime(money(35000)).quantity(3).build();
        assertTotal(calculate(List.of(detail)), 105000);
    }

    @Test
    @DisplayName("TC04 Tính món theo cân")
    void usesWeightForWeightedDish() {
        var detail =
                OrderDetail.builder()
                        .priceAtOrderTime(money(200000))
                        .weightKg(new BigDecimal("0.35"))
                        .build();
        assertTotal(calculate(List.of(detail)), 70000);
    }

    @Test
    @DisplayName("TC05 Nhận biết còn món chờ cân")
    void flagsPendingWeight() {
        var detail = OrderDetail.builder().status(OrderDetailStatus.PENDING_WEIGHT).build();
        assertThat(calculate(List.of(detail)).isHasPendingWeight()).isTrue();
    }

    @Test
    @DisplayName("TC06 Bỏ món hủy mà không thu tiền")
    void excludesNonBillableCancellation() {
        var detail = line(35000);
        detail.setStatus(OrderDetailStatus.CANCELLED);
        detail.setIsBillable(false);
        assertTotal(calculate(List.of(detail)), 0);
    }

    @Test
    @DisplayName("TC07 Giữ món hủy vẫn tính tiền")
    void includesBillableCancellation() {
        var detail = line(35000);
        detail.setStatus(OrderDetailStatus.CANCELLED);
        detail.setIsBillable(true);
        assertTotal(calculate(List.of(detail)), 35000);
    }

    @Test
    @DisplayName("TC08 Làm tròn từng dòng trước khi cộng")
    void roundsEachLineBeforeAdding() {
        var detail = line(10000);
        detail.setPrice(new BigDecimal("10000.50"));
        assertTotal(calculate(List.of(detail, detail)), 20002);
    }

    @Test
    @DisplayName("TC09 Áp dụng khuyến mãi hóa đơn đã chốt")
    void usesLockedInvoicePromotion() {
        var bill =
                calculate(
                        List.of(line(100000)),
                        List.of(),
                        PromotionSelection.locked(1L, "Promo", money(20000)));
        assertThat(bill.getOrderPromotionId()).isEqualTo(1L);
        assertTotal(bill, 80000);
    }

    @Test
    @DisplayName("TC10 Giới hạn khuyến mãi cấp hóa đơn")
    void capsInvoicePromotion() {
        var bill =
                calculate(
                        List.of(line(40000)),
                        List.of(),
                        PromotionSelection.locked(1L, "Promo", money(60000)));
        assertThat(bill.getOrderPromotionDiscount()).isEqualByComparingTo(money(40000));
        assertTotal(bill, 0);
    }

    @Test
    @DisplayName("TC11 Áp dụng khoản giảm cố định")
    void appliesFixedDiscount() {
        var discount = discount(DiscountType.FIXED_AMOUNT, 15000);
        assertTotal(calculate(List.of(line(100000)), List.of(discount), NO_PROMOTION), 85000);
    }

    @Test
    @DisplayName("TC12 Tính phần trăm sau khi trừ khuyến mãi")
    void calculatesPercentageAfterPromotion() {
        var bill =
                calculate(
                        List.of(line(100000)),
                        List.of(discount(DiscountType.PERCENTAGE, 10)),
                        PromotionSelection.locked(1L, "Promo", money(20000)));
        assertThat(bill.getManualDiscount()).isEqualByComparingTo(money(8000));
        assertTotal(bill, 72000);
    }

    @Test
    @DisplayName("TC13 Giới hạn tổng giảm tay theo số tiền còn lại")
    void capsCombinedManualDiscounts() {
        var first = discount(DiscountType.FIXED_AMOUNT, 30000);
        var second = discount(DiscountType.FIXED_AMOUNT, 30000);
        var bill = calculate(List.of(line(50000)), List.of(first, second), NO_PROMOTION);
        assertThat(bill.getManualDiscount()).isEqualByComparingTo(money(50000));
        assertTotal(bill, 0);
    }

    @Test
    @DisplayName("TC14 Tính phí dịch vụ sau chiết khấu")
    void calculatesServiceFeeAfterDiscount() {
        session.setServiceFeeRateAtOpen(money(5));
        var bill =
                calculate(
                        List.of(line(100000)),
                        List.of(discount(DiscountType.FIXED_AMOUNT, 20000)),
                        NO_PROMOTION);
        assertThat(bill.getServiceFee()).isEqualByComparingTo(money(4000));
        assertTotal(bill, 84000);
    }

    @Test
    @DisplayName("TC15 Tính VAT trên cả phí dịch vụ")
    void includesServiceFeeInVatBase() {
        session.setServiceFeeRateAtOpen(money(5));
        session.setVatRateAtOpen(money(10));
        branch.setVatAppliedOnServiceFee(true);
        var bill = calculate(List.of(line(100000)));
        assertThat(bill.getVatBase()).isEqualByComparingTo(money(105000));
        assertTotal(bill, 115500);
    }

    @Test
    @DisplayName("TC16 Tính VAT trên tiền hàng sau giảm")
    void excludesServiceFeeFromVatBase() {
        session.setServiceFeeRateAtOpen(money(5));
        session.setVatRateAtOpen(money(10));
        branch.setVatAppliedOnServiceFee(false);
        var bill = calculate(List.of(line(100000)));
        assertThat(bill.getVatBase()).isEqualByComparingTo(money(100000));
        assertTotal(bill, 115000);
    }

    @Test
    @DisplayName("TC17 Dùng tỷ lệ đã lưu lúc mở phiên bàn")
    void usesSessionFeeAndVatRates() {
        session.setServiceFeeRateAtOpen(money(5));
        session.setVatRateAtOpen(money(8));
        branch.setServiceFeeRate(money(10));
        branch.setVatRate(money(12));
        branch.setVatAppliedOnServiceFee(false);
        assertTotal(calculate(List.of(line(100000))), 113000);
    }

    @Test
    @DisplayName("TC18 Giữ số đã lưu của hóa đơn lịch sử")
    void preservesStoredInvoiceTotals() {
        session.setVatRateAtOpen(money(10));
        branch.setVatAppliedOnServiceFee(false);
        var invoice =
                Invoice.builder()
                        .tableSession(session)
                        .branch(branch)
                        .subTotalBeforeDiscount(money(100000))
                        .serviceFee(money(5000))
                        .vatAmount(money(10500))
                        .grandTotal(money(115500))
                        .build();
        var bill = calculator.describeInvoice(invoice, List.of());
        assertThat(bill.isVatOnServiceFee()).isTrue();
        assertTotal(bill, 115500);
    }

    @Test
    @DisplayName("TC19 Hiển thị tên bàn phục vụ tại chỗ")
    void displaysDiningTableName() {
        session.setTable(DiningTable.builder().name("Bàn 7").build());
        assertThat(session.getDisplayName()).isEqualTo("Bàn 7");
        assertThat(session.isTakeaway()).isFalse();
    }

    @Test
    @DisplayName("TC20 Hiển thị mã thay cho tên bàn")
    void displaysTakeawaySessionName() {
        session.setId(25L);
        assertThat(session.isTakeaway()).isTrue();
        assertThat(session.getDisplayName()).isEqualTo("Mang về #25");
    }

    @Test
    @DisplayName("TC21 Thêm món khi đang phục vụ")
    void allowsAddingToServingTakeaway() {
        session.setStatus(TableSessionStatus.SERVING);
        assertThat(session.canAddTakeawayItems(false)).isTrue();
    }

    @Test
    @DisplayName("TC22 Thêm món khi chờ thanh toán và chưa lập hóa đơn")
    void allowsAddingBeforeTakeawayInvoice() {
        session.setStatus(TableSessionStatus.WAITING_FOR_PAY);
        assertThat(session.canAddTakeawayItems(false)).isTrue();
    }

    @Test
    @DisplayName("TC23 Chặn thêm món sau khi đã lập hóa đơn chờ thanh toán")
    void blocksAddingAfterTakeawayInvoice() {
        session.setStatus(TableSessionStatus.WAITING_FOR_PAY);
        assertThat(session.canAddTakeawayItems(true)).isFalse();
    }

    @Test
    @DisplayName("TC24 Chặn thêm món vào phiên đã đóng")
    void blocksAddingToClosedTakeaway() {
        session.setStatus(TableSessionStatus.CLOSED);
        assertThat(session.canAddTakeawayItems(false)).isFalse();
    }

    @Test
    @DisplayName("TC25 Lưu người xử lý thông báo")
    void recordsNotificationResolution() {
        var notification = StaffNotification.builder().build();
        var now = Instant.parse("2026-01-01T08:00:00Z");
        notification.resolve(11L, now);
        assertThat(notification.getResolvedById()).isEqualTo(11L);
        assertThat(notification.getResolvedAt()).isEqualTo(now);
    }

    @Test
    @DisplayName("TC26 Giữ lần đánh dấu xử lý đầu tiên")
    void preservesFirstNotificationResolution() {
        var notification = StaffNotification.builder().build();
        var now = Instant.parse("2026-01-01T08:00:00Z");
        notification.resolve(11L, now);
        notification.resolve(12L, now.plusSeconds(15));
        assertThat(notification.getResolvedById()).isEqualTo(11L);
        assertThat(notification.getResolvedAt()).isEqualTo(now);
    }

    private BillBreakdown calculate(List<OrderDetail> details) {
        return calculate(details, List.of(), NO_PROMOTION);
    }

    private BillBreakdown calculate(
            List<OrderDetail> details,
            List<ManualDiscount> discounts,
            PromotionSelection promotion) {
        return calculator.calculate(session, branch, details, discounts, promotion);
    }

    private static OrderDetail line(long price) {
        return OrderDetail.builder().status(OrderDetailStatus.SERVED).price(money(price)).build();
    }

    private static ManualDiscount discount(DiscountType type, long value) {
        return ManualDiscount.builder().type(type).value(money(value)).build();
    }

    private static void assertTotal(BillBreakdown bill, long expected) {
        assertThat(bill.getGrandTotal()).isEqualByComparingTo(money(expected));
    }

    private static BigDecimal money(long value) {
        return BigDecimal.valueOf(value);
    }
}
