package org.example.takeout.infrastructure.messaging.outbox;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.springframework.dao.DuplicateKeyException;

import java.util.List;

@Mapper
public interface OutboxMapper extends BaseMapper<Outbox> {

    default Outbox insertOrSelect(Outbox candidate) {
        try {
            insertPending(candidate);
            return candidate;
        } catch (DuplicateKeyException exception) {
            Outbox existing = selectByMessageIdForShare(candidate.getMessageId());
            if (existing == null) {
                throw exception;
            }
            return existing;
        }
    }

    @Insert("""
            INSERT INTO mq_outbox
                (message_id, message_type, `exchange`, routing_key, payload,
                 is_finish, retry_count, next_retry_time, create_time, update_time)
            VALUES
                (#{messageId}, #{messageType}, #{exchange}, #{routingKey}, #{payload},
                 FALSE, 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertPending(Outbox candidate);

    @Select("SELECT * FROM mq_outbox WHERE message_id = #{messageId} FOR SHARE")
    Outbox selectByMessageIdForShare(@Param("messageId") String messageId);

    @Select("""
            SELECT * FROM mq_outbox
            WHERE is_finish = FALSE AND next_retry_time <= CURRENT_TIMESTAMP
            ORDER BY next_retry_time, id
            LIMIT #{limit}
            """)
    List<Outbox> selectDue(@Param("limit") int limit);

    @Update("""
            UPDATE mq_outbox
            SET next_retry_time = TIMESTAMPADD(
                    SECOND,
                    LEAST(300, 30 * POW(2, LEAST(retry_count + CASE WHEN #{retry} THEN 1 ELSE 0 END, 4))),
                    CURRENT_TIMESTAMP
                ),
                retry_count = retry_count + CASE WHEN #{retry} THEN 1 ELSE 0 END,
                update_time = CURRENT_TIMESTAMP
            WHERE id = #{id}
              AND is_finish = FALSE
              AND next_retry_time <= CURRENT_TIMESTAMP
              AND (#{retry} = TRUE OR retry_count = 0)
            """)
    int claimForPublish(@Param("id") long id, @Param("retry") boolean retry);

    @Update("""
            UPDATE mq_outbox
            SET is_finish = TRUE, update_time = CURRENT_TIMESTAMP
            WHERE id = #{id} AND is_finish = FALSE
            """)
    int updateToFinish(@Param("id") long id);
}
