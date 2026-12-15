package org.example.takeout.infrastructure.messaging.consumer.failure;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
public class FailureRecorder {

    private static final int MAX_DETAIL_LENGTH = 1024;

    private final MessageFailureClassifier classifier;
    private final MessageFailureMapper failureMapper;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(String messageId, String sourceQueue, Exception exception) {
        FailureReason reason = classifier.classify(exception);
        String detail = exception.getMessage();
        if (detail != null && detail.codePointCount(0, detail.length()) > MAX_DETAIL_LENGTH) {
            detail = detail.substring(0, detail.offsetByCodePoints(0, MAX_DETAIL_LENGTH));
        }

        failureMapper.saveLatestFailure(messageId, sourceQueue, exception.getClass().getName(),
                reason.name(), detail);
    }
}
