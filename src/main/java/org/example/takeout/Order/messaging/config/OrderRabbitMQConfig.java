package org.example.takeout.Order.messaging.config;

import org.example.takeout.Order.messaging.message.OrderMessage;
import org.springframework.amqp.core.*;
import org.springframework.amqp.support.converter.DefaultJacksonJavaTypeMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

@Configuration
public class OrderRabbitMQConfig {

    public static final String ORDER_CREATED_MESSAGE_TYPE = "order.created";
    public static final String ORDER_PAID_MESSAGE_TYPE = "order.paid";

    @Bean
    public DefaultJacksonJavaTypeMapper orderMessageTypeMapper() {
        DefaultJacksonJavaTypeMapper typeMapper = new DefaultJacksonJavaTypeMapper();
        typeMapper.addTrustedPackages(OrderMessage.class.getPackageName());
        // Keep the AMQP type ID used by messages published before the package move.
        typeMapper.setIdClassMapping(Map.of("org.example.takeout.Order.Producter.OrderMessage", OrderMessage.class));
        return typeMapper;
    }

    public static final String ORDER_EXCHANGE = "order.exchange";
    public static final String ORDER_QUEUE = "order.created.queue";
    public static final String ORDER_ROUTING_KEY = "order.created";

    public static final String ORDER_PAID_QUEUE = "order.paid.queue";
    public static final String ORDER_PAID_ROUTING_KEY = "order.paid";

    public static final String DEAD_EXCHANGE = "dead.exchange";
    public static final String DEAD_QUEUE = "order.dead.queue";
    public static final String DEAD_ROUTING_KEY = "order.dead";

    // 业务 Exchange
    @Bean
    public DirectExchange orderExchange() {
        return new DirectExchange(ORDER_EXCHANGE, true, false);
    }

    // 业务 Quorum Queue
    @Bean
    public Queue orderQueue() {
        return QueueBuilder.durable(ORDER_QUEUE)
                .quorum()

                // Delayed Retry
                .withArgument("x-delayed-retry-type", "failed")
                .withArgument("x-delayed-retry-min", 10_000)
                .withArgument("x-delayed-retry-max", 60_000)

                // Delivery Limit
                .withArgument("x-delivery-limit", 3)

                // Dead Letter Exchange
                .deadLetterExchange(DEAD_EXCHANGE)
                .deadLetterRoutingKey(DEAD_ROUTING_KEY)

                .build();
    }

    // 业务 Exchange -> 业务 Queue
    @Bean
    public Binding orderBinding() {
        return BindingBuilder
                .bind(orderQueue())
                .to(orderExchange())
                .with(ORDER_ROUTING_KEY);
    }

    // 订单支付成功 Quorum Queue
    @Bean
    public Queue orderPaidQueue() {
        return QueueBuilder.durable(ORDER_PAID_QUEUE)
                .quorum()

                // Delayed Retry
                .withArgument("x-delayed-retry-type", "failed")
                .withArgument("x-delayed-retry-min", 10_000)
                .withArgument("x-delayed-retry-max", 60_000)

                // Delivery Limit
                .withArgument("x-delivery-limit", 3)

                // Dead Letter Exchange
                .deadLetterExchange(DEAD_EXCHANGE)
                .deadLetterRoutingKey(DEAD_ROUTING_KEY)

                .build();
    }

    // 业务 Exchange -> 订单支付成功 Queue
    @Bean
    public Binding orderPaidBinding() {
        return BindingBuilder
                .bind(orderPaidQueue())
                .to(orderExchange())
                .with(ORDER_PAID_ROUTING_KEY);
    }

    // 死信 Exchange
    @Bean
    public DirectExchange deadExchange() {
        return new DirectExchange(DEAD_EXCHANGE, true, false);
    }

    // 死信 Queue
    @Bean
    public Queue deadQueue() {
        return QueueBuilder.durable(DEAD_QUEUE).build();
    }

    // 死信 Exchange -> 死信 Queue
    @Bean
    public Binding deadBinding() {
        return BindingBuilder
                .bind(deadQueue())
                .to(deadExchange())
                .with(DEAD_ROUTING_KEY);
    }
}
