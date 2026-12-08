package org.example.takeout.Order.messaging.message;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import org.example.takeout.infrastructure.messaging.message.BaseMessage;

import java.time.LocalDateTime;

@Data
@JsonIgnoreProperties("userId")
public class OrderMessage implements BaseMessage {

    private String messageId;

    private Long orderId;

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
