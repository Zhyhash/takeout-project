package org.example.takeout.infrastructure.messaging.consumer.failure;

import org.example.takeout.Common.Exception.BusinessException;
import org.example.takeout.Common.Result.ResultCodeEnum;
import org.example.takeout.infrastructure.messaging.exception.NonRetryableException;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class FailureRecorderTest {

    private final MessageFailureMapper mapper = mock(MessageFailureMapper.class);
    private final FailureRecorder recorder = new FailureRecorder(new MessageFailureClassifier(), mapper);

    @Test
    void recordsBusinessExceptionWithItsOriginalDetailAndNormalizedReason() {
        BusinessException failure = new BusinessException(ResultCodeEnum.PARAM_ERROR, "订单 ID 不合法");

        recorder.record("event-1", "order.created.queue", failure);

        verify(mapper).saveLatestFailure("event-1", "order.created.queue",
                BusinessException.class.getName(), "INVALID_PARAMETER", "订单 ID 不合法");
    }

    @Test
    void nonRetryableFailureDoesNotFallBackToUnknownEvenWhenItsCauseIsTransient() {
        var failure = new NonRetryableException("invalid", new java.sql.SQLTimeoutException());
        recorder.record("event-4", "order.created.queue", failure);

        verify(mapper).saveLatestFailure("event-4", "order.created.queue",
                NonRetryableException.class.getName(), "INVALID_MESSAGE", "invalid");
    }

    @Test
    void keepsUnknownExceptionWithoutMessage() {
        recorder.record("event-2", "order.created.queue", new Exception());

        verify(mapper).saveLatestFailure("event-2", "order.created.queue",
                Exception.class.getName(), "UNKNOWN", null);
    }

    @Test
    void limitsDetailToColumnLengthWithoutSplittingUnicodeCharacters() {
        String prefix = "长".repeat(1023) + "🚚";
        recorder.record("event-3", "order.created.queue", new IllegalStateException(prefix + "超长内容"));

        verify(mapper).saveLatestFailure("event-3", "order.created.queue",
                IllegalStateException.class.getName(), "INVALID_STATE", prefix);
    }
}
