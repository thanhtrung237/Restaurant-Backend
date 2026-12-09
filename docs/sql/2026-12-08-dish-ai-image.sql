SET @dish_ai_image_ddl = IF(
    EXISTS (SELECT 1 FROM information_schema.columns
            WHERE table_schema = DATABASE() AND table_name = 'dish' AND column_name = 'ai_image'),
    'SELECT 1', 'ALTER TABLE dish ADD COLUMN ai_image BIT(1) NOT NULL DEFAULT b''0'''
);
PREPARE dish_ai_image_migration FROM @dish_ai_image_ddl;
EXECUTE dish_ai_image_migration;
DEALLOCATE PREPARE dish_ai_image_migration;

CREATE TABLE IF NOT EXISTS dish_image_generation_quota (
    restaurant_id BIGINT NOT NULL,
    quota_date DATE NOT NULL,
    calls INT NOT NULL DEFAULT 0,
    PRIMARY KEY (restaurant_id, quota_date),
    FOREIGN KEY (restaurant_id) REFERENCES restaurant(id)
);
