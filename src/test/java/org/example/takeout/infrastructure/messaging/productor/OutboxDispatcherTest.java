package org.example.takeout.infrastructure.messaging.productor;

import org.example.takeout.Order.messaging.message.OrderMessage;
import org.example.takeout.infrastructure.messaging.outbox.Outbox;
import org.example.takeout.infrastructure.messaging.outbox.OutboxDispatcher;
import org.example.takeout.infrastructure.messaging.outbox.OutboxMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OutboxDispatcherTest {

    @Mock
    private RabbitTemplate rabbitTemplate;

    @Mock
    private OutboxMapper outboxMapper;

    @Mock
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void stubIndependentTransactions() {
        lenient().when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenAnswer(invocation -> new SimpleTransactionStatus());
    }

    @Test
    void dispatchClaimsAndSendsStoredPayloadUsingRegisteredMessageType() {
        Outbox outbox = orderOutbox(42L);
        when(outboxMapper.claimForPublish(42L, true)).thenReturn(1);
        completeConfirm(true, null, null);

        messageProducer().dispatch(outbox);

        verify(outboxMapper).claimForPublish(42L, true);
        ArgumentCaptor<OrderMessage> messageCaptor = ArgumentCaptor.forClass(OrderMessage.class);
        verify(rabbitTemplate).convertAndSend(eq("order.exchange"), eq("order.created"),
                messageCaptor.capture(), any(MessagePostProcessor.class), any(CorrelationData.class));
        assertThat(messageCaptor.getValue()).isEqualTo(new OrderMessage("event-42", 42L, null));
        verify(outboxMapper).updateToFinish(42L);
    }

    @Test
    void dispatchDoesNotSendWhenAnotherDispatcherAlreadyClaimedMessage() {
        when(outboxMapper.claimForPublish(42L, true)).thenReturn(0);

        messageProducer().dispatch(orderOutbox(42L));

        verifyNoInteractions(rabbitTemplate);
        verify(outboxMapper, never()).updateToFinish(42L);
    }

    @Test
    void nackedMessageRemainsUnfinished() {
        when(outboxMapper.claimForPublish(42L, true)).thenReturn(1);
        completeConfirm(false, "broker nack", null);

        messageProducer().dispatch(orderOutbox(42L));

        verify(rabbitTemplate).convertAndSend(anyString(), anyString(),
                any(OrderMessage.class), any(MessagePostProcessor.class), any(CorrelationData.class));
        verify(outboxMapper, never()).updateToFinish(42L);
    }

    @Test
    void acknowledgedButReturnedMessageRemainsUnfinished() {
        when(outboxMapper.claimForPublish(42L, true)).thenReturn(1);
        ReturnedMessage returned = new ReturnedMessage(
                new Message(new byte[0], new MessageProperties()),
                312,
                "NO_ROUTE",
                "order.exchange",
                "order.created");
        completeConfirm(true, null, returned);

        messageProducer().dispatch(orderOutbox(42L));

        verify(rabbitTemplate).convertAndSend(anyString(), anyString(),
                any(OrderMessage.class), any(MessagePostProcessor.class), any(CorrelationData.class));
        verify(outboxMapper, never()).updateToFinish(42L);
    }

    @Test
    void failedConfirmRemainsUnfinished() {
        when(outboxMapper.claimForPublish(42L, true)).thenReturn(1);
        failConfirm(new IllegalStateException("channel closed"));

        messageProducer().dispatch(orderOutbox(42L));

        verify(rabbitTemplate).convertAndSend(anyString(), anyString(),
                any(OrderMessage.class), any(MessagePostProcessor.class), any(CorrelationData.class));
        verify(outboxMapper, never()).updateToFinish(42L);
    }

    @Test
    void dispatchWaitsForBrokerConfirmBeforeReturning() throws Exception {
        Outbox outbox = orderOutbox(42L);
        when(outboxMapper.claimForPublish(42L, true)).thenReturn(1);
        BlockingQueue<CorrelationData> sentMessages = new LinkedBlockingQueue<>();
        doAnswer(invocation -> {
            sentMessages.add(invocation.getArgument(4));
            return null;
        }).when(rabbitTemplate).convertAndSend(anyString(), anyString(),
                any(OrderMessage.class), any(MessagePostProcessor.class), any(CorrelationData.class));
        ExecutorService executor = Executors.newSingleThreadExecutor();

        try {
            Future<?> dispatch = executor.submit(() -> messageProducer().dispatch(outbox));
            CorrelationData correlationData = sentMessages.poll(1, TimeUnit.SECONDS);

            assertThat(correlationData).isNotNull();
            assertThat(dispatch.isDone()).isFalse();
            assertThatThrownBy(() -> correlationData.getFuture().get(150, TimeUnit.MILLISECONDS))
                    .isInstanceOf(TimeoutException.class);

            correlationData.getFuture().complete(new CorrelationData.Confirm(true, null));
            dispatch.get(1, TimeUnit.SECONDS);

            verify(outboxMapper).updateToFinish(42L);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void runtimeSendFailureLeavesRowUnfinished() {
        when(outboxMapper.claimForPublish(42L, true)).thenReturn(1);
        doThrow(new IllegalStateException("broker unavailable"))
                .when(rabbitTemplate).convertAndSend(anyString(), anyString(),
                        any(OrderMessage.class), any(MessagePostProcessor.class), any(CorrelationData.class));

        messageProducer().dispatch(orderOutbox(42L));

        verify(outboxMapper, never()).updateToFinish(42L);
    }

    @Test
    void dispatcherContinuesAfterOneMessageFailsToDispatch() {
        Outbox first = orderOutbox(41L);
        Outbox second = orderOutbox(42L);
        MessageProducer producer = org.mockito.Mockito.mock(MessageProducer.class);
        when(outboxMapper.selectDue(100)).thenReturn(List.of(first, second));
        doThrow(new IllegalStateException("message cannot be decoded")).when(producer).dispatch(first);
        OutboxDispatcher dispatcher = new OutboxDispatcher(outboxMapper, producer);

        dispatcher.dispatchPendingMessages();

        verify(outboxMapper).selectDue(100);
        verify(producer).dispatch(first);
        verify(producer).dispatch(second);
    }

    @Test
    void dispatcherDoesNothingWhenThereAreNoDueMessages() {
        when(outboxMapper.selectDue(100)).thenReturn(List.of());
        MessageProducer producer = org.mockito.Mockito.mock(MessageProducer.class);

        new OutboxDispatcher(outboxMapper, producer).dispatchPendingMessages();

        verify(outboxMapper).selectDue(100);
        verifyNoInteractions(producer);
    }

    private MessageProducer messageProducer() {
        return new MessageProducer(rabbitTemplate, JsonMapper.builder().build(), outboxMapper, transactionManager);
    }

    private void completeConfirm(boolean acknowledged, String reason, ReturnedMessage returned) {
        doAnswer(invocation -> {
            CorrelationData correlationData = invocation.getArgument(4);
            if (returned != null) {
                correlationData.setReturned(returned);
            }
            correlationData.getFuture().complete(new CorrelationData.Confirm(acknowledged, reason));
            return null;
        }).when(rabbitTemplate).convertAndSend(anyString(), anyString(),
                any(OrderMessage.class), any(MessagePostProcessor.class), any(CorrelationData.class));
    }

    private void failConfirm(Throwable failure) {
        doAnswer(invocation -> {
            CorrelationData correlationData = invocation.getArgument(4);
            correlationData.getFuture().completeExceptionally(failure);
            return null;
        }).when(rabbitTemplate).convertAndSend(anyString(), anyString(),
                any(OrderMessage.class), any(MessagePostProcessor.class), any(CorrelationData.class));
    }

    private static Outbox orderOutbox(long id) {
        Outbox outbox = new Outbox();
        outbox.setId(id);
        outbox.setMessageId("event-" + id);
        outbox.setMessageType("order.created");
        outbox.setExchange("order.exchange");
        outbox.setRoutingKey("order.created");
        outbox.setPayload("{\"messageId\":\"event-" + id + "\",\"orderId\":" + id + ",\"createTime\":null}");
        return outbox;
    }
}
