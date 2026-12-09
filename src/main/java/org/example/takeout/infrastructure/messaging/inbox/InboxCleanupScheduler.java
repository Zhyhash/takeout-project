package org.example.takeout.infrastructure.messaging.inbox;

import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

@Component
@RequiredArgsConstructor
public class InboxCleanupScheduler {

    private static final int BATCH_SIZE = 1000;
    private static final int CLEANUP_INTERVAL_MINUTES = 5;

    private final InboxMapper inboxMapper;

    @Scheduled(fixedDelay = CLEANUP_INTERVAL_MINUTES, initialDelay = CLEANUP_INTERVAL_MINUTES,
            timeUnit = TimeUnit.MINUTES)
    public void cleanupExpiredInboxRecords() {
        inboxMapper.deleteExpiredRecords(BATCH_SIZE);
    }
}
