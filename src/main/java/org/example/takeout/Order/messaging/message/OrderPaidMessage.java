package org.example.takeout.Order.messaging.message;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import org.example.takeout.infrastructure.messaging.message.BaseMessage;

import java.time.LocalDateTime;

@Data
public class OrderPaidMessage implements BaseMessage {
    private String messageId;
    private Long orderId;
    private Long userId;
    private Long merchantId;
    private LocalDateTime paidAt;

    @JsonCreator
    public OrderPaidMessage(@JsonProperty("messageId") String messageId,
                            @JsonProperty("orderId") Long orderId,
                            @JsonProperty("userId") Long userId,
                            @JsonProperty("merchantId") Long merchantId,
                            @JsonProperty("paidAt") LocalDateTime paidAt) {
        this.messageId = messageId;
        this.orderId = orderId;
        this.userId = userId;
        this.merchantId = merchantId;
        this.paidAt = paidAt;
    }
}
