CREATE TABLE IF NOT EXISTS `mq_outbox` (
    `id` BIGINT NOT NULL AUTO_INCREMENT,
    `message_id` VARCHAR(64) NOT NULL,
    `exchange` VARCHAR(128) NOT NULL,
    `routing_key` VARCHAR(128) NOT NULL,
    `payload` JSON NOT NULL,
    `is_finish` BOOLEAN NOT NULL DEFAULT FALSE,
    `retry_count` INT NOT NULL DEFAULT 0,
    `next_retry_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_mq_outbox_message_id` (`message_id`),
    KEY `idx_mq_outbox_retry` (`is_finish`, `next_retry_time`, `id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
