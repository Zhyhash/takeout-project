package org.example.takeout.Order.messaging.message;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import org.example.takeout.infrastructure.messaging.message.BaseMessage;

import java.time.LocalDateTime;

@Data
public class OrderMessage implements BaseMessage {

    private String messageId;

    private Long orderId;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Long userId;

    private LocalDateTime createTime;

    @JsonCreator
    public OrderMessage(@JsonProperty("messageId") String messageId,
                        @JsonProperty("orderId") Long orderId,
                        @JsonProperty("createTime") LocalDateTime createTime) {
        this.messageId = messageId;
        this.orderId = orderId;
        this.createTime = createTime;
    }
}
