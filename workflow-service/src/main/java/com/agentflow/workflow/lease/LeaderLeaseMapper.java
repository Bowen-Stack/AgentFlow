package com.agentflow.workflow.lease;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/** leader_lease 表访问：所有时间判断都用数据库时钟，避免副本时钟漂移。 */
@Mapper
public interface LeaderLeaseMapper {

    /**
     * 当前持有者续租，或抢占已过期租约。原子条件更新：并发抢占同一过期行时，
     * InnoDB 行锁让后到者看到已被改写的 holder_id，影响行数为 0，不会双双成功。
     */
    @Update("UPDATE leader_lease SET holder_id = #{holder},"
            + " expires_at = DATE_ADD(NOW(3), INTERVAL #{ttlMs} MICROSECOND)"
            + " WHERE lease_key = #{key}"
            + " AND (holder_id = #{holder} OR expires_at < NOW(3))")
    int renewOrTakeover(@Param("key") String key,
                        @Param("holder") String holder,
                        @Param("ttlMs") long ttlMs);

    /** 租约行不存在时尝试建立；已存在则忽略。 */
    @Insert("INSERT IGNORE INTO leader_lease (lease_key, holder_id, expires_at)"
            + " VALUES (#{key}, #{holder}, DATE_ADD(NOW(3), INTERVAL #{ttlMs} MICROSECOND))")
    int insertIfAbsent(@Param("key") String key,
                       @Param("holder") String holder,
                       @Param("ttlMs") long ttlMs);

    @Delete("DELETE FROM leader_lease WHERE lease_key = #{key} AND holder_id = #{holder}")
    int release(@Param("key") String key, @Param("holder") String holder);
}
