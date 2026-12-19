package org.example.takeout.infrastructure.messaging.deadletter;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 死信收集记录。保存从死信队列取出的消息原文及其 broker 元数据，
 * 供人工排查与重放，不参与业务事务。
 */
@Data
@TableName("mq_dead_letter")
public class DeadLetterRecord {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 原始消息 ID */
    private String messageId;

    /** 原始队列 */
    private String sourceQueue;

    /** 原始交换机，列名是 MySQL 关键字，需反引号转义 */
    @TableField("`exchange`")
    private String exchange;

    /** 原始路由键 */
    private String routingKey;

    /** 原始消息体，对应 RabbitMQ Message.getBody() 的字节数组，按原样保存 */
    private byte[] payload;

    /** x-death 等 broker 元数据，JSON 文本，可能为空 */
    private String brokerMetadata;

    /** 处理状态：PENDING / REPLAYING / REPLAYED / REVIEW（需要人工审核） */
    private String status;

    private Integer retryCount;
    /** 当前重放轮次已发起的发布次数，收到发布确认后清零。 */
    private int publishAttemptCount;
    private LocalDateTime nextRetryTime;

    /** 收集时间 */
    private LocalDateTime createTime;
}
