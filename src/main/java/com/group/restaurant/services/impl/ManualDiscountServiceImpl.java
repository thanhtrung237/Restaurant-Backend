package com.group.restaurant.services.impl;

import com.group.restaurant.dtos.request.manualDiscount.ManualDiscountAddRequest;
import com.group.restaurant.dtos.response.invoice.InvoiceResponse;
import com.group.restaurant.dtos.response.manualDiscount.ManualDiscountResponse;
import com.group.restaurant.enums.DiscountType;
import com.group.restaurant.enums.InvoiceStatus;
import com.group.restaurant.enums.TableSessionStatus;
import com.group.restaurant.exceptions.ConflictException;
import com.group.restaurant.exceptions.InvalidParamException;
import com.group.restaurant.exceptions.ResourceNotFoundException;
import com.group.restaurant.mappers.ManualDiscountMapper;
import com.group.restaurant.models.Invoice;
import com.group.restaurant.models.InvoiceDiscountApproval;
import com.group.restaurant.models.ManualDiscount;
import com.group.restaurant.repositories.AccountRepository;
import com.group.restaurant.repositories.InvoiceRepository;
import com.group.restaurant.repositories.ManualDiscountRepository;
import com.group.restaurant.repositories.PaymentRepository;
import com.group.restaurant.services.AuditLogService;
import com.group.restaurant.services.InvoiceService;
import com.group.restaurant.services.ManualDiscountService;
import com.group.restaurant.services.OrderNotificationService;
import com.group.restaurant.services.audit.AuditAction;
import com.group.restaurant.services.audit.AuditEvent;
import com.group.restaurant.utils.SecurityUtils;
import com.group.restaurant.utils.TenantGuard;
import java.math.BigDecimal;
import java.util.List;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional
public class ManualDiscountServiceImpl implements ManualDiscountService {

    private final ManualDiscountRepository manualDiscountRepository;
    private final AccountRepository accountRepository;
    private final InvoiceRepository invoiceRepository;
    private final ManualDiscountMapper manualDiscountMapper;
    private final AuditLogService auditLogService;
    private final TenantGuard tenantGuard;
    private final InvoiceService invoiceService;
    private final PaymentRepository paymentRepository;
    private final SecurityUtils securityUtils;
    private final OrderNotificationService orderNotificationService;

    @Override
    public ManualDiscountResponse createManualDiscount(ManualDiscountAddRequest request) {
        throw new InvalidParamException("Gửi yêu cầu chiết khấu trên màn Chốt bàn.");
    }

    private ManualDiscount saveAndAudit(ManualDiscount manualDiscount) {
        ManualDiscount saved = manualDiscountRepository.save(manualDiscount);

        // FR-LOG-01: chiết khấu tay là hành động dễ bị lạm dụng nhất — luôn phải có vết,
        // kèm chi nhánh để QL chi nhánh đối soát được.
        auditLogService.record(
                AuditEvent.builder()
                        .entityType("ManualDiscount")
                        .entityId(saved.getId())
                        .actionType(AuditAction.DISCOUNT)
                        .branchId(resolveBranchId(saved))
                        .valueAfter(
                                "type="
                                        + saved.getType()
                                        + "; value="
                                        + saved.getValue()
                                        + "; orderId="
                                        + (saved.getOrder() != null
                                                ? saved.getOrder().getId()
                                                : null)
                                        + "; invoiceId="
                                        + (saved.getInvoice() != null
                                                ? saved.getInvoice().getId()
                                                : null))
                        .reason(saved.getReason())
                        .build());

        return saved;
    }

    @Override
    public InvoiceResponse replaceInvoiceDiscount(
            Long invoiceId, ManualDiscountAddRequest request) {
        if (request.getOrderId() != null || request.getInvoiceId() != null) {
            throw new InvalidParamException(
                    "Chiết khấu này áp dụng cho toàn hóa đơn theo mã trên đường dẫn.");
        }
        Invoice invoice = lockEditableInvoice(invoiceId);
        changeDiscount(invoice, request);
        return invoiceService.getInvoiceById(invoiceId);
    }

