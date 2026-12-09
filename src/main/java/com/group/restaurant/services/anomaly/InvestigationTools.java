package com.group.restaurant.services.anomaly;

import static com.group.restaurant.services.anomaly.Investigation.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
class InvestigationTools {
    private static final int MAX_ROWS = 50;
    private final JdbcClient jdbc;

    record Output(List<Map<String, Object>> rows, boolean truncated) {}

    InvestigationTools(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    static List<Map<String, Object>> declarations() {
        var number = Map.of("type", "INTEGER");
        var string = Map.of("type", "STRING");
        var days = Map.of("days", number);
        return List.of(
                declaration(
                        "get_invoice_details",
                        "Hóa đơn cảnh báo và các dòng chiết khấu",
                        Map.of("invoiceId", number),
                        "invoiceId"),
                declaration(
                        "get_session_timeline",
                        "Các lượt gọi, hủy món, chia sẻ tạm tính và thu tiền trong phiên",
                        Map.of("sessionId", number),
                        "sessionId"),
                declaration(
                        "get_staff_discount_history",
                        "Lịch sử giảm giá theo ca và mã người duyệt",
                        Map.of("accountId", number, "days", number),
                        "accountId",
                        "days"),
                declaration(
                        "get_staff_cancellation_history",
                        "Thống kê hủy món theo ca và mã lý do",
                        Map.of("accountId", number, "days", number),
                        "accountId",
                        "days"),
                declaration(
                        "query_audit_log",
                        "Nhật ký rút gọn. actionType và performedById là tùy chọn",
                        Map.of(
                                "branchId",
                                number,
                                "days",
                                number,
                                "limit",
                                number,
                                "actionType",
                                string,
                                "performedById",
                                number),
                        "branchId",
                        "days",
                        "limit"),
                declaration(
                        "get_branch_baseline",
                        "Đường cơ sở. metric là DISCOUNT hoặc CANCELLATION",
                        Map.of("branchId", number, "days", number, "metric", string),
                        "branchId",
                        "days",
                        "metric"),
                declaration(
                        "compare_with_peers",
                        "So sánh với nhóm đồng nghiệp ẩn danh. metric là DISCOUNT hoặc CANCELLATION",
                        Map.of(
                                "branchId",
                                number,
                                "accountId",
                                number,
                                "days",
                                number,
                                "metric",
                                string),
                        "branchId",
                        "accountId",
                        "days",
                        "metric"));
    }

    private static Map<String, Object> declaration(
            String name, String description, Map<String, ?> fields, String... required) {
        return Map.of(
                "name",
                name,
                "description",
                description,
                "parameters",
                Map.of("type", "OBJECT", "properties", fields, "required", List.of(required)));
    }

    @Transactional(readOnly = true, timeout = 4)
    public Output execute(Job job, String name, JsonNode args) {
        int days = args.has("days") ? bounded(args, "days", 1, 90) : 30;
        int limit = args.has("limit") ? bounded(args, "limit", 1, MAX_ROWS) : MAX_ROWS;
        if (args.has("branchId") && id(args, "branchId") != job.branchId())
            throw new IllegalArgumentException("Chi nhánh ngoài phạm vi");
        var params = new LinkedHashMap<String, Object>();
        params.put("branch", job.branchId());
        params.put("restaurant", job.restaurantId());
        params.put("from", job.to().minusDays(days));
        params.put("to", job.to());
        params.put("windowFrom", job.from());
        params.put("limit", limit + 1);
        String sql =
                switch (name) {
                    case "get_invoice_details" -> {
                        requireSubject(job, id(args, "invoiceId"), "SUSPICIOUS_DISCOUNT");
                        params.put("subject", job.subjectId());
                        yield INVOICE;
                    }
                    case "get_session_timeline" -> {
                        requireSubject(job, id(args, "sessionId"), "REPEATED_TABLE_CANCELLATIONS");
                        params.put("subject", job.subjectId());
                        yield TIMELINE;
                    }
                    case "get_staff_discount_history" -> {
                        scopeStaff(job, args, params);
                        yield DISCOUNT_HISTORY;
                    }
                    case "get_staff_cancellation_history" -> {
                        scopeStaff(job, args, params);
                        yield CANCEL_HISTORY;
                    }
                    case "query_audit_log" -> {
                        if (args.has("performedById")) {
                            long staff = id(args, "performedById");
                            assertStaff(job, staff);
                            params.put("actor", staff);
                        } else params.put("actor", 0L);
                        String action = args.path("actionType").asText("");
                        if (!action.matches("[A-Z_]{0,50}"))
                            throw new IllegalArgumentException("Mã thao tác sai");
                        params.put("action", action);
                        params.put("hour", job.hour() == null ? -1 : job.hour());
                        yield AUDIT;
                    }
                    case "get_branch_baseline" ->
                            metric(args).equals("DISCOUNT") ? BASELINE_DISCOUNT : BASELINE_CANCEL;
                    case "compare_with_peers" -> {
                        scopeStaff(job, args, params);
                        yield metric(args).equals("DISCOUNT") ? PEERS_DISCOUNT : PEERS_CANCEL;
                    }
                    default -> throw new IllegalArgumentException("Công cụ không được phép");
                };
        var rows = jdbc.sql(sql).params(params).query().listOfRows();
        return new Output(
                List.copyOf(rows.subList(0, Math.min(rows.size(), limit))), rows.size() > limit);
    }

    private void scopeStaff(Job job, JsonNode args, Map<String, Object> params) {
        long staff = id(args, "accountId");
        assertStaff(job, staff);
        params.put("staff", staff);
    }

    @Transactional(readOnly = true, timeout = 4)
    public List<Long> cancellationActors(Job job) {
        String sql =
                """
                SELECT DISTINCT od.cancelled_by FROM order_detail od
                JOIN table_session ts ON ts.id = od.table_session_id
                JOIN branch b ON b.id = ts.branch_id
                JOIN account ac ON ac.id = od.cancelled_by AND ac.restaurant_id = b.restaurant_id
                WHERE b.id = :branch AND b.restaurant_id = :restaurant
                  AND ts.is_deleted = false AND b.is_deleted = false AND od.is_deleted = false AND od.status = 3
                  AND ts.created_at BETWEEN :from AND :to
                  AND (:subject = 0 OR ts.id = :subject)
                  AND (:hour = -1 OR HOUR(od.created_at) = :hour)
                ORDER BY od.cancelled_by LIMIT 3
                """;
        return jdbc.sql(sql)
                .param("branch", job.branchId())
                .param("restaurant", job.restaurantId())
                .param("from", job.from())
                .param("to", job.to())
                .param("subject", job.subjectId() == null ? 0L : job.subjectId())
                .param("hour", job.hour() == null ? -1 : job.hour())
                .query(Long.class)
                .list();
    }

    private void assertStaff(Job job, long account) {
        long found =
                jdbc.sql(
                                """
                SELECT COUNT(*) FROM account a WHERE a.id = :staff AND a.restaurant_id = :restaurant
                AND (EXISTS (SELECT 1 FROM assignment g WHERE g.account_id = a.id
                        AND g.branch_id = :branch AND g.is_deleted = false)
                    OR EXISTS (SELECT 1 FROM audit_log l WHERE l.performed_by = a.id
                        AND l.branch_id = :branch AND l.is_deleted = false
                        AND l.occurred_at BETWEEN :from AND :to)
                    OR EXISTS (SELECT 1 FROM manual_discount m JOIN invoice i ON i.id = m.invoice_id
                        WHERE m.applied_by = a.id AND i.branch_id = :branch AND m.is_deleted = false
                        AND i.is_deleted = false AND i.created_at BETWEEN :from AND :to)
                    OR EXISTS (SELECT 1 FROM order_detail od JOIN table_session ts ON ts.id = od.table_session_id
                        WHERE od.cancelled_by = a.id AND ts.branch_id = :branch AND od.is_deleted = false
                        AND ts.is_deleted = false AND od.cancelled_at BETWEEN :from AND :to))
                """)
                        .param("staff", account)
                        .param("restaurant", job.restaurantId())
                        .param("branch", job.branchId())
                        .param("from", job.to().minusDays(90))
                        .param("to", job.to())
                        .query(Long.class)
                        .single();
        if (found == 0) throw new IllegalArgumentException("Nhân viên ngoài phạm vi");
    }

    private static void requireSubject(Job job, long id, String type) {
        if (job.subjectId() == null || job.subjectId() != id || !job.type().name().equals(type))
            throw new IllegalArgumentException("Đối tượng ngoài phạm vi cảnh báo");
    }

    private static long id(JsonNode args, String field) {
        var value = args.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() <= 0)
            throw new IllegalArgumentException("Tham số ID không hợp lệ");
        return value.longValue();
    }

