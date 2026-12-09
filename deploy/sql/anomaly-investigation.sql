-- Apply on the application's MySQL schema before using investigations.
CREATE TABLE IF NOT EXISTS anomaly_investigation (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    restaurant_id BIGINT NOT NULL,
    branch_id BIGINT NOT NULL,
    alert_id VARCHAR(100) NOT NULL,
    alert_type VARCHAR(40) NOT NULL,
    severity VARCHAR(20) NOT NULL,
    trigger_type VARCHAR(16) NOT NULL,
    status VARCHAR(12) NOT NULL,
    mode VARCHAR(12),
    verdict VARCHAR(32),
    confidence DECIMAL(5,4),
    summary TEXT,
    evidence_json JSON,
    recommendations_json JSON,
    tool_trace_json JSON,
    outcome_json JSON,
    model VARCHAR(100),
    requested_by BIGINT,
    started_at DATETIME(6) NOT NULL,
    finished_at DATETIME(6),
    error_message VARCHAR(250),
    window_from DATETIME(6) NOT NULL,
    window_to DATETIME(6) NOT NULL,
    UNIQUE KEY uk_anomaly_investigation (branch_id, alert_id, window_from, window_to, trigger_type),
    KEY ix_anomaly_investigation_branch (restaurant_id, branch_id, started_at),
    KEY ix_anomaly_investigation_status (status, started_at)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS anomaly_agent_daily_quota (
    restaurant_id BIGINT NOT NULL,
    quota_date DATE NOT NULL,
    calls INT NOT NULL DEFAULT 0,
    PRIMARY KEY (restaurant_id, quota_date)
) ENGINE=InnoDB;

