package org.example.takeout.infrastructure.messaging.inbox;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface InboxMapper extends BaseMapper<Inbox> {

    @Delete("""
            DELETE FROM mq_inbox
            WHERE create_time <= TIMESTAMPADD(DAY, -7, CURRENT_TIMESTAMP)
            ORDER BY create_time, id
            LIMIT #{limit}
            """)
    int deleteExpiredRecords(@Param("limit") int limit);
}
