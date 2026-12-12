package com.group.restaurant.services.printing;

import com.group.restaurant.configurations.jwt.AccountUserDetails;
import com.group.restaurant.dtos.response.invoice.QrCodeResponse;
import com.group.restaurant.enums.InvoiceStatus;
import com.group.restaurant.enums.OrderDetailStatus;
import com.group.restaurant.models.Invoice;
import com.group.restaurant.models.OrderDetail;
import com.group.restaurant.repositories.OrderDetailOptionRepository;
import com.group.restaurant.repositories.OrderDetailRepository;
import com.group.restaurant.repositories.PaymentRepository;
import com.group.restaurant.services.billing.BillCalculator;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.text.NumberFormat;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Slf4j
@Service
@RequiredArgsConstructor
public class PrintEvents {
    private final PrintStore store;
    private final OrderDetailRepository details;
    private final OrderDetailOptionRepository options;
    private final BillCalculator billCalculator;
    private final PaymentRepository payments;

    private static final DateTimeFormatter PRINT_TIME =
            DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");

    private record Receipt(String text, PrintLayout layout) {}

    private record ReceiptItem(
            String name, BigDecimal unitPrice, boolean weighed, String options) {}

    private record ItemAmount(BigDecimal quantity, BigDecimal total) {
        ItemAmount add(ItemAmount other) {
            return new ItemAmount(quantity.add(other.quantity), total.add(other.total));
        }
    }

    @Value("${pos.print-management.enabled:false}")
    private boolean enabled;

    public boolean managesBankPrinting(long branch) {
        return enabled && receiptPrinter(branch, true).isPresent();
    }

    public boolean hasReceiptPrinter(long branch) {
        return enabled
                && store.printers(branch).stream()
                        .anyMatch(
                                p ->
                                        p.config().enabled()
                                                && p.config().kind()
                                                        == PrintConfiguration.Kind.RECEIPT);
    }

