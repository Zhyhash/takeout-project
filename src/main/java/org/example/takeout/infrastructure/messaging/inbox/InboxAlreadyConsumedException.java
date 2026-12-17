package org.example.takeout.infrastructure.messaging.inbox;

/**
 * Inbox 唯一键冲突：表示该消息已被当前队列消费过。
 * 只由 Inbox 插入的唯一键冲突转换而来，业务表的唯一键异常不会转换为该异常。
 */
public class InboxAlreadyConsumedException extends RuntimeException {

    public InboxAlreadyConsumedException(String message, Throwable cause) {
        super(message, cause);
    }
}