    @Override
    public InvoiceResponse clearInvoiceDiscount(Long invoiceId) {
        Invoice invoice = lockEditableInvoice(invoiceId);
        changeDiscount(invoice, null);
        return invoiceService.getInvoiceById(invoiceId);
    }

    private void changeDiscount(Invoice invoice, ManualDiscountAddRequest discount) {
        if (invoice.getDiscountApproval() != null) {
            throw new ConflictException("Hóa đơn đã có yêu cầu chiết khấu đang chờ duyệt.");
        }
        Long branchId = invoice.getBranch().getId();
        if (tenantGuard.isCashierAtBranch(branchId) || !tenantGuard.canManageBranch(branchId)) {
            if (discount != null) validateInvoiceDiscount(invoice, discount);
            requestApproval(invoice, discount);
            return;
        }
        applyDiscount(invoice, discount, securityUtils.getCurrentAccountId(), null);
    }

    private void applyDiscount(
            Invoice invoice, ManualDiscountAddRequest discount, Long appliedBy, Long approvedBy) {
        if (discount == null) {
            removeInvoiceDiscounts(invoice);
            invoiceService.recalculatePendingInvoice(invoice.getId());
        } else {
            saveInvoiceDiscount(invoice, discount, appliedBy, approvedBy);
        }
    }

    private void validateInvoiceDiscount(Invoice invoice, ManualDiscountAddRequest request) {
        BigDecimal value = request.getValue();
        BigDecimal base =
                invoice.getSubTotalBeforeDiscount().subtract(invoice.getTotalPromotionDiscount());
        if (value.signum() <= 0
                || value.stripTrailingZeros().scale() > 0
                || (request.getType() == DiscountType.PERCENTAGE
                        && value.compareTo(BigDecimal.valueOf(100)) >= 0)
                || (request.getType() == DiscountType.FIXED_AMOUNT
                        && (value.compareTo(BigDecimal.valueOf(99_999_999)) > 0
                                || value.compareTo(base) >= 0))) {
            throw new InvalidParamException(
                    "Nhập số nguyên dương nhỏ hơn 100% hoặc nhỏ hơn tiền hàng sau khuyến mãi.");
        }
    }

    private ManualDiscount saveInvoiceDiscount(
            Invoice invoice, ManualDiscountAddRequest request, Long appliedBy, Long approvedBy) {
        validateInvoiceDiscount(invoice, request);
        removeInvoiceDiscounts(invoice);
        ManualDiscount saved =
                saveAndAudit(
                        ManualDiscount.builder()
                                .invoice(invoice)
                                .appliedBy(accountRepository.getReferenceById(appliedBy))
                                .approvedBy(
                                        approvedBy == null
                                                ? null
                                                : accountRepository.getReferenceById(approvedBy))
                                .type(request.getType())
                                .value(request.getValue())
                                .reason(request.getReason().trim())
                                .build());
        invoiceService.recalculatePendingInvoice(invoice.getId());
        if (invoice.getGrandTotal().signum() <= 0) {
            throw new InvalidParamException("Hóa đơn cần còn số tiền phải thu sau chiết khấu.");
        }
        return saved;
    }

    @Override
    public InvoiceDiscountApproval getApproval(Long invoiceId) {
        return lockEditableInvoice(invoiceId).getDiscountApproval();
    }

