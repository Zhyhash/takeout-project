package org.example.takeout.Order.messaging.consumer;

import com.rabbitmq.client.Channel;
import lombok.RequiredArgsConstructor;
import org.example.takeout.Order.messaging.config.OrderRabbitMQConfig;
import org.example.takeout.Order.messaging.message.OrderPaidMessage;
import org.example.takeout.infrastructure.messaging.consumer.MessageConsumerHandler;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.io.IOException;


@Component
@RequiredArgsConstructor
public class OrderPaidConsumer {

    private final MessageConsumerHandler consumerHandler;
    private final OrderMessageService orderMessageService;

    @RabbitListener(queues = OrderRabbitMQConfig.ORDER_PAID_QUEUE)
    public void handle(
            OrderPaidMessage message,
            Channel channel,
            Message rawMessage
    ) throws IOException {
        consumerHandler.handle(
                message,
                channel,
                rawMessage,
                orderMessageService::notifyMerchantNewOrder
        );
    }
}
