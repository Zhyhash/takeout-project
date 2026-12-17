package org.example.takeout.infrastructure.messaging.config;

import org.example.takeout.Config.SchedulingConfig;
import org.example.takeout.Order.messaging.config.OrderRabbitMQConfig;
import org.example.takeout.Order.messaging.message.OrderMessage;
import org.example.takeout.infrastructure.messaging.outbox.OutboxDispatcher;
import org.example.takeout.infrastructure.messaging.outbox.OutboxMapper;
import org.example.takeout.infrastructure.messaging.productor.MessageProducer;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.boot.amqp.autoconfigure.RabbitAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.transaction.PlatformTransactionManager;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class RabbitMQConfigTest {

    @Test
    void defaultRabbitTemplateAndOrderListenerUseJson() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class,
                        RabbitAutoConfiguration.class, TaskSchedulingAutoConfiguration.class))
                .withUserConfiguration(RabbitMQConfig.class, SchedulingConfig.class, OrderRabbitMQConfig.class,
                        OrderListener.class, MessageProducer.class, OutboxDispatcher.class,
                        SchedulingConfiguration.class)
                .withBean(OutboxMapper.class, () -> mock(OutboxMapper.class))
                .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
                .withPropertyValues("spring.rabbitmq.listener.simple.auto-startup=false",
                        "outbox.dispatch.interval-ms=3600000")
                .run(context -> {
                    assertThat(context).hasSingleBean(MessageConverter.class);
                    assertThat(context).hasSingleBean(MessageProducer.class).hasSingleBean(OutboxDispatcher.class);
                    assertThat(context).hasBean("taskScheduler");
                    assertThat(context.getBean(ScheduledTaskHolder.class).getScheduledTasks()).hasSize(1);
                    MessageConverter converter = context.getBean(RabbitTemplate.class).getMessageConverter();
                    assertThat(converter).isSameAs(context.getBean(MessageConverter.class));

                    OrderMessage order = new OrderMessage("event-1", 42L,
                            LocalDateTime.of(2026, 12, 4, 12, 30, 15, 123_000_000));
                    Message message = converter.toMessage(order, new MessageProperties());
                    assertThat(message.getMessageProperties().getContentType())
                            .isEqualTo(MessageProperties.CONTENT_TYPE_JSON);
                    assertThat(message.getMessageProperties().getHeaders())
                            .containsEntry("__TypeId__", "org.example.takeout.Order.Producter.OrderMessage");
                    assertThat(new String(message.getBody(), StandardCharsets.UTF_8)).doesNotContain("\"userId\"");
                    assertThat(converter.fromMessage(message)).isEqualTo(order);

                    Message legacyMessage = new Message("""
                            {"messageId":"event-1","orderId":42,"userId":10001,"createTime":"2026-12-04T12:30:15.123"}
                            """.getBytes(StandardCharsets.UTF_8), message.getMessageProperties());
                    OrderMessage messageWithUserId = (OrderMessage) converter.fromMessage(legacyMessage);
                    assertThat(messageWithUserId).isNotEqualTo(order);
                    assertThat(messageWithUserId.getUserId()).isEqualTo(10001L);

                    OrderMessage orderWithUserId = new OrderMessage("event-2", 43L,
                            LocalDateTime.of(2026, 12, 4, 12, 30, 15, 123_000_000));
                    orderWithUserId.setUserId(10002L);
                    Message messageWithUserIdPayload = converter.toMessage(orderWithUserId, new MessageProperties());
                    assertThat(new String(messageWithUserIdPayload.getBody(), StandardCharsets.UTF_8))
                            .contains("\"userId\":10002");
                    assertThat(converter.fromMessage(messageWithUserIdPayload)).isEqualTo(orderWithUserId);

                    Message legacyMessageWithoutUserId = new Message("""
                            {"messageId":"event-1","orderId":42,"createTime":"2026-12-04T12:30:15.123"}
                            """.getBytes(StandardCharsets.UTF_8), message.getMessageProperties());
                    assertThat(converter.fromMessage(legacyMessageWithoutUserId)).isEqualTo(order);

                    RabbitListenerEndpointRegistry registry = context.getBean(RabbitListenerEndpointRegistry.class);
                    assertThat(registry.getListenerContainers()).singleElement().satisfies(container -> {
                        ChannelAwareMessageListener listener = (ChannelAwareMessageListener) container.getMessageListener();
                        listener.onMessage(legacyMessage, null);
                        OrderListener orderListener = context.getBean(OrderListener.class);
                        assertThat(orderListener.receivedOrder.getUserId()).isEqualTo(10001L);

                        orderListener.receivedOrder = null;
                        MessageProperties legacyOutboxProperties = new MessageProperties();
                        legacyOutboxProperties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
                        listener.onMessage(new Message(legacyMessageWithoutUserId.getBody(), legacyOutboxProperties), null);
                        assertThat(orderListener.receivedOrder).isEqualTo(order);
                    });
                });
    }

    @Test
    void orderQueueDeclaresDelayedRetryAndDeadLetterRouting() {
        OrderRabbitMQConfig config = new OrderRabbitMQConfig();
        var orderQueue = config.orderQueue();

        assertThat(orderQueue.getName()).isEqualTo(OrderRabbitMQConfig.ORDER_QUEUE);
        assertThat(orderQueue.isDurable()).isTrue();
        assertThat(orderQueue.getArguments())
                .containsEntry("x-queue-type", "quorum")
                .containsEntry("x-delayed-retry-type", "failed")
                .containsEntry("x-delayed-retry-min", 10_000)
                .containsEntry("x-delayed-retry-max", 60_000)
                .containsEntry("x-delivery-limit", 3)
                .containsEntry("x-dead-letter-exchange", OrderRabbitMQConfig.DEAD_EXCHANGE)
                .containsEntry("x-dead-letter-routing-key", OrderRabbitMQConfig.DEAD_ROUTING_KEY);
        assertThat(config.deadBinding().getExchange()).isEqualTo(OrderRabbitMQConfig.DEAD_EXCHANGE);
        assertThat(config.deadBinding().getRoutingKey()).isEqualTo(OrderRabbitMQConfig.DEAD_ROUTING_KEY);
        assertThat(config.deadBinding().getDestination()).isEqualTo(OrderRabbitMQConfig.DEAD_QUEUE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    static class SchedulingConfiguration {
    }

    static class OrderListener {

        private OrderMessage receivedOrder;

        @RabbitListener(queues = "order.created.queue")
        public void receive(OrderMessage order) {
            receivedOrder = order;
        }
    }
}
