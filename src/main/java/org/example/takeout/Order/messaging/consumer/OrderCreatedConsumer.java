package org.example.takeout.Order.messaging.consumer;

import com.rabbitmq.client.Channel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.takeout.Order.messaging.message.OrderMessage;
import org.example.takeout.infrastructure.messaging.exception.NonRetryableException;
import org.example.takeout.infrastructure.messaging.exception.RetryableException;
import org.example.takeout.infrastructure.messaging.queue.QueueService;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.io.IOException;


@Component
@Slf4j
@RequiredArgsConstructor
public class OrderCreatedConsumer {
    private final QueueService queueService;
    private final OrderMessageService orderMessageService;


    @RabbitListener(queues = "order.created.queue")
    public void handle(
            OrderMessage message,
            Channel channel,
            Message rawMessage
    ) throws IOException {

        long deliveryTag = rawMessage.getMessageProperties()
                .getDeliveryTag();

        String consumerQueue = rawMessage.getMessageProperties().getConsumerQueue();


        try {

            Long queueId = queueService.selectByQueueName(consumerQueue);

            if (null == queueId || queueId <= 0){
                channel.basicReject(deliveryTag, false);
                return;
            }
            
            log.info("Received Order Created: {}", message);

            orderMessageService.consume(message,queueId);

        } catch (RetryableException e) {

            log.warn("可重试的消息异常: {}", message, e);

            channel.basicReject(deliveryTag, true);

            return;

        }catch (NonRetryableException e) {
            log.error("不可重试的消息异常: {}", message, e);

            channel.basicReject(deliveryTag, false);
            return;
        }catch (Exception e) {
            log.error("未知异常: {}，交给broker有限的重试", message, e);
            channel.basicReject(deliveryTag, true);
            return;
        }
        channel.basicAck(deliveryTag, false);
    }

}
