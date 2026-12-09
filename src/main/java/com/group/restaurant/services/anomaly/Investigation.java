package com.group.restaurant.services.anomaly;

import com.group.restaurant.enums.AnomalySeverity;
import com.group.restaurant.enums.AnomalyType;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

public final class Investigation {
    private Investigation() {}

    public enum Mode {
        LLM,
        FALLBACK
    }

    public enum Status {
        RUNNING,
        DONE,
        FAILED
    }

    public enum Trigger {
        MANUAL,
        SCHEDULED
    }

    public enum Verdict {
        LIKELY_FRAUD,
        SUSPICIOUS,
        LIKELY_BENIGN,
        INSUFFICIENT_DATA
    }

    public record Job(
            long id,
            long restaurantId,
            long branchId,
            String alertId,
            AnomalyType type,
            AnomalySeverity severity,
            Long subjectId,
            Integer hour,
            Trigger trigger,
            Long requestedBy,
            LocalDateTime from,
            LocalDateTime to,
            LocalDateTime startedAt) {}

    public record Evidence(String fact, String tool, String entityRef) {}

    public record Trace(
            String tool,
            Map<String, Object> arguments,
            long durationMs,
            String summary,
            boolean truncated) {}

    public record Outcome(
            Mode mode,
            String model,
            Verdict verdict,
            double confidence,
            String summary,
            List<Evidence> evidence,
            List<String> benignExplanations,
            List<String> recommendedActions,
            List<String> limitations,
            List<Trace> toolTrace) {}

    public record View(
            long id,
            long branchId,
            String alertId,
            AnomalyType alertType,
            Trigger trigger,
            Status status,
            Outcome result,
            LocalDateTime startedAt,
            LocalDateTime finishedAt,
            String errorMessage,
            LocalDateTime windowFrom,
            LocalDateTime windowTo) {}
}
