CREATE TABLE IF NOT EXISTS `mq_queue` (
    `id` BIGINT NOT NULL AUTO_INCREMENT,
    `queue_name` VARCHAR(128) NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_queue_name` (`queue_name`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