    private static int bounded(JsonNode args, String field, int min, int max) {
        long value = id(args, field);
        if (value < min || value > max) throw new IllegalArgumentException("Tham số vượt giới hạn");
        return (int) value;
    }

    private static String metric(JsonNode args) {
        String value = args.path("metric").asText("");
        if (!value.equals("DISCOUNT") && !value.equals("CANCELLATION"))
            throw new IllegalArgumentException("Chỉ số không hợp lệ");
        return value;
    }

    private static final String INVOICE =
            """
            SELECT CONCAT('Invoice#', i.id) AS entityRef, i.id AS invoiceId,
                i.created_at AS invoiceAt, i.sub_total_before_discount AS subtotal,
                i.total_manual_discount AS discountAmount,
                ROUND(100 * i.total_manual_discount / NULLIF(i.sub_total_before_discount, 0),2) AS discountPct,
                b.discount_approval_threshold AS thresholdVnd,
                i.total_manual_discount > b.discount_approval_threshold AS exceedsThreshold,
                m.id AS discountId, m.applied_by AS appliedBy, m.approved_by AS approvedBy,
                m.type AS discountTypeCode, m.value AS enteredDiscount
            FROM invoice i JOIN branch b ON b.id = i.branch_id
            LEFT JOIN manual_discount m ON m.invoice_id = i.id AND m.is_deleted = false
            WHERE b.id = :branch AND b.restaurant_id = :restaurant AND b.is_deleted = false
                AND i.id = :subject AND i.is_deleted = false AND i.created_at BETWEEN :windowFrom AND :to
            ORDER BY m.id LIMIT :limit
            """;