    @Override
    @PreAuthorize("hasAnyRole('BRANCH_MANAGER', 'MANAGER')")
    public InvoiceResponse decideApproval(Long invoiceId, String requestId, boolean approved) {
        Invoice invoice = lockEditableInvoice(invoiceId);
        tenantGuard.assertBranchAssigned(
                invoice.getBranch().getId(), TenantGuard.ROLE_BRANCH_MANAGER);
        InvoiceDiscountApproval request = invoice.getDiscountApproval();
        if (request == null || !requestId.equals(request.getRequestId())) {
            throw new ConflictException("Yêu cầu đã thay đổi. Vui lòng tải lại.");
        }
        if (request.getRequestedBy().equals(securityUtils.getCurrentAccountId())) {
            throw new AccessDeniedException("Yêu cầu cần được xử lý bởi một quản lý khác.");
        }
        if (approved && request.getQuotedTotal().compareTo(invoice.getGrandTotal()) != 0) {
            throw new ConflictException(
                    "Tổng tiền đã thay đổi. Hãy từ chối yêu cầu cũ rồi kiểm tra lại.");
        }
        invoice.setDiscountApproval(null);
        if (approved) {
            ManualDiscountAddRequest discount = null;
            if (request.getType() != null) {
                discount = new ManualDiscountAddRequest();
                discount.setType(request.getType());
                discount.setValue(request.getValue());
                discount.setReason(request.getReason());
            }
            applyDiscount(
                    invoice,
                    discount,
                    request.getRequestedBy(),
                    securityUtils.getCurrentAccountId());
        }
        if (!approved) orderNotificationService.notifySessionUpdated(invoice.getTableSession());
        recordApproval(
                invoice, request, approved ? "Duyệt chiết khấu" : "Từ chối chiết khấu", approved);
        return invoiceService.getInvoiceById(invoiceId);
    }

    @Override
    public InvoiceResponse cancelApproval(Long invoiceId, String requestId) {
        Invoice invoice = lockEditableInvoice(invoiceId);
        InvoiceDiscountApproval request = invoice.getDiscountApproval();
        if (request == null || !requestId.equals(request.getRequestId())) {
            throw new ConflictException("Yêu cầu đã thay đổi. Vui lòng tải lại.");
        }
        if (!request.getRequestedBy().equals(securityUtils.getCurrentAccountId())) {
            throw new AccessDeniedException("Chỉ người gửi mới có thể hủy yêu cầu.");
        }
        invoice.setDiscountApproval(null);
        recordApproval(invoice, request, "Hủy yêu cầu chiết khấu", false);
        orderNotificationService.notifySessionUpdated(invoice.getTableSession());
        return invoiceService.getInvoiceById(invoiceId);
    }

    private void requestApproval(Invoice invoice, ManualDiscountAddRequest discount) {
        Long requester = securityUtils.getCurrentAccountId();
        if (requester == null)
            throw new AccessDeniedException("Cần đăng nhập để gửi yêu cầu chiết khấu.");
        InvoiceDiscountApproval request =
                new InvoiceDiscountApproval(
                        java.util.UUID.randomUUID().toString(),
                        requester,
                        discount == null ? null : discount.getType(),
                        discount == null ? null : discount.getValue(),
                        discount == null
                                ? "Bỏ chiết khấu toàn hóa đơn"
                                : discount.getReason().trim(),
                        invoice.getGrandTotal());
        invoice.setDiscountApproval(request);
        recordApproval(invoice, request, "Gửi yêu cầu chiết khấu", false);
        orderNotificationService.notifyDiscountApprovalRequested(invoice.getTableSession());
        orderNotificationService.notifySessionUpdated(invoice.getTableSession());
    }

    private void recordApproval(
            Invoice invoice, InvoiceDiscountApproval request, String action, boolean approved) {
        auditLogService.record(
                AuditEvent.builder()
                        .entityType("Invoice")
                        .entityId(invoice.getId())
                        .branchId(invoice.getBranch().getId())
                        .actionType(AuditAction.DISCOUNT)
                        .approvedByAccountId(approved ? securityUtils.getCurrentAccountId() : null)
                        .valueBefore("quotedTotal=" + request.getQuotedTotal())
                        .valueAfter(
                                "requester="
                                        + request.getRequestedBy()
                                        + "; type="
                                        + request.getType()
                                        + "; value="
                                        + request.getValue()
                                        + "; grandTotal="
                                        + invoice.getGrandTotal())
                        .reason(action + " · " + request.getReason())
                        .build());
    }

