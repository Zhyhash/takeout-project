package org.example.takeout.infrastructure.messaging.consumer;

import com.rabbitmq.client.Channel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.takeout.infrastructure.messaging.consumer.failure.FailureRecorder;
import org.example.takeout.infrastructure.messaging.exception.NonRetryableException;
import org.example.takeout.infrastructure.messaging.inbox.InboxAlreadyConsumedException;
import org.example.takeout.infrastructure.messaging.inbox.InboxConsumeService;
import org.example.takeout.infrastructure.messaging.message.BaseMessage;
import org.example.takeout.infrastructure.messaging.message.MessageProcessor;
import org.example.takeout.infrastructure.messaging.queue.QueueService;
import org.springframework.amqp.core.Message;
import org.springframework.stereotype.Component;

import java.io.IOException;

@Component
@RequiredArgsConstructor
@Slf4j
public class MessageConsumerHandler {

    private final QueueService queueService;
    private final InboxConsumeService inboxConsumeService;
    private final FailureRecorder failureRecorder;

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
                throw new NonRetryableException("消息对应的队列不存在或未注册，queue=" + consumerQueue);
            } else {
                ack = tryConsume(message, queueId, processor);
                requeue = !ack;
            }
        } catch (Exception e) {
            requeue = !(e instanceof NonRetryableException);
            log.error("消息消费失败，queue={}, messageId={}", consumerQueue, message.getMessageId(), e);
            try {
                failureRecorder.record(message.getMessageId(), consumerQueue, e);
            } catch (RuntimeException recordFailure) {
                // 记录失败不能阻止原消息按既定策略被拒绝。
                log.error("保存消费异常失败，queue={}, messageId={}", consumerQueue, message.getMessageId(), recordFailure);
            }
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
        } catch (InboxAlreadyConsumedException e) {
            return true;
        }
    }
}
