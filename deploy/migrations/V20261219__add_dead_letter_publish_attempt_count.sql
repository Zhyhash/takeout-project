ALTER TABLE `mq_dead_letter`
    ADD COLUMN `publish_attempt_count` INT NOT NULL DEFAULT 0 COMMENT '当前重放轮次已发起的发布次数';
