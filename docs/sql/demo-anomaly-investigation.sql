-- Run the whole script in the local MySQL schema. Demo only.
SET NAMES utf8mb4;
SET @demo_restaurant_code = 'BM001';
SET @demo_tag = 'seed:anomaly-investigation-v1';

DROP TEMPORARY TABLE IF EXISTS tmp_anomaly_cases;
CREATE TEMPORARY TABLE tmp_anomaly_cases (
    case_no INT PRIMARY KEY,
    branch_no INT NOT NULL,
    opened DATETIME NOT NULL,
    subtotal DECIMAL(14,2) NOT NULL,
    discount DECIMAL(14,2) NOT NULL,
    cancellations INT NOT NULL
);
INSERT INTO tmp_anomaly_cases VALUES
    (1, 1, '2025-11-14 18:00:00', 400000, 120000, 4),
    (2, 1, '2025-11-21 18:00:00', 450000, 135000, 0),
    (3, 1, '2025-11-23 18:00:00', 400000,  24000, 0),
    (4, 2, '2026-01-16 19:00:00', 500000, 175000, 4),
    (5, 2, '2026-01-18 19:00:00', 500000,  30000, 0),
    (6, 1, '2025-10-24 12:00:00', 250000,  10000, 0),
    (7, 1, '2025-10-31 18:00:00', 300000,  15000, 0),
    (8, 1, '2025-11-04 11:00:00', 350000,  21000, 0),
    (9, 1, '2025-11-08 15:00:00', 325000,  13000, 0),
    (10, 1, '2025-11-12 19:00:00', 380000, 19000, 0),
    (11, 1, '2025-11-14 13:00:00', 300000, 12000, 0);

START TRANSACTION;

DROP TEMPORARY TABLE IF EXISTS tmp_anomaly_seed;
CREATE TEMPORARY TABLE tmp_anomaly_seed AS
WITH target_branches AS (
    SELECT b.id, r.id AS restaurant_id, ROW_NUMBER() OVER (ORDER BY b.id) AS branch_no
    FROM branch b JOIN restaurant r ON r.id = b.restaurant_id
    WHERE r.code = @demo_restaurant_code AND r.is_deleted = 0 AND b.is_deleted = 0
), staff AS (
    SELECT DISTINCT b.id AS branch_id, a.id AS account_id, UPPER(ro.code) AS role_code
    FROM target_branches b
    JOIN assignment s ON s.is_deleted = 0 AND (s.branch_id = b.id OR s.branch_id IS NULL)
    JOIN account a ON a.id = s.account_id AND a.restaurant_id = b.restaurant_id AND a.is_deleted = 0
    JOIN role ro ON ro.id = s.role_id AND ro.is_deleted = 0
), branch_resources AS (
    SELECT b.*,
        (SELECT MIN(t.id) FROM dining_table t WHERE t.branch_id = b.id AND t.is_deleted = 0) AS table_id,
        (SELECT MIN(d.id) FROM dish d
         WHERE d.restaurant_id = b.restaurant_id AND d.is_deleted = 0
            AND (d.branch_id IS NULL OR d.branch_id = b.id) AND d.sold_by_weight = 0) AS dish_id,
        (SELECT MIN(s.account_id) FROM staff s WHERE s.branch_id = b.id AND s.role_code = 'CASHIER') AS cashier_id
    FROM target_branches b
)
SELECT c.*, b.id AS branch_id, b.restaurant_id, b.table_id, b.dish_id, b.cashier_id,
    CONCAT('DEMO-AI-', b.id, '-', LPAD(c.case_no, 2, '0')) AS invoice_no,
    COALESCE(
        (SELECT MIN(s.account_id) FROM staff s WHERE s.branch_id = b.id AND s.role_code = 'CASHIER'
             AND s.account_id <> b.cashier_id), b.cashier_id) AS peer_id,
    (SELECT MIN(s.account_id) FROM staff s WHERE s.branch_id = b.id
         AND s.role_code IN ('MANAGER','BRANCH_MANAGER') AND s.account_id <> b.cashier_id) AS approver_id,
    (SELECT MIN(s.account_id) FROM staff s WHERE s.branch_id = b.id AND s.role_code = 'WAITER') AS waiter_id
