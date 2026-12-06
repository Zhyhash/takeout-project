package org.example.takeout.Order.messaging.consumer;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.takeout.Order.messaging.message.OrderMessage;
import org.example.takeout.infrastructure.messaging.inbox.Inbox;
import org.example.takeout.infrastructure.messaging.inbox.InboxMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Slf4j
public class OrderMessageService {

    private final InboxMapper inboxMapper;

    @Transactional(rollbackFor = Exception.class)
    public void consume(OrderMessage message, Long queueId) {

        try {
            inboxMapper.insert(buildInbox(message, queueId));
        } catch (DuplicateKeyException e) {
            return;
        }

        processOrder(message);

    }

    private Inbox buildInbox(OrderMessage message, Long queueId) {
        return new Inbox(message.getMessageId(),queueId);
    }

    private void processOrder(OrderMessage message) {
        log.info("处理订单: {}", message.getOrderId());
    }
}
