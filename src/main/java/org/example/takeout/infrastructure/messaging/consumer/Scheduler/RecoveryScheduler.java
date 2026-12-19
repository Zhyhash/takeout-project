package org.example.takeout.infrastructure.messaging.consumer.Scheduler;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.takeout.infrastructure.messaging.deadletter.DeadLetterRecord;
import org.example.takeout.infrastructure.messaging.deadletter.DeadLetterRecordMapper;
import org.example.takeout.infrastructure.messaging.deadletter.DeadLetterRecordService;
import org.example.takeout.infrastructure.messaging.deadletter.PublishFailureAlert;
import org.example.takeout.infrastructure.messaging.deadletter.PublishRetryPolicy;
import org.example.takeout.infrastructure.messaging.deadletter.ReplayPolicy;
import org.example.takeout.infrastructure.messaging.exception.NonRetryableException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
public class RecoveryScheduler {
    private static final int BATCH_SIZE = 100;

    private final DeadLetterRecordService deadLetterRecordService;
    private final DeadLetterRecordMapper deadLetterRecordMapper;

    @Scheduled(fixedDelay = 10_000, scheduler = "mqTaskScheduler")
    public void replayPendingDeadLetters() {
        for (ReplayPolicy policy : ReplayPolicy.values()) {
            List<DeadLetterRecord> pending = deadLetterRecordMapper.selectDueReplays(
                    policy.getReasons(), policy.delaySeconds(0), NonRetryableException.class.getName(), BATCH_SIZE);
            replayBatch(pending);
        }
    }

    @Scheduled(fixedDelay = 10_000, scheduler = "mqTaskScheduler")
    public void retryUnconfirmedReplays() {
        replayBatch(deadLetterRecordMapper.selectDueUnconfirmedReplays(BATCH_SIZE));
    }

    private void replayBatch(List<DeadLetterRecord> records) {
        for (DeadLetterRecord record : records) {
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            try {
                deadLetterRecordService.replay(record);
            } catch (Exception e) {
                log.error("处理死信重放失败，queue={}, messageId={}",
                        record.getSourceQueue(), record.getMessageId(), e);
            }
        }
    }

    @Scheduled(fixedDelay = 60_000,scheduler = "mqTaskScheduler")
    public void clearConsumedReplays() {
        long afterId = 0;
        List<DeadLetterRecord> consumed;
        do {
            consumed = deadLetterRecordMapper.selectConsumedReplays(afterId, BATCH_SIZE);
            for (DeadLetterRecord record : consumed) {
                afterId = record.getId();
                try {
                    deadLetterRecordService.delete(record.getSourceQueue(), record.getMessageId());
                } catch (Exception e) {
                    log.error("清理重放记录失败，queue={}, messageId={}",
                            record.getSourceQueue(), record.getMessageId(), e);
                }
            }
        } while (consumed.size() == BATCH_SIZE);
    }

    @Scheduled(fixedDelay = 300_000, scheduler = "mqTaskScheduler")
    public void alertPublishFailures() {
        for (PublishFailureAlert alert
                : deadLetterRecordMapper.selectPublishFailureAlerts(PublishRetryPolicy.ALERT_PUBLISH_ATTEMPTS)) {
            log.error("死信重放长期未获发布确认，queue={}, failureCount={}, maxAttempts={}",
                    alert.getSourceQueue(), alert.getFailureCount(), alert.getMaxAttempts());
        }
    }
}
