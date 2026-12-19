package org.example.takeout.infrastructure.messaging.deadletter;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.takeout.infrastructure.messaging.consumer.failure.MessageFailureMapper;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.IntFunction;

@Slf4j
@Service
@RequiredArgsConstructor
public class DeadLetterRecordService {

    static final String REPLAY_ATTEMPT_HEADER = "replay-attempt";
    private static final int MAX_REPLAY_ATTEMPTS = 3;

    private final DeadLetterRecordMapper deadLetterRecordMapper;
    private final MessageFailureMapper messageFailureMapper;
    private final RabbitTemplate rabbitTemplate;

    @Transactional(rollbackFor = Exception.class)
    public void saveIfAbsent(DeadLetterRecord record) {
        try {
            deadLetterRecordMapper.insert(record);
        } catch (DuplicateKeyException e) {

            DeadLetterRecord existing =
                    deadLetterRecordMapper.selectBySourceQueueAndMessageId(
                            record.getSourceQueue(),
                            record.getMessageId()
                    );

            if (existing == null) {
                throw new IllegalStateException(
                        "死信记录唯一键冲突，但未找到已有记录"
                );
            }

            if (!Arrays.equals(
                    existing.getPayload(),
                    record.getPayload()
            )) {
                throw new IllegalStateException(
                        "相同消息标识对应不同 Payload"
                );
            }



            // 只有本轮重放重新进入 DLQ 才能安排下一次，重复投递的旧死信不能重置进度。
            //attempt是本次重试次数，retryCount是已经重试的次数
            Integer attempt = record.getRetryCount();
            if (attempt == null || !attempt.equals(existing.getRetryCount()+1) ||
                    !"REPLAYING".equals(existing.getStatus())) {
                return;
            }
            //转为REVIEW不再重试 或者 转为PENDING继续
            //为了处理重放后再次消费失败的情况，额外设计的状态转换。
            rescheduleOrMarkReview(existing.getId(), attempt, currentAttempt ->
                    ReplayPolicy.nextDelaySeconds(
                            messageFailureMapper.selectFailureReason(
                                    record.getSourceQueue(),
                                    record.getMessageId()),
                            currentAttempt));
        }
    }

    private void rescheduleOrMarkReview(long id, int attempt, IntFunction<Integer> delaySeconds) {
        if (attempt >= MAX_REPLAY_ATTEMPTS) {
            deadLetterRecordMapper.updateStatusToReview(id, attempt);
            return;
        }
        deadLetterRecordMapper.rescheduleReplay(id, attempt, delaySeconds.apply(attempt));
    }

    // 单条认领和发布确认在同一事务内，确认前进程中断会回滚认领。重复投递由 Inbox 去重。
    @Transactional(rollbackFor = Exception.class)
    public void replay(DeadLetterRecord record) {
        int delaySeconds = PublishRetryPolicy.delaySeconds(record.getPublishAttemptCount());
        if (deadLetterRecordMapper.claimReplay(record, delaySeconds) == 0) {
            return;
        }

        // 未确认的发布沿用本轮次数，只有消费失败再次进入死信队列才递增 retry_count。
        int attempt = record.getRetryCount() + 1;
        try {
            publishToSourceQueue(record, attempt);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("等待重放确认被中断，queue={}, messageId={}", record.getSourceQueue(), record.getMessageId(), e);
            return;
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            log.warn("死信重放发布失败，queue={}, messageId={}", record.getSourceQueue(), record.getMessageId(), e);
            return;
        }
        deadLetterRecordMapper.clearReplayRetryTime(record.getId(), record.getRetryCount());
    }

    //重新投递消息
    private void publishToSourceQueue(DeadLetterRecord record, int attempt)
            throws InterruptedException, ExecutionException, TimeoutException {
        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setContentEncoding(StandardCharsets.UTF_8.name());
        properties.setMessageId(record.getMessageId());
        properties.setHeader(REPLAY_ATTEMPT_HEADER, attempt);

        // 默认交换机按队列名直投，避免原交换机把消息再次分发给其他队列。
        CorrelationData correlation = new CorrelationData();
        rabbitTemplate.send("", record.getSourceQueue(), new Message(record.getPayload(), properties), correlation);
        CorrelationData.Confirm confirm = correlation.getFuture().get(10, TimeUnit.SECONDS);
        if (!confirm.ack()) {
            throw new IllegalStateException("重放收到 NACK，原因为 " + confirm.reason());
        }
        if (correlation.getReturned() != null) {
            throw new IllegalStateException("重放消息被退回，原因为 " + Objects.requireNonNull(correlation.getReturned()).getReplyText());
        }
    }


    @Transactional(rollbackFor = Exception.class)
    public void delete(String sourceQueue, String messageId) {
        if (deadLetterRecordMapper.updateStatusToFinish(sourceQueue, messageId) == 1) {
            messageFailureMapper.deleteFailure(sourceQueue, messageId);
        }
    }
}
