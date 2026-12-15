package org.example.takeout.infrastructure.messaging.deadletter;

import com.rabbitmq.client.Channel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.io.IOException;

@Slf4j
@Component
@RequiredArgsConstructor
public class DeadLetterListener {

    private final DeadLetterCollector deadLetterCollector;
    private final DeadLetterRecordService deadLetterRecordService;

    @RabbitListener(queues = "order.dead.queue")
    public void handle(
            Message message,
            Channel channel
    ) throws IOException {

        long deliveryTag = message.getMessageProperties()
                .getDeliveryTag();


        DeadLetterRecord record = deadLetterCollector.collect(message);
        deadLetterRecordService.saveIfAbsent(record);

        channel.basicAck(deliveryTag, false);
    }
}
