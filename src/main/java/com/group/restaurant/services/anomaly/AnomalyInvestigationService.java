package com.group.restaurant.services.anomaly;

import static com.group.restaurant.services.anomaly.Investigation.*;
import static org.springframework.http.HttpStatus.*;

import com.group.restaurant.configurations.jwt.AccountUserDetails;
import com.group.restaurant.dtos.response.report.AnomalyAlert;
import com.group.restaurant.enums.AnomalySeverity;
import com.group.restaurant.enums.OperationalPermission;
import com.group.restaurant.repositories.BranchRepository;
import com.group.restaurant.services.AnomalyDetectionService;
import com.group.restaurant.services.AuditLogService;
import com.group.restaurant.services.OperationalPermissionService;
import com.group.restaurant.services.audit.AuditEvent;
import com.group.restaurant.utils.TenantGuard;
import jakarta.annotation.PreDestroy;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@Slf4j
public class AnomalyInvestigationService {
    private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private final BranchRepository branches;
    private final TenantGuard tenant;
    private final OperationalPermissionService permissions;
    private final AnomalyDetectionService detection;
    private final InvestigationStore store;
    private final InvestigationAgent agent;
    private final AuditLogService audit;
    private final InvestigationDiscord discord;
    private final ExecutorService executor =
            new ThreadPoolExecutor(
                    2,
                    2,
                    0,
                    TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(12),
                    Thread.ofPlatform().name("anomaly-investigation-", 0).factory());

    @Value("${anomaly.agent.enabled:true}")
    private boolean enabled;

    @Value("${anomaly.agent.daily-calls:40}")
    private int dailyCalls;

    @Value("${anomaly.agent.scheduler.enabled:false}")
    private boolean schedulerEnabled;

    @Value("${anomaly.agent.scheduler.max-per-run:5}")
    private int scheduledLimit;

    public AnomalyInvestigationService(
            BranchRepository branches,
            TenantGuard tenant,
            OperationalPermissionService permissions,
            AnomalyDetectionService detection,
            InvestigationStore store,
            InvestigationAgent agent,
            AuditLogService audit,
            InvestigationDiscord discord) {
        this.branches = branches;
        this.tenant = tenant;
        this.permissions = permissions;
        this.detection = detection;
        this.store = store;
        this.agent = agent;
        this.audit = audit;
        this.discord = discord;
    }

    public long investigate(
            List<Long> ids,
            LocalDateTime from,
            LocalDateTime to,
            String alertId,
            AccountUserDetails principal) {
        range(from, to);
        var checked = checkBranches(ids);
        long restaurant = restaurant();
        var alert =
                detection.detectForInvestigation(checked, from, to).getAlerts().stream()
                        .filter(value -> alertId.equals(value.getId()))
                        .findFirst()
                        .orElseThrow(
                                () ->
                                        new ResponseStatusException(
                                                NOT_FOUND,
                                                "Không tìm thấy cảnh báo trong khoảng đã chọn."));
        long branch = number(alert, "branchId").longValue();
        if (!checked.contains(branch)) throw new ResponseStatusException(FORBIDDEN);
        return queue(
                restaurant,
                branch,
                alert,
                from,
                to,
                Trigger.MANUAL,
                principal == null ? null : principal.getAccount().getId());
    }

    public View get(long id) {
        var view =
                store.get(restaurant(), id)
                        .orElseThrow(() -> new ResponseStatusException(NOT_FOUND));
        checkBranches(List.of(view.branchId()));
        return view;
    }

    public List<View> list(List<Long> ids, LocalDateTime from, LocalDateTime to) {
        range(from, to);
        return store.list(restaurant(), checkBranches(ids), from, to);
    }

