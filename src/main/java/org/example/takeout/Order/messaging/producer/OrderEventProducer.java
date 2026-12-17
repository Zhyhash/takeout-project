package org.example.takeout.Order.messaging.producer;

import lombok.RequiredArgsConstructor;
import org.example.takeout.Order.messaging.config.OrderRabbitMQConfig;
import org.example.takeout.Order.messaging.message.OrderMessage;
import org.example.takeout.Order.messaging.message.OrderPaidMessage;
import org.example.takeout.infrastructure.messaging.productor.MessageProducer;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class OrderEventProducer {

    private final MessageProducer messageProducer;

    public void publishOrderCreated(OrderMessage message) {
        messageProducer.publish(
                OrderRabbitMQConfig.ORDER_EXCHANGE,
                OrderRabbitMQConfig.ORDER_ROUTING_KEY,
                OrderRabbitMQConfig.ORDER_CREATED_MESSAGE_TYPE,
                message
        );
    }

    public void enqueueOrderCreated(OrderMessage message) {
        messageProducer.enqueue(
                OrderRabbitMQConfig.ORDER_EXCHANGE,
                OrderRabbitMQConfig.ORDER_ROUTING_KEY,
                OrderRabbitMQConfig.ORDER_CREATED_MESSAGE_TYPE,
                message
        );
    }

    public void enqueueOrderPaid(OrderPaidMessage message) {
        messageProducer.enqueue(
                OrderRabbitMQConfig.ORDER_EXCHANGE,
                OrderRabbitMQConfig.ORDER_PAID_ROUTING_KEY,
                OrderRabbitMQConfig.ORDER_PAID_MESSAGE_TYPE,
                message
        );
    }
}
