package com.agentflow.workflow.execution;

import com.agentflow.common.cache.RedisCircuitGuard;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * 单节点试跑频率限制：每用户每分钟最多 N 次（N 可配置），超限返回 429。
 *
 * <p>Redis 为主账本（多副本共享），Redis 不可用时退回进程内固定窗口——试跑会真实调用模型，
 * 不能因为缓存故障就完全失去频率保护。
 */
@Component
public class PreviewRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(PreviewRateLimiter.class);
    private static final String KEY_PREFIX = "af:preview:rate:";
    private static final DefaultRedisScript<Long> INCREMENT_SCRIPT = new DefaultRedisScript<>(
            "local c = redis.call('incr', KEYS[1]) "
                    + "if c == 1 then redis.call('expire', KEYS[1], ARGV[1]) end "
                    + "return c",
            Long.class);
    private static final int LOCAL_PRUNE_THRESHOLD = 10_000;

    private final StringRedisTemplate redis;
    private final int maxPerMinute;
    private final Map<String, LocalWindow> local = new ConcurrentHashMap<>();

    @Autowired
    public PreviewRateLimiter(
            StringRedisTemplate redis,
            @Value("${agentflow.preview.rate-limit-per-minute:20}") int maxPerMinute) {
        this.redis = redis;
        this.maxPerMinute = Math.max(1, maxPerMinute);
    }

    /** 测试 / 无 Redis 场景：仅使用进程内窗口。 */
    PreviewRateLimiter(int maxPerMinute) {
        this(null, maxPerMinute);
    }

    public void check(String tenantId, String userId) {
        String minute = String.valueOf(System.currentTimeMillis() / 1000 / 60);
        String subject = tenantId + ":" + userId;
        if (redis != null && RedisCircuitGuard.allow(redis)) {
            String key = KEY_PREFIX + subject + ":" + minute;
            try {
                Long count = redis.execute(INCREMENT_SCRIPT, List.of(key), "120");
                RedisCircuitGuard.success(redis);
                if (count != null && count > maxPerMinute) {
                    throw rateLimited();
                }
                return;
            } catch (BusinessException e) {
                throw e;
            } catch (RuntimeException e) {
                RedisCircuitGuard.failure(redis);
                log.warn("preview rate limit redis unavailable, falling back to in-process: {}",
                        e.toString());
            }
        }
        if (local.size() > LOCAL_PRUNE_THRESHOLD) {
            local.clear();
        }
        LocalWindow window = local.compute(subject, (k, old) -> {
            if (old == null || !old.minute.equals(minute)) {
                return new LocalWindow(minute);
            }
            old.count.incrementAndGet();
            return old;
        });
        if (window.count.get() > maxPerMinute) {
            throw rateLimited();
        }
    }

    private BusinessException rateLimited() {
        return new BusinessException(ErrorCode.AGT_RATE_LIMIT_001,
                "preview rate limit exceeded: " + maxPerMinute + " per minute");
    }

    private static final class LocalWindow {
        private final String minute;
        private final AtomicInteger count = new AtomicInteger(1);

        private LocalWindow(String minute) {
            this.minute = minute;
        }
    }
}
