package com.group.restaurant.services.printing;

import com.group.restaurant.enums.InvoiceStatus;
import com.group.restaurant.enums.OrderDetailStatus;
import com.group.restaurant.models.Invoice;
import com.group.restaurant.models.OrderDetail;
import com.group.restaurant.repositories.OrderDetailOptionRepository;
import com.group.restaurant.repositories.OrderDetailRepository;
import java.nio.charset.StandardCharsets;
import java.text.NumberFormat;
import java.util.*;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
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

    public String manualReceipt(Invoice invoice, boolean prebill) {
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
        String text =
                receipt(
                        invoice,
                        prebill ? "PHIẾU TẠM TÍNH" : "HÓA ĐƠN THANH TOÁN",
                        prebill ? "" : "Đã thanh toán");
        return store.queue(
                branch,
                printer.id(),
                printer.config(),
                prebill ? PrintStore.Ticket.PREBILL : PrintStore.Ticket.RECEIPT,
                "manual:" + PrintStore.uuid(),
                text);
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
                    var text =
                            receipt(
                                    invoice,
                                    "HÓA ĐƠN THANH TOÁN",
                                    bank ? "Đã xác nhận chuyển khoản" : "Đã thanh toán");
                    var printer = receiptPrinter(branch, bank);
                    printer.ifPresent(
                            p ->
                                    afterCommit(
                                            () ->
                                                    store.queue(
                                                            branch,
                                                            p.id(),
                                                            p.config(),
                                                            kind,
                                                            key,
                                                            text)));
                });
    }

    private String receipt(Invoice invoice, String title, String paymentLabel) {
        var format = NumberFormat.getNumberInstance(Locale.forLanguageTag("vi-VN"));
        var session = invoice.getTableSession();
        var text =
                new StringBuilder(invoice.getBranch().getName())
                        .append("\n")
                        .append(title)
                        .append("\n")
                        .append(invoice.getInvoiceNumber())
                        .append("\n")
                        .append(session.getDisplayName())
                        .append("\n----------------\n");
        details.findByTableSessionId(session.getId()).stream()
                .filter(line -> line.getStatus() != OrderDetailStatus.CANCELLED)
                .forEach(
                        line ->
                                text.append(line.getDish().getName())
                                        .append(" × ")
                                        .append(line.getQuantity())
                                        .append("   ")
                                        .append(
                                                format.format(
                                                        line.getPrice() == null
                                                                ? 0
                                                                : line.getPrice()))
                                        .append(" đ\n"));
        text.append("----------------\nTỔNG CỘNG ")
                .append(format.format(invoice.getGrandTotal()))
                .append(" đ\n")
                .append(paymentLabel);
        return text.toString();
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
                                    var text =
                                            new StringBuilder(heading)
                                                    .append("\n")
                                                    .append(session.getDisplayName())
                                                    .append("\n");
                                    for (var item : batch) {
                                        text.append(item.getDish().getName())
                                                .append(" × ")
                                                .append(item.getQuantity())
                                                .append("\n");
                                        var selected =
                                                options.findByOrderDetailId(item.getId()).stream()
                                                        .map(
                                                                option ->
                                                                        option.getOptionItem()
                                                                                .getName())
                                                        .collect(Collectors.joining(", "));
                                        if (!selected.isBlank())
                                            text.append("  + ").append(selected).append("\n");
                                        if (item.getNote() != null)
                                            text.append("  ").append(item.getNote()).append("\n");
                                    }
                                    afterCommit(
                                            () ->
                                                    store.queue(
                                                            branch,
                                                            printer.id(),
                                                            printer.config(),
                                                            kind,
                                                            key,
                                                            text.toString()));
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
