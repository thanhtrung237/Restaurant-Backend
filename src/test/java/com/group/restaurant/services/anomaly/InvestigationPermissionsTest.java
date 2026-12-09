package com.group.restaurant.services.anomaly;

import static com.group.restaurant.services.anomaly.Investigation.*;
import static com.group.restaurant.services.anomaly.InvestigationAgentTest.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.group.restaurant.dtos.response.report.AnomalyAlert;
import com.group.restaurant.dtos.response.report.AnomalyReportResponse;
import com.group.restaurant.enums.AnomalySeverity;
import com.group.restaurant.enums.AnomalyType;
import com.group.restaurant.enums.OperationalPermission;
import com.group.restaurant.repositories.BranchRepository;
import com.group.restaurant.services.AnomalyDetectionService;
import com.group.restaurant.services.AuditLogService;
import com.group.restaurant.services.OperationalPermissionService;
import com.group.restaurant.utils.TenantGuard;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class InvestigationPermissionsTest {
    private final TenantGuard tenant = mock(TenantGuard.class);
    private final OperationalPermissionService permissions =
            mock(OperationalPermissionService.class);
    private final AnomalyDetectionService detection = mock(AnomalyDetectionService.class);
    private final InvestigationStore store = mock(InvestigationStore.class);
    private final AnomalyInvestigationService service =
            new AnomalyInvestigationService(
                    mock(BranchRepository.class),
                    tenant,
                    permissions,
                    detection,
                    store,
                    mock(InvestigationAgent.class),
                    mock(AuditLogService.class),
                    mock(InvestigationDiscord.class));

    @AfterEach
    void close() {
        service.shutdown();
    }

    @Test
    void deniesStartAndReadWithoutBranchReportPermission() {
        when(tenant.currentRestaurantIdOrNull()).thenReturn(1L);
        doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN))
                .when(permissions)
                .require(2L, OperationalPermission.VIEW_REPORT);
        assertThatThrownBy(
                        () ->
                                service.investigate(
                                        List.of(2L), NOW.minusDays(1), NOW, "ANOM-DISC-7", null))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        error ->
                                org.assertj.core.api.Assertions.assertThat(error.getStatusCode())
                                        .isEqualTo(HttpStatus.FORBIDDEN));
        verifyNoInteractions(detection, store);

        when(store.get(1, 9))
                .thenReturn(
                        Optional.of(
                                new View(
                                        9,
                                        2,
                                        "ANOM-DISC-7",
                                        AnomalyType.SUSPICIOUS_DISCOUNT,
                                        Trigger.MANUAL,
                                        Status.RUNNING,
                                        null,
                                        NOW,
                                        null,
                                        null,
                                        NOW.minusDays(1),
                                        NOW)));
        assertThatThrownBy(() -> service.get(9))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        error ->
                                org.assertj.core.api.Assertions.assertThat(error.getStatusCode())
                                        .isEqualTo(HttpStatus.FORBIDDEN));
    }

    @Test
    void startsDiscountAndSurgeWithTheCorrectNullableSubjectFields() {
        when(tenant.currentRestaurantIdOrNull()).thenReturn(1L);
        var discount =
                AnomalyAlert.builder()
                        .id("ANOM-DISC-7")
                        .type(AnomalyType.SUSPICIOUS_DISCOUNT)
                        .severity(AnomalySeverity.CRITICAL)
                        .metrics(Map.of("branchId", 2L, "invoiceId", 7L))
                        .build();
        var surge =
                AnomalyAlert.builder()
                        .id("ANOM-SURGE-2-18")
                        .type(AnomalyType.SURGE_CANCELLATION)
                        .severity(AnomalySeverity.CRITICAL)
                        .metrics(Map.of("branchId", 2L, "hour", 18))
                        .build();
        when(detection.detectForInvestigation(List.of(2L), NOW.minusDays(1), NOW))
                .thenReturn(
                        AnomalyReportResponse.builder().alerts(List.of(discount, surge)).build());
        when(store.create(any()))
                .thenAnswer(
                        call -> {
                            Job job = call.getArgument(0);
                            if (job.type() == AnomalyType.SUSPICIOUS_DISCOUNT) {
                                assertThat(job.hour()).isNull();
                                assertThat(job.subjectId()).isEqualTo(7L);
                            } else {
                                assertThat(job.hour()).isEqualTo(18);
                                assertThat(job.subjectId()).isNull();
                            }
                            return new InvestigationStore.Created(9, false);
                        });
        assertThat(service.investigate(List.of(2L), NOW.minusDays(1), NOW, discount.getId(), null))
                .isEqualTo(9L);
        assertThat(service.investigate(List.of(2L), NOW.minusDays(1), NOW, surge.getId(), null))
                .isEqualTo(9L);
    }
}
