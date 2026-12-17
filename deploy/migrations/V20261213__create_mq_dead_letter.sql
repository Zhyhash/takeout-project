CREATE TABLE IF NOT EXISTS `mq_dead_letter` (
    `id` BIGINT NOT NULL AUTO_INCREMENT,
    `message_id` VARCHAR(64) NOT NULL COMMENT '原始消息 ID',
    `source_queue` VARCHAR(128) NOT NULL COMMENT '原始队列',
    `exchange` VARCHAR(128) NOT NULL COMMENT '原始交换机',
    `routing_key` VARCHAR(128) NOT NULL COMMENT '原始路由键',
    `payload` LONGBLOB NOT NULL COMMENT '原始消息体，对应 RabbitMQ Message.getBody() 的字节，原样保存，不要求是合法 JSON',
    `broker_metadata` JSON NULL COMMENT 'x-death 等 broker 元数据，可能为空',
    `status` VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT '处理状态：PENDING/REPLAYING/REPLAYED/REVIEW（需要人工审核）',
    `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '收集时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_mq_dead_letter_source_message` (`source_queue`, `message_id`),
    KEY `idx_mq_dead_letter_status_create_time` (`status`, `create_time`, `id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
