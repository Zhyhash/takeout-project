package org.example.takeout.infrastructure.messaging.consumer.failure;

public enum FailureReason {

    // 数据库
    DATABASE_UNAVAILABLE,
    DATABASE_TIMEOUT,
    DATABASE_ERROR,

    // Redis
    REDIS_UNAVAILABLE,
    REDIS_OPERATION_ERROR,

    // 外部服务
    EXTERNAL_SERVICE_UNAVAILABLE,

    // 业务异常
    INVALID_PARAMETER,
    BUSINESS_ERROR,
    AUTH_ERROR,
    INVALID_STATE,

    // 其他
    FILE_STORAGE_ERROR,
    INVALID_MESSAGE,
    UNKNOWN
}
