package org.example.takeout.infrastructure.messaging.queue;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.springframework.stereotype.Service;

@Service
public class QueueService {

    private final MqQueueMapper mqQueueMapper;

    public QueueService(MqQueueMapper mqQueueMapper) {
        this.mqQueueMapper = mqQueueMapper;
    }

    public Long selectByQueueName(String consumerQueueName) {
        if (null == consumerQueueName || consumerQueueName.isEmpty())
            return null;
        MqQueue mqQueue = mqQueueMapper.
                selectOne(Wrappers.<MqQueue>lambdaQuery().
                        eq(MqQueue::getQueueName, consumerQueueName));
        if (mqQueue == null)
            return null;
        return mqQueue.getId();
    }
}
