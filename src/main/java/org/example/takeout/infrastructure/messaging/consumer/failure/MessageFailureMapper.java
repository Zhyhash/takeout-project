package org.example.takeout.infrastructure.messaging.consumer.failure;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface MessageFailureMapper {

    @Insert("""
            INSERT INTO mq_message_failure
                (message_id, source_queue, exception_type, failure_reason, failure_detail, failed_at)
            VALUES
                (#{messageId}, #{sourceQueue}, #{exceptionType}, #{failureReason}, #{failureDetail}, CURRENT_TIMESTAMP(6))
            ON DUPLICATE KEY UPDATE
                exception_type = #{exceptionType},
                failure_reason = #{failureReason},
                failure_detail = #{failureDetail},
                failed_at = CURRENT_TIMESTAMP(6)
            """)
    void saveLatestFailure(@Param("messageId") String messageId,
                           @Param("sourceQueue") String sourceQueue,
                           @Param("exceptionType") String exceptionType,
                           @Param("failureReason") String failureReason,
                           @Param("failureDetail") String failureDetail);

    @Select("""
            SELECT failure_reason FROM mq_message_failure
            WHERE source_queue = #{sourceQueue} AND message_id = #{messageId}
            """)
    String selectFailureReason(@Param("sourceQueue") String sourceQueue,
                               @Param("messageId") String messageId);

    @Delete("""
            DELETE FROM mq_message_failure
            WHERE source_queue = #{sourceQueue}
              AND message_id = #{messageId}
            """)
    void deleteFailure(@Param("sourceQueue") String sourceQueue,
                       @Param("messageId") String messageId);
}
