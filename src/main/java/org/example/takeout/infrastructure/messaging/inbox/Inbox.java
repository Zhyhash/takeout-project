package org.example.takeout.infrastructure.messaging.inbox;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("mq_inbox")
public class Inbox {
    Long id;
    Long queueId;
    String messageId;
    LocalDateTime  createTime;

    public Inbox(String messageId, Long queueId) {
        this.messageId = messageId;
        this.queueId = queueId;
    }
}
