package org.example.takeout.Order.messaging.consumer;

import com.rabbitmq.client.Channel;
import lombok.RequiredArgsConstructor;
import org.example.takeout.Order.messaging.message.OrderMessage;
import org.example.takeout.infrastructure.messaging.consumer.MessageConsumerHandler;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.io.IOException;


@Component
@RequiredArgsConstructor
public class OrderCreatedConsumer {

    private final MessageConsumerHandler consumerHandler;
    private final OrderMessageService orderMessageService;

    @RabbitListener(queues = "order.created.queue")
    public void handle(
            OrderMessage message,
            Channel channel,
            Message rawMessage
    ) throws IOException {

        consumerHandler.handle(
                message,
                channel,
                rawMessage,
                orderMessageService::processOrder
        );
    }
}
