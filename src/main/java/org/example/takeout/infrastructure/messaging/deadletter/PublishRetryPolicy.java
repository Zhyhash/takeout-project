package org.example.takeout.infrastructure.messaging.deadletter;

/** 同一轮死信重放内的发布退避，首次发布计入告警次数。 */
public final class PublishRetryPolicy {

    /** 发布达到该次数仍未确认时触发告警，之后按最长间隔继续补发，不设上限。 */
    public static final int ALERT_PUBLISH_ATTEMPTS = 8;
    private static final int INITIAL_PUBLISH_DELAY = 60;
    private static final int MAX_PUBLISH_DELAY = 600;

    private PublishRetryPolicy() {
    }

    /** 按认领前已发起的发布次数计算本次发布后的等待时间。 */
    public static int delaySeconds(int publishAttemptCount) {
        int delay = INITIAL_PUBLISH_DELAY;
        for (int i = 0; i < publishAttemptCount && delay < MAX_PUBLISH_DELAY; i++) {
            delay = Math.min(delay * 2, MAX_PUBLISH_DELAY);
        }
        return delay;
    }
}
