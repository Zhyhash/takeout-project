package org.example.takeout.infrastructure.messaging.deadletter;

import lombok.Data;

/** 发布达到告警次数仍在补发的记录，按来源队列聚合。 */
@Data
public class PublishFailureAlert {

    private String sourceQueue;

    /** 该队列下达到告警次数的记录条数 */
    private long failureCount;

    /** 该队列下最大的本轮发布次数 */
    private int maxAttempts;
}
