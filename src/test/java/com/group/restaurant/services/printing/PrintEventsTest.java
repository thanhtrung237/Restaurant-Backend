package com.group.restaurant.services.printing;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.group.restaurant.models.*;
import com.group.restaurant.repositories.OrderDetailOptionRepository;
import com.group.restaurant.repositories.OrderDetailRepository;
import com.group.restaurant.repositories.PaymentRepository;
import com.group.restaurant.services.billing.BillCalculator;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class PrintEventsTest {
    private final PrintStore store = mock(PrintStore.class);
    private final OrderDetailRepository details = mock(OrderDetailRepository.class);
    private final OrderDetailOptionRepository options = mock(OrderDetailOptionRepository.class);
    private final PrintEvents events =
            new PrintEvents(
                    store,
                    details,
                    options,
                    new BillCalculator(null, null, null),
                    mock(PaymentRepository.class));

    @Test
    void routesOnlyConfiguredPaymentKindsToReceiptPrinter() {
        ReflectionTestUtils.setField(events, "enabled", true);
        var invoice = mock(Invoice.class);
        var branch = mock(Branch.class);
        var session = mock(TableSession.class);
        when(invoice.getBranch()).thenReturn(branch);
        when(branch.getId()).thenReturn(1L);
        when(branch.getName()).thenReturn("Chi nhánh");
        when(invoice.getId()).thenReturn(10L);
        when(invoice.getInvoiceNumber()).thenReturn("HD-10");
        when(invoice.getTableSession()).thenReturn(session);
        when(session.getId()).thenReturn(4L);
        when(session.getDisplayName()).thenReturn("Bàn 5");
        when(invoice.getGrandTotal()).thenReturn(BigDecimal.valueOf(20000));
        var config =
                new PrintConfiguration(
                        UUID.randomUUID(),
                        "Receipt",
                        PrintConfiguration.Kind.RECEIPT,
                        PrintConfiguration.Transport.WINDOWS,
                        "Queue",
                        9100,
                        80,
                        1,
                        true,
                        true,
                        true,
                        false,
                        false,
                        false,
                        false,
                        null,
                        null,
                        false,
                        false);
        when(store.printers(1)).thenReturn(List.of(new PrintStore.Printer("receipt", config)));
        events.paid(invoice, false);
        events.paid(invoice, true);
        verify(store)
                .queue(
                        eq(1L),
                        eq("receipt"),
                        eq(config),
                        eq(PrintStore.Ticket.BANK),
                        eq("paid:10"),
                        contains("20.000"),
                        argThat(
                                layout ->
                                        layout.rows().stream()
                                                .anyMatch(
                                                        row ->
                                                                row.cells()
                                                                        .equals(
                                                                                List.of(
                                                                                        "Đơn giá",
                                                                                        "SL",
                                                                                        "Thành tiền")))));
        verify(store, never())
                .queue(
                        anyLong(),
                        anyString(),
                        any(),
                        eq(PrintStore.Ticket.CASH),
                        anyString(),
                        anyString(),
                        any());
    }
}
