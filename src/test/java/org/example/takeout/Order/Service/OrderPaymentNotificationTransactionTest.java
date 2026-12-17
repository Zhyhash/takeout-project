package org.example.takeout.Order.Service;

import org.apache.ibatis.annotations.Mapper;
import org.example.takeout.Common.Exception.BusinessException;
import org.example.takeout.Common.Utils.Context.UserContextHolder;
import org.example.takeout.Config.MybatisPlusConfig;
import org.example.takeout.Order.Domain.DeliveryFeeCalculator;
import org.example.takeout.Order.Enums.OrderStatusEnum;
import org.example.takeout.Order.Mapper.OrderMapper;
import org.example.takeout.Order.messaging.config.OrderRabbitMQConfig;
import org.example.takeout.Order.messaging.message.OrderPaidMessage;
import org.example.takeout.Order.messaging.producer.OrderEventProducer;
import org.example.takeout.infrastructure.messaging.outbox.OutboxMapper;
import org.example.takeout.infrastructure.messaging.productor.MessageProducer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verifyNoInteractions;

/** Real H2 mapper and Spring transactions for the payment-success outbox event. */
@SpringJUnitConfig(OrderPaymentNotificationTransactionTest.TestConfig.class)
class OrderPaymentNotificationTransactionTest {

    private static final long ORDER_ID = 501L;
    private static final long USER_ID = 101L;
    private static final long MERCHANT_ID = 201L;

    @Autowired private OrderService orderService;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private DataSource dataSource;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private RabbitTemplate rabbitTemplate;

    @BeforeEach
    void resetDatabase() {
        reset(rabbitTemplate);
        UserContextHolder.setUserId(USER_ID);
        jdbcTemplate.execute("DROP TABLE IF EXISTS orders");
        jdbcTemplate.execute("DROP TABLE IF EXISTS mq_outbox");
        jdbcTemplate.execute("""
                CREATE TABLE orders (
                    id BIGINT PRIMARY KEY,
                    order_no VARCHAR(64) NOT NULL,
                    user_id BIGINT NOT NULL,
                    request_id VARCHAR(64) NOT NULL,
                    request_hash VARCHAR(64),
                    merchant_id BIGINT NOT NULL,
                    merchant_name VARCHAR(255),
                    total_amount DECIMAL(10, 2),
                    delivery_fee DECIMAL(10, 2) NOT NULL DEFAULT 0.00,
                    status INT NOT NULL,
                    cancel_source INT,
                    receiver_name VARCHAR(64),
                    receiver_phone VARCHAR(32),
                    receiver_address VARCHAR(255),
                    remark VARCHAR(255),
                    create_time TIMESTAMP NOT NULL,
                    timeout_cancel_available_at TIMESTAMP,
                    update_time TIMESTAMP,
                    finish_time TIMESTAMP,
                    original_amount DECIMAL(10, 2),
                    discount_amount DECIMAL(10, 2),
                    pay_time TIMESTAMP,
                    merchant_seen BOOLEAN NOT NULL DEFAULT FALSE
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE mq_outbox (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    message_id VARCHAR(64) NOT NULL UNIQUE,
                    message_type VARCHAR(64),
                    `exchange` VARCHAR(255) NOT NULL,
                    routing_key VARCHAR(255) NOT NULL,
                    payload VARCHAR(4096) NOT NULL,
                    is_finish BOOLEAN NOT NULL DEFAULT FALSE,
                    retry_count INT NOT NULL DEFAULT 0,
                    next_retry_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbcTemplate.update("""
                INSERT INTO orders (id, order_no, user_id, request_id, merchant_id, merchant_name,
                    total_amount, status, receiver_name, receiver_phone, receiver_address,
                    create_time, timeout_cancel_available_at, update_time)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, ORDER_ID, "ORD-501", USER_ID, "request-501", MERCHANT_ID, "Test merchant",
                123.45, OrderStatusEnum.WAIT_PAY.getCode(), "Test user", "13000000000", "Test address",
                LocalDateTime.now().minusMinutes(1), LocalDateTime.now().plusMinutes(29),
                LocalDateTime.now());
    }

    @AfterEach
    void clearContext() {
        UserContextHolder.clear();
    }

    @Test
    void paymentPersistsPaidEventInTransactionAndWaitsForCommit() {
        new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> {
            orderService.payOrder(ORDER_ID);

            assertEquals(OrderStatusEnum.PAID.getCode(), status());
            assertOutboxPersisted();
            verifyNoInteractions(rabbitTemplate);
            assertEquals(OrderStatusEnum.WAIT_PAY.getCode(), committedStatus());
        });

