package com.group.restaurant.controllers;

import com.group.restaurant.dtos.response.base.ApiResponse;
import com.group.restaurant.models.OrderDetail;
import com.group.restaurant.repositories.OrderDetailRepository;
import com.group.restaurant.services.printing.PrintEvents;
import com.group.restaurant.services.printing.PrintStore;
import com.group.restaurant.utils.TenantGuard;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * FR-SRV-07: Endpoint để reprint phiếu bếp theo order nếu cần.
 */
@RestController
@RequestMapping("/api/v1/kitchen-tickets")
@RequiredArgsConstructor
public class KitchenTicketController {

    private final OrderDetailRepository orderDetailRepository;
    private final TenantGuard tenant;
    private final PrintEvents printEvents;

    /**
     * Reprint phiếu bếp cho một order (Phục vụ bấm in lại).
     * Chỉ in những dòng đang PREPARING.
     */
    @PostMapping("/reprint/{orderId}")
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public ResponseEntity<ApiResponse<String>> reprintByOrder(@PathVariable Long orderId) {
        List<OrderDetail> preparingDetails =
                orderDetailRepository.findByOrderIdAndStatus(
                        orderId, com.group.restaurant.enums.OrderDetailStatus.PREPARING);

        if (!preparingDetails.isEmpty()) {
            var branch = preparingDetails.getFirst().getOrder().getTableSession().getBranch();
            tenant.assertBranchAssigned(branch.getId());
            printEvents.kitchen(
                    preparingDetails,
                    PrintStore.Ticket.KITCHEN,
                    "PHIẾU BẾP · IN LẠI",
                    PrintStore.uuid(),
                    true);
        }
        return ResponseEntity.ok(
                ApiResponse.success("Đã gửi lại phiếu bếp cho order #" + orderId, null));
    }
}
