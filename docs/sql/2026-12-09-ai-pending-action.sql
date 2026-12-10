CREATE TABLE IF NOT EXISTS ai_pending_action (
    id CHAR(36) PRIMARY KEY,
    restaurant_id BIGINT NOT NULL,
    account_id BIGINT NOT NULL,
    action_type VARCHAR(50) NOT NULL,
    target_id BIGINT NOT NULL,
    payload_json JSON NOT NULL,
    preview_json JSON NOT NULL,
    status VARCHAR(12) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    resolved_at DATETIME(6),
    result_message VARCHAR(250),
    KEY ix_ai_pending_owner (restaurant_id, account_id, status, expires_at)
) ENGINE=InnoDB;
