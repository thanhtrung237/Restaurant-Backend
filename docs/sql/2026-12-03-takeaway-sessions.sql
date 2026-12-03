-- Run in the application's MySQL schema to enable takeaway sessions on an existing database.
-- Keep the existing type and foreign key when allowing sessions with no assigned table.
SET @takeaway_table_type = (
  SELECT COLUMN_TYPE
  FROM INFORMATION_SCHEMA.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME = 'table_session'
    AND COLUMN_NAME = 'table_id'
    AND IS_NULLABLE = 'NO'
);
SET @takeaway_ddl = CONCAT_WS(', ',
  IF(@takeaway_table_type IS NULL, NULL,
    CONCAT('MODIFY COLUMN table_id ', @takeaway_table_type, ' NULL')),
  IF(EXISTS(SELECT 1 FROM INFORMATION_SCHEMA.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'table_session' AND COLUMN_NAME = 'picked_up_at'),
    NULL, 'ADD COLUMN picked_up_at DATETIME(6) NULL')
);
SET @takeaway_ddl = IF(@takeaway_ddl = '',
  'SELECT ''Takeaway session schema already up to date''',
  CONCAT('ALTER TABLE table_session ', @takeaway_ddl));
PREPARE takeaway_session_migration FROM @takeaway_ddl;
EXECUTE takeaway_session_migration;
DEALLOCATE PREPARE takeaway_session_migration;