    private Invoice lockEditableInvoice(Long invoiceId) {
        Invoice invoice =
                invoiceRepository
                        .findForPayment(invoiceId)
                        .orElseThrow(
                                () ->
                                        new ResourceNotFoundException(
                                                "Không tìm thấy hóa đơn: " + invoiceId));
        tenantGuard.assertBranchAssigned(
                invoice.getBranch().getId(),
                TenantGuard.ROLE_CASHIER,
                TenantGuard.ROLE_BRANCH_MANAGER,
                TenantGuard.ROLE_MANAGER);
        BigDecimal paid = paymentRepository.sumAmountByInvoiceId(invoiceId);
        if (invoice.getStatus() != InvoiceStatus.PENDING
                || invoice.getTableSession() == null
                || invoice.getTableSession().getStatus() != TableSessionStatus.WAITING_FOR_PAY
                || (paid != null && paid.signum() > 0)) {
            throw new ConflictException(
                    "Chỉ có thể sửa chiết khấu khi hóa đơn đang chờ thanh toán và chưa nhận tiền.");
        }
        return invoice;
    }

    private void removeInvoiceDiscounts(Invoice invoice) {
        manualDiscountRepository.findByInvoiceId(invoice.getId()).stream()
                .filter(
                        discount ->
                                discount.getOrder() == null && discount.getOrderDetail() == null)
                .forEach(this::softDeleteAndAudit);
        manualDiscountRepository.flush();
    }

    @Override
    @Transactional(readOnly = true)
    public ManualDiscountResponse getManualDiscountById(Long id) {
        ManualDiscount manualDiscount = findById(id);
        return manualDiscountMapper.toResponse(manualDiscount);
    }

    @Override
    @Transactional(readOnly = true)
    public List<ManualDiscountResponse> getByOrder(Long orderId) {
        return manualDiscountRepository.findByOrderId(orderId).stream()
                .map(manualDiscountMapper::toResponse)
                .collect(Collectors.toList());
    }

    @Override
    @Transactional(readOnly = true)
    public List<ManualDiscountResponse> getByInvoice(Long invoiceId) {
        return manualDiscountRepository.findByInvoiceId(invoiceId).stream()
                .map(manualDiscountMapper::toResponse)
                .collect(Collectors.toList());
    }

    @Override
    public void deleteManualDiscount(Long id) {
        throw new InvalidParamException("Gửi yêu cầu bỏ chiết khấu trên màn Chốt bàn.");
    }

    private void softDeleteAndAudit(ManualDiscount manualDiscount) {
        manualDiscount.softDelete(null);
        manualDiscountRepository.save(manualDiscount);

        auditLogService.record(
                AuditEvent.builder()
                        .entityType("ManualDiscount")
                        .entityId(manualDiscount.getId())
                        .actionType(AuditAction.DELETE)
                        .branchId(resolveBranchId(manualDiscount))
                        .valueBefore(
                                "type="
                                        + manualDiscount.getType()
                                        + "; value="
                                        + manualDiscount.getValue())
                        .reason("Xóa chiết khấu thủ công")
                        .build());
    }

    /** Chi nhánh của chiết khấu suy ra từ hóa đơn, hoặc từ phiên bàn của order. */
    private Long resolveBranchId(ManualDiscount md) {
        if (md.getInvoice() != null && md.getInvoice().getBranch() != null) {
            return md.getInvoice().getBranch().getId();
        }
        if (md.getOrder() != null
                && md.getOrder().getTableSession() != null
                && md.getOrder().getTableSession().getBranch() != null) {
            return md.getOrder().getTableSession().getBranch().getId();
        }
        return null;
    }

    private ManualDiscount findById(Long id) {
        return manualDiscountRepository
                .findById(id)
                .orElseThrow(
                        () ->
                                new ResourceNotFoundException(
                                        "Không tìm thấy giảm giá thủ công với ID: " + id));
    }
}
