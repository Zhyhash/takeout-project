package org.example.takeout.infrastructure.messaging.deadletter;

import lombok.Getter;
import org.example.takeout.infrastructure.messaging.consumer.failure.FailureReason;

import java.util.Set;

import static org.example.takeout.infrastructure.messaging.consumer.failure.FailureReason.*;

//快慢重试在RecoveryScheduler定时任务里面，不是显式调用
public enum ReplayPolicy {
    // DATABASE_TIMEOUT 包括锁竞争。DATABASE_ERROR 也可能是完整性约束冲突，不自动重放。
    FAST(10, 60, Set.of(DATABASE_TIMEOUT)),
    SLOW(60, 600, Set.of(DATABASE_UNAVAILABLE, REDIS_UNAVAILABLE, REDIS_OPERATION_ERROR,
            EXTERNAL_SERVICE_UNAVAILABLE, FILE_STORAGE_ERROR, UNKNOWN));

    private final int initialSeconds;
    private final int maxSeconds;
    @Getter
    private final Set<FailureReason> reasons;

    ReplayPolicy(int initialSeconds, int maxSeconds, Set<FailureReason> reasons) {
        this.initialSeconds = initialSeconds;
        this.maxSeconds = maxSeconds;
        this.reasons = reasons;
    }

    public int delaySeconds(int retryCount) {
        int delay = initialSeconds;
        for (int i = 0; i < retryCount && delay < maxSeconds; i++) {
            delay = Math.min(delay * 2, maxSeconds);
        }
        return delay;
    }

    static Integer nextDelaySeconds(String failureReason, int retryCount) {
        String reason = failureReason == null ? UNKNOWN.name() : failureReason;
        for (ReplayPolicy policy : values()) {
            if (policy.reasons.stream().anyMatch(value -> value.name().equals(reason))) {
                return policy.delaySeconds(retryCount);
            }
        }
        return null;
    }
}
