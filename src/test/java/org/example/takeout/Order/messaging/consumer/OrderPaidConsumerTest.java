package org.example.takeout.Order.messaging.consumer;

import com.rabbitmq.client.Channel;
import org.example.takeout.Common.Exception.BusinessException;
import org.example.takeout.Common.Result.ResultCodeEnum;
import org.example.takeout.Order.messaging.config.OrderRabbitMQConfig;
import org.example.takeout.Order.messaging.message.OrderPaidMessage;
import org.example.takeout.infrastructure.messaging.consumer.MessageConsumerHandler;
import org.example.takeout.infrastructure.messaging.consumer.failure.FailureRecorder;
import org.example.takeout.infrastructure.messaging.exception.NonRetryableException;
import org.example.takeout.infrastructure.messaging.inbox.InboxAlreadyConsumedException;
import org.example.takeout.infrastructure.messaging.inbox.InboxConsumeService;
import org.example.takeout.infrastructure.messaging.queue.QueueService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DuplicateKeyException;

import java.io.IOException;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderPaidConsumerTest {

    private static final String QUEUE_NAME = OrderRabbitMQConfig.ORDER_PAID_QUEUE;
    private static final long QUEUE_ID = 17L;
    private static final long DELIVERY_TAG = 804L;

    @Mock
    private QueueService queueService;

    @Mock
    private InboxConsumeService inboxConsumeService;

    @Mock
    private FailureRecorder failureRecorder;

    @Mock
    private OrderMessageService orderMessageService;

    @Mock
    private Channel channel;

    private OrderPaidConsumer consumer;
    private OrderPaidMessage orderMessage;
    private Message rawMessage;

    @BeforeEach
    void setUp() {
        MessageConsumerHandler consumerHandler = new MessageConsumerHandler(queueService, inboxConsumeService, failureRecorder);
        consumer = new OrderPaidConsumer(consumerHandler, orderMessageService);
        orderMessage = new OrderPaidMessage("event-1", 42L, 101L, 201L,
                LocalDateTime.of(2026, 12, 6, 10, 30));

        MessageProperties properties = new MessageProperties();
        properties.setDeliveryTag(DELIVERY_TAG);
        properties.setConsumerQueue(QUEUE_NAME);
        rawMessage = new Message(new byte[0], properties);
    }

    @Test
    void successfulConsumptionAcknowledgesCurrentDeliveryOnce() throws Exception {
        givenQueueId(QUEUE_ID);
        when(inboxConsumeService.consume(eq(orderMessage), eq(QUEUE_ID), any())).thenReturn(true);

        consumer.handle(orderMessage, channel, rawMessage);

        verify(inboxConsumeService).consume(eq(orderMessage), eq(QUEUE_ID), any());
        verify(channel).basicAck(DELIVERY_TAG, false);
        verifyNoMoreInteractions(channel);
    }

    @Test
    void acknowledgementFailureDoesNotTriggerReject() throws Exception {
        givenQueueId(QUEUE_ID);
        when(inboxConsumeService.consume(eq(orderMessage), eq(QUEUE_ID), any())).thenReturn(true);
        IOException channelFailure = new IOException("ACK write failed");
        doThrow(channelFailure).when(channel).basicAck(DELIVERY_TAG, false);

        assertThatThrownBy(() -> consumer.handle(orderMessage, channel, rawMessage)).isSameAs(channelFailure);

        verify(channel).basicAck(DELIVERY_TAG, false);
        verifyNoMoreInteractions(channel);
    }

    @Test
    void duplicateMessageIsAcknowledgedWithoutReject() throws Exception {
        givenQueueId(QUEUE_ID);
        when(inboxConsumeService.consume(eq(orderMessage), eq(QUEUE_ID), any()))
                .thenThrow(new InboxAlreadyConsumedException("duplicate inbox key", null));

        consumer.handle(orderMessage, channel, rawMessage);

        verifyNoInteractions(failureRecorder);
        verify(inboxConsumeService).consume(eq(orderMessage), eq(QUEUE_ID), any());
        verify(channel).basicAck(DELIVERY_TAG, false);
        verifyNoMoreInteractions(channel);
    }

    @Test
    void businessDuplicateKeyExceptionIsRejectedForRetry() throws Exception {
        givenQueueId(QUEUE_ID);
        DuplicateKeyException failure = new DuplicateKeyException("business unique key conflict");
        when(inboxConsumeService.consume(eq(orderMessage), eq(QUEUE_ID), any())).thenThrow(failure);

        consumer.handle(orderMessage, channel, rawMessage);

        verify(failureRecorder).record("event-1", QUEUE_NAME, failure);
        verify(inboxConsumeService).consume(eq(orderMessage), eq(QUEUE_ID), any());
        verify(channel).basicReject(DELIVERY_TAG, true);
        verifyNoMoreInteractions(channel);
    }

    @Test
    void lockWaitTimeoutIsRejectedForRetry() throws Exception {
        givenQueueId(QUEUE_ID);
        CannotAcquireLockException failure = new CannotAcquireLockException("lock wait timeout");
        when(inboxConsumeService.consume(eq(orderMessage), eq(QUEUE_ID), any())).thenThrow(failure);

        consumer.handle(orderMessage, channel, rawMessage);

        verify(failureRecorder).record("event-1", QUEUE_NAME, failure);
        verify(inboxConsumeService).consume(eq(orderMessage), eq(QUEUE_ID), any());
        verify(channel).basicReject(DELIVERY_TAG, true);
        verifyNoMoreInteractions(channel);
    }

    @Test
    void databaseBusinessExceptionIsRejectedForConfiguredBrokerRetry() throws Exception {
        givenQueueId(QUEUE_ID);
        when(inboxConsumeService.consume(eq(orderMessage), eq(QUEUE_ID), any()))
                .thenThrow(new BusinessException(ResultCodeEnum.DATABASE_ERROR, "订单明细保存失败"));

        consumer.handle(orderMessage, channel, rawMessage);

        verify(inboxConsumeService).consume(eq(orderMessage), eq(QUEUE_ID), any());
        verify(channel).basicReject(DELIVERY_TAG, true);
        verifyNoMoreInteractions(channel);
    }

    @Test
    void nonRetryableExceptionIsRejectedWithoutRequeue() throws Exception {
        givenQueueId(QUEUE_ID);
        NonRetryableException failure = new NonRetryableException("invalid message");
        when(inboxConsumeService.consume(eq(orderMessage), eq(QUEUE_ID), any())).thenThrow(failure);
        doThrow(new IllegalStateException("record failed")).when(failureRecorder).record("event-1", QUEUE_NAME, failure);

        consumer.handle(orderMessage, channel, rawMessage);

        verify(failureRecorder).record("event-1", QUEUE_NAME, failure);
        verify(inboxConsumeService).consume(eq(orderMessage), eq(QUEUE_ID), any());
        verify(channel).basicReject(DELIVERY_TAG, false);
        verifyNoMoreInteractions(channel);
    }

    @Test
    void queueLookupFailureIsRecordedByQueueNameAndRequeuedEvenIfRecordingFails() throws Exception {
        IllegalStateException failure = new IllegalStateException("queue lookup failed");
        when(queueService.selectByQueueName(QUEUE_NAME)).thenThrow(failure);
        doThrow(new IllegalStateException("record failed")).when(failureRecorder).record("event-1", QUEUE_NAME, failure);

        consumer.handle(orderMessage, channel, rawMessage);

        verify(failureRecorder).record("event-1", QUEUE_NAME, failure);
        verify(channel).basicReject(DELIVERY_TAG, true);
        verifyNoMoreInteractions(channel);
    }

    @Test
    void unknownExceptionFollowsExistingRequeuePolicy() throws Exception {
        givenQueueId(QUEUE_ID);
        when(inboxConsumeService.consume(eq(orderMessage), eq(QUEUE_ID), any()))
                .thenThrow(new IllegalStateException("unexpected failure"));

        consumer.handle(orderMessage, channel, rawMessage);

        verify(inboxConsumeService).consume(eq(orderMessage), eq(QUEUE_ID), any());
        verify(channel).basicReject(DELIVERY_TAG, true);
        verifyNoMoreInteractions(channel);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0L, -1L})
    void missingOrInvalidQueueIsRejectedWithoutRequeue(Long queueId) throws IOException {
        givenQueueId(queueId);

        consumer.handle(orderMessage, channel, rawMessage);

        verify(channel).basicReject(DELIVERY_TAG, false);
        verifyNoMoreInteractions(channel);
        verifyNoInteractions(inboxConsumeService, orderMessageService);
    }

    @Test
    void missingQueueRejectFailureDoesNotTriggerSecondDisposition() throws IOException {
        givenQueueId(null);
        IOException channelFailure = new IOException("Reject write failed");
        doThrow(channelFailure).when(channel).basicReject(DELIVERY_TAG, false);

        Throwable thrown = catchThrowable(() -> consumer.handle(orderMessage, channel, rawMessage));

        verify(channel).basicReject(DELIVERY_TAG, false);
        verifyNoMoreInteractions(channel);
        assertThat(thrown).isSameAs(channelFailure);
    }

    @Test
    void serviceReturningFalseIsRejectedForRetry() throws Exception {
        givenQueueId(QUEUE_ID);
        when(inboxConsumeService.consume(eq(orderMessage), eq(QUEUE_ID), any())).thenReturn(false);

        consumer.handle(orderMessage, channel, rawMessage);

        verify(inboxConsumeService).consume(eq(orderMessage), eq(QUEUE_ID), any());
        verify(channel).basicReject(DELIVERY_TAG, true);
        verifyNoMoreInteractions(channel);
    }

    private void givenQueueId(Long queueId) {
        when(queueService.selectByQueueName(QUEUE_NAME)).thenReturn(queueId);
    }
}
