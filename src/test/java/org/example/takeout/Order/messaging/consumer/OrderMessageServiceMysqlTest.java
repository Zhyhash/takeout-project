package org.example.takeout.Order.messaging.consumer;

import com.rabbitmq.client.Channel;
import org.apache.ibatis.annotations.Mapper;
import org.example.takeout.Config.MybatisPlusConfig;
import org.example.takeout.Order.messaging.message.OrderMessage;
import org.example.takeout.infrastructure.messaging.consumer.MessageConsumerHandler;
import org.example.takeout.infrastructure.messaging.inbox.InboxConsumeService;
import org.example.takeout.infrastructure.messaging.inbox.InboxMapper;
import org.example.takeout.infrastructure.messaging.queue.MqQueueMapper;
import org.example.takeout.infrastructure.messaging.queue.QueueService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

/** Creates and drops a private schema on the local MySQL server selected by the test port. */
@SpringJUnitConfig(OrderMessageServiceMysqlTest.TestConfig.class)
@EnabledIfSystemProperty(named = "takeout.test.mysql.port", matches = "[0-9]{1,5}")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OrderMessageServiceMysqlTest {

    private static final String MESSAGE_ID = "order-created-42";
    private static final long ORDER_ID = 42L;
    private static final long ORDER_QUEUE_ID = 11L;
    private static final long OTHER_QUEUE_ID = 12L;
    private static final long DELIVERY_TAG = 804L;
    private static final String ORDER_QUEUE = "order.created.queue";

    @Autowired
    private OrderMessageService orderMessageService;

    @Autowired
    private InboxConsumeService inboxConsumeService;

    @Autowired
    private OrderCreatedConsumer consumer;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DataSource dataSource;

    @BeforeEach
    void resetMigrationTables() {
        jdbcTemplate.update("DELETE FROM mq_inbox");
        jdbcTemplate.update("DELETE FROM mq_queue");
        jdbcTemplate.update("INSERT INTO mq_queue (id, queue_name) VALUES (?, ?), (?, ?)",
                ORDER_QUEUE_ID, ORDER_QUEUE, OTHER_QUEUE_ID, "other.order.queue");
    }

    @Test
    void mapperWritesToInboxTableCreatedByProductionMigration() throws Exception {
        assertThat(inboxConsumeService.consume(orderMessage(), ORDER_QUEUE_ID,
                orderMessageService::processOrder)).isTrue();

        assertThat(queueIdsForMessage()).containsExactly(ORDER_QUEUE_ID);
    }

    @Nested
    class TransactionBehavior {

        @Test
        void processesOrderAfterInboxInsertAndCommitsBeforeAcknowledgement() throws Exception {
            OrderMessage message = spy(orderMessage());
            doReturn("new order delivery").when(message).toString();
            doAnswer(invocation -> {
                assertInboxInsertIsInActiveTransaction();
                return invocation.callRealMethod();
            }).when(message).getOrderId();
            Channel channel = mock(Channel.class);
            doAnswer(invocation -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                assertThat(queueIdsForMessage()).containsExactly(ORDER_QUEUE_ID);
                return null;
            }).when(channel).basicAck(DELIVERY_TAG, false);

            consumer.handle(message, channel, rawDelivery());

            verify(message).getOrderId();
            verify(channel).basicAck(DELIVERY_TAG, false);
            verifyNoMoreInteractions(channel);
            assertThat(queueIdsForMessage()).containsExactly(ORDER_QUEUE_ID);
        }

        @Test
        void duplicateCompositeKeySkipsProcessingAndConsumerAcknowledges() throws Exception {
            jdbcTemplate.update("INSERT INTO mq_inbox (queue_id, message_id) VALUES (?, ?)",
                    ORDER_QUEUE_ID, MESSAGE_ID);
            OrderMessage message = spy(orderMessage());
            doReturn("duplicate order delivery").when(message).toString();
            Channel channel = mock(Channel.class);

            assertThatThrownBy(() -> inboxConsumeService.consume(message, ORDER_QUEUE_ID,
                    orderMessageService::processOrder))
                    .isInstanceOf(DuplicateKeyException.class);
            consumer.handle(message, channel, rawDelivery());

            verify(message, never()).getOrderId();
            verify(channel).basicAck(DELIVERY_TAG, false);
            verifyNoMoreInteractions(channel);
            assertThat(queueIdsForMessage()).containsExactly(ORDER_QUEUE_ID);
        }

        @Test
        void processingFailureRollsBackInboxAndLeavesKeyAvailableForRetry() throws Exception {
            IllegalStateException processingFailure = new IllegalStateException("order processing failed");
            OrderMessage message = spy(orderMessage());
            doAnswer(invocation -> {
                assertInboxInsertIsInActiveTransaction();
                throw processingFailure;
            }).when(message).getOrderId();

            assertThatThrownBy(() -> inboxConsumeService.consume(message, ORDER_QUEUE_ID,
                    orderMessageService::processOrder))
                    .isSameAs(processingFailure);

            assertThat(queueIdsForMessage()).isEmpty();
            assertThat(inboxConsumeService.consume(orderMessage(), ORDER_QUEUE_ID,
                    orderMessageService::processOrder)).isTrue();
            assertThat(queueIdsForMessage()).containsExactly(ORDER_QUEUE_ID);
        }

        @Test
        void sameMessageIdIsProcessedIndependentlyByDifferentQueues() throws Exception {
            OrderMessage firstDelivery = spy(orderMessage());
            OrderMessage secondDelivery = spy(orderMessage());

            assertThat(inboxConsumeService.consume(firstDelivery, ORDER_QUEUE_ID,
                    orderMessageService::processOrder)).isTrue();
            assertThat(inboxConsumeService.consume(secondDelivery, OTHER_QUEUE_ID,
                    orderMessageService::processOrder)).isTrue();

            verify(firstDelivery).getOrderId();
            verify(secondDelivery).getOrderId();
            assertThat(queueIdsForMessage()).containsExactly(ORDER_QUEUE_ID, OTHER_QUEUE_ID);
        }

        @Test
        void mysqlLockWaitTimeoutPropagatesAndConsumerRequeues() throws Exception {
            OrderMessage message = spy(orderMessage());
            doReturn("locked order delivery").when(message).toString();
            Channel channel = mock(Channel.class);

            try (var lockingConnection = dataSource.getConnection()) {
                lockingConnection.setAutoCommit(false);
                try (var insert = lockingConnection.prepareStatement(
                        "INSERT INTO mq_inbox (queue_id, message_id) VALUES (?, ?)")) {
                    insert.setLong(1, ORDER_QUEUE_ID);
                    insert.setString(2, MESSAGE_ID);
                    assertThat(insert.executeUpdate()).isEqualTo(1);

                    assertThatThrownBy(() -> inboxConsumeService.consume(message, ORDER_QUEUE_ID,
                            orderMessageService::processOrder))
                            .isInstanceOf(CannotAcquireLockException.class)
                            .rootCause().isInstanceOfSatisfying(SQLException.class,
                                    failure -> assertThat(failure.getErrorCode()).isEqualTo(1205));
                    consumer.handle(message, channel, rawDelivery());

                    verify(message, never()).getOrderId();
                    verify(channel).basicReject(DELIVERY_TAG, true);
                    verifyNoMoreInteractions(channel);
                    assertThat(queueIdsForMessage()).isEmpty();
                } finally {
                    lockingConnection.rollback();
                }
            }

            assertThat(queueIdsForMessage()).isEmpty();
            assertThat(inboxConsumeService.consume(orderMessage(), ORDER_QUEUE_ID,
                    orderMessageService::processOrder)).isTrue();
            assertThat(queueIdsForMessage()).containsExactly(ORDER_QUEUE_ID);
        }

        @Test
        void lockExceptionAfterInsertRollsBackBeforeConsumerRequeues() throws Exception {
            OrderMessage message = spy(orderMessage());
            doReturn("order delivery with processing timeout").when(message).toString();
            doAnswer(invocation -> {
                assertInboxInsertIsInActiveTransaction();
                throw new CannotAcquireLockException("order processing lock wait timed out");
            }).when(message).getOrderId();
            Channel channel = mock(Channel.class);
            doAnswer(invocation -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                assertThat(queueIdsForMessage()).isEmpty();
                return null;
            }).when(channel).basicReject(DELIVERY_TAG, true);

            consumer.handle(message, channel, rawDelivery());

            verify(channel).basicReject(DELIVERY_TAG, true);
            verifyNoMoreInteractions(channel);
        }
    }

    private void assertInboxInsertIsInActiveTransaction() {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
        assertThat(queueIdsForMessage()).containsExactly(ORDER_QUEUE_ID);
    }

    private List<Long> queueIdsForMessage() {
        return jdbcTemplate.queryForList(
                "SELECT queue_id FROM mq_inbox WHERE message_id = ? ORDER BY queue_id", Long.class, MESSAGE_ID);
    }

    private static OrderMessage orderMessage() {
        return new OrderMessage(MESSAGE_ID, ORDER_ID, LocalDateTime.of(2026, 12, 5, 10, 0));
    }

    private static Message rawDelivery() {
        var properties = new MessageProperties();
        properties.setConsumerQueue(ORDER_QUEUE);
        properties.setDeliveryTag(DELIVERY_TAG);
        return new Message(new byte[0], properties);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @Import({MybatisPlusConfig.class, OrderMessageService.class, InboxConsumeService.class,
            MessageConsumerHandler.class, OrderCreatedConsumer.class, QueueService.class})
    @MapperScan(basePackageClasses = {InboxMapper.class, MqQueueMapper.class}, annotationClass = Mapper.class)
    static class TestConfig {

        @Bean
        TestDatabase testDatabase() {
            int port = Integer.parseInt(System.getProperty("takeout.test.mysql.port"));
            String user = System.getProperty("takeout.test.mysql.user", "root");
            String password = System.getProperty("takeout.test.mysql.password", "root");
            String serverUrl = "jdbc:mysql://127.0.0.1:" + port + "/";
            String options = "?sslMode=DISABLED&allowPublicKeyRetrieval=true";
            String schema = "takeout_inbox_test_" + UUID.randomUUID().toString().replace("-", "");
            JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(serverUrl + options, user, password));
            admin.execute("CREATE DATABASE " + schema);

            DataSource dataSource = new DriverManagerDataSource(
                    serverUrl + schema + options + "&sessionVariables=innodb_lock_wait_timeout=1", user, password);
            TestDatabase database = new TestDatabase(admin, schema, dataSource);
            try {
                new ResourceDatabasePopulator(
                        new ClassPathResource("db/migration/V20261205__create_mq_inbox.sql"),
                        new ClassPathResource("db/migration/V20261205_1__create_mq_queue.sql")).execute(dataSource);
                return database;
            } catch (RuntimeException failure) {
                try {
                    database.close();
                } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
                throw failure;
            }
        }

        @Bean
        DataSource dataSource(TestDatabase database) {
            return database.dataSource();
        }

        @Bean
        JdbcTemplate jdbcTemplate(DataSource dataSource) {
            return new JdbcTemplate(dataSource);
        }

        @Bean
        DataSourceTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }
    }

    private record TestDatabase(JdbcTemplate admin, String schema, DataSource dataSource) implements AutoCloseable {
        @Override
        public void close() {
            admin.execute("DROP DATABASE " + schema);
        }
    }
}
