package org.example.takeout.infrastructure.messaging.outbox;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.takeout.infrastructure.messaging.productor.MessageProducer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@RequiredArgsConstructor
@Slf4j
public class OutboxDispatcher {

    private static final int BATCH_SIZE = 100;

    private final OutboxMapper outboxMapper;
    private final MessageProducer messageProducer;

    @Scheduled(
            scheduler = "mqTaskScheduler",
            fixedDelayString = "${outbox.dispatch.interval-ms:5000}",
            initialDelayString = "${outbox.dispatch.interval-ms:5000}"
    )
    public void dispatchPendingMessages() {
        List<Outbox> pendingMessages = outboxMapper.selectDue(BATCH_SIZE);
        for (Outbox pendingMessage : pendingMessages) {
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            try {
                messageProducer.dispatch(pendingMessage);
            } catch (RuntimeException failure) {
                log.error("Outbox 消息分发失败, id={}, messageId={}",
                        pendingMessage.getId(), pendingMessage.getMessageId(), failure);
            }
        }
    }
}
