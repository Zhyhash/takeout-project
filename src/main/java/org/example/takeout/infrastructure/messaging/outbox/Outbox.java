package org.example.takeout.infrastructure.messaging.outbox;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("mq_outbox")
public class Outbox {

    @TableId(type = IdType.AUTO)
    private Long id;
    private String messageId;

    /**
     * 业务消息类型标识，例如 {@code order.created}。
     * <p>
     * payload 落库时只是一段 JSON 文本，本身不带任何 Java 类型信息，而投递时需要把它
     * 还原成具体的 {@link org.example.takeout.infrastructure.messaging.message.BaseMessage}
     * 子类：MessageProducer 用本字段在类型注册表里查出目标 Class，反序列化后再交给
     * {@code rabbitTemplate.convertAndSend}。这一步会往消息头写入 __TypeId__，消费者
     * 才能按实际类型绑定方法参数；不带类型头就只能依赖监听方法的参数类型推断，一旦
     * 多个消息类型共用队列就会歧义。
     * <p>
     * 同一字段还承担另外两个职责：发布前校验 payload 与注册类型一致；
     * 同一 messageId 重复投递时用于判断两次内容是否相同。
     * <p>
     * 可空：V20261207_1 之前写入的历史行没有记录类型，保留 NULL，投递时退化为直接
     * 发送原始 JSON 字节，由监听方法推断类型。
     */
    private String messageType;

    @TableField("`exchange`")
    private String exchange;
    private String routingKey;
    private String payload;
    private Boolean isFinish;
    private Integer retryCount;
    private LocalDateTime nextRetryTime;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}
