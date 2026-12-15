CREATE TABLE IF NOT EXISTS `mq_message_failure` (
    `message_id` VARCHAR(64) NOT NULL COMMENT '原始业务消息 ID',
    `source_queue` VARCHAR(128) NOT NULL COMMENT '原始消费队列名',
    `exception_type` VARCHAR(512) NOT NULL COMMENT 'Java 异常全限定类名',
    `failure_reason` VARCHAR(64) NOT NULL COMMENT '规范化失败分类',
    `failure_detail` VARCHAR(1024) NULL COMMENT '简要异常信息',
    `failed_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '最近失败时间',
    PRIMARY KEY (`source_queue`, `message_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '消息最近一次消费失败记录';
