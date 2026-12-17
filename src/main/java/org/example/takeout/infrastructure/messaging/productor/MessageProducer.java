package org.example.takeout.infrastructure.messaging.productor;

import lombok.extern.slf4j.Slf4j;
import org.example.takeout.Order.messaging.config.OrderRabbitMQConfig;
import org.example.takeout.Order.messaging.message.OrderMessage;
import org.example.takeout.Order.messaging.message.OrderPaidMessage;
import org.example.takeout.infrastructure.messaging.message.BaseMessage;
import org.example.takeout.infrastructure.messaging.outbox.Outbox;
import org.example.takeout.infrastructure.messaging.outbox.OutboxMapper;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.Assert;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.IntSupplier;

@Component
@Slf4j
public class MessageProducer {

    private static final long CONFIRM_TIMEOUT_SECONDS = 10;

    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;
    private final OutboxMapper outboxMapper;
    private final TransactionTemplate outboxTransaction;
    private final TransactionTemplate publishStateTransaction;
    private final Map<String, Class<? extends BaseMessage>> messageTypes = Map.of(
            OrderRabbitMQConfig.ORDER_CREATED_MESSAGE_TYPE, OrderMessage.class,
            OrderRabbitMQConfig.ORDER_PAID_MESSAGE_TYPE, OrderPaidMessage.class
    );

    public MessageProducer(RabbitTemplate rabbitTemplate, ObjectMapper objectMapper, OutboxMapper outboxMapper,
                           PlatformTransactionManager transactionManager) {
        this.rabbitTemplate = rabbitTemplate;
        this.objectMapper = objectMapper;
        this.outboxMapper = outboxMapper;
        this.outboxTransaction = new TransactionTemplate(transactionManager);
        this.publishStateTransaction = new TransactionTemplate(transactionManager);
        this.publishStateTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    //这玩意已经没用了，不过我们目前保留他，万一以后有用呢
    @Deprecated
    public <T extends BaseMessage> void publish(String exchange, String routingKey, String messageType, T message) {
        validateMessage(messageType, message);
        Outbox candidate = buildOutbox(exchange, routingKey, messageType, message);
        Outbox stored = persistOutbox(candidate);
        if (stored != candidate) {
            return;
        }

        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            claimAndPublish(candidate, false);
            return;
        }

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    claimAndPublish(candidate, false);
                }
            });
        }
    }

    public <T extends BaseMessage> void enqueue(String exchange, String routingKey, String messageType, T message) {
        validateMessage(messageType, message);
        persistOutbox(buildOutbox(exchange, routingKey, messageType, message));
    }

    private <T extends BaseMessage> void validateMessage(String messageType, T message) {
        Assert.notNull(message, "Message must not be null");
        Assert.hasText(message.getMessageId(), "Message ID must not be blank");
        Assert.hasText(messageType, "Message type must not be blank");
        Assert.isTrue(payloadTypeFor(messageType).isInstance(message), "Message does not match its registered type");
    }

    //插入outbox等待事务定时执行发送message
    private Outbox persistOutbox(Outbox candidate) {
        return outboxTransaction.execute(status -> {
            Outbox existing = outboxMapper.insertOrSelect(candidate);
            if (existing != candidate) {
                verifySameMessage(candidate, existing);
            }
            return existing;
        });
    }

    public void dispatch(Outbox outbox) {
        claimAndPublish(outbox, true);
    }

    private void claimAndPublish(Outbox outbox, boolean retry) {
        try {
            // 先提交认领及退避时间，再发送。发送失败或进程退出后，由 Dispatcher 到期接手。
            if (writePublishState(() -> outboxMapper.claimForPublish(outbox.getId(), retry)) == 0) {
                return;
            }

            // 返回消息按 correlation ID 匹配，每次发送使用不同的 ID。
            CorrelationData correlationData = new CorrelationData();
            sendOutboxMessage(outbox, correlationData);
            CorrelationData.Confirm confirm = correlationData.getFuture().get(CONFIRM_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            ReturnedMessage returned = correlationData.getReturned();
            if (!confirm.ack()) {
                log.warn("Outbox 发布收到 NACK，messageId={}, reason={}", outbox.getMessageId(), confirm.reason());
            } else if (returned != null) {
                log.warn("Outbox 消息被退回，messageId={}, replyCode={}", outbox.getMessageId(), returned.getReplyCode());
            } else {
                writePublishState(() -> outboxMapper.updateToFinish(outbox.getId()));
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            log.warn("Outbox 发布等待被中断，messageId={}", outbox.getMessageId(), interrupted);
        } catch (ExecutionException | TimeoutException | RuntimeException failure) {
            log.warn("Outbox 发布或记录确认结果失败，messageId={}", outbox.getMessageId(), failure);
        }
    }


    // Spring 的 afterCommit 仍绑定原事务资源，此时需要独立提交每次状态写入。
    private int writePublishState(IntSupplier write) {
        return publishStateTransaction.execute(status -> write.getAsInt());
    }


    private void sendOutboxMessage(Outbox outbox, CorrelationData correlationData) {
        if (outbox.getMessageType() == null) {
            // 历史记录没有类型标识，使用原始 JSON，支持根据监听方法参数推断类型。
            MessageProperties properties = new MessageProperties();
            properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
            properties.setContentEncoding(StandardCharsets.UTF_8.name());
            properties.setMessageId(outbox.getMessageId());
            Message message = new Message(outbox.getPayload().getBytes(StandardCharsets.UTF_8), properties);
            rabbitTemplate.send(outbox.getExchange(), outbox.getRoutingKey(), message, correlationData);
            return;
        }

        BaseMessage message = objectMapper.readValue(outbox.getPayload(), payloadTypeFor(outbox.getMessageType()));
        //保证每一个message都有messageID，通过回调接口将message赋予ID
        //保证里面的MessageProperties有数值（Message结构为MessageProperties+Body，Body里面有JSON数据）
        //我们不从JSON里面拿数据，因为可能构造异常，直接放入MessageProperties里面
        rabbitTemplate.convertAndSend(
                outbox.getExchange(),
                outbox.getRoutingKey(),
                message,
                amqpMessage -> {
                    amqpMessage.getMessageProperties()
                            .setMessageId(outbox.getMessageId());
                    return amqpMessage;
                },
                correlationData
        );
    }

    private Class<? extends BaseMessage> payloadTypeFor(String messageType) {
        Class<? extends BaseMessage> payloadType = messageTypes.get(messageType);
        if (payloadType == null) {
            throw new IllegalStateException("Unknown Outbox message type: " + messageType);
        }
        return payloadType;
    }

    private void verifySameMessage(Outbox candidate, Outbox stored) {
        if (!Objects.equals(candidate.getMessageId(), stored.getMessageId())
                || !Objects.equals(candidate.getMessageType(), stored.getMessageType())
                || !Objects.equals(candidate.getExchange(), stored.getExchange())
                || !Objects.equals(candidate.getRoutingKey(), stored.getRoutingKey())
                || !objectMapper.readTree(candidate.getPayload()).equals(objectMapper.readTree(stored.getPayload()))) {
            throw new IllegalStateException("Outbox message ID already has different data: " + candidate.getMessageId());
        }
    }

    private Outbox buildOutbox(String exchange, String routingKey, String messageType, BaseMessage message) {
        Outbox outbox = new Outbox();
        outbox.setMessageId(message.getMessageId());
        outbox.setMessageType(messageType);
        outbox.setExchange(exchange);
        outbox.setRoutingKey(routingKey);
        outbox.setPayload(objectMapper.writeValueAsString(message));
        return outbox;
    }
}
