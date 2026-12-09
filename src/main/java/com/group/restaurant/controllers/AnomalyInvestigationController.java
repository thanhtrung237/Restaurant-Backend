package com.group.restaurant.controllers;

import com.group.restaurant.configurations.jwt.AccountUserDetails;
import com.group.restaurant.dtos.response.base.ResponseSuccess;
import com.group.restaurant.services.anomaly.AnomalyInvestigationService;
import com.group.restaurant.services.anomaly.Investigation.View;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("${api.prefix}/reports/anomalies")
@PreAuthorize("isAuthenticated()")
public class AnomalyInvestigationController {
    private final AnomalyInvestigationService service;

    public AnomalyInvestigationController(AnomalyInvestigationService service) {
        this.service = service;
    }

    public record Start(
            @NotEmpty @Size(max = 50) List<@NotNull @Positive Long> branchIds,
            @NotNull LocalDateTime from,
            @NotNull LocalDateTime to,
            @NotBlank @Size(max = 100) String alertId) {}

    public record Accepted(long investigationId) {}

    @PostMapping("/investigate")
    public ResponseEntity<ResponseSuccess<Accepted>> start(
            @Valid @RequestBody Start input,
            @AuthenticationPrincipal AccountUserDetails principal) {
        long id =
                service.investigate(
                        input.branchIds(), input.from(), input.to(), input.alertId(), principal);
        return ResponseEntity.accepted()
                .body(
                        new ResponseSuccess<>(
                                HttpStatus.ACCEPTED,
                                "Đã tiếp nhận yêu cầu điều tra",
                                new Accepted(id)));
    }

    @GetMapping("/investigations/{id}")
    public ResponseSuccess<View> get(@PathVariable long id) {
        return new ResponseSuccess<>(HttpStatus.OK, "Kết quả điều tra", service.get(id));
    }

    @GetMapping("/investigations")
    public ResponseSuccess<List<View>> list(
            @RequestParam List<Long> branchIds,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime to) {
        return new ResponseSuccess<>(
                HttpStatus.OK, "Lịch sử điều tra", service.list(branchIds, from, to));
    }
}
