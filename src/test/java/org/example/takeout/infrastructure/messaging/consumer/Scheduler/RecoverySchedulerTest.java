package org.example.takeout.infrastructure.messaging.consumer.Scheduler;

import org.apache.ibatis.annotations.Mapper;
import org.example.takeout.Config.MybatisPlusConfig;
import org.example.takeout.infrastructure.messaging.consumer.failure.MessageFailureMapper;
import org.example.takeout.infrastructure.messaging.deadletter.*;
import org.example.takeout.infrastructure.messaging.exception.NonRetryableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@SpringJUnitConfig(RecoverySchedulerTest.Config.class)
class RecoverySchedulerTest {
    private static final String QUEUE = "order.created.queue";
    private static final byte[] BODY = {1, 2, 3};

    @Autowired RecoveryScheduler scheduler;
    @Autowired DeadLetterRecordService service;
    @Autowired DeadLetterRecordMapper mapper;
    @Autowired RabbitTemplate rabbit;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void prepareTables() {
        reset(rabbit);
        jdbc.execute("DROP ALL OBJECTS");
        jdbc.execute("""
                CREATE TABLE mq_dead_letter (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY, message_id VARCHAR(64), source_queue VARCHAR(128),
                    `exchange` VARCHAR(128), routing_key VARCHAR(128), broker_metadata VARCHAR(4096),
                    payload BLOB, status VARCHAR(16) DEFAULT 'PENDING', create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    retry_count INT DEFAULT 0, next_retry_time TIMESTAMP, UNIQUE(source_queue, message_id))
                """);
        jdbc.execute("""
                CREATE TABLE mq_message_failure (
                    message_id VARCHAR(64), source_queue VARCHAR(128), failure_reason VARCHAR(64),
                    exception_type VARCHAR(512) DEFAULT 'Exception', PRIMARY KEY (source_queue, message_id))
                """);
        jdbc.execute("CREATE TABLE mq_queue (id BIGINT PRIMARY KEY, queue_name VARCHAR(128))");
        jdbc.execute("CREATE TABLE mq_inbox (queue_id BIGINT, message_id VARCHAR(64))");
        jdbc.update("INSERT INTO mq_queue VALUES (1, ?), (2, 'other')", QUEUE);
        doAnswer(call -> {
            CorrelationData data = call.getArgument(3);
            data.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbit).send(eq(""), eq(QUEUE), any(Message.class), any(CorrelationData.class));
    }

    @Test
    void onlyDueWhitelistedFailuresAreReplayedIncludingMissingFailureAsSlowUnknown() {
        pending("fast", "DATABASE_TIMEOUT", 15);
        pending("early", "DATABASE_TIMEOUT", 1);
        pending("slow", "REDIS_UNAVAILABLE", 70);
        pending("unknown", null, 70);
        pending("too-soon", null, 15);
        pending("business", "BUSINESS_ERROR", 600);
        pending("constraint", "DATABASE_ERROR", 600);
        pending("new-reason", "UNRECOGNIZED", 600);
        pending("legacy", "UNKNOWN", 600);
        jdbc.update("UPDATE mq_message_failure SET exception_type=? WHERE message_id='legacy'",
                NonRetryableException.class.getName());
        jdbc.update("INSERT INTO mq_message_failure (message_id,source_queue,failure_reason) VALUES ('unknown','other','INVALID_STATE')");

        scheduler.replayPendingDeadLetters();
        scheduler.replayPendingDeadLetters();

        assertThat(jdbc.queryForList("SELECT message_id FROM mq_dead_letter WHERE status='REPLAYING' ORDER BY id",
                String.class)).containsExactly("fast", "slow", "unknown");
        verify(rabbit, times(3)).send(eq(""), eq(QUEUE), any(Message.class), any(CorrelationData.class));
    }

    @Test
    void replayPreservesBodyAndIdAndOnlyCurrentFailedAttemptReturnsToPending() {
        pending("a", "DATABASE_TIMEOUT", 15);
        DeadLetterRecord stale = record("a");
        scheduler.replayPendingDeadLetters();

        var captor = org.mockito.ArgumentCaptor.forClass(Message.class);
        verify(rabbit).send(eq(""), eq(QUEUE), captor.capture(), any(CorrelationData.class));
        Message message = captor.getValue();
        assertThat(message.getBody()).isEqualTo(BODY);
        MessageProperties properties = message.getMessageProperties();
        assertThat(properties.getMessageId()).isEqualTo("a");
        assertThat(properties.getContentType()).isEqualTo(MessageProperties.CONTENT_TYPE_JSON);
        assertThat(properties.getHeaders()).containsEntry("replay-attempt", 1);

        properties.setHeader("x-first-death-queue", QUEUE);
        properties.setHeader("x-first-death-exchange", "");
        properties.setHeader("x-first-death-reason", "rejected");
        properties.setHeader("x-death", List.of(Map.of("queue", QUEUE, "exchange", "",
                "reason", "rejected", "routing-keys", List.of(QUEUE))));
        DeadLetterCollector collector = new DeadLetterCollector(JsonMapper.builder().build());
        service.saveIfAbsent(collector.collect(message));
        assertThat(record("a").getStatus()).isEqualTo("PENDING");
        assertThat(secondsUntilRetry("a")).isBetween(18, 20);
        service.replay(stale, ReplayPolicy.FAST);
        scheduler.replayPendingDeadLetters();
        verifyNoMoreInteractions(rabbit);

        jdbc.update("UPDATE mq_dead_letter SET next_retry_time = CURRENT_TIMESTAMP");
        scheduler.replayPendingDeadLetters();
        service.saveIfAbsent(collector.collect(message));
        assertThat(record("a").getStatus()).isEqualTo("REPLAYING");
        assertThat(record("a").getRetryCount()).isEqualTo(2);
    }

    @Test
    void negativeConfirmAndUnroutableAndSendFailureBackOffWithoutStoppingBatch() {
        pending("nack", "UNKNOWN", 80);
        pending("returned", "UNKNOWN", 80);
        pending("failed", "UNKNOWN", 80);
        pending("ok", "UNKNOWN", 80);
        doAnswer(call -> {
            Message message = call.getArgument(2);
            String id = message.getMessageProperties().getMessageId();
            CorrelationData data = call.getArgument(3);
            if ("failed".equals(id)) {
                throw new IllegalStateException("broker unavailable");
            }
            if ("returned".equals(id)) {
                data.setReturned(new ReturnedMessage(message, 312, "NO_ROUTE", "", QUEUE));
            }
            data.getFuture().complete(new CorrelationData.Confirm(!"nack".equals(id), null));
            return null;
        }).when(rabbit).send(eq(""), eq(QUEUE), any(Message.class), any(CorrelationData.class));

        scheduler.replayPendingDeadLetters();

        for (String id : List.of("nack", "returned", "failed")) {
            assertThat(record(id).getStatus()).isEqualTo("PENDING");
            assertThat(secondsUntilRetry(id)).isBetween(117, 120);
        }
        assertThat(record("ok").getStatus()).isEqualTo("REPLAYING");
    }

    @Test
    void cleanupRequiresBothInboxKeysAndRollsBackOnlyTheFailedDelete() {
        for (String id : List.of("blocked", "ok", "wrong-queue", "pending")) {
            pending(id, "UNKNOWN", 80);
        }
        jdbc.update("UPDATE mq_dead_letter SET status='REPLAYING' WHERE message_id!='pending'");
        jdbc.update("INSERT INTO mq_inbox VALUES (1,'blocked'), (1,'ok'), (2,'wrong-queue'), (1,'pending')");
        jdbc.execute("""
                CREATE TABLE hold_failure (source_queue VARCHAR(128), message_id VARCHAR(64),
                    FOREIGN KEY(source_queue, message_id) REFERENCES mq_message_failure(source_queue, message_id))
                """);
        jdbc.update("INSERT INTO hold_failure VALUES (?, 'blocked')", QUEUE);

        scheduler.clearConsumedReplays();

        assertThat(record("blocked").getStatus()).isEqualTo("REPLAYING");
        assertThat(record("wrong-queue").getStatus()).isEqualTo("REPLAYING");
        assertThat(record("pending").getStatus()).isEqualTo("PENDING");
        assertThat(record("ok").getStatus()).isEqualTo("REPLAYED");
        assertThat(jdbc.queryForList("SELECT message_id FROM mq_message_failure", String.class))
                .containsExactlyInAnyOrder("blocked", "wrong-queue", "pending");
        jdbc.update("DELETE FROM hold_failure");
        scheduler.clearConsumedReplays();
        assertThat(record("blocked").getStatus()).isEqualTo("REPLAYED");
    }

    @Test
    void exponentialDelaysStopAtTheConfiguredCaps() {
        assertThat(List.of(0, 1, 2, 3, 4, 100)).extracting(ReplayPolicy.FAST::delaySeconds)
                .containsExactly(10, 20, 40, 60, 60, 60);
        assertThat(List.of(0, 1, 2, 3, 4, 100)).extracting(ReplayPolicy.SLOW::delaySeconds)
                .containsExactly(60, 120, 240, 480, 600, 600);
    }

    @Test
    void exhaustedReplayIsMarkedForReviewOnPublishFailure() {
        pending("exhausted", "UNKNOWN", 80);
        jdbc.update("UPDATE mq_dead_letter SET retry_count = 2 WHERE message_id = 'exhausted'");
        doAnswer(call -> {
            throw new IllegalStateException("broker unavailable");
        }).when(rabbit).send(eq(""), eq(QUEUE), any(Message.class), any(CorrelationData.class));

        scheduler.replayPendingDeadLetters();

        DeadLetterRecord record = record("exhausted");
        assertThat(record.getStatus()).isEqualTo("REVIEW");
        assertThat(record.getRetryCount()).isEqualTo(3);
        assertThat(record.getNextRetryTime()).isNull();
        verify(rabbit).send(eq(""), eq(QUEUE), any(Message.class), any(CorrelationData.class));
    }

    @Test
    void exhaustedReplayIsMarkedForReviewWhenReturnedToDeadLetterQueue() {
        pending("exhausted", "UNKNOWN", 80);
        jdbc.update("UPDATE mq_dead_letter SET status = 'REPLAYING', retry_count = 3 WHERE message_id = 'exhausted'");
        DeadLetterRecord redelivered = new DeadLetterRecord();
        redelivered.setMessageId("exhausted");
        redelivered.setSourceQueue(QUEUE);
        redelivered.setPayload(BODY);
        redelivered.setRetryCount(3);

        service.saveIfAbsent(redelivered);

        DeadLetterRecord record = record("exhausted");
        assertThat(record.getStatus()).isEqualTo("REVIEW");
        assertThat(record.getRetryCount()).isEqualTo(3);
        assertThat(record.getNextRetryTime()).isNull();
    }

    private void pending(String id, String reason, int age) {
        jdbc.update("""
                INSERT INTO mq_dead_letter(message_id,source_queue,payload,create_time)
                VALUES (?,?,?,TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP))
                """, id, QUEUE, BODY, -age);
        if (reason != null) {
            jdbc.update("INSERT INTO mq_message_failure(message_id,source_queue,failure_reason) VALUES (?,?,?)",
                    id, QUEUE, reason);
        }
    }

    private DeadLetterRecord record(String id) {
        return mapper.selectBySourceQueueAndMessageId(QUEUE, id);
    }

    private int secondsUntilRetry(String id) {
        return jdbc.queryForObject("""
                SELECT TIMESTAMPDIFF(SECOND, CURRENT_TIMESTAMP, next_retry_time)
                FROM mq_dead_letter WHERE message_id=?
                """, Integer.class, id);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @Import({MybatisPlusConfig.class, RecoveryScheduler.class, DeadLetterRecordService.class})
    @MapperScan(basePackageClasses = {DeadLetterRecordMapper.class, MessageFailureMapper.class}, annotationClass = Mapper.class)
    static class Config {
        @Bean DataSource dataSource() {
            return new DriverManagerDataSource("jdbc:h2:mem:recovery;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        }
        @Bean DataSourceTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }
        @Bean JdbcTemplate jdbcTemplate(DataSource dataSource) {
            return new JdbcTemplate(dataSource);
        }
        @Bean RabbitTemplate rabbitTemplate() {
            return mock(RabbitTemplate.class);
        }
    }
}