    private long queue(
            long restaurant,
            long branch,
            AnomalyAlert alert,
            LocalDateTime from,
            LocalDateTime to,
            Trigger trigger,
            Long account) {
        Long subject =
                switch (alert.getType()) {
                    case SUSPICIOUS_DISCOUNT -> number(alert, "invoiceId").longValue();
                    case REPEATED_TABLE_CANCELLATIONS -> number(alert, "sessionId").longValue();
                    default -> null;
                };
        Integer hour =
                alert.getType() == com.group.restaurant.enums.AnomalyType.SURGE_CANCELLATION
                        ? Integer.valueOf(number(alert, "hour").intValue())
                        : null;
        var started = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
        var draft =
                new Job(
                        0,
                        restaurant,
                        branch,
                        alert.getId(),
                        alert.getType(),
                        alert.getSeverity(),
                        subject,
                        hour,
                        trigger,
                        account,
                        from.truncatedTo(ChronoUnit.MICROS),
                        to.truncatedTo(ChronoUnit.MICROS),
                        started);
        var result = store.create(draft);
        if (!result.queued()) return result.id();
        var job =
                new Job(
                        result.id(),
                        restaurant,
                        branch,
                        draft.alertId(),
                        draft.type(),
                        draft.severity(),
                        subject,
                        hour,
                        trigger,
                        account,
                        draft.from(),
                        draft.to(),
                        started);
        audit(job, "INVESTIGATION_STARTED");
        try {
            executor.execute(() -> run(job));
        } catch (RejectedExecutionException ex) {
            store.fail(job, "Hàng đợi đang đầy. Vui lòng thử lại.");
            audit(job, "INVESTIGATION_FAILED");
        }
        return result.id();
    }

    private void run(Job job) {
        try {
            var outcome =
                    agent.investigate(
                            job,
                            enabled,
                            () -> store.claim(job.restaurantId(), LocalDate.now(ZONE), dailyCalls));
            if (store.complete(job, outcome)) {
                audit(job, "INVESTIGATION_COMPLETED");
                discord.send(job, outcome);
            }
        } catch (RuntimeException ex) {
            log.warn(
                    "Investigation failed id={} cause={}", job.id(), ex.getClass().getSimpleName());
            store.fail(job, "Không thể hoàn tất điều tra.");
            audit(job, "INVESTIGATION_FAILED");
        }
    }

    @Scheduled(cron = "${anomaly.agent.scheduler.cron:0 10 0 * * *}", zone = "Asia/Ho_Chi_Minh")
    public void schedule() {
        if (!schedulerEnabled || scheduledLimit < 1) return;
        var from = LocalDate.now(ZONE).minusDays(1).atStartOfDay();
        var to = from.plusDays(1).minusSeconds(1);
        int count = 0;
        for (var branch : branches.findAll()) {
            long branchId = branch.getId();
            long restaurant = branch.getRestaurant().getId();
            var alerts = detection.detectForInvestigation(List.of(branchId), from, to).getAlerts();
            for (var alert : alerts) {
                if (alert.getSeverity() != AnomalySeverity.CRITICAL) continue;
                queue(restaurant, branchId, alert, from, to, Trigger.SCHEDULED, null);
                if (++count >= scheduledLimit) return;
            }
        }
    }

    private void audit(Job job, String action) {
        audit.record(
                AuditEvent.builder()
                        .entityType("AnomalyInvestigation")
                        .entityId(job.id())
                        .actionType(action)
                        .restaurantId(job.restaurantId())
                        .branchId(job.branchId())
                        .performedByAccountId(job.requestedBy())
                        .reason("Điều tra cảnh báo vận hành")
                        .build());
    }

    private List<Long> checkBranches(List<Long> ids) {
        if (ids == null || ids.isEmpty() || ids.size() > 50)
            throw new ResponseStatusException(BAD_REQUEST, "Chọn từ 1 đến 50 chi nhánh.");
        var checked = ids.stream().distinct().toList();
        for (long id : checked) {
            tenant.assertBranch(id);
            permissions.require(id, OperationalPermission.VIEW_REPORT);
        }
        return checked;
    }

    private long restaurant() {
        var restaurant = tenant.currentRestaurantIdOrNull();
        if (restaurant == null) throw new ResponseStatusException(FORBIDDEN);
        return restaurant;
    }

    private static void range(LocalDateTime from, LocalDateTime to) {
        if (from == null || to == null || to.isBefore(from))
            throw new ResponseStatusException(BAD_REQUEST, "Khoảng ngày điều tra không hợp lệ.");
    }

    private static Number number(AnomalyAlert alert, String key) {
        if (alert.getMetrics().get(key) instanceof Number n) return n;
        throw new ResponseStatusException(BAD_REQUEST, "Cảnh báo thiếu thông tin điều tra.");
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
