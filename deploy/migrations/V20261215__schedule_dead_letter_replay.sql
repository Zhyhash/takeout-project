ALTER TABLE `mq_dead_letter`
    ADD COLUMN `retry_count` INT NOT NULL DEFAULT 0 COMMENT '已发起的重放次数',
    ADD COLUMN `next_retry_time` DATETIME(6) NULL COMMENT '重放失败后的下次尝试时间，首次按收集时间计算',
    ADD INDEX `idx_mq_dead_letter_replay` (`status`, `next_retry_time`, `id`);
