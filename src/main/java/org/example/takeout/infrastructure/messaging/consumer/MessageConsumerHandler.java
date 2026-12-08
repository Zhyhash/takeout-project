package org.example.takeout.infrastructure.messaging.consumer;

import com.rabbitmq.client.Channel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.takeout.infrastructure.messaging.exception.NonRetryableException;
import org.example.takeout.infrastructure.messaging.exception.RetryableException;
import org.example.takeout.infrastructure.messaging.inbox.InboxConsumeService;
import org.example.takeout.infrastructure.messaging.message.BaseMessage;
import org.example.takeout.infrastructure.messaging.message.MessageProcessor;
import org.example.takeout.infrastructure.messaging.queue.QueueService;
import org.springframework.amqp.core.Message;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

import java.io.IOException;

@Component
@RequiredArgsConstructor
@Slf4j
public class MessageConsumerHandler {

    private final QueueService queueService;
    private final InboxConsumeService inboxConsumeService;

    public <T extends BaseMessage> void handle(
            T message,
            Channel channel,
            Message rawMessage,
            MessageProcessor<T> processor
    ) throws IOException {

        long deliveryTag = rawMessage.getMessageProperties()
                .getDeliveryTag();

        String consumerQueue = rawMessage.getMessageProperties()
                .getConsumerQueue();

        boolean ack = false;
        boolean requeue;

        try {
            Long queueId = queueService.selectByQueueName(consumerQueue);

            if (queueId == null || queueId <= 0) {
                requeue = false;
            } else {
                ack = tryConsume(message, queueId, processor);
                requeue = !ack;
            }

        } catch (RetryableException e) {
            requeue = true;
        } catch (NonRetryableException e) {
            requeue = false;
        } catch (Exception e) {
            log.error("未知异常", e);
            requeue = true;
        }

        if (ack) {
            channel.basicAck(deliveryTag, false);
        } else {
            channel.basicReject(deliveryTag, requeue);
        }
    }

    private <T extends BaseMessage> boolean tryConsume(
            T message,
            Long queueId,
            MessageProcessor<T> processor
    ) throws Exception {
        try {
            return inboxConsumeService.consume(message, queueId, processor);
        } catch (DuplicateKeyException e) {
            return true;
        } catch (CannotAcquireLockException e) {
            return false;
        }
    }
}
