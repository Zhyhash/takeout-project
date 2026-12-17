-- Tokeout MySQL 8 deployment baseline.
--
-- Source: MysqlApiIntegrationTest.recreateSchema().
-- Purpose: initialize a new deployment database without deleting existing data.
-- Note: CREATE TABLE IF NOT EXISTS does not migrate an existing table. Use a
-- versioned migration when an already deployed schema needs to be changed.
-- Flyway also supplies B20261008__initial_schema.sql for completely empty schemas.
-- Keep the old create_time order index out of this initializer: the immutable
-- V20261007 migration creates it when adopting a Compose-initialized database.

CREATE DATABASE IF NOT EXISTS `takeout`
    CHARACTER SET utf8mb4
    COLLATE utf8mb4_0900_ai_ci;

USE `takeout`;

CREATE TABLE IF NOT EXISTS `user` (
    `id` bigint UNSIGNED NOT NULL AUTO_INCREMENT,
    `phone` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
    `password` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
    `nickname` varchar(50) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT '',
    `email` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL,
    `status` tinyint NOT NULL DEFAULT 1,
    `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
    `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    `username` varchar(50) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_as_cs NOT NULL,
    PRIMARY KEY (`id`) USING BTREE,
    UNIQUE INDEX `uk_user_phone` (`phone` ASC) USING BTREE,
    UNIQUE INDEX `uk_user_username` (`username` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `merchant` (
    `id` bigint NOT NULL AUTO_INCREMENT,
    `username` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_as_cs NOT NULL,
    `phone` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
    `password` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
    `address` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT '',
    `longitude` decimal(10,7) NULL DEFAULT NULL COMMENT '店铺取货经度',
    `latitude` decimal(10,7) NULL DEFAULT NULL COMMENT '店铺取货纬度',
    `status` tinyint NOT NULL DEFAULT 0,
    `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
    `merchant_name` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
    `picture` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL,
    `merchant_description` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL,
    `opening_time` time NOT NULL DEFAULT '08:00:00',
    `closing_time` time NOT NULL DEFAULT '22:00:00',
    `version` int NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    `balance` decimal(12,2) NOT NULL DEFAULT 0.00 COMMENT '当前账户余额',
    `total_income` decimal(12,2) NOT NULL DEFAULT 0.00 COMMENT '历史累计已结算收入',
    PRIMARY KEY (`id`) USING BTREE,
    UNIQUE INDEX `uk_merchant_phone` (`phone` ASC) USING BTREE,
    UNIQUE INDEX `uk_merchant_username` (`username` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `category` (
    `id` bigint NOT NULL AUTO_INCREMENT COMMENT '分类ID',
    `merchant_id` bigint NOT NULL COMMENT '所属商家ID',
    `category_name` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '分类名称',
    `status` tinyint NOT NULL DEFAULT 0 COMMENT '状态: 0-正常使用, 1-非法分类 (对应 CategoryStatusEnum)',
    `is_default` tinyint NOT NULL DEFAULT 0 COMMENT '类型: 0-默认分类, 1-商家自主分类 (对应 CategoryDefaultEnum)',
    PRIMARY KEY (`id`) USING BTREE,
    UNIQUE INDEX `uk_merchant_category` (`merchant_id` ASC, `category_name` ASC) USING BTREE,
    INDEX `idx_merchant_id` (`merchant_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT = '商品分类表' ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `product` (
    `id` bigint NOT NULL AUTO_INCREMENT COMMENT '商品ID',
    `category_id` bigint NOT NULL COMMENT '分类ID',
    `product_name` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '商品名称',
    `image_url` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci DEFAULT NULL COMMENT '商品图片URL',
    `price` decimal(10, 2) NOT NULL COMMENT '商品价格',
    `stock` int NOT NULL DEFAULT 0 COMMENT '库存数量',
    `stock_version` int NOT NULL DEFAULT 0 COMMENT '库存基准版本：商家显式重设库存时递增',
    `merchant_id` bigint NOT NULL COMMENT '所属商家ID',
    `is_deleted` tinyint NOT NULL DEFAULT 0 COMMENT '是否删除: 0-未删除, 1-已删除',
    `active_name_guard` tinyint GENERATED ALWAYS AS (
        CASE WHEN `is_deleted` = 0 THEN 1 ELSE NULL END
    ) STORED COMMENT '仅用于约束未删除商品名称唯一',
    `status` tinyint NOT NULL DEFAULT 1 COMMENT '商品状态: 0-在售, 1-下架, 2-售罄',
    `description` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci DEFAULT NULL COMMENT '商品描述',
    `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `version` int NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    PRIMARY KEY (`id`) USING BTREE,
    INDEX `idx_category_id` (`category_id` ASC) USING BTREE,
    INDEX `idx_merchant_id` (`merchant_id` ASC) USING BTREE,
    UNIQUE INDEX `uk_merchant_product_active`
        (`merchant_id`, `product_name`, `active_name_guard`) USING BTREE,
    CONSTRAINT `fk_product_category`
        FOREIGN KEY (`category_id`) REFERENCES `category` (`id`)
        ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE = InnoDB CHARACTER SET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT = '商品表' ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `cart` (
    `id` bigint UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '购物车id',
    `user_id` bigint UNSIGNED NOT NULL COMMENT '用户id',
    `product_id` bigint UNSIGNED NOT NULL COMMENT '商品id',
    `product_name` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
    `quantity` int NOT NULL DEFAULT 1 COMMENT '商品数量',
    `price` decimal(10, 2) NOT NULL COMMENT '加入购物车时的商品价格',
    `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '修改时间',
    `merchant_id` bigint NOT NULL,
    `product_image` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
    `version` int NOT NULL DEFAULT 0,
    PRIMARY KEY (`id`) USING BTREE,
    UNIQUE INDEX `uk_user_product` (`user_id` ASC, `product_id` ASC) USING BTREE
        COMMENT '一个用户对同一个商品只能有一条购物车记录',
    INDEX `idx_user_id` (`user_id` ASC) USING BTREE,
    INDEX `idx_product_id` (`product_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT = '购物车表' ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `cart_header` (
    `user_id` bigint UNSIGNED NOT NULL,
    `merchant_id` bigint UNSIGNED DEFAULT NULL,
    PRIMARY KEY (`user_id`)
) ENGINE = InnoDB CHARACTER SET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `orders` (
    `id` bigint NOT NULL AUTO_INCREMENT,
    `order_no` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
    `user_id` bigint NOT NULL,
    `request_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '客户端下单请求唯一标识',
    `request_hash` char(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '收货信息和备注的SHA-256请求指纹',
    `merchant_id` bigint NOT NULL,
    `merchant_name` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
    `total_amount` decimal(10, 2) NOT NULL,
    `delivery_fee` decimal(10, 2) NOT NULL DEFAULT 0.00 COMMENT '配送费',
    `status` tinyint NOT NULL DEFAULT 0,
    `cancel_source` tinyint NULL DEFAULT NULL
        COMMENT '订单取消原因：1用户主动取消，2商家拒单，3系统超时取消，4平台取消',
    `receiver_name` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
    `receiver_phone` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
    `receiver_address` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
    `remark` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL,
    `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
    `timeout_cancel_available_at` datetime NOT NULL
        DEFAULT (CURRENT_TIMESTAMP + INTERVAL 30 MINUTE)
        COMMENT '下次允许超时取消扫描的时间',
    `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    `finish_time` datetime NULL DEFAULT NULL,
    `original_amount` decimal(10, 2) NOT NULL DEFAULT 0.00,
    `discount_amount` decimal(10, 2) NOT NULL DEFAULT 0.00,
    `pay_time` datetime NULL DEFAULT NULL,
    `payment_started_at` datetime NULL DEFAULT NULL COMMENT 'Payment eligibility acquired',
    `merchant_seen` tinyint(1) NOT NULL DEFAULT 0 COMMENT '商家是否已查看订单',
    PRIMARY KEY (`id`) USING BTREE,
    UNIQUE INDEX `uk_order_no` (`order_no` ASC) USING BTREE,
    UNIQUE INDEX `uk_orders_user_request_id` (`user_id` ASC, `request_id` ASC) USING BTREE,
    INDEX `idx_order_user` (`user_id` ASC) USING BTREE,
    INDEX `idx_order_merchant` (`merchant_id` ASC) USING BTREE,
    INDEX `idx_order_merchant_status_seen_create_time_id`
        (`merchant_id` ASC, `status` ASC, `merchant_seen` ASC, `create_time` ASC, `id` ASC) USING BTREE,
    INDEX `idx_order_status_timeout_cancel_time_id`
        (`status` ASC, `timeout_cancel_available_at` ASC, `id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `order_item` (
    `id` bigint NOT NULL AUTO_INCREMENT,
    `order_id` bigint NOT NULL,
    `product_id` bigint NOT NULL,
    `product_name` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
    `product_price` decimal(10, 2) NOT NULL,
    `quantity` int NOT NULL DEFAULT 1,
    `stock_version` int NOT NULL DEFAULT 0 COMMENT '预扣库存时的商品库存基准版本',
    `subtotal` decimal(10, 2) NOT NULL,
    `product_picture` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL,
    PRIMARY KEY (`id`) USING BTREE,
    INDEX `idx_order_item_order` (`order_id` ASC) USING BTREE,
    INDEX `idx_order_item_product` (`product_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `rider` (
    `id` bigint NOT NULL AUTO_INCREMENT,
    `name` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_as_cs NOT NULL,
    `phone` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
    `password` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
    `status` int NOT NULL,
    `create_time` datetime NOT NULL,
    `update_time` datetime NULL DEFAULT NULL,
    `is_delete` int NOT NULL,
    `balance` decimal(12,2) NOT NULL DEFAULT 0.00 COMMENT '当前账户余额',
    `total_income` decimal(12,2) NOT NULL DEFAULT 0.00 COMMENT '历史累计已结算收入',
    PRIMARY KEY (`id`) USING BTREE,
    UNIQUE INDEX `uk_rider_name` (`name` ASC) USING BTREE,
    UNIQUE INDEX `uk_rider_phone` (`phone` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `delivery_task` (
    `id` bigint NOT NULL AUTO_INCREMENT,
    `order_id` bigint NOT NULL,
    `rider_id` bigint NULL DEFAULT NULL,
    `merchant_name` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
    `delivery_reward` decimal(10,2) NOT NULL COMMENT '配送奖励金额快照',
    `receiver_name` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '收货人姓名快照',
    `status` int NOT NULL,
    `create_time` datetime NOT NULL COMMENT '商家制作完成，任务创建时间',
    `accepted_time` datetime NULL DEFAULT NULL COMMENT '骑手接取时间，当前也代表开始配送时间',
    `delivered_time` datetime NULL DEFAULT NULL COMMENT '骑手确认送达时间',
    `update_time` datetime NULL DEFAULT NULL COMMENT '更新时间',
    `receiver_phone` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '收货人联系电话快照',
    `receiver_address` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '收货地址快照',
    `merchant_address` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '商家地址快照',
    `pickup_longitude` decimal(10,7) NULL DEFAULT NULL COMMENT '商家取货经度快照',
    `pickup_latitude` decimal(10,7) NULL DEFAULT NULL COMMENT '商家取货纬度快照',
    `merchant_phone` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '商家联系电话快照',
    PRIMARY KEY (`id`) USING BTREE,
    UNIQUE INDEX `uk_delivery_task_order_id` (`order_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `income_record` (
    `id` bigint NOT NULL AUTO_INCREMENT,
    `beneficiary_type` tinyint NOT NULL COMMENT '收益归属类型：1-骑手, 2-商家',
    `beneficiary_id` bigint NOT NULL COMMENT '收益归属对象 ID',
    `order_id` bigint NOT NULL COMMENT '关联订单 ID',
    `type` tinyint NOT NULL COMMENT '流水类型：1-配送报酬, 2-订单收入',
    `amount` decimal(12, 2) NOT NULL COMMENT '收益金额',
    `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_income_record_beneficiary_order_type`
        (`beneficiary_type`, `beneficiary_id`, `order_id`, `type`),
    UNIQUE KEY `uk_income_record_order_type` (`order_id`, `type`),
    KEY `idx_income_record_beneficiary_time`
        (`beneficiary_type`, `beneficiary_id`, `create_time`, `id`),
    CONSTRAINT `chk_income_record_event_identity` CHECK (
        (`beneficiary_type` = 1 AND `type` = 1)
        OR (`beneficiary_type` = 2 AND `type` = 2)
    ),
    CONSTRAINT `chk_income_record_nonnegative_amount` CHECK (`amount` >= 0.00),
    CONSTRAINT `fk_income_record_order` FOREIGN KEY (`order_id`) REFERENCES `orders` (`id`)
        ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE = InnoDB CHARACTER SET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT = '商家与骑手收益流水';

CREATE TABLE IF NOT EXISTS `cache_invalidation_task` (
    `id` bigint NOT NULL AUTO_INCREMENT,
    `cache_key` varchar(255) NOT NULL,
    `status` tinyint NOT NULL DEFAULT 0 COMMENT '任务状态: 0-PENDING, 1-SUCCESS, 2-FAILED',
    `retry_count` int NOT NULL DEFAULT 0 COMMENT '已经失败的次数',
    `next_retry_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '最早再次执行时间',
    `created_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (`id`),
    INDEX `idx_status_created_time` (`status`, `created_time`)
) ENGINE = InnoDB
  CHARACTER SET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '缓存失效任务表';

CREATE TABLE IF NOT EXISTS `mq_queue` (
    `id` BIGINT NOT NULL AUTO_INCREMENT,
    `queue_name` VARCHAR(128) NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_queue_name` (`queue_name`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `mq_inbox` (
    `id` BIGINT NOT NULL AUTO_INCREMENT,
    `message_id` VARCHAR(64) NOT NULL,
    `queue_id` BIGINT NOT NULL,
    `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_queue_message` (`queue_id`, `message_id`),
    KEY `idx_mq_inbox_create_time_id` (`create_time`, `id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `mq_outbox` (
    `id` BIGINT NOT NULL AUTO_INCREMENT,
    `message_id` VARCHAR(64) NOT NULL,
    `message_type` VARCHAR(64) NULL DEFAULT NULL,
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

CREATE TABLE IF NOT EXISTS `mq_message_failure` (
    `message_id` VARCHAR(64) NOT NULL COMMENT '原始业务消息 ID',
    `source_queue` VARCHAR(128) NOT NULL COMMENT '原始消费队列名',
    `exception_type` VARCHAR(512) NOT NULL COMMENT 'Java 异常全限定类名',
    `failure_reason` VARCHAR(64) NOT NULL COMMENT '规范化失败分类',
    `failure_detail` VARCHAR(1024) NULL COMMENT '简要异常信息',
    `failed_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '最近失败时间',
    PRIMARY KEY (`source_queue`, `message_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '消息最近一次消费失败记录';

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

-- Test-only Stripe references. Order status remains in orders; no payment secrets are persisted.
-- Start at V20261030.1 so Flyway can apply the recovery schema changes in order.
CREATE TABLE IF NOT EXISTS `order_stripe_payments` (
    `order_id` bigint NOT NULL,
    `payment_intent_id` varchar(255) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL,
    `amount_minor` bigint NOT NULL COMMENT 'CNY fen, copied from the server-side order total',
    `currency` char(3) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'cny',
    `stripe_status` varchar(64) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL,
    `idempotency_key` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
    `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (`order_id`),
    UNIQUE KEY `uk_order_stripe_payment_intent` (`payment_intent_id`),
    UNIQUE KEY `uk_order_stripe_idempotency` (`idempotency_key`),
    CONSTRAINT `chk_order_stripe_cny` CHECK (`currency` = 'cny'),
    CONSTRAINT `chk_order_stripe_amount` CHECK (`amount_minor` > 0 AND `amount_minor` <= 99999999),
    CONSTRAINT `fk_order_stripe_order` FOREIGN KEY (`order_id`) REFERENCES `orders` (`id`)
        ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `stripe_payment_events` (
    `event_id` varchar(255) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `payment_intent_id` varchar(255) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `event_type` varchar(100) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (`event_id`),
    KEY `idx_stripe_payment_events_intent` (`payment_intent_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- One refund record per order; an unknown creation result keeps the original idempotency key.
CREATE TABLE IF NOT EXISTS `order_stripe_refunds` (
    `order_id` bigint NOT NULL,
    `refund_id` varchar(255) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL,
    `amount_minor` bigint NOT NULL,
    `currency` varchar(10) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `idempotency_key` varchar(255) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `stripe_status` varchar(32) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL,
    `failure_reason` varchar(64) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL,
    `reconciliation_state` varchar(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `retry_count` int NOT NULL DEFAULT 0,
    `next_retry_at` datetime NULL DEFAULT NULL,
    `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
    `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (`order_id`),
    UNIQUE KEY `uk_order_stripe_refund_id` (`refund_id`),
    UNIQUE KEY `uk_order_stripe_refund_idempotency` (`idempotency_key`),
    KEY `idx_order_stripe_refunds_status` (`stripe_status`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `stripe_refund_events` (
    `event_id` varchar(255) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `refund_id` varchar(255) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `event_type` varchar(100) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (`event_id`),
    KEY `idx_stripe_refund_events_refund` (`refund_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
