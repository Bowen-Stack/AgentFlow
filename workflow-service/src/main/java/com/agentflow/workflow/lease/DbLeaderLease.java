package com.agentflow.workflow.lease;

import java.time.Duration;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * 基于 MySQL 行锁的选主租约（替代后台轮询里的 RedisLease 尽力租约）。
 *
 * <p>选主口径：对 {@code leader_lease} 表按 key 做一次条件 UPDATE（当前持有者续租，
 * 或过期后抢占）+ 一次 INSERT IGNORE 首次建行，由 InnoDB 行锁保证同一个 key 同一时刻
 * 只有一个副本返回 true。应用不参与时间判断，统一使用数据库 {@code NOW(3)}。
 *
 * <p>与 RedisLease 的区别：Redis 版 fail-open（Redis 挂了也继续做），只适合减少重复劳动；
 * 这里数据库不可用时直接抛异常由调用方记录并下一轮重试——投影写库本身也依赖同一数据库，
 * 「选主成功但写不进」没有意义，fail-closed 更符合正确性预期。
 */
@Component
public class DbLeaderLease implements LeaderLease {

    private final LeaderLeaseMapper mapper;
    /** 每个进程实例一个 holder 标识；续租时据此判断租约是否仍归自己。 */
    private final String holderId = UUID.randomUUID().toString();

    public DbLeaderLease(LeaderLeaseMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public boolean hold(String key, Duration ttl) {
        long ttlMs = Math.max(1L, ttl.toMillis());
        if (mapper.renewOrTakeover(key, holderId, ttlMs) == 1) {
            return true;
        }
        return mapper.insertIfAbsent(key, holderId, ttlMs) == 1;
    }

    @Override
    public void release(String key) {
        mapper.release(key, holderId);
    }
}