    private static final String TIMELINE =
            """
            SELECT CONCAT('Session#', ts.id) AS entityRef, ts.opened_at AS openedAt, ts.closed_at AS closedAt,
                o.id AS orderId, o.created_at AS orderAt, od.id AS cancelledLine,
                od.cancel_reason AS reasonCode, od.cancelled_by AS cancelledBy, od.cancelled_at AS cancelledAt,
                od.quantity AS quantity, od.price_at_order_time AS unitPrice,
                (SELECT MAX(i.quote_shared_at) FROM invoice i
                    WHERE i.table_session_id = ts.id AND i.branch_id = :branch AND i.is_deleted = false
                    AND i.quote_shared_at <= :to) AS quoteSharedAt,
                (SELECT MAX(p.paid_at) FROM payment p JOIN invoice i ON i.id = p.invoice_id
                    WHERE i.table_session_id = ts.id AND i.branch_id = :branch
                    AND i.is_deleted = false AND p.is_deleted = false AND p.paid_at <= :to) AS paidAt
            FROM table_session ts JOIN branch b ON b.id = ts.branch_id
            LEFT JOIN orders o ON o.table_session_id = ts.id AND o.is_deleted = false AND o.created_at <= :to
            LEFT JOIN order_detail od ON od.order_id = o.id AND od.is_deleted = false AND od.status = 3
                AND od.cancelled_at <= :to
            WHERE b.id = :branch AND b.restaurant_id = :restaurant AND b.is_deleted = false
                AND ts.id = :subject AND ts.is_deleted = false AND ts.created_at BETWEEN :windowFrom AND :to
            ORDER BY o.created_at, od.cancelled_at LIMIT :limit
            """;

