package org.example.takeout.infrastructure.messaging.exception;


//这里的异常只保留不可重试异常，可重试的直接统一归类
public class NonRetryableException extends RuntimeException {

    public NonRetryableException(String message) {
        super(message);
    }

    public NonRetryableException(String message, Throwable cause) {
        super(message, cause);
    }
}

