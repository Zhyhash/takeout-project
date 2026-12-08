-- Existing messages remain untyped because their payload type was not recorded.
SET @mq_outbox_message_type_exists = (
    SELECT COUNT(*)
    FROM information_schema.columns
    WHERE table_schema = DATABASE()
      AND table_name = 'mq_outbox'
      AND column_name = 'message_type'
);
SET @mq_outbox_message_type_sql = IF(
    @mq_outbox_message_type_exists = 0,
    'ALTER TABLE `mq_outbox` ADD COLUMN `message_type` VARCHAR(64) NULL DEFAULT NULL AFTER `message_id`',
    'SELECT 1 AS mq_outbox_message_type_already_exists'
);
PREPARE mq_outbox_message_type_statement FROM @mq_outbox_message_type_sql;
EXECUTE mq_outbox_message_type_statement;
DEALLOCATE PREPARE mq_outbox_message_type_statement;
