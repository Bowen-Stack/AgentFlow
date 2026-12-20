package com.agentflow.connector.service;

import com.agentflow.common.cache.RedisCircuitGuard;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/**
 * 连接器调用幂等缓存 + in-flight 执行锁（从 ConnectorInvoker 拆出）。
 *
 * <p>Redis 只做加速与并发去重：任何 Redis 异常都 fail-open（读不到缓存当未命中、抢不到
 * 锁时按冲突返回/放行）；幂等结果的权威去重在 DB 持久化账本 {@link SideEffectLedger}。
 */
final class RedisCallCache {

    private static final Logger log = LoggerFactory.getLogger(RedisCallCache.class);
    private static final Duration CACHE_TTL = Duration.ofHours(24);
    /** 幂等执行锁 TTL：足够覆盖一次出网，防同 callId 并发双出网（TOCTOU）。 */
    static final Duration LOCK_TTL = Duration.ofSeconds(30);
    /** 锁续约间隔——TTL 的 1/3，确保长调用期间锁不过期。 */
    private static final long LOCK_RENEW_INTERVAL_SECONDS = LOCK_TTL.toSeconds() / 3;
    /** 释放锁只在持有者是自己时才删——否则 TTL 过期后被别人拿到，会误删他人锁。 */
    private static final String RELEASE_LOCK_SCRIPT =
            "if redis.call('get', KEYS[1]) == ARGV[1] then "
                    + "return redis.call('del', KEYS[1]) else return 0 end";
    /** 续约锁 TTL——仅当锁值仍是自己的 token 时才续约，防止误续他人锁。 */
    private static final String RENEW_LOCK_SCRIPT =
            "if redis.call('get', KEYS[1]) == ARGV[1] then "
                    + "return redis.call('expire', KEYS[1], ARGV[2]) else return 0 end";

    /** 锁续约 watchdog——长调用期间定期续约，防止 TTL 到期后同 callId 重复出网。 */
    private final ScheduledExecutorService lockRenewer = Executors.newScheduledThreadPool(1, r -> {
        Thread t = new Thread(r, "connector-lock-renewer");
        t.setDaemon(true);
        return t;
    });

    private final StringRedisTemplate redis;

    RedisCallCache(StringRedisTemplate redis) {
        this.redis = redis;
    }

    String safeGet(String key) {
        if (!RedisCircuitGuard.allow(redis)) {
            return null;
        }
        try {
            String value = redis.opsForValue().get(key);
            RedisCircuitGuard.success(redis);
            return value;
        } catch (Exception e) {
            RedisCircuitGuard.failure(redis);
            log.warn("redis get failed, continue without idempotency cache: {}", e.toString());
            return null;
        }
    }

    void safeSet(String key, String value) {
        if (!RedisCircuitGuard.allow(redis)) {
            return;
        }
        try {
            redis.opsForValue().set(key, value, CACHE_TTL);
            RedisCircuitGuard.success(redis);
        } catch (Exception e) {
            RedisCircuitGuard.failure(redis);
            log.warn("redis set failed: {}", e.toString());
        }
    }

    /**
     * 抢幂等执行锁。Redis 异常时 fail-open（返回 true 继续出网）——保持可用性，
     * 因为幂等结果的权威去重仍在下游工具侧按 callId 完成；此处只消除本地并发双出网。
     */
    boolean acquireLock(String cacheKey, String token) {
        if (!RedisCircuitGuard.allow(redis)) {
            return true;
        }
        try {
            boolean acquired = Boolean.TRUE.equals(redis.opsForValue()
                    .setIfAbsent(cacheKey + ":lock", token, LOCK_TTL));
            RedisCircuitGuard.success(redis);
            return acquired;
        } catch (Exception e) {
            RedisCircuitGuard.failure(redis);
            log.warn("redis lock unavailable, proceed without in-flight guard: {}", e.toString());
            return true;
        }
    }

    /** 启动锁续约 watchdog；调用方负责 cancel 返回的 future。 */
    ScheduledFuture<?> scheduleRenewal(String cacheKey, String token) {
        return lockRenewer.scheduleAtFixedRate(
                () -> renewLock(cacheKey, token),
                LOCK_RENEW_INTERVAL_SECONDS, LOCK_RENEW_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    /** 仅当锁值仍是自己写入的 token 才删除，避免 TTL 过期后误删新持有者的锁。 */
    void releaseLock(String cacheKey, String token) {
        if (!RedisCircuitGuard.allow(redis)) {
            return;
        }
        try {
            redis.execute(new DefaultRedisScript<>(RELEASE_LOCK_SCRIPT, Long.class),
                    List.of(cacheKey + ":lock"), token);
            RedisCircuitGuard.success(redis);
        } catch (Exception e) {
            RedisCircuitGuard.failure(redis);
            log.warn("redis lock release failed: {}", e.toString());
        }
    }

    private void renewLock(String cacheKey, String token) {
        if (!RedisCircuitGuard.allow(redis)) {
            return;
        }
        try {
            redis.execute(new DefaultRedisScript<>(RENEW_LOCK_SCRIPT, Long.class),
                    List.of(cacheKey + ":lock"), token, String.valueOf(LOCK_TTL.toSeconds()));
            RedisCircuitGuard.success(redis);
        } catch (Exception e) {
            RedisCircuitGuard.failure(redis);
            log.warn("redis lock renew failed: {}", e.toString());
        }
    }
}