        assertEquals(OrderStatusEnum.PAID.getCode(), committedStatus());
        assertOutboxPersisted();
        assertEquals(1, outboxCount());
        verifyNoInteractions(rabbitTemplate);
    }

    @Test
    void directPaymentCommitsAndRepeatedPaymentDoesNotEnqueueAgain() {
        orderService.payOrder(ORDER_ID);

        assertEquals(OrderStatusEnum.PAID.getCode(), committedStatus());
        assertNotNull(jdbcTemplate.queryForObject(
                "SELECT pay_time FROM orders WHERE id = ?", LocalDateTime.class, ORDER_ID));
        assertOutboxPersisted();
        assertEquals(1, outboxCount());
        assertThrows(BusinessException.class, () -> orderService.payOrder(ORDER_ID));
        assertEquals(1, outboxCount());
    }

    @Test
    void outerTransactionRollbackRestoresPaymentAndPersistsNoOutbox() {
        assertThrows(IllegalStateException.class, () ->
                new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> {
                    orderService.payOrder(ORDER_ID);
                    assertEquals(OrderStatusEnum.PAID.getCode(), status());
                    assertOutboxPersisted();
                    throw new IllegalStateException("downstream operation failed");
                }));

        assertUnpaidAndNoOutbox();
    }

    @Test
    void databaseFailureDuringSimulatedPaymentRollsBackAndPersistsNoOutbox() {
        jdbcTemplate.execute("ALTER TABLE orders ADD CONSTRAINT reject_paid CHECK (status <> 2)");

        assertThrows(DataAccessException.class, () -> orderService.payOrder(ORDER_ID));

        assertUnpaidAndNoOutbox();
    }

    @Test
    void expiredPaymentDoesNotChangeOrderOrPersistOutbox() {
        jdbcTemplate.update("UPDATE orders SET create_time = ? WHERE id = ?",
                LocalDateTime.now().minusMinutes(31), ORDER_ID);

        assertThrows(BusinessException.class, () -> orderService.payOrder(ORDER_ID));

        assertUnpaidAndNoOutbox();
    }

    @Test
    void paymentByAnotherUserDoesNotChangeOrderOrPersistOutbox() {
        UserContextHolder.setUserId(USER_ID + 1);

        assertThrows(BusinessException.class, () -> orderService.payOrder(ORDER_ID));

        assertUnpaidAndNoOutbox();
    }

    private void assertOutboxPersisted() {
        Map<String, Object> event = jdbcTemplate.queryForMap(
                "SELECT message_id, message_type, `exchange`, routing_key, payload, is_finish "
                        + "FROM mq_outbox WHERE message_id = ?", "order.paid:" + ORDER_ID);
        assertEquals("order.paid:" + ORDER_ID, event.get("message_id"));
        assertEquals(OrderRabbitMQConfig.ORDER_PAID_MESSAGE_TYPE, event.get("message_type"));
        assertEquals(OrderRabbitMQConfig.ORDER_EXCHANGE, event.get("exchange"));
        assertEquals(OrderRabbitMQConfig.ORDER_PAID_ROUTING_KEY, event.get("routing_key"));
        assertEquals(Boolean.FALSE, event.get("is_finish"));

        OrderPaidMessage payload = objectMapper.readValue((String) event.get("payload"), OrderPaidMessage.class);
        assertEquals("order.paid:" + ORDER_ID, payload.getMessageId());
        assertEquals(ORDER_ID, payload.getOrderId());
        assertEquals(USER_ID, payload.getUserId());
        assertEquals(MERCHANT_ID, payload.getMerchantId());
        assertNotNull(payload.getPaidAt());
    }

    private Integer status() {
        return jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = ?", Integer.class, ORDER_ID);
    }

    private Integer committedStatus() {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet order = statement.executeQuery("SELECT status FROM orders WHERE id = " + ORDER_ID)) {
            assertTrue(order.next());
            return order.getInt("status");
        } catch (java.sql.SQLException failure) {
            throw new AssertionError("Could not read committed order", failure);
        }
    }

    private int outboxCount() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM mq_outbox", Integer.class);
    }

    private void assertUnpaidAndNoOutbox() {
        assertEquals(OrderStatusEnum.WAIT_PAY.getCode(), committedStatus());
        assertNull(jdbcTemplate.queryForObject(
                "SELECT pay_time FROM orders WHERE id = ?", LocalDateTime.class, ORDER_ID));
        assertEquals(Boolean.FALSE, jdbcTemplate.queryForObject(
                "SELECT merchant_seen FROM orders WHERE id = ?", Boolean.class, ORDER_ID));
        assertEquals(0, outboxCount());
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @Import({MybatisPlusConfig.class, MessageProducer.class, OrderEventProducer.class,
            JacksonAutoConfiguration.class})
    @MapperScan(basePackageClasses = {OrderMapper.class, OutboxMapper.class},
            annotationClass = Mapper.class)
    static class TestConfig {
        @Bean
        DataSource dataSource() {
            return new DriverManagerDataSource(
                    "jdbc:h2:mem:order-payment-notification;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        }

        @Bean
        JdbcTemplate jdbcTemplate(DataSource dataSource) {
            return new JdbcTemplate(dataSource);
        }

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        RabbitTemplate rabbitTemplate() {
            return mock(RabbitTemplate.class);
        }

        @Bean
        OrderService orderService(OrderMapper orderMapper, OrderEventProducer orderEventProducer) {
            return new OrderService(orderEventProducer, null, null, null, orderMapper, null, null, null, null,
                    new DeliveryFeeCalculator(), null);
        }
    }
}
