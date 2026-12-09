package com.group.restaurant.services.anomaly;

import static com.group.restaurant.services.anomaly.Investigation.*;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.restaurant.enums.AnomalyType;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
class InvestigationStore {
    record Created(long id, boolean queued) {}

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    InvestigationStore(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    Created create(Job job) {
        var keys = new GeneratedKeyHolder();
        try {
            jdbc.sql(
                            """
                    INSERT INTO anomaly_investigation
                    (restaurant_id, branch_id, alert_id, alert_type, severity, trigger_type, status,
                        requested_by, started_at, window_from, window_to)
                    VALUES (?, ?, ?, ?, ?, ?, 'RUNNING', ?, ?, ?, ?)
                    """)
                    .param(job.restaurantId())
                    .param(job.branchId())
                    .param(job.alertId())
                    .param(job.type().name())
                    .param(job.severity().name())
                    .param(job.trigger().name())
                    .param(job.requestedBy())
                    .param(job.startedAt())
                    .param(job.from())
                    .param(job.to())
                    .update(keys, "id");
            return new Created(keys.getKey().longValue(), true);
        } catch (DuplicateKeyException duplicate) {
            var existing =
                    jdbc.sql(
                                    """
                    SELECT id FROM anomaly_investigation WHERE restaurant_id = ? AND branch_id = ?
                        AND alert_id = ? AND window_from = ? AND window_to = ? AND trigger_type = ?
                    """)
                            .params(
                                    job.restaurantId(),
                                    job.branchId(),
                                    job.alertId(),
                                    job.from(),
                                    job.to(),
                                    job.trigger().name())
                            .query(Long.class)
                            .single();
            if (job.trigger() == Trigger.SCHEDULED) return new Created(existing, false);
            int retry =
                    jdbc.sql(
                                    """
                    UPDATE anomaly_investigation SET status = 'RUNNING', started_at = ?, finished_at = NULL,
                    error_message = NULL, requested_by = ?
                    WHERE id = ? AND (status = 'FAILED' OR (status = 'RUNNING' AND started_at < ?))
                    """)
                            .param(job.startedAt())
                            .param(job.requestedBy())
                            .param(existing)
                            .param(job.startedAt().minusMinutes(10))
                            .update();
            return new Created(existing, retry == 1);
        }
    }

    boolean complete(Job job, Outcome result) {
        return jdbc.sql(
                                """
                UPDATE anomaly_investigation SET status = 'DONE', mode = ?, verdict = ?, confidence = ?,
                    summary = ?, evidence_json = ?, recommendations_json = ?, tool_trace_json = ?, outcome_json = ?,
                    model = ?, finished_at = ?
                WHERE id = ? AND status = 'RUNNING' AND started_at = ?
                """)
                        .param(result.mode().name())
                        .param(result.verdict().name())
                        .param(result.confidence())
                        .param(result.summary())
                        .param(encode(result.evidence()))
                        .param(encode(result.recommendedActions()))
                        .param(encode(result.toolTrace()))
                        .param(encode(result))
                        .param(result.model())
                        .param(LocalDateTime.now())
                        .param(job.id())
                        .param(job.startedAt())
                        .update()
                == 1;
    }

    void fail(Job job, String reason) {
        jdbc.sql(
                        """
                UPDATE anomaly_investigation SET status = 'FAILED', error_message = ?, finished_at = ?
                WHERE id = ? AND status = 'RUNNING' AND started_at = ?
                """)
                .params(reason, LocalDateTime.now(), job.id(), job.startedAt())
                .update();
    }

    Optional<View> get(long restaurant, long id) {
        return jdbc.sql("SELECT * FROM anomaly_investigation WHERE restaurant_id = ? AND id = ?")
                .params(restaurant, id)
                .query(mapper())
                .optional();
    }

    List<View> list(long restaurant, List<Long> branches, LocalDateTime from, LocalDateTime to) {
        return jdbc.sql(
                        """
                SELECT * FROM anomaly_investigation WHERE restaurant_id = :restaurant AND branch_id IN (:branches)
                AND window_from >= :from AND window_to <= :to
                ORDER BY started_at DESC, id DESC LIMIT 50
                """)
                .param("restaurant", restaurant)
                .param("branches", branches)
                .param("from", from)
                .param("to", to)
                .query(mapper())
                .list();
    }

    @Transactional
    public boolean claim(long restaurant, LocalDate day, int limit) {
        if (limit <= 0) return false;
        jdbc.sql(
                        """
                INSERT INTO anomaly_agent_daily_quota (restaurant_id, quota_date, calls)
                VALUES (?, ?, 0) ON DUPLICATE KEY UPDATE calls = calls
                """)
                .params(restaurant, day)
                .update();
        return jdbc.sql(
                                """
                UPDATE anomaly_agent_daily_quota SET calls = calls + 1
                WHERE restaurant_id = ? AND quota_date = ? AND calls < ?
                """)
                        .params(restaurant, day, limit)
                        .update()
                == 1;
    }

    private RowMapper<View> mapper() {
        return (rs, row) -> {
            String outcome = rs.getString("outcome_json");
            Timestamp finished = rs.getTimestamp("finished_at");
            var started = rs.getTimestamp("started_at").toLocalDateTime();
            var status = Status.valueOf(rs.getString("status"));
            var error = rs.getString("error_message");
            if (status == Status.RUNNING
                    && started.isBefore(LocalDateTime.now().minusMinutes(10))) {
                status = Status.FAILED;
                error = "Lượt điều tra đã gián đoạn. Vui lòng chạy lại.";
            }
            return new View(
                    rs.getLong("id"),
                    rs.getLong("branch_id"),
                    rs.getString("alert_id"),
                    AnomalyType.valueOf(rs.getString("alert_type")),
                    Trigger.valueOf(rs.getString("trigger_type")),
                    status,
                    outcome == null ? null : decode(outcome),
                    started,
                    finished == null ? null : finished.toLocalDateTime(),
                    error,
                    rs.getTimestamp("window_from").toLocalDateTime(),
                    rs.getTimestamp("window_to").toLocalDateTime());
        };
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot encode investigation");
        }
    }

    private Outcome decode(String value) {
        try {
            return json.readValue(value, Outcome.class);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot decode investigation");
        }
    }
}
