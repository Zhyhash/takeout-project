package org.example.takeout.infrastructure.messaging.deadletter;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.example.takeout.infrastructure.messaging.consumer.failure.FailureReason;

import java.util.List;
import java.util.Set;

@Mapper
public interface DeadLetterRecordMapper extends BaseMapper<DeadLetterRecord> {

    /**
     * 按「原始队列 + 原始消息 ID」精确查找死信记录。
     * 对应唯一键 uk_mq_dead_letter_source_message(source_queue, message_id)，
     * 供 saveIfAbsent 在插入遇到唯一键冲突后回查已有记录。
     *
     * @param sourceQueue 原始队列
     * @param messageId   原始消息 ID
     * @return 已有记录，不存在时返回 null
     */
    @Select("""
            SELECT *
            FROM mq_dead_letter
            WHERE source_queue = #{sourceQueue}
              AND message_id = #{messageId}
            """)
    DeadLetterRecord selectBySourceQueueAndMessageId(@Param("sourceQueue") String sourceQueue,
                                                    @Param("messageId") String messageId);

    @Select("""
            <script>
            SELECT d.id, d.message_id, d.source_queue, d.payload, d.retry_count
            FROM mq_dead_letter d
            LEFT JOIN mq_message_failure f
              ON f.source_queue = d.source_queue AND f.message_id = d.message_id
            WHERE d.status = 'PENDING'
              AND d.retry_count &lt; 3
              AND (f.exception_type IS NULL OR f.exception_type != #{nonRetryableType})
              AND COALESCE(f.failure_reason, 'UNKNOWN') IN
              <foreach collection="reasons" item="reason" open="(" separator="," close=")">
                  #{reason}
              </foreach>
              AND COALESCE(d.next_retry_time, TIMESTAMPADD(SECOND, #{initialSeconds}, d.create_time))
                  &lt;= CURRENT_TIMESTAMP(6)
            ORDER BY COALESCE(d.next_retry_time, TIMESTAMPADD(SECOND, #{initialSeconds}, d.create_time)), d.id
            LIMIT #{limit}
            </script>
            """)
    List<DeadLetterRecord> selectDueReplays(@Param("reasons") Set<FailureReason> reasons,
                                            @Param("initialSeconds") int initialSeconds,
                                            @Param("nonRetryableType") String nonRetryableType,
                                            @Param("limit") int limit);

    @Update("""
            UPDATE mq_dead_letter
            SET status = 'REPLAYING', retry_count = retry_count + 1, next_retry_time = NULL
            WHERE id = #{id} AND status = 'PENDING' AND retry_count = #{retryCount}
              AND (next_retry_time IS NULL OR next_retry_time <= CURRENT_TIMESTAMP(6))
            """)
    int claimReplay(@Param("id") long id, @Param("retryCount") int retryCount);

    @Update("""
            UPDATE mq_dead_letter
            SET status = 'PENDING', next_retry_time = TIMESTAMPADD(SECOND, #{delaySeconds}, CURRENT_TIMESTAMP(6))
            WHERE id = #{id} AND status = 'REPLAYING' AND retry_count = #{attempt}
            """)
    int rescheduleReplay(@Param("id") long id, @Param("attempt") int attempt,
                         @Param("delaySeconds") Integer delaySeconds);

    @Update("""
            UPDATE mq_dead_letter
            SET status = 'REVIEW', next_retry_time = NULL
            WHERE id = #{id} AND status = 'REPLAYING' AND retry_count = #{attempt}
            """)
    int updateStatusToReview(@Param("id") long id, @Param("attempt") int attempt);

    // Inbox 与业务在同一事务提交，记录存在即表示该队列已消费成功。
    @Select("""
            SELECT d.id, d.source_queue, d.message_id
            FROM mq_dead_letter d
            JOIN mq_queue q ON q.queue_name = d.source_queue
            JOIN mq_inbox i ON i.queue_id = q.id AND i.message_id = d.message_id
            WHERE d.status = 'REPLAYING' AND d.id > #{afterId}
            ORDER BY d.id
            LIMIT #{limit}
            """)
    List<DeadLetterRecord> selectConsumedReplays(@Param("afterId") long afterId,
                                                 @Param("limit") int limit);

    @Update("""
            UPDATE mq_dead_letter
            SET status = 'REPLAYED'
            WHERE source_queue = #{sourceQueue}
              AND message_id = #{messageId}
              AND status = 'REPLAYING'
            """)
    int updateStatusToFinish(@Param("sourceQueue") String sourceQueue,
                             @Param("messageId") String messageId);
}
