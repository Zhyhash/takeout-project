package org.example.takeout.infrastructure.messaging.deadletter;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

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
}
