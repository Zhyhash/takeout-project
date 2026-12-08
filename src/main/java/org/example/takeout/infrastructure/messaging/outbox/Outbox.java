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
