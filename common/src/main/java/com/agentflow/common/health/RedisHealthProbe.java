package com.agentflow.common.health;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Redis 探针：一次 PING。超时/异常一律记 down 并保留简短原因。
 *
 * <p>只取异常类型与消息首段——驱动异常里可能带连接串，不能原样出网。
 *
 * <p>除 Lettuce 自身的命令/连接超时外，这里再加一道硬超时：即使客户端配置被覆盖或
 * 连接处于半开状态，健康检查也必须很快返回 DEGRADED，不能把 /health 拖到几十秒。
 */
public final class RedisHealthProbe implements HealthProbe {

    /** 单次探活的硬上限；Lettuce 正常已配置 1s 命令超时，这里兜住异常阻塞。 */
    static final Duration DEFAULT_TIMEOUT = Duration.ofMillis(1_500);

    private final StringRedisTemplate redis;
    private final Duration timeout;
    private final ExecutorService executor = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "redis-health-probe");
        thread.setDaemon(true);
        return thread;
    });

    public RedisHealthProbe(StringRedisTemplate redis) {
        this(redis, DEFAULT_TIMEOUT);
    }

    public RedisHealthProbe(StringRedisTemplate redis, Duration timeout) {
        this.redis = redis;
        this.timeout = timeout == null || timeout.isNegative() || timeout.isZero()
                ? DEFAULT_TIMEOUT : timeout;
    }

    @Override
    public DependencyHealth check() {
        Future<DependencyHealth> future = executor.submit(this::ping);
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            return DependencyHealth.down("redis", "timeout after " + timeout.toMillis() + "ms");
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return DependencyHealth.down("redis", "health probe interrupted");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            return DependencyHealth.down("redis", DependencyHealth.summarise(cause));
        }
    }

    private DependencyHealth ping() {
        try {
            String pong = redis.execute(
                    (org.springframework.data.redis.core.RedisCallback<String>) connection -> {
                        connection.ping();
                        return "PONG";
                    },
                    true);
            return "PONG".equals(pong)
                    ? DependencyHealth.up("redis")
                    : DependencyHealth.down("redis", "unexpected ping reply");
        } catch (Exception e) {
            return DependencyHealth.down("redis", DependencyHealth.summarise(e));
        }
    }
}
