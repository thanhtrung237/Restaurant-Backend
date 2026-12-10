CREATE TABLE IF NOT EXISTS ai_conversation (
    id CHAR(36) PRIMARY KEY,
    restaurant_id BIGINT NOT NULL,
    account_id BIGINT NOT NULL,
    title VARCHAR(120) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    last_message_at DATETIME(6) NOT NULL,
    message_count INT NOT NULL DEFAULT 0,
    KEY ix_ai_conversation_account (account_id, last_message_at DESC, id),
    KEY ix_ai_conversation_restaurant (restaurant_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS ai_message (
    id CHAR(36) PRIMARY KEY,
    conversation_id CHAR(36) NOT NULL,
    seq INT NOT NULL,
    role VARCHAR(12) NOT NULL,
    kind VARCHAR(12) NOT NULL,
    content TEXT NOT NULL,
    meta_json JSON,
    client_message_id CHAR(36),
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_ai_message_seq (conversation_id, seq),
    UNIQUE KEY uk_ai_message_retry (conversation_id, client_message_id),
    CONSTRAINT fk_ai_message_conversation FOREIGN KEY (conversation_id)
        REFERENCES ai_conversation(id) ON DELETE CASCADE
) ENGINE=InnoDB;
