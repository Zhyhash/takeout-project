package org.example.takeout.infrastructure.messaging.consumer.failure;

import org.example.takeout.Common.Exception.*;
import org.example.takeout.infrastructure.messaging.exception.NonRetryableException;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.stereotype.Component;

import java.sql.*;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

@Component
public class MessageFailureClassifier {

    public FailureReason classify(Throwable throwable) {

        if (throwable == null) {
            return FailureReason.UNKNOWN;
        }

        // 1. 业务异常优先读取错误码
        if (throwable instanceof BusinessException e) {
            return classifyBusinessException(e);
        }

        // 2. 自定义异常
        if (throwable instanceof NonRetryableException) {
            return FailureReason.INVALID_MESSAGE;
        }

        if (throwable instanceof CartItemInvalidException) {
            return FailureReason.BUSINESS_ERROR;
        }

        if (throwable instanceof AuthException) {
            return FailureReason.AUTH_ERROR;
        }

        if (throwable instanceof RedisCacheUnavailableException
                || throwable instanceof LoginAttemptStoreException) {
            return FailureReason.REDIS_UNAVAILABLE;
        }

        if (throwable instanceof RedisGeoOperationException) {
            return FailureReason.REDIS_OPERATION_ERROR;
        }

        if (throwable instanceof FileStorageException) {
            return FailureReason.FILE_STORAGE_ERROR;
        }

        if (throwable instanceof LoginRateLimitException) {
            return FailureReason.BUSINESS_ERROR;
        }

        // 3. 数据库异常
        FailureReason failureReason = classifyDatabaseException(throwable);
        if (failureReason !=null) {
            return failureReason;
        }

        if (throwable instanceof DataAccessResourceFailureException) {
            return FailureReason.DATABASE_UNAVAILABLE;
        }

        // 4. 其他异常
        if (throwable instanceof IllegalStateException) {
            return FailureReason.INVALID_STATE;
        }

        return FailureReason.UNKNOWN;
    }

    private FailureReason classifyBusinessException(
            BusinessException exception) {

        return switch (exception.getCodeEnum()) {
            case PARAM_ERROR -> FailureReason.INVALID_PARAMETER;

            case DATABASE_ERROR -> FailureReason.DATABASE_ERROR;

            case UNAUTHORIZED, FORBIDDEN -> FailureReason.AUTH_ERROR;

            case FILE_UPLOAD_ERROR -> FailureReason.FILE_STORAGE_ERROR;

            case BUSINESS_ERROR, CART_EMPTY, RATE_LIMIT_EXCEEDED ->
                    FailureReason.BUSINESS_ERROR;

            case SERVICE_UNAVAILABLE, PAYMENT_ERROR, SERVER_ERROR,
                 UNKNOWN_ERROR, SUCCESS -> FailureReason.UNKNOWN;

        };
    }

    private FailureReason classifyDatabaseException(
            Throwable throwable) {

        if (throwable instanceof CannotAcquireLockException
                || throwable instanceof QueryTimeoutException) {
            return FailureReason.DATABASE_TIMEOUT;
        }

        if (throwable instanceof DataAccessResourceFailureException) {
            return FailureReason.DATABASE_UNAVAILABLE;
        }

        SQLException sqlException = findSQLException(throwable);

        if (sqlException instanceof SQLTransientConnectionException
                || sqlException instanceof SQLRecoverableException) {
            return FailureReason.DATABASE_UNAVAILABLE;
        }

        if (sqlException instanceof SQLTimeoutException) {
            return FailureReason.DATABASE_TIMEOUT;
        }

        if (sqlException instanceof SQLIntegrityConstraintViolationException) {
            return FailureReason.DATABASE_ERROR;
        }

        if (throwable instanceof DataAccessException
                || sqlException != null) {
            return FailureReason.DATABASE_ERROR;
        }

        return null;
    }

    private SQLException findSQLException(Throwable throwable) {

        //IdentityHashMap 做 visited 集合防止循环 cause 链
        Set<Throwable> visited =
                Collections.newSetFromMap(new IdentityHashMap<>());

        Throwable current = throwable;

        while (current != null && visited.add(current)) {

            if (current instanceof SQLException sqlException) {
                return sqlException;
            }

            current = current.getCause();
        }

        return null;
    }
}
