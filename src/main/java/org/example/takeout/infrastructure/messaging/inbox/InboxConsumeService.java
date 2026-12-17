package org.example.takeout.infrastructure.messaging.inbox;

import org.example.takeout.infrastructure.messaging.message.BaseMessage;
import org.example.takeout.infrastructure.messaging.message.MessageProcessor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class InboxConsumeService {
    private final InboxMapper inboxMapper;

    public InboxConsumeService(InboxMapper inboxMapper) {
        this.inboxMapper = inboxMapper;
    }

    @Transactional(rollbackFor = Exception.class)
    public <T extends BaseMessage> boolean consume(
            T message,
            Long queueId,
            MessageProcessor<T> processor
    ) throws Exception {

        try {
            inboxMapper.insert(new Inbox(message.getMessageId(), queueId));
        } catch (DuplicateKeyException e) {
            throw new InboxAlreadyConsumedException(
                    "消息已消费，queueId=" + queueId + ", messageId=" + message.getMessageId(),
                    e
            );
        }

        processor.process(message);
        return true;
    }
}
