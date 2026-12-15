package org.example.takeout.infrastructure.messaging.deadletter;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Arrays;

@Slf4j
@Service
public class DeadLetterRecordService {

    private final DeadLetterRecordMapper deadLetterRecordMapper;

    public DeadLetterRecordService(DeadLetterRecordMapper deadLetterRecordMapper) {
        this.deadLetterRecordMapper = deadLetterRecordMapper;
    }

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
        }
    }
}
