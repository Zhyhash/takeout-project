package org.example.takeout.Order.messaging.consumer;

import com.rabbitmq.client.Channel;
import org.apache.ibatis.annotations.Mapper;
import org.example.takeout.Config.MybatisPlusConfig;
import org.example.takeout.Merchant.Service.MerchantSseService;
import org.example.takeout.Order.messaging.message.OrderPaidMessage;
import org.example.takeout.infrastructure.messaging.consumer.MessageConsumerHandler;
import org.example.takeout.infrastructure.messaging.consumer.failure.FailureRecorder;
import org.example.takeout.infrastructure.messaging.consumer.failure.MessageFailureClassifier;
import org.example.takeout.infrastructure.messaging.consumer.failure.MessageFailureMapper;
import org.example.takeout.infrastructure.messaging.inbox.InboxAlreadyConsumedException;
import org.example.takeout.infrastructure.messaging.inbox.InboxConsumeService;
import org.example.takeout.infrastructure.messaging.inbox.InboxMapper;
import org.example.takeout.infrastructure.messaging.queue.MqQueueMapper;
import org.example.takeout.infrastructure.messaging.queue.QueueService;
import org.flywaydb.core.Flyway;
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
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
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
import static org.mockito.Mockito.*;

/** Creates and drops a private schema on the local MySQL server selected by the test port. */
@SpringJUnitConfig(OrderMessageServiceMysqlTest.TestConfig.class)
@EnabledIfSystemProperty(named = "takeout.test.mysql.port", matches = "[0-9]{1,5}")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OrderMessageServiceMysqlTest {

    private static final String MESSAGE_ID = "order-paid-42";
    private static final long USER_ID = 101L;
    private static final long MERCHANT_ID = 201L;
    private static final long ORDER_ID = 42L;
    private static final long DELIVERY_TAG = 804L;
    private static final String ORDER_QUEUE = "order.paid.queue";
    private static final String OTHER_QUEUE = "other.order.queue";

    @Autowired
    private OrderMessageService orderMessageService;

    @Autowired
    private InboxConsumeService inboxConsumeService;

    @Autowired
    private OrderPaidConsumer consumer;

    @Autowired
    private FailureRecorder failureRecorder;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private MerchantSseService merchantSseService;

    @Autowired
    private DataSource dataSource;

    private long orderQueueId;
    private long otherQueueId;

    @BeforeEach
    void resetInbox() {
        jdbcTemplate.update("DELETE FROM mq_inbox");
        jdbcTemplate.update("DELETE FROM mq_message_failure");
        reset(merchantSseService);
        orderQueueId = jdbcTemplate.queryForObject("SELECT id FROM mq_queue WHERE queue_name = ?", Long.class, ORDER_QUEUE);
        otherQueueId = jdbcTemplate.queryForObject("SELECT id FROM mq_queue WHERE queue_name = ?", Long.class, OTHER_QUEUE);
    }

    @Test
    void latestFailureReplacesOnlyTheSameQueueAndMessage() {
        failureRecorder.record(MESSAGE_ID, ORDER_QUEUE, new IllegalStateException("first"));
        failureRecorder.record(MESSAGE_ID, OTHER_QUEUE, new IllegalStateException("other"));
        LocalDateTime firstFailure = jdbcTemplate.queryForObject(
                "SELECT failed_at FROM mq_message_failure WHERE source_queue = ?", LocalDateTime.class, ORDER_QUEUE);

        failureRecorder.record(MESSAGE_ID, ORDER_QUEUE, new CannotAcquireLockException("retry"));

        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM mq_message_failure", Integer.class)).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT failure_detail FROM mq_message_failure WHERE source_queue = ?", String.class, OTHER_QUEUE))
                .isEqualTo("other");
        var saved = jdbcTemplate.queryForMap(
                "SELECT * FROM mq_message_failure WHERE source_queue = ? AND message_id = ?", ORDER_QUEUE, MESSAGE_ID);
        assertThat(saved).containsEntry("exception_type", CannotAcquireLockException.class.getName())
                .containsEntry("failure_reason", "DATABASE_TIMEOUT")
                .containsEntry("failure_detail", "retry");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT failed_at FROM mq_message_failure WHERE source_queue = ?", LocalDateTime.class, ORDER_QUEUE))
                .isAfter(firstFailure);
    }

    @Test
    void mapperWritesToInboxTableCreatedByProductionMigration() throws Exception {
        assertThat(inboxConsumeService.consume(orderMessage(), orderQueueId,
                orderMessageService::notifyMerchantNewOrder)).isTrue();

        assertThat(queueIdsForMessage()).containsExactly(orderQueueId);
        verify(merchantSseService).notifyNewOrder(MERCHANT_ID);
    }

    @Nested
    class TransactionBehavior {

        @Test
        void processesOrderAfterInboxInsertAndCommitsBeforeAcknowledgement() throws Exception {
            OrderPaidMessage message = spy(orderMessage());
            doReturn("new order delivery").when(message).toString();
            doAnswer(invocation -> {
                assertInboxInsertIsInActiveTransaction();
                return invocation.callRealMethod();
            }).when(message).getMerchantId();
            Channel channel = mock(Channel.class);
            doAnswer(invocation -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                assertThat(queueIdsForMessage()).containsExactly(orderQueueId);
                return null;
            }).when(channel).basicAck(DELIVERY_TAG, false);

            consumer.handle(message, channel, rawDelivery());

            verify(message).getMerchantId();
            verify(channel).basicAck(DELIVERY_TAG, false);
            verifyNoMoreInteractions(channel);
            assertThat(queueIdsForMessage()).containsExactly(orderQueueId);
        }

        @Test
        void duplicateCompositeKeySkipsProcessingAndConsumerAcknowledges() throws Exception {
            jdbcTemplate.update("INSERT INTO mq_inbox (queue_id, message_id) VALUES (?, ?)",
                    orderQueueId, MESSAGE_ID);
            OrderPaidMessage message = spy(orderMessage());
            doReturn("duplicate order delivery").when(message).toString();
            Channel channel = mock(Channel.class);

            assertThatThrownBy(() -> inboxConsumeService.consume(message, orderQueueId,
                    orderMessageService::notifyMerchantNewOrder))
                    .isInstanceOf(InboxAlreadyConsumedException.class)
                    .hasCauseInstanceOf(DuplicateKeyException.class);
            consumer.handle(message, channel, rawDelivery());

            verify(message, never()).getMerchantId();
            verify(channel).basicAck(DELIVERY_TAG, false);
            verifyNoMoreInteractions(channel);
            assertThat(queueIdsForMessage()).containsExactly(orderQueueId);
        }

        @Test
        void processorDuplicateKeyExceptionIsNotConvertedToInboxAlreadyConsumed() {
            DuplicateKeyException businessFailure = new DuplicateKeyException("business unique key conflict");
            OrderPaidMessage message = spy(orderMessage());
            doAnswer(invocation -> {
                assertInboxInsertIsInActiveTransaction();
                throw businessFailure;
            }).when(message).getMerchantId();

            assertThatThrownBy(() -> inboxConsumeService.consume(message, orderQueueId,
                    orderMessageService::notifyMerchantNewOrder))
                    .isSameAs(businessFailure);

            assertThat(queueIdsForMessage()).isEmpty();
        }

        @Test
        void processingFailureRollsBackInboxAndLeavesKeyAvailableForRetry() throws Exception {
            IllegalStateException processingFailure = new IllegalStateException("order processing failed");
            OrderPaidMessage message = spy(orderMessage());
            doAnswer(invocation -> {
                assertInboxInsertIsInActiveTransaction();
                throw processingFailure;
            }).when(message).getMerchantId();

            assertThatThrownBy(() -> inboxConsumeService.consume(message, orderQueueId,
                    orderMessageService::notifyMerchantNewOrder))
                    .isSameAs(processingFailure);

            assertThat(queueIdsForMessage()).isEmpty();
            assertThat(inboxConsumeService.consume(orderMessage(), orderQueueId,
                    orderMessageService::notifyMerchantNewOrder)).isTrue();
            assertThat(queueIdsForMessage()).containsExactly(orderQueueId);
        }

        @Test
        void sameMessageIdIsProcessedIndependentlyByDifferentQueues() throws Exception {
            OrderPaidMessage firstDelivery = spy(orderMessage());
            OrderPaidMessage secondDelivery = spy(orderMessage());

            assertThat(inboxConsumeService.consume(firstDelivery, orderQueueId,
                    orderMessageService::notifyMerchantNewOrder)).isTrue();
            assertThat(inboxConsumeService.consume(secondDelivery, otherQueueId,
                    orderMessageService::notifyMerchantNewOrder)).isTrue();

            verify(firstDelivery).getMerchantId();
            verify(secondDelivery).getMerchantId();
            assertThat(queueIdsForMessage()).containsExactly(orderQueueId, otherQueueId);
        }

        @Test
        void mysqlLockWaitTimeoutPropagatesAndConsumerRequeues() throws Exception {
            OrderPaidMessage message = spy(orderMessage());
            doReturn("locked order delivery").when(message).toString();
            Channel channel = mock(Channel.class);

            try (var lockingConnection = dataSource.getConnection()) {
                lockingConnection.setAutoCommit(false);
                try (var insert = lockingConnection.prepareStatement(
                        "INSERT INTO mq_inbox (queue_id, message_id) VALUES (?, ?)")) {
                    insert.setLong(1, orderQueueId);
                    insert.setString(2, MESSAGE_ID);
                    assertThat(insert.executeUpdate()).isEqualTo(1);

                    assertThatThrownBy(() -> inboxConsumeService.consume(message, orderQueueId,
                            orderMessageService::notifyMerchantNewOrder))
                            .isInstanceOf(CannotAcquireLockException.class)
                            .rootCause().isInstanceOfSatisfying(SQLException.class,
                                    failure -> assertThat(failure.getErrorCode()).isEqualTo(1205));
                    consumer.handle(message, channel, rawDelivery());

                    verify(message, never()).getMerchantId();
                    verify(channel).basicReject(DELIVERY_TAG, true);
                    verifyNoMoreInteractions(channel);
                    assertThat(queueIdsForMessage()).isEmpty();
                } finally {
                    lockingConnection.rollback();
                }
            }

            assertThat(queueIdsForMessage()).isEmpty();
            assertThat(inboxConsumeService.consume(orderMessage(), orderQueueId,
                    orderMessageService::notifyMerchantNewOrder)).isTrue();
            assertThat(queueIdsForMessage()).containsExactly(orderQueueId);
        }

        @Test
        void lockExceptionAfterInsertRollsBackBeforeConsumerRequeues() throws Exception {
            OrderPaidMessage message = spy(orderMessage());
            doReturn("order delivery with processing timeout").when(message).toString();
            doAnswer(invocation -> {
                assertInboxInsertIsInActiveTransaction();
                throw new CannotAcquireLockException("order processing lock wait timed out");
            }).when(message).getMerchantId();
            Channel channel = mock(Channel.class);
            doAnswer(invocation -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                assertThat(queueIdsForMessage()).isEmpty();
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT failure_detail FROM mq_message_failure
                        WHERE message_id = ? AND source_queue = ? AND failure_reason = 'DATABASE_TIMEOUT'
                        """, String.class, MESSAGE_ID, ORDER_QUEUE)).isEqualTo("order processing lock wait timed out");
                return null;
            }).when(channel).basicReject(DELIVERY_TAG, true);

            consumer.handle(message, channel, rawDelivery());

            verify(channel).basicReject(DELIVERY_TAG, true);
            verifyNoMoreInteractions(channel);
        }
    }

    private void assertInboxInsertIsInActiveTransaction() {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
        assertThat(queueIdsForMessage()).containsExactly(orderQueueId);
    }

    private List<Long> queueIdsForMessage() {
        return jdbcTemplate.queryForList(
                "SELECT queue_id FROM mq_inbox WHERE message_id = ? ORDER BY queue_id", Long.class, MESSAGE_ID);
    }

    private static OrderPaidMessage orderMessage() {
        return new OrderPaidMessage(MESSAGE_ID, ORDER_ID, USER_ID, MERCHANT_ID,
                LocalDateTime.of(2026, 12, 5, 10, 0));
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
            MessageConsumerHandler.class, OrderPaidConsumer.class, QueueService.class,
            FailureRecorder.class, MessageFailureClassifier.class})
    @MapperScan(basePackageClasses = {InboxMapper.class, MqQueueMapper.class, MessageFailureMapper.class},
            annotationClass = Mapper.class)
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
                Flyway.configure()
                        .dataSource(dataSource)
                        .load()
                        .migrate();
                new JdbcTemplate(dataSource).update(
                        "INSERT INTO mq_queue (queue_name) VALUES (?)", OTHER_QUEUE);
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
        MerchantSseService merchantSseService() {
            return mock(MerchantSseService.class);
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
