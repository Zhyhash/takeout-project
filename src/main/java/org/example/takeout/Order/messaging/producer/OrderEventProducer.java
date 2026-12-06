package org.example.takeout.Order.messaging.producer;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.takeout.Order.messaging.message.OrderMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.UUID;

@Slf4j
@Component
@RequiredArgsConstructor
public class OrderEventProducer {
    private final RabbitTemplate rabbitTemplate;


    public void createOrderEvent(Long orderId) {
        OrderMessage message = new OrderMessage(
                UUID.randomUUID().toString(),
                orderId,
                10001L,
                LocalDateTime.now()
        );
        CorrelationData correlationData =
                new CorrelationData(message.getMessageId());

        rabbitTemplate.convertAndSend("order.exchange",
                "order.created", message,correlationData);
        correlationData.getFuture().whenComplete((confirm, ex) -> {
            if (ex != null) {
                // 发布确认结果无法正常获取
                return;
            }


            if (!confirm.ack()) {
                //没有ACK，也就是NACK
                log.error("NACK: {}", confirm.reason());
            } else if (correlationData.getReturned() != null) {
                //ACK了，但是消息被退回，也就是return分支
                log.error("Message returned: {}",
                        correlationData.getReturned());
            }else {
                //ACK成功，期望的发布结果。
            }
        });
    }
}
