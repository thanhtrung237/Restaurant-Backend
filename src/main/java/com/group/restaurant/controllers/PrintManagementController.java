package com.group.restaurant.controllers;

import com.group.restaurant.dtos.response.invoice.QrCodeResponse;
import com.group.restaurant.exceptions.ConflictException;
import com.group.restaurant.repositories.InvoiceRepository;
import com.group.restaurant.services.InvoiceService;
import com.group.restaurant.services.printing.PrintConfiguration;
import com.group.restaurant.services.printing.PrintEvents;
import com.group.restaurant.services.printing.PrintStore;
import com.group.restaurant.utils.TenantGuard;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("${api.prefix}/print-management/{branch}")
@PreAuthorize("hasAnyRole('MANAGER','BRANCH_MANAGER')")
public class PrintManagementController {
    private final PrintStore store;
    private final TenantGuard tenant;
    private final PrintEvents events;
    private final InvoiceRepository invoices;
    private final InvoiceService invoiceService;

    record Registration(@NotBlank @Size(max = 120) String name) {}

    record JobId(String id) {}

    private void check(long branch) {
        tenant.assertBranchAssigned(
                branch, TenantGuard.ROLE_MANAGER, TenantGuard.ROLE_BRANCH_MANAGER);
    }

    @GetMapping("/routing")
    @PreAuthorize("hasAnyRole('MANAGER','BRANCH_MANAGER','CASHIER')")
    public Object routing(@PathVariable long branch) {
        tenant.assertBranchAssigned(
                branch,
                TenantGuard.ROLE_MANAGER,
                TenantGuard.ROLE_BRANCH_MANAGER,
                TenantGuard.ROLE_CASHIER);
        return java.util.Map.of(
                "bankManaged",
                events.managesBankPrinting(branch),
                "receiptConfigured",
                events.hasReceiptPrinter(branch));
    }

    @GetMapping("/devices")
    public Object devices(@PathVariable long branch) {
        check(branch);
        return store.devices(branch);
    }

    @PostMapping("/receipts/{invoiceId}")
    @PreAuthorize("hasAnyRole('MANAGER','BRANCH_MANAGER','CASHIER')")
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public JobId receipt(
            @PathVariable long branch,
            @PathVariable long invoiceId,
            @RequestParam(defaultValue = "false") boolean prebill) {
        tenant.assertBranchAssigned(
                branch,
                TenantGuard.ROLE_MANAGER,
                TenantGuard.ROLE_BRANCH_MANAGER,
                TenantGuard.ROLE_CASHIER);
        var invoice =
                invoices.findById(invoiceId)
                        .filter(value -> value.getBranch().getId().equals(branch))
                        .orElseThrow(
                                () ->
                                        new org.springframework.web.server.ResponseStatusException(
                                                org.springframework.http.HttpStatus.NOT_FOUND,
                                                "Không tìm thấy hóa đơn ở chi nhánh này."));
        QrCodeResponse qr = null;
        if (prebill && invoice.getStatus() == com.group.restaurant.enums.InvoiceStatus.PENDING) {
            try {
                qr = invoiceService.generateQrCode(invoiceId);
            } catch (ConflictException unavailable) {
                // The prebill can still be printed for cash when a payment QR is unavailable.
            }
        }
        String seller =
                invoice.getStatus() == com.group.restaurant.enums.InvoiceStatus.ISSUED
                        ? invoiceService.getInvoiceById(invoiceId).getEInvoiceIssuedByName()
                        : null;
        return new JobId(events.manualReceipt(invoice, prebill, qr, seller));
    }

    @PostMapping("/devices")
    public Object register(@PathVariable long branch, @Valid @RequestBody Registration input) {
        check(branch);
        return store.register(branch, input.name());
    }

    @DeleteMapping("/devices/{id}")
    public void revoke(@PathVariable long branch, @PathVariable UUID id) {
        check(branch);
        store.revoke(branch, id);
    }

    @GetMapping("/printers")
    public Object printers(@PathVariable long branch) {
        check(branch);
        return store.printers(branch);
    }

    @PostMapping("/printers")
    public Object add(@PathVariable long branch, @Valid @RequestBody PrintConfiguration input) {
        check(branch);
        return new JobId(store.save(branch, null, input));
    }

    @PutMapping("/printers/{id}")
    public Object edit(
            @PathVariable long branch,
            @PathVariable UUID id,
            @Valid @RequestBody PrintConfiguration input) {
        check(branch);
        return new JobId(store.save(branch, id, input));
    }

    @DeleteMapping("/printers/{id}")
    public void delete(@PathVariable long branch, @PathVariable UUID id) {
        check(branch);
        store.delete(branch, id);
    }

    @PostMapping("/{action:test|check}")
    public JobId test(
            @PathVariable long branch,
            @PathVariable String action,
            @Valid @RequestBody PrintConfiguration input) {
        check(branch);
        store.validate(branch, input);
        var kind = action.equals("check") ? PrintStore.Ticket.CHECK : PrintStore.Ticket.TEST;
        return new JobId(
                store.queue(
                        branch,
                        null,
                        input,
                        kind,
                        action + ":" + PrintStore.uuid(),
                        "T&T POS\nPHIẾU IN THỬ\n"
                                + input.name()
                                + "\nTiếng Việt: Hóa đơn · Phiếu bếp"));
    }

    @GetMapping("/jobs")
    public Object history(@PathVariable long branch) {
        check(branch);
        return store.history(branch);
    }

    @PostMapping("/jobs/{id}/reprint")
    public JobId reprint(@PathVariable long branch, @PathVariable UUID id) {
        check(branch);
        return new JobId(store.reprint(branch, id));
    }
}