    private static final String DISCOUNT_STAFF_INVOICES =
            """
            SELECT DISTINCT m.applied_by AS staffId, i.id AS invoiceId, i.created_at AS invoiceAt,
                i.total_manual_discount AS amount,
                100 * i.total_manual_discount / NULLIF(i.sub_total_before_discount, 0) AS pct
            FROM manual_discount m JOIN invoice i ON i.id = m.invoice_id JOIN branch b ON b.id = i.branch_id
            JOIN account a ON a.id = m.applied_by AND a.restaurant_id = b.restaurant_id
            WHERE b.id = :branch AND b.restaurant_id = :restaurant AND b.is_deleted = false
                AND m.is_deleted = false AND i.is_deleted = false AND i.status IN (1,4)
                AND i.created_at BETWEEN :from AND :to AND i.total_manual_discount > 0
            """;
    private static final String DISCOUNT_HISTORY =
            """
            SELECT CONCAT('Staff#', :staff) AS entityRef, t.*, p.approverId, p.approvedInvoiceCount
            FROM (
                SELECT COUNT(*) AS invoiceCount, SUM(amount) AS sumAmount, ROUND(AVG(pct),2) AS averagePct,
                SUM(CASE WHEN HOUR(invoiceAt) BETWEEN 6 AND 13 THEN 1 ELSE 0 END) AS morningCount,
                SUM(CASE WHEN HOUR(invoiceAt) BETWEEN 14 AND 16 THEN 1 ELSE 0 END) AS afternoonCount,
                SUM(CASE WHEN HOUR(invoiceAt) < 6 OR HOUR(invoiceAt) >= 17 THEN 1 ELSE 0 END) AS eveningCount
                FROM (
            """
                    + DISCOUNT_STAFF_INVOICES
                    + """
                ) AS scoped WHERE staffId = :staff GROUP BY staffId
            ) AS t LEFT JOIN (
                SELECT m.approved_by AS approverId, COUNT(DISTINCT s.invoiceId) AS approvedInvoiceCount
                FROM (
            """
                    + DISCOUNT_STAFF_INVOICES
                    + """
                ) AS s JOIN manual_discount m ON m.invoice_id = s.invoiceId AND m.applied_by = :staff
                WHERE s.staffId = :staff AND m.is_deleted = false GROUP BY m.approved_by
            ) AS p ON 1=1 ORDER BY p.approvedInvoiceCount DESC LIMIT :limit
            """;