FROM tmp_anomaly_cases c JOIN branch_resources b ON b.branch_no = c.branch_no
WHERE b.table_id IS NOT NULL AND b.dish_id IS NOT NULL AND b.cashier_id IS NOT NULL;

INSERT INTO table_session (branch_id, table_id, guest_count, status, opened_at, closed_at,
                           note, is_deleted, created_at, create_by)
SELECT s.branch_id, s.table_id, 4, 3, s.opened, s.opened + INTERVAL 30 MINUTE,
       'Dữ liệu mô phỏng để thử điều tra bất thường', 0, s.opened, @demo_tag
FROM tmp_anomaly_seed s
WHERE NOT EXISTS (
    SELECT 1 FROM table_session ts WHERE ts.branch_id = s.branch_id
        AND ts.created_at = s.opened AND ts.create_by = @demo_tag
);

INSERT INTO orders (table_session_id, ordered_by, status, is_deleted, created_at, create_by)
SELECT ts.id, COALESCE(s.waiter_id, s.cashier_id), 2, 0, s.opened + INTERVAL 2 MINUTE, @demo_tag
FROM tmp_anomaly_seed s
JOIN table_session ts ON ts.branch_id = s.branch_id AND ts.created_at = s.opened AND ts.create_by = @demo_tag
WHERE NOT EXISTS (SELECT 1 FROM orders o WHERE o.table_session_id = ts.id AND o.create_by = @demo_tag);

INSERT INTO order_detail (dish_id, order_id, table_session_id, quantity, served_quantity,
    price_at_order_time, price, status, is_billable, is_printed, print_count,
    is_take_away, cancel_reason, cancelled_by, cancelled_at, is_deleted, created_at, create_by)
SELECT s.dish_id, o.id, ts.id, IF(detail_seq.seq = 0, 4, 1), IF(detail_seq.seq = 0, 4, 0),
    IF(detail_seq.seq = 0, s.subtotal / 4, 65000), IF(detail_seq.seq = 0, s.subtotal, 65000),
    IF(detail_seq.seq = 0, 2, 3), IF(detail_seq.seq = 0, 1, 0), 1, 1, 0,
    IF(detail_seq.seq = 0, NULL, 0), IF(detail_seq.seq = 0, NULL, COALESCE(s.waiter_id, s.cashier_id)),
    IF(detail_seq.seq = 0, NULL, TIMESTAMPADD(MINUTE, 10 + detail_seq.seq, s.opened)),
    0, TIMESTAMPADD(MINUTE, 3 + detail_seq.seq, s.opened), @demo_tag
FROM tmp_anomaly_seed s
JOIN table_session ts ON ts.branch_id = s.branch_id AND ts.created_at = s.opened AND ts.create_by = @demo_tag
JOIN orders o ON o.table_session_id = ts.id AND o.create_by = @demo_tag
JOIN (SELECT 0 AS seq UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4) detail_seq
    ON detail_seq.seq <= s.cancellations
WHERE NOT EXISTS (
    SELECT 1 FROM order_detail od WHERE od.order_id = o.id AND od.create_by = @demo_tag
       AND od.created_at = TIMESTAMPADD(MINUTE, 3 + detail_seq.seq, s.opened)
);

INSERT INTO invoice (branch_id, table_session_id, order_id, invoice_number, invoice_note,
    sub_total_before_discount, total_promotion_discount, total_manual_discount, service_fee,
    vat_amount, grand_total, status, e_invoice_attempt_count, quote_shared_at, is_deleted, created_at, create_by)
SELECT s.branch_id, ts.id, o.id, s.invoice_no, 'Hóa đơn mô phỏng điều tra bất thường',
    s.subtotal, 0, s.discount, 0, 0, s.subtotal - s.discount, 1, 0,
    s.opened + INTERVAL 24 MINUTE, 0, s.opened + INTERVAL 25 MINUTE, @demo_tag
FROM tmp_anomaly_seed s
JOIN table_session ts ON ts.branch_id = s.branch_id AND ts.created_at = s.opened AND ts.create_by = @demo_tag
JOIN orders o ON o.table_session_id = ts.id AND o.create_by = @demo_tag
WHERE NOT EXISTS (
    SELECT 1 FROM invoice i WHERE i.branch_id = s.branch_id AND i.invoice_number = s.invoice_no
);

