package org.example.takeout.infrastructure.messaging.config;

import org.example.takeout.Order.messaging.config.OrderRabbitMQConfig;
import org.example.takeout.Order.messaging.message.OrderMessage;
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
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class RabbitMQConfigTest {

    @Test
    void defaultRabbitTemplateAndOrderListenerUseJson() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class, RabbitAutoConfiguration.class))
                .withUserConfiguration(RabbitMQConfig.class, OrderRabbitMQConfig.class, OrderListener.class)
                .withPropertyValues("spring.rabbitmq.listener.simple.auto-startup=false")
                .run(context -> {
                    assertThat(context).hasSingleBean(MessageConverter.class);
                    MessageConverter converter = context.getBean(RabbitTemplate.class).getMessageConverter();
                    assertThat(converter).isSameAs(context.getBean(MessageConverter.class));

                    OrderMessage order = new OrderMessage("event-1", 42L, 10001L,
                            LocalDateTime.of(2026, 12, 4, 12, 30, 15, 123_000_000));
                    Message message = converter.toMessage(order, new MessageProperties());
                    assertThat(message.getMessageProperties().getContentType())
                            .isEqualTo(MessageProperties.CONTENT_TYPE_JSON);
                    assertThat(message.getMessageProperties().getHeaders())
                            .containsEntry("__TypeId__", "org.example.takeout.Order.Producter.OrderMessage");
                    assertThat(converter.fromMessage(message)).isEqualTo(order);

                    RabbitListenerEndpointRegistry registry = context.getBean(RabbitListenerEndpointRegistry.class);
                    assertThat(registry.getListenerContainers()).singleElement().satisfies(container -> {
                        ChannelAwareMessageListener listener = (ChannelAwareMessageListener) container.getMessageListener();
                        listener.onMessage(message, null);
                    });
                    assertThat(context.getBean(OrderListener.class).receivedOrder).isEqualTo(order);
                });
    }

    static class OrderListener {

        private OrderMessage receivedOrder;

        @RabbitListener(queues = "order.created.queue")
        public void receive(OrderMessage order) {
            receivedOrder = order;
        }
    }
}
