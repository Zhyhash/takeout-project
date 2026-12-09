SET @mq_inbox_cleanup_index_exists = (
    SELECT COUNT(*)
    FROM information_schema.statistics
    WHERE table_schema = DATABASE()
      AND table_name = 'mq_inbox'
      AND index_name = 'idx_mq_inbox_create_time_id'
);
SET @mq_inbox_cleanup_index_sql = IF(
    @mq_inbox_cleanup_index_exists = 0,
    'ALTER TABLE `mq_inbox` ADD INDEX `idx_mq_inbox_create_time_id` (`create_time`, `id`)',
    'SELECT 1 AS mq_inbox_cleanup_index_already_exists'
);
PREPARE mq_inbox_cleanup_index_statement FROM @mq_inbox_cleanup_index_sql;
EXECUTE mq_inbox_cleanup_index_statement;
DEALLOCATE PREPARE mq_inbox_cleanup_index_statement;