INSERT INTO manual_discount (invoice_id, applied_by, approved_by, type, value,
    reason, is_deleted, created_at, create_by)
SELECT i.id, IF(s.discount >= 100000 OR s.case_no IN (6, 8, 10, 11), s.cashier_id, s.peer_id),
    IF(s.discount >= 100000, s.approver_id, NULL), 2, s.discount,
    'Mô phỏng chiết khấu để kiểm tra báo cáo', 0, i.created_at, @demo_tag
FROM tmp_anomaly_seed s
JOIN invoice i ON i.branch_id = s.branch_id AND i.invoice_number = s.invoice_no AND i.create_by = @demo_tag
WHERE NOT EXISTS (SELECT 1 FROM manual_discount m WHERE m.invoice_id = i.id AND m.create_by = @demo_tag);

INSERT INTO payment (invoice_id, method, amount, paid_at, amount_tendered, is_deleted, created_at, create_by)
SELECT i.id, 1, i.grand_total, s.opened + INTERVAL 28 MINUTE, i.grand_total,
    0, s.opened + INTERVAL 28 MINUTE, @demo_tag
FROM tmp_anomaly_seed s
JOIN invoice i ON i.branch_id = s.branch_id AND i.invoice_number = s.invoice_no AND i.create_by = @demo_tag
WHERE NOT EXISTS (SELECT 1 FROM payment p WHERE p.invoice_id = i.id AND p.create_by = @demo_tag);

INSERT INTO audit_log (restaurant_id, branch_id, performed_by, approved_by, action_type, entity_type,
    entity_id, reason, occurred_at, is_deleted, created_at, create_by)
SELECT s.restaurant_id, s.branch_id, m.applied_by, m.approved_by, 'DISCOUNT', 'Invoice',
    i.id, 'Sự kiện chiết khấu mô phỏng', i.created_at, 0, i.created_at, @demo_tag
FROM tmp_anomaly_seed s
JOIN invoice i ON i.branch_id = s.branch_id AND i.invoice_number = s.invoice_no AND i.create_by = @demo_tag
JOIN manual_discount m ON m.invoice_id = i.id AND m.create_by = @demo_tag
WHERE NOT EXISTS (
    SELECT 1 FROM audit_log a WHERE a.branch_id = s.branch_id AND a.entity_type = 'Invoice'
        AND a.entity_id = i.id AND a.create_by = @demo_tag AND a.action_type = 'DISCOUNT'
);

INSERT INTO audit_log (restaurant_id, branch_id, performed_by, action_type, entity_type,
    entity_id, reason, occurred_at, is_deleted, created_at, create_by)
SELECT s.restaurant_id, s.branch_id, od.cancelled_by, 'CANCEL', 'OrderDetail', od.id,
    'Sự kiện hủy món mô phỏng', od.cancelled_at, 0, od.cancelled_at, @demo_tag
FROM tmp_anomaly_seed s
JOIN table_session ts ON ts.branch_id = s.branch_id AND ts.created_at = s.opened AND ts.create_by = @demo_tag
JOIN order_detail od ON od.table_session_id = ts.id AND od.status = 3 AND od.create_by = @demo_tag
WHERE NOT EXISTS (
    SELECT 1 FROM audit_log a WHERE a.branch_id = s.branch_id AND a.entity_type = 'OrderDetail'
        AND a.entity_id = od.id AND a.create_by = @demo_tag AND a.action_type = 'CANCEL'
);

COMMIT;

SELECT i.branch_id, i.invoice_number, DATE(i.created_at) AS demo_date,
    i.sub_total_before_discount AS subtotal, i.total_manual_discount AS discount,
    ROUND(100 * i.total_manual_discount / NULLIF(i.sub_total_before_discount, 0), 2) AS discount_pct,
    (SELECT COUNT(*) FROM order_detail od WHERE od.table_session_id = i.table_session_id
        AND od.status = 3 AND od.is_deleted = 0) AS cancelled_lines
FROM tmp_anomaly_seed s
JOIN invoice i ON i.branch_id = s.branch_id AND i.invoice_number = s.invoice_no AND i.create_by = @demo_tag
ORDER BY i.created_at;

DROP TEMPORARY TABLE tmp_anomaly_seed;
DROP TEMPORARY TABLE tmp_anomaly_cases;

