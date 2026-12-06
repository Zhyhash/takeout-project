package org.example.takeout.Order.messaging.message;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

import java.time.LocalDateTime;

@Data
public class OrderMessage {

    private String messageId;

    private Long orderId;

    private Long userId;

    private LocalDateTime createTime;

    @JsonCreator
    public OrderMessage(@JsonProperty("messageId") String messageId,
                        @JsonProperty("orderId") Long orderId,
                        @JsonProperty("userId") long userId,
                        @JsonProperty("createTime") LocalDateTime createTime) {
        this.messageId = messageId;
        this.orderId = orderId;
        this.userId = userId;
        this.createTime = createTime;
    }
}