    private static final String CANCEL_ROWS =
            """
            FROM order_detail od JOIN orders o ON o.id = od.order_id
            JOIN table_session ts ON ts.id = od.table_session_id JOIN branch b ON b.id = ts.branch_id
            WHERE b.id = :branch AND b.restaurant_id = :restaurant AND b.is_deleted = false
            AND od.is_deleted = false AND o.is_deleted = false AND ts.is_deleted = false
            """;
    private static final String CANCEL_HISTORY =
            """
            SELECT CONCAT('Staff#', :staff) AS entityRef, c.*, r.*
            FROM (
                SELECT od.cancel_reason AS reasonCode, COUNT(*) AS cancellationCount,
                    SUM(CASE WHEN HOUR(od.cancelled_at) BETWEEN 6 AND 13 THEN 1 ELSE 0 END) AS morningCount,
                    SUM(CASE WHEN HOUR(od.cancelled_at) BETWEEN 14 AND 16 THEN 1 ELSE 0 END) AS afternoonCount,
                    SUM(CASE WHEN HOUR(od.cancelled_at) < 6 OR HOUR(od.cancelled_at) >= 17 THEN 1 ELSE 0 END) AS eveningCount
            """
                    + CANCEL_ROWS
                    + """
                AND od.status = 3 AND od.cancelled_by = :staff AND od.cancelled_at BETWEEN :from AND :to
                GROUP BY od.cancel_reason
            ) AS c CROSS JOIN (
                SELECT COUNT(*) AS orderedLines,
                    ROUND(100.0 * SUM(CASE WHEN od.status = 3 THEN 1 ELSE 0 END) / NULLIF(COUNT(*),0),2)
                    AS ownOrderCancelledPct
            """
                    + CANCEL_ROWS
                    + """
                AND o.ordered_by = :staff AND od.created_at BETWEEN :from AND :to
            ) AS r ORDER BY c.cancellationCount DESC LIMIT :limit
            """;
    private static final String AUDIT =
            """
            SELECT CONCAT('Audit#', l.id) AS entityRef, l.occurred_at AS occurredAt,
                CASE WHEN l.action_type IN ('CANCEL','DISCOUNT','UPDATE','CREATE','DELETE','PAYMENT')
                    THEN l.action_type ELSE 'OTHER' END AS actionCode,
                l.entity_id AS relatedId, l.performed_by AS performedBy, l.approved_by AS approvedBy
            FROM audit_log l JOIN branch b ON b.id = l.branch_id
            WHERE b.id = :branch AND b.restaurant_id = :restaurant AND l.is_deleted = false
                AND b.is_deleted = false AND l.occurred_at BETWEEN :from AND :to
                AND (:actor = 0 OR l.performed_by = :actor) AND (:action = '' OR l.action_type = :action)
                AND (:hour = -1 OR HOUR(l.occurred_at) = :hour)
            ORDER BY l.occurred_at DESC, l.id DESC LIMIT :limit
            """;
    private static final String BASELINE_DISCOUNT =
            """
            SELECT CONCAT('Branch#', b.id) AS entityRef, COUNT(*) AS sampleCount,
                ROUND(AVG(100 * COALESCE(i.total_manual_discount,0) / i.sub_total_before_discount),2) AS averagePct,
                ROUND(STDDEV_POP(100 * COALESCE(i.total_manual_discount,0) / i.sub_total_before_discount),2) AS stdDevPct
            FROM invoice i JOIN branch b ON b.id = i.branch_id
            WHERE b.id = :branch AND b.restaurant_id = :restaurant AND b.is_deleted = false
                AND i.is_deleted = false AND i.status IN (1,4) AND i.sub_total_before_discount > 0
                AND i.created_at BETWEEN :from AND :to
            GROUP BY b.id LIMIT :limit
            """;
    private static final String BASELINE_CANCEL =
            """
            SELECT CONCAT('Branch#', :branch) AS entityRef, hourOfDay, COUNT(*) AS activeHourSamples,
                ROUND(AVG(cancelCount),2) AS avgCancellations,
                ROUND(STDDEV_POP(cancelCount),2) AS stdDevCancellations
            FROM (
                SELECT DATE(od.created_at) AS workDate, HOUR(od.created_at) AS hourOfDay,
                    SUM(CASE WHEN od.status = 3 THEN 1 ELSE 0 END) AS cancelCount
            """
                    + CANCEL_ROWS
                    + """
                AND od.created_at BETWEEN :from AND :to
                GROUP BY DATE(od.created_at), HOUR(od.created_at)
            ) AS hourly GROUP BY hourOfDay ORDER BY hourOfDay LIMIT :limit
            """;

    private static final String PEER_SUMMARY =
            """
            SELECT CONCAT('Staff#', :staff) AS entityRef, MAX(CASE WHEN staffId = :staff THEN metric END) AS staffPct,
                COUNT(CASE WHEN staffId <> :staff THEN metric END) AS peerCount,
                ROUND(AVG(CASE WHEN staffId <> :staff THEN metric END),2) AS anonymousPeerAvgPct
            FROM (
            """;
    private static final String PEER_LIMIT =
            """
            ) AS per_staff
            HAVING COUNT(CASE WHEN staffId = :staff THEN metric END) > 0
            LIMIT :limit
            """;
    private static final String PEERS_DISCOUNT =
            PEER_SUMMARY
                    + "SELECT staffId, AVG(pct) AS metric FROM ("
                    + DISCOUNT_STAFF_INVOICES
                    + """
            ) AS scoped GROUP BY staffId
            """
                    + PEER_LIMIT;
    private static final String PEERS_CANCEL =
            PEER_SUMMARY
                    + """
                SELECT o.ordered_by AS staffId, 100.0 * AVG(CASE WHEN od.status = 3 THEN 1 ELSE 0 END) AS metric
            """
                    + CANCEL_ROWS
                    + """
                AND o.ordered_by IS NOT NULL AND od.created_at BETWEEN :from AND :to
                GROUP BY o.ordered_by
            """
                    + PEER_LIMIT;
}
