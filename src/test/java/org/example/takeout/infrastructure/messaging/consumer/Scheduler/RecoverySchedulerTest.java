package org.example.takeout.infrastructure.messaging.consumer.Scheduler;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.apache.ibatis.annotations.Mapper;
import org.example.takeout.Config.MybatisPlusConfig;
import org.example.takeout.infrastructure.messaging.consumer.failure.MessageFailureMapper;
import org.example.takeout.infrastructure.messaging.deadletter.*;
import org.example.takeout.infrastructure.messaging.exception.NonRetryableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.annotation.MapperScan;
import org.slf4j.LoggerFactory;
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
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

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
                    retry_count INT DEFAULT 0, next_retry_time TIMESTAMP, publish_attempt_count INT NOT NULL DEFAULT 0,
                    UNIQUE(source_queue, message_id))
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
        service.replay(stale);
        scheduler.replayPendingDeadLetters();
        verifyNoMoreInteractions(rabbit);

        jdbc.update("UPDATE mq_dead_letter SET next_retry_time = CURRENT_TIMESTAMP");
        scheduler.replayPendingDeadLetters();
        service.saveIfAbsent(collector.collect(message));
        assertThat(record("a").getStatus()).isEqualTo("REPLAYING");
        assertThat(record("a").getRetryCount()).isEqualTo(1);
        assertThat(record("a").getNextRetryTime()).isNull();
    }

    @Test
    void onlyConfirmedAndRoutedPublishesClearTheRetryTime() {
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
        scheduler.retryUnconfirmedReplays();

        for (String id : List.of("nack", "returned", "failed")) {
            assertThat(record(id).getStatus()).isEqualTo("REPLAYING");
            assertThat(record(id).getRetryCount()).isZero();
            assertThat(record(id).getPublishAttemptCount()).isOne();
            assertThat(secondsUntilRetry(id)).isBetween(57, 60);
        }
        assertThat(record("ok").getStatus()).isEqualTo("REPLAYING");
        assertThat(record("ok").getNextRetryTime()).isNull();
        assertThat(record("ok").getPublishAttemptCount()).isZero();
        verify(rabbit, times(4)).send(eq(""), eq(QUEUE), any(Message.class), any(CorrelationData.class));
    }

    @Test
    void concurrentWorkersOnlyRepublishOnceAfterConfirmIsLost() throws Exception {
        pending("lost-confirm", "UNKNOWN", 80);
        doAnswer(call -> {
            CorrelationData data = call.getArgument(3);
            data.getFuture().completeExceptionally(new TimeoutException("confirm lost"));
            return null;
        }).doAnswer(call -> {
            CorrelationData data = call.getArgument(3);
            data.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbit).send(eq(""), eq(QUEUE), any(Message.class), any(CorrelationData.class));

        scheduler.replayPendingDeadLetters();
        assertThat(secondsUntilRetry("lost-confirm")).isBetween(57, 60);
        jdbc.update("UPDATE mq_dead_letter SET next_retry_time = CURRENT_TIMESTAMP");

        var workers = Executors.newFixedThreadPool(2);
        var barrier = new CyclicBarrier(2);
        try {
            java.util.concurrent.Callable<Void> retry = () -> {
                DeadLetterRecord due = mapper.selectDueUnconfirmedReplays(1).get(0);
                barrier.await(5, TimeUnit.SECONDS);
                service.replay(due);
                return null;
            };
            var first = workers.submit(retry);
            var second = workers.submit(retry);
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
        }

        verify(rabbit, times(2)).send(eq(""), eq(QUEUE), any(Message.class), any(CorrelationData.class));
        assertThat(record("lost-confirm").getNextRetryTime()).isNull();
        assertThat(record("lost-confirm").getRetryCount()).isZero();
        assertThat(record("lost-confirm").getPublishAttemptCount()).isZero();
    }

    @Test
    void lostConfirmSkipsAlreadyConsumedMessagesEvenBeforeCleanup() {
        pending("consumed", "UNKNOWN", 80);
        pending("other-queue", "UNKNOWN", 80);
        pending("pending", "UNKNOWN", 80);
        jdbc.update("""
                UPDATE mq_dead_letter SET status='REPLAYING', next_retry_time=CURRENT_TIMESTAMP, publish_attempt_count=1
                WHERE message_id != 'pending'
                """);
        jdbc.update("INSERT INTO mq_inbox VALUES (1,'consumed'), (2,'other-queue')");

        scheduler.retryUnconfirmedReplays();
        scheduler.clearConsumedReplays();

        var captor = org.mockito.ArgumentCaptor.forClass(Message.class);
        verify(rabbit).send(eq(""), eq(QUEUE), captor.capture(), any(CorrelationData.class));
        assertThat(captor.getValue().getMessageProperties().getMessageId()).isEqualTo("other-queue");
        assertThat(record("consumed").getStatus()).isEqualTo("REPLAYED");
        assertThat(record("consumed").getNextRetryTime()).isNull();
        assertThat(record("consumed").getPublishAttemptCount()).isZero();
        assertThat(record("pending").getStatus()).isEqualTo("PENDING");
    }

    @Test
    void cleanupRequiresBothInboxKeysAndRollsBackOnlyTheFailedDelete() {
        for (String id : List.of("blocked", "ok", "wrong-queue", "pending")) {
            pending(id, "UNKNOWN", 80);
        }
        jdbc.update("UPDATE mq_dead_letter SET status='REPLAYING' WHERE message_id!='pending'");
        jdbc.update("INSERT INTO mq_inbox VALUES (1,'blocked'), (1,'ok'), (2,'wrong-queue')");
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
    void cleanupClosesPendingAndReviewRecordsOnceTheMessageIsConsumed() {
        pending("duplicate", "UNKNOWN", 80);
        pending("review-unconsumed", "UNKNOWN", 80);
        jdbc.update("UPDATE mq_dead_letter SET retry_count = 2 WHERE message_id = 'duplicate'");
        jdbc.update("UPDATE mq_dead_letter SET status = 'REVIEW', retry_count = 3 WHERE message_id = 'review-unconsumed'");
        doAnswer(call -> {
            CorrelationData data = call.getArgument(3);
            data.getFuture().completeExceptionally(new TimeoutException("confirm lost"));
            return null;
        }).doAnswer(call -> {
            CorrelationData data = call.getArgument(3);
            data.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbit).send(eq(""), eq(QUEUE), any(Message.class), any(CorrelationData.class));

        // 第 3 轮首发确认丢失，到期补发后原队列里留有两份副本。
        scheduler.replayPendingDeadLetters();
        jdbc.update("UPDATE mq_dead_letter SET next_retry_time = CURRENT_TIMESTAMP");
        scheduler.retryUnconfirmedReplays();
        verify(rabbit, times(2)).send(eq(""), eq(QUEUE), any(Message.class), any(CorrelationData.class));

        // 首发副本第 3 次消费失败回到 DLQ 并转为 REVIEW，补发副本随后才消费成功。
        DeadLetterRecord redelivered = new DeadLetterRecord();
        redelivered.setSourceQueue(QUEUE);
        redelivered.setMessageId("duplicate");
        redelivered.setPayload(BODY);
        redelivered.setRetryCount(3);
        service.saveIfAbsent(redelivered);
        assertThat(record("duplicate").getStatus()).isEqualTo("REVIEW");
        pending("consumed-before-replay", "UNKNOWN", 80);
        jdbc.update("INSERT INTO mq_inbox VALUES (1,'duplicate'), (1,'consumed-before-replay')");

        scheduler.clearConsumedReplays();

        assertThat(record("duplicate").getStatus()).isEqualTo("REPLAYED");
        assertThat(record("duplicate").getRetryCount()).isEqualTo(3);
        assertThat(record("consumed-before-replay").getStatus()).isEqualTo("REPLAYED");
        assertThat(record("review-unconsumed").getStatus()).isEqualTo("REVIEW");
        assertThat(jdbc.queryForList("SELECT message_id FROM mq_message_failure", String.class))
                .containsExactly("review-unconsumed");
    }

    @Test
    void exponentialDelaysStopAtTheConfiguredCaps() {
        assertThat(List.of(0, 1, 2, 3, 4, 100)).extracting(ReplayPolicy.FAST::delaySeconds)
                .containsExactly(10, 20, 40, 60, 60, 60);
        assertThat(List.of(0, 1, 2, 3, 4, 100)).extracting(ReplayPolicy.SLOW::delaySeconds)
                .containsExactly(60, 120, 240, 480, 600, 600);
    }

    @Test
    void publishBackoffAlertsAfterEightSendsAndKeepsRetryingAtTheCap() {
        pending("unconfirmed", "DATABASE_TIMEOUT", 15);
        doThrow(new IllegalStateException("broker unavailable"))
                .when(rabbit).send(eq(""), eq(QUEUE), any(Message.class), any(CorrelationData.class));

        scheduler.replayPendingDeadLetters();
        assertThat(secondsUntilRetry("unconfirmed")).isBetween(57, 60);
        assertThat(record("unconfirmed").getPublishAttemptCount()).isOne();

        int publishCount = 1;
        for (int delay : List.of(120, 240, 480, 600, 600, 600, 600)) {
            jdbc.update("UPDATE mq_dead_letter SET next_retry_time = CURRENT_TIMESTAMP");
            scheduler.retryUnconfirmedReplays();
            publishCount++;
            assertThat(record("unconfirmed").getPublishAttemptCount()).isEqualTo(publishCount);
            assertThat(secondsUntilRetry("unconfirmed")).isBetween(delay - 3, delay);
        }

        // 第 8 次仍未确认：状态和轮次不变，进入告警聚合，到期后按 600 秒间隔继续补发。
        DeadLetterRecord exhausted = record("unconfirmed");
        assertThat(exhausted.getStatus()).isEqualTo("REPLAYING");
        assertThat(exhausted.getRetryCount()).isZero();
        assertThat(exhausted.getPublishAttemptCount()).isEqualTo(8);
        assertThat(mapper.selectPublishFailureAlerts(PublishRetryPolicy.ALERT_PUBLISH_ATTEMPTS)).hasSize(1);
        jdbc.update("UPDATE mq_dead_letter SET next_retry_time = CURRENT_TIMESTAMP");
        assertThat(mapper.selectDueUnconfirmedReplays(1)).extracting(DeadLetterRecord::getMessageId)
                .containsExactly("unconfirmed");
        scheduler.retryUnconfirmedReplays();
        assertThat(record("unconfirmed").getPublishAttemptCount()).isEqualTo(9);
        assertThat(secondsUntilRetry("unconfirmed")).isBetween(597, 600);
        verify(rabbit, times(9)).send(eq(""), eq(QUEUE), any(Message.class), any(CorrelationData.class));

        // Broker 恢复后下一次补发成功，发布次数和补发时间清零，不再出现在告警聚合里。
        doAnswer(call -> {
            CorrelationData data = call.getArgument(3);
            data.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbit).send(eq(""), eq(QUEUE), any(Message.class), any(CorrelationData.class));
        jdbc.update("UPDATE mq_dead_letter SET next_retry_time = CURRENT_TIMESTAMP");
        scheduler.retryUnconfirmedReplays();
        verify(rabbit, times(10)).send(eq(""), eq(QUEUE), any(Message.class), any(CorrelationData.class));
        assertThat(record("unconfirmed").getPublishAttemptCount()).isZero();
        assertThat(record("unconfirmed").getNextRetryTime()).isNull();
        assertThat(mapper.selectPublishFailureAlerts(PublishRetryPolicy.ALERT_PUBLISH_ATTEMPTS)).isEmpty();

        // 此前未确认的副本仍可能因消费失败回到 DLQ，下一轮开始时发布次数重新计数。
        DeadLetterRecord redelivered = new DeadLetterRecord();
        redelivered.setSourceQueue(QUEUE);
        redelivered.setMessageId("unconfirmed");
        redelivered.setPayload(BODY);
        redelivered.setRetryCount(1);
        service.saveIfAbsent(redelivered);
        DeadLetterRecord nextRound = record("unconfirmed");
        assertThat(nextRound.getStatus()).isEqualTo("PENDING");
        assertThat(nextRound.getRetryCount()).isOne();
        assertThat(nextRound.getPublishAttemptCount()).isZero();
        assertThat(secondsUntilRetry("unconfirmed")).isBetween(17, 20);

        // 下一轮重新计数：首次发布计入 1，退避从 60 秒重新开始。
        doThrow(new IllegalStateException("broker unavailable"))
                .when(rabbit).send(eq(""), eq(QUEUE), any(Message.class), any(CorrelationData.class));
        jdbc.update("UPDATE mq_dead_letter SET next_retry_time = CURRENT_TIMESTAMP");
        scheduler.replayPendingDeadLetters();
        assertThat(record("unconfirmed").getPublishAttemptCount()).isOne();
        assertThat(secondsUntilRetry("unconfirmed")).isBetween(57, 60);
        verify(rabbit, times(11)).send(eq(""), eq(QUEUE), any(Message.class), any(CorrelationData.class));
    }

    @Test
    void unconfirmedThirdAttemptCanBeRepublishedWithoutConsumingAnotherAttempt() {
        pending("exhausted", "UNKNOWN", 80);
        jdbc.update("UPDATE mq_dead_letter SET retry_count = 2 WHERE message_id = 'exhausted'");
        doThrow(new IllegalStateException("broker unavailable"))
                .doThrow(new IllegalStateException("still unavailable"))
                .doAnswer(call -> {
                    CorrelationData data = call.getArgument(3);
                    data.getFuture().complete(new CorrelationData.Confirm(true, null));
                    return null;
                }).when(rabbit).send(eq(""), eq(QUEUE), any(Message.class), any(CorrelationData.class));

        scheduler.replayPendingDeadLetters();
        assertThat(record("exhausted").getStatus()).isEqualTo("REPLAYING");
        assertThat(secondsUntilRetry("exhausted")).isBetween(57, 60);

        jdbc.update("UPDATE mq_dead_letter SET next_retry_time = CURRENT_TIMESTAMP");
        DeadLetterRecord stale = mapper.selectDueUnconfirmedReplays(1).get(0);
        scheduler.retryUnconfirmedReplays();
        service.replay(stale);
        assertThat(secondsUntilRetry("exhausted")).isBetween(117, 120);
        assertThat(record("exhausted").getPublishAttemptCount()).isEqualTo(2);
        verify(rabbit, times(2)).send(eq(""), eq(QUEUE), any(Message.class), any(CorrelationData.class));

        jdbc.update("UPDATE mq_dead_letter SET next_retry_time = CURRENT_TIMESTAMP");
        service.replay(stale);
        verify(rabbit, times(2)).send(eq(""), eq(QUEUE), any(Message.class), any(CorrelationData.class));
        scheduler.retryUnconfirmedReplays();
        scheduler.retryUnconfirmedReplays();
        service.replay(stale);

        DeadLetterRecord record = record("exhausted");
        assertThat(record.getStatus()).isEqualTo("REPLAYING");
        assertThat(record.getRetryCount()).isEqualTo(2);
        assertThat(record.getPublishAttemptCount()).isZero();
        assertThat(record.getNextRetryTime()).isNull();
        var captor = org.mockito.ArgumentCaptor.forClass(Message.class);
        verify(rabbit, times(3)).send(eq(""), eq(QUEUE), captor.capture(), any(CorrelationData.class));
        for (Message message : captor.getAllValues()) {
            assertThat(message.getMessageProperties().getMessageId()).isEqualTo("exhausted");
            assertThat(message.getMessageProperties().getHeaders()).containsEntry("replay-attempt", 3);
            assertThat(message.getBody()).isEqualTo(BODY);
        }
    }

    @Test
    void exhaustedReplayIsMarkedForReviewWhenReturnedToDeadLetterQueue() {
        pending("exhausted", "UNKNOWN", 80);
        jdbc.update("""
                UPDATE mq_dead_letter SET status = 'REPLAYING', retry_count = 2, publish_attempt_count = 8,
                    next_retry_time = CURRENT_TIMESTAMP
                WHERE message_id = 'exhausted'
                """);
        DeadLetterRecord redelivered = new DeadLetterRecord();
        redelivered.setMessageId("exhausted");
        redelivered.setSourceQueue(QUEUE);
        redelivered.setPayload(BODY);
        redelivered.setRetryCount(3);

        service.saveIfAbsent(redelivered);
        scheduler.retryUnconfirmedReplays();
        verifyNoInteractions(rabbit);

        DeadLetterRecord record = record("exhausted");
        assertThat(record.getStatus()).isEqualTo("REVIEW");
        assertThat(record.getRetryCount()).isEqualTo(3);
        assertThat(record.getPublishAttemptCount()).isZero();
        assertThat(record.getNextRetryTime()).isNull();
    }

    @Test
    void publishFailuresAreAggregatedPerQueueInAlertLogs() {
        for (String id : List.of("eight", "nine", "below-threshold", "consumed", "review", "other-queue")) {
            pending(id, "UNKNOWN", 80);
        }
        jdbc.update("""
                UPDATE mq_dead_letter SET status = 'REPLAYING',
                    next_retry_time = TIMESTAMPADD(SECOND, 600, CURRENT_TIMESTAMP)
                """);
        jdbc.update("UPDATE mq_dead_letter SET publish_attempt_count = 8 WHERE message_id IN ('eight', 'consumed', 'review', 'other-queue')");
        jdbc.update("UPDATE mq_dead_letter SET publish_attempt_count = 9 WHERE message_id = 'nine'");
        jdbc.update("UPDATE mq_dead_letter SET publish_attempt_count = 12, next_retry_time = NULL WHERE message_id = 'confirmed'");
        jdbc.update("UPDATE mq_dead_letter SET status = 'REVIEW' WHERE message_id = 'review'");
        // consumed 的副本已消费成功但尚未清理，不告警；other-queue 只在别的队列有 Inbox，仍然告警。
        jdbc.update("INSERT INTO mq_inbox VALUES (1,'consumed'), (1,'other-queue')");
        jdbc.update("UPDATE mq_dead_letter SET source_queue = 'other' WHERE message_id = 'other-queue'");
        Logger logger = (Logger) LoggerFactory.getLogger(RecoveryScheduler.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);

        scheduler.alertPublishFailures();

        List<String> messages = logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        assertThat(messages).hasSize(2);
        assertThat(messages.get(0)).contains("queue=order.created.queue", "failureCount=2", "maxAttempts=9");
        assertThat(messages.get(1)).contains("queue=other", "failureCount=1", "maxAttempts=8");
        assertThat(logs.list).extracting(ILoggingEvent::getLevel).containsOnly(Level.ERROR);
        logger.detachAppender(logs);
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
