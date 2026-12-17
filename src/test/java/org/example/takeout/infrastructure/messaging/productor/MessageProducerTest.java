package org.example.takeout.infrastructure.messaging.productor;

import org.example.takeout.Order.messaging.config.OrderRabbitMQConfig;
import org.example.takeout.Order.messaging.message.OrderMessage;
import org.example.takeout.Order.messaging.message.OrderPaidMessage;
import org.example.takeout.Order.messaging.producer.OrderEventProducer;
import org.example.takeout.infrastructure.messaging.outbox.Outbox;
import org.example.takeout.infrastructure.messaging.outbox.OutboxMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class MessageProducerTest {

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

    @AfterEach
    void clearTransactionSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    void orderPublisherPersistsTypedJsonAndFinishesBeforeReturningOnAck() throws Exception {
        JsonMapper objectMapper = JsonMapper.builder().build();
        MessageProducer messageProducer = messageProducer(objectMapper);
        OrderEventProducer orderEventProducer = new OrderEventProducer(messageProducer);
        OrderMessage message = orderMessage();
        when(outboxMapper.insertOrSelect(any(Outbox.class))).thenAnswer(invocation -> {
            Outbox outbox = invocation.getArgument(0);
            outbox.setId(42L);
            return outbox;
        });
        when(outboxMapper.claimForPublish(42L, false)).thenReturn(1);
        completeConfirm(true, null);

        orderEventProducer.publishOrderCreated(message);

        ArgumentCaptor<Outbox> outboxCaptor = ArgumentCaptor.forClass(Outbox.class);
        verify(outboxMapper).insertOrSelect(outboxCaptor.capture());
        Outbox outbox = outboxCaptor.getValue();
        assertThat(outbox.getMessageType()).isEqualTo(OrderRabbitMQConfig.ORDER_CREATED_MESSAGE_TYPE);
        assertThat(objectMapper.readValue(outbox.getPayload(), OrderMessage.class)).isEqualTo(message);
        verify(outboxMapper).claimForPublish(42L, false);

        ArgumentCaptor<MessagePostProcessor> processorCaptor = ArgumentCaptor.forClass(MessagePostProcessor.class);
        ArgumentCaptor<CorrelationData> correlationCaptor = ArgumentCaptor.forClass(CorrelationData.class);
        verify(rabbitTemplate).convertAndSend(
                eq(OrderRabbitMQConfig.ORDER_EXCHANGE),
                eq(OrderRabbitMQConfig.ORDER_ROUTING_KEY),
                any(OrderMessage.class),
                processorCaptor.capture(),
                correlationCaptor.capture()
        );
        Message sent = processorCaptor.getValue().postProcessMessage(new Message(new byte[0]));
        assertThat(sent.getMessageProperties().getMessageId()).isEqualTo(message.getMessageId());
        assertThat(correlationCaptor.getValue().getFuture().isDone()).isTrue();
        verify(outboxMapper).updateToFinish(42L);
    }

    @Test
    void orderPublisherCanEnqueueWithoutDispatchingInsideTheCurrentTransaction() throws Exception {
        JsonMapper objectMapper = JsonMapper.builder().build();
        MessageProducer messageProducer = messageProducer(objectMapper);
        OrderEventProducer orderEventProducer = new OrderEventProducer(messageProducer);
        OrderMessage message = orderMessage();
        when(outboxMapper.insertOrSelect(any(Outbox.class))).thenAnswer(invocation -> {
            Outbox outbox = invocation.getArgument(0);
            outbox.setId(42L);
            return outbox;
        });
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        orderEventProducer.enqueueOrderCreated(message);

        ArgumentCaptor<Outbox> outboxCaptor = ArgumentCaptor.forClass(Outbox.class);
        verify(outboxMapper).insertOrSelect(outboxCaptor.capture());
        Outbox outbox = outboxCaptor.getValue();
        assertThat(outbox.getMessageType()).isEqualTo(OrderRabbitMQConfig.ORDER_CREATED_MESSAGE_TYPE);
        assertThat(objectMapper.readValue(outbox.getPayload(), OrderMessage.class)).isEqualTo(message);
        assertThat(TransactionSynchronizationManager.getSynchronizations()).isEmpty();
        verifyNoInteractions(rabbitTemplate);
        verify(outboxMapper, never()).claimForPublish(anyLong(), anyBoolean());
        verify(outboxMapper, never()).updateToFinish(anyLong());
    }

    @Test
    void orderPaidEnqueuePersistsTypedPaidMessageWithoutSending() throws Exception {
        JsonMapper objectMapper = JsonMapper.builder().build();
        MessageProducer messageProducer = messageProducer(objectMapper);
        OrderEventProducer orderEventProducer = new OrderEventProducer(messageProducer);
        OrderPaidMessage message = new OrderPaidMessage("order.paid:42", 42L, 101L, 201L,
                java.time.LocalDateTime.of(2026, 12, 16, 12, 0));
        when(outboxMapper.insertOrSelect(any(Outbox.class))).thenAnswer(invocation -> {
            Outbox outbox = invocation.getArgument(0);
            outbox.setId(43L);
            return outbox;
        });
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        orderEventProducer.enqueueOrderPaid(message);

        ArgumentCaptor<Outbox> outboxCaptor = ArgumentCaptor.forClass(Outbox.class);
        verify(outboxMapper).insertOrSelect(outboxCaptor.capture());
        Outbox outbox = outboxCaptor.getValue();
        assertThat(outbox.getMessageType()).isEqualTo(OrderRabbitMQConfig.ORDER_PAID_MESSAGE_TYPE);
        assertThat(outbox.getExchange()).isEqualTo(OrderRabbitMQConfig.ORDER_EXCHANGE);
        assertThat(outbox.getRoutingKey()).isEqualTo(OrderRabbitMQConfig.ORDER_PAID_ROUTING_KEY);
        assertThat(objectMapper.readValue(outbox.getPayload(), OrderPaidMessage.class)).isEqualTo(message);
        assertThat(TransactionSynchronizationManager.getSynchronizations()).isEmpty();
        verifyNoInteractions(rabbitTemplate);
    }

    @Test
    void identicalMessageDoesNotDispatchAgain() {
        MessageProducer messageProducer = messageProducer(JsonMapper.builder().build());
        when(outboxMapper.insertOrSelect(any(Outbox.class))).thenAnswer(invocation -> {
            Outbox candidate = invocation.getArgument(0);
            Outbox existing = new Outbox();
            existing.setId(42L);
            existing.setMessageId(candidate.getMessageId());
            existing.setMessageType(candidate.getMessageType());
            existing.setExchange(candidate.getExchange());
            existing.setRoutingKey(candidate.getRoutingKey());
            existing.setPayload(candidate.getPayload());
            return existing;
        });

        messageProducer.publish("order.exchange", "order.created", "order.created", orderMessage());

        verifyNoInteractions(rabbitTemplate);
        verify(outboxMapper, never()).claimForPublish(anyLong(), eq(false));
        verify(outboxMapper, never()).updateToFinish(anyLong());
    }

    @Test
    void existingMessageWithChangedImmutableFieldsFailsWithoutDispatch() {
        MessageProducer messageProducer = messageProducer(JsonMapper.builder().build());
        when(outboxMapper.insertOrSelect(any(Outbox.class))).thenAnswer(invocation -> {
            Outbox candidate = invocation.getArgument(0);
            Outbox existing = new Outbox();
            existing.setId(42L);
            existing.setMessageId(candidate.getMessageId());
            existing.setMessageType(candidate.getMessageType());
            existing.setExchange(candidate.getExchange());
            existing.setRoutingKey("order.updated");
            existing.setPayload(candidate.getPayload());
            return existing;
        });

        assertThatThrownBy(() -> messageProducer.publish(
                "order.exchange", "order.created", "order.created", orderMessage()))
                .isInstanceOf(IllegalStateException.class);

        verifyNoInteractions(rabbitTemplate);
        verify(outboxMapper, never()).claimForPublish(anyLong(), eq(false));
    }

    @Test
    void businessPublishWaitsForTransactionCommitBeforeDispatching() {
        MessageProducer messageProducer = messageProducer(JsonMapper.builder().build());
        when(outboxMapper.insertOrSelect(any(Outbox.class))).thenAnswer(invocation -> {
            Outbox outbox = invocation.getArgument(0);
            outbox.setId(42L);
            return outbox;
        });
        when(outboxMapper.claimForPublish(42L, false)).thenReturn(1);
        completeConfirm(true, null);
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        messageProducer.publish("order.exchange", "order.created", "order.created", orderMessage());

        verifyNoInteractions(rabbitTemplate);
        verify(outboxMapper, never()).claimForPublish(anyLong(), eq(false));

        TransactionSynchronizationManager.getSynchronizations().get(0).afterCommit();

        verify(outboxMapper).claimForPublish(42L, false);
        verify(outboxMapper).updateToFinish(42L);
        verify(rabbitTemplate).convertAndSend(eq("order.exchange"), eq("order.created"),
                any(OrderMessage.class), any(MessagePostProcessor.class), any(CorrelationData.class));
    }

    @Test
    void businessPublishDoesNotDispatchAfterTransactionRollback() {
        MessageProducer messageProducer = messageProducer(JsonMapper.builder().build());
        when(outboxMapper.insertOrSelect(any(Outbox.class))).thenAnswer(invocation -> {
            Outbox outbox = invocation.getArgument(0);
            outbox.setId(42L);
            return outbox;
        });
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        messageProducer.publish("order.exchange", "order.created", "order.created", orderMessage());

        for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations()) {
            synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        }

        verifyNoInteractions(rabbitTemplate);
        verify(outboxMapper, never()).claimForPublish(anyLong(), eq(false));
    }

    @Test
    void afterCommitSendFailureDoesNotEscapeToBusinessCaller() {
        MessageProducer messageProducer = messageProducer(JsonMapper.builder().build());
        when(outboxMapper.insertOrSelect(any(Outbox.class))).thenAnswer(invocation -> {
            Outbox outbox = invocation.getArgument(0);
            outbox.setId(42L);
            return outbox;
        });
        when(outboxMapper.claimForPublish(42L, false)).thenReturn(1);
        doThrow(new IllegalStateException("broker unavailable"))
                .when(rabbitTemplate).convertAndSend(any(String.class), any(String.class),
                        any(OrderMessage.class), any(MessagePostProcessor.class), any(CorrelationData.class));
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        messageProducer.publish("order.exchange", "order.created", "order.created", orderMessage());

        TransactionSynchronizationManager.getSynchronizations().get(0).afterCommit();

        verify(rabbitTemplate).convertAndSend(any(String.class), any(String.class),
                any(OrderMessage.class), any(MessagePostProcessor.class), any(CorrelationData.class));
        verify(outboxMapper, never()).updateToFinish(42L);
    }

    @Test
    void failedConfirmDoesNotFinishOutboxRow() {
        MessageProducer messageProducer = messageProducer(JsonMapper.builder().build());
        when(outboxMapper.insertOrSelect(any(Outbox.class))).thenAnswer(invocation -> {
            Outbox outbox = invocation.getArgument(0);
            outbox.setId(42L);
            return outbox;
        });
        when(outboxMapper.claimForPublish(42L, false)).thenReturn(1);
        completeConfirmFailure(new IllegalStateException("channel closed"));

        messageProducer.publish("order.exchange", "order.created", "order.created", orderMessage());

        verify(rabbitTemplate).convertAndSend(any(String.class), any(String.class),
                any(OrderMessage.class), any(MessagePostProcessor.class), any(CorrelationData.class));
        verify(outboxMapper, never()).updateToFinish(42L);
    }

    private MessageProducer messageProducer(JsonMapper objectMapper) {
        return new MessageProducer(rabbitTemplate, objectMapper, outboxMapper, transactionManager);
    }

    private void completeConfirm(boolean acknowledged, String reason) {
        doAnswer(invocation -> {
            CorrelationData correlationData = invocation.getArgument(4);
            correlationData.getFuture().complete(new CorrelationData.Confirm(acknowledged, reason));
            return null;
        }).when(rabbitTemplate).convertAndSend(any(String.class), any(String.class),
                any(OrderMessage.class), any(MessagePostProcessor.class), any(CorrelationData.class));
    }

    private void completeConfirmFailure(Throwable failure) {
        doAnswer(invocation -> {
            CorrelationData correlationData = invocation.getArgument(4);
            correlationData.getFuture().completeExceptionally(failure);
            return null;
        }).when(rabbitTemplate).convertAndSend(any(String.class), any(String.class),
                any(OrderMessage.class), any(MessagePostProcessor.class), any(CorrelationData.class));
    }

    private static OrderMessage orderMessage() {
        return new OrderMessage("order-created-42", 42L, null);
    }
}