    public String manualReceipt(
            Invoice invoice, boolean prebill, QrCodeResponse qr, String seller) {
        if (!prebill
                && invoice.getStatus() != InvoiceStatus.PAID
                && invoice.getStatus() != InvoiceStatus.ISSUED)
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.CONFLICT, "Hóa đơn chưa thanh toán đủ.");
        if (prebill && invoice.getStatus() != InvoiceStatus.PENDING)
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.CONFLICT,
                    "Phiếu tạm tính đã hết hiệu lực.");
        long branch = invoice.getBranch().getId();
        var printer =
                store.printers(branch).stream()
                        .filter(
                                p ->
                                        p.config().enabled()
                                                && p.config().kind()
                                                        == PrintConfiguration.Kind.RECEIPT)
                        .findFirst()
                        .orElseThrow(
                                () ->
                                        new org.springframework.web.server.ResponseStatusException(
                                                org.springframework.http.HttpStatus.CONFLICT,
                                                "Chi nhánh chưa có máy in hóa đơn đang bật."));
        var receipt = receipt(invoice, prebill, qr, "", prebill ? currentEmployeeName() : seller);
        return store.queue(
                branch,
                printer.id(),
                printer.config(),
                prebill ? PrintStore.Ticket.PREBILL : PrintStore.Ticket.RECEIPT,
                "manual:" + PrintStore.uuid(),
                receipt.text(),
                receipt.layout());
    }

    private Optional<PrintStore.Printer> receiptPrinter(long branch, boolean bank) {
        return store.printers(branch).stream()
                .filter(
                        p ->
                                p.config().enabled()
                                        && p.config().kind() == PrintConfiguration.Kind.RECEIPT
                                        && (bank ? p.config().autoBank() : p.config().autoCash()))
                .findFirst();
    }

    public void transfer(long sessionId, String from, String to) {
        if (!enabled) return;
        prepare(
                () ->
                        kitchen(
                                details.findByTableSessionId(sessionId).stream()
                                        .filter(
                                                item ->
                                                        item.getStatus()
                                                                        == OrderDetailStatus
                                                                                .PREPARING
                                                                || item.getStatus()
                                                                        == OrderDetailStatus.SERVED)
                                        .toList(),
                                PrintStore.Ticket.TRANSFER,
                                "PHIẾU CHUYỂN BÀN\n" + from + " → " + to,
                                PrintStore.uuid(),
                                false));
    }

    public void paid(Invoice invoice, boolean bank) {
        if (!enabled) return;
        long branch = invoice.getBranch().getId();
        String key = "paid:" + invoice.getId();
        var kind = bank ? PrintStore.Ticket.BANK : PrintStore.Ticket.CASH;
        prepare(
                () -> {
                    var printer = receiptPrinter(branch, bank);
                    if (printer.isPresent()) {
                        var p = printer.get();
                        var receipt =
                                receipt(
                                        invoice,
                                        false,
                                        null,
                                        bank ? "Đã xác nhận chuyển khoản" : "",
                                        bank ? null : currentEmployeeName());
                        afterCommit(
                                () ->
                                        store.queue(
                                                branch,
                                                p.id(),
                                                p.config(),
                                                kind,
                                                key,
                                                receipt.text(),
                                                receipt.layout()));
                    }
                });
    }

    private Receipt receipt(
            Invoice invoice,
            boolean prebill,
            QrCodeResponse qr,
            String paymentLabel,
            String seller) {
        var session = invoice.getTableSession();
        var lines = details.findByTableSessionId(session.getId());
        var bill = billCalculator.describeInvoice(invoice, lines);
        var rows = new ArrayList<PrintLayout.Row>();
        var heading = prebill ? "Phiếu tạm tính" : "Hóa đơn thanh toán";
        rows.add(row("center", invoice.getBranch().getName()));
        rows.add(row("title", heading));
        rows.add(row("center", "Số hóa đơn " + invoice.getInvoiceNumber()));
        rows.add(row("center", session.getDisplayName()));
        if (prebill) {
            rows.add(row("center", "Giờ in: " + now().format(PRINT_TIME)));
        } else {
            payments.findByInvoiceId(invoice.getId()).stream()
                    .map(payment -> payment.getPaidAt())
                    .filter(Objects::nonNull)
                    .max(Comparator.naturalOrder())
                    .ifPresent(
                            time ->
                                    rows.add(
                                            row(
                                                    "center",
                                                    "Thanh toán: " + time.format(PRINT_TIME))));
            if (invoice.getEInvoiceIssuedAt() != null)
                rows.add(
                        row(
                                "center",
                                "Phát hành: " + invoice.getEInvoiceIssuedAt().format(PRINT_TIME)));
            if (invoice.getEInvoiceRef() != null && !invoice.getEInvoiceRef().isBlank())
                rows.add(row("center", "Mã tham chiếu " + invoice.getEInvoiceRef()));
        }
        if (seller != null && !seller.isBlank())
            rows.add(row("center", "Nhân viên bán: " + seller));

        rows.add(row("price-header", "Đơn giá", "SL", "Thành tiền"));
        var items = new LinkedHashMap<ReceiptItem, ItemAmount>();
        for (var line : lines) {
            if (!BillCalculator.shouldChargeDetail(line)) continue;
            var unitPrice =
                    line.getPriceAtOrderTime() == null
                            ? BigDecimal.ZERO
                            : line.getPriceAtOrderTime();
            var weight = line.getWeightKg();
            var quantity = weight == null ? BigDecimal.valueOf(line.getQuantity()) : weight;
            var selected =
                    options.findByOrderDetailId(line.getId()).stream()
                            .map(
                                    option ->
                                            option.getOptionItem().getName()
                                                    + (option.getPriceSnapshot().signum() > 0
                                                            ? " (+"
                                                                    + money(
                                                                            option
                                                                                    .getPriceSnapshot())
                                                                    + ")"
                                                            : ""))
                            .sorted()
                            .collect(Collectors.joining(" · "));
            var item =
                    new ReceiptItem(line.getDish().getName(), unitPrice, weight != null, selected);
            var total = line.getPrice() == null ? unitPrice.multiply(quantity) : line.getPrice();
            items.merge(item, new ItemAmount(quantity, total), ItemAmount::add);
        }
        items.forEach(
                (item, amount) -> {
                    rows.add(row("name", item.name()));
                    if (!item.options().isBlank()) rows.add(row("note", item.options()));
                    rows.add(
                            row(
                                    "prices",
                                    money(item.unitPrice()) + (item.weighed() ? " / kg" : ""),
                                    amount.quantity()
                                                    .stripTrailingZeros()
                                                    .toPlainString()
                                                    .replace('.', ',')
                                            + (item.weighed() ? " kg" : ""),
                                    money(amount.total())));
                });
        rows.add(row("amount", "Tiền hàng", money(bill.getGrossSubTotal())));
        addAmount(rows, "Khuyến mãi món", bill.getItemPromotionDiscount().negate());
        var promoName = bill.getOrderPromotionName();
        addAmount(
                rows,
                promoName == null ? "Khuyến mãi đơn" : "Khuyến mãi đơn (" + promoName + ")",
                bill.getOrderPromotionDiscount().negate());
        addAmount(rows, "Chiết khấu thủ công", bill.getManualDiscount().negate());
        addAmount(rows, "Phí dịch vụ", bill.getServiceFee());
        addAmount(rows, "VAT", bill.getVatAmount());
        rows.add(row("total", "Tổng cộng", money(invoice.getGrandTotal())));
        int qrAfterRow = rows.size();
        String qrImageUrl = null;
        if (qr != null && qr.getQrImageUrl() != null && !qr.getQrImageUrl().isBlank()) {
            rows.add(row("amount", "Còn phải chuyển", money(qr.getRemainingAmount())));
            qrAfterRow = rows.size();
            qrImageUrl = qr.getQrImageUrl();
            rows.add(row("center", qr.getBankName() + " · " + qr.getAccountNo()));
            rows.add(row("center", qr.getAccountName()));
            rows.add(row("center", "Nội dung chuyển khoản " + qr.getTransferContent()));
        }
        if (!paymentLabel.isBlank()) rows.add(row("center", paymentLabel));
        return new Receipt(plainText(rows), new PrintLayout(rows, qrImageUrl, qrAfterRow));
    }

    private static String currentEmployeeName() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof AccountUserDetails user
                ? user.getAccount().getFullName()
                : null;
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneId.of("Asia/Ho_Chi_Minh"));
    }

    private static PrintLayout.Row row(String style, String... cells) {
        return new PrintLayout.Row(
                style, Arrays.stream(cells).map(cell -> cell == null ? "" : cell).toList());
    }

    private static String money(BigDecimal amount) {
        return NumberFormat.getIntegerInstance(Locale.forLanguageTag("vi-VN"))
                        .format(amount.setScale(0, RoundingMode.HALF_UP))
                + "đ";
    }

    private static void addAmount(List<PrintLayout.Row> rows, String label, BigDecimal amount) {
        if (amount.signum() != 0) rows.add(row("amount", label, money(amount)));
    }

    private static String plainText(List<PrintLayout.Row> rows) {
        return rows.stream()
                .map(row -> String.join("   ", row.cells()))
                .collect(Collectors.joining("\n"));
    }

    public void kitchen(
            List<OrderDetail> items,
            PrintStore.Ticket kind,
            String heading,
            String event,
            boolean manual) {
        if (!enabled || items.isEmpty()) return;
        prepare(
                () -> {
                    var session = items.getFirst().getOrder().getTableSession();
                    long branch = session.getBranch().getId();
                    var printers =
                            store.printers(branch).stream()
                                    .filter(
                                            p ->
                                                    p.config().enabled()
                                                            && p.config().kind()
                                                                    == PrintConfiguration.Kind
                                                                            .KITCHEN)
                                    .filter(
                                            p ->
                                                    manual
                                                            || switch (kind) {
                                                                case CANCEL ->
                                                                        p.config().cancelTicket();
                                                                case TRANSFER ->
                                                                        p.config().transferTicket();
                                                                default -> p.config().autoKitchen();
                                                            })
                                    .toList();
                    var groups = new LinkedHashMap<PrintStore.Printer, List<OrderDetail>>();
                    for (var item : items) {
                        String station = item.getDish().getKitchenStationType();
                        Long category =
                                item.getDish().getCategory() == null
                                        ? null
                                        : item.getDish().getCategory().getId();
                        var printer =
                                printers.stream()
                                        .filter(
                                                p ->
                                                        (p.config().categoryId() == null
                                                                        || p.config()
                                                                                .categoryId()
                                                                                .equals(category))
                                                                && (p.config().station() == null
                                                                        || p.config()
                                                                                .station()
                                                                                .isBlank()
                                                                        || p.config()
                                                                                .station()
                                                                                .equalsIgnoreCase(
                                                                                        station)))
                                        .max(
                                                Comparator.comparingInt(
                                                        p ->
                                                                (p.config().categoryId() == null
                                                                                ? 0
                                                                                : 2)
                                                                        + (p.config().station()
                                                                                                == null
                                                                                        || p.config()
                                                                                                .station()
                                                                                                .isBlank()
                                                                                ? 0
                                                                                : 1)));
                        printer.ifPresent(
                                p -> groups.computeIfAbsent(p, key -> new ArrayList<>()).add(item));
                    }
                    groups.forEach(
                            (printer, lines) -> {
                                var batches =
                                        printer.config().separateItems()
                                                ? lines.stream().map(List::of).toList()
                                                : List.of(lines);
                                for (var batch : batches) {
                                    String ids =
                                            batch.stream()
                                                    .map(d -> d.getId().toString())
                                                    .sorted()
                                                    .collect(Collectors.joining(","));
                                    String key =
                                            UUID.nameUUIDFromBytes(
                                                            (kind
                                                                            + ":"
                                                                            + event
                                                                            + ":"
                                                                            + printer.id()
                                                                            + ":"
                                                                            + ids)
                                                                    .getBytes(
                                                                            StandardCharsets.UTF_8))
                                                    .toString();
                                    var rows = new ArrayList<PrintLayout.Row>();
                                    rows.add(
                                            row(
                                                    "center",
                                                    session.getBranch()
                                                            .getName()
                                                            .toUpperCase(Locale.ROOT)));
                                    rows.add(row("title", "*** " + heading + " ***"));
                                    rows.add(
                                            row(
                                                    "table",
                                                    session.isTakeaway()
                                                            ? session.getDisplayName()
                                                            : "BÀN: " + session.getDisplayName()));
                                    rows.add(row("center", "Giờ in: " + now().format(PRINT_TIME)));
                                    rows.add(row("kitchen-header", "TÊN MÓN", "SL"));
                                    int portions = 0;
                                    for (var item : batch) {
                                        portions += item.getQuantity();
                                        String weight =
                                                item.getWeightKg() == null
                                                        ? ""
                                                        : " ("
                                                                + item.getWeightKg()
                                                                        .stripTrailingZeros()
                                                                        .toPlainString()
                                                                        .replace('.', ',')
                                                                + " kg)";
                                        rows.add(
                                                row(
                                                        "kitchen-item",
                                                        item.getDish().getName() + weight,
                                                        "×" + item.getQuantity()));
                                        var selected =
                                                options.findByOrderDetailId(item.getId()).stream()
                                                        .map(
                                                                option ->
                                                                        option.getOptionItem()
                                                                                .getName())
                                                        .collect(Collectors.joining(", "));
                                        if (!selected.isBlank())
                                            rows.add(row("note", "+ " + selected));
                                        if (Boolean.TRUE.equals(item.getIsTakeAway()))
                                            rows.add(row("note", "Mang về"));
                                        if (item.getNote() != null && !item.getNote().isBlank())
                                            rows.add(row("note", "* Ghi chú: " + item.getNote()));
                                    }
                                    rows.add(row("footer", "Tổng số phần: " + portions + " phần"));
                                    afterCommit(
                                            () ->
                                                    store.queue(
                                                            branch,
                                                            printer.id(),
                                                            printer.config(),
                                                            kind,
                                                            key,
                                                            plainText(rows),
                                                            new PrintLayout(
                                                                    rows, null, rows.size())));
                                }
                            });
                });
    }

    private void afterCommit(Runnable work) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            prepare(work);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        if (status == STATUS_COMMITTED) prepare(work);
                    }
                });
    }

    private void prepare(Runnable work) {
        try {
            work.run();
        } catch (RuntimeException failure) {
            log.warn("Print event failed: {}", failure.getClass().getSimpleName());
        }
    }
}
