package com.agentflow.workflow.auth;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.security.JwtService;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * 登录认证：恒定时间（未知账号走 dummy 哈希比对）+ 登录失败限流（5 次/60s）。
 *
 * <p>限流账本以 Redis 为主：多副本共享同一计数，滚动发布/扩容不会让攻击者
 * 按副本数翻倍尝试额度。Redis 故障时退回进程内窗口（保留原有兜底语义），
 * 限流降级为单副本口径但绝不整体失效。
 */
@Service
public class AuthService {

    private static final String DUMMY_HASH =
            "$2a$12$C6UzMDM.H6dfI/f/IKcEeO7ZBUYbI2fUL5jH9hTDN6Q8eQZbB5D7K";
    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    private static final int MAX_FAILURES = 5;
    private static final long WINDOW_MS = 60_000;
    private static final String FAIL_KEY_PREFIX = "af:login:fail:";
    /** 计数与过期必须原子完成：incr 成功而 expire 失败会留下永久驻留的计数键。 */
    private static final DefaultRedisScript<Long> FAIL_COUNT_SCRIPT = new DefaultRedisScript<>(
            "local c = redis.call('incr', KEYS[1]) "
                    + "if c == 1 then redis.call('expire', KEYS[1], ARGV[1]) end "
                    + "return c",
            Long.class);
    /** 超过这个数才做一次全量过期回收：避免每次失败登录都 O(n) 遍历整表。 */
    private static final int PRUNE_THRESHOLD = 1_024;
    /** 硬上限：活跃 key 真的撑到这个量级时整表清空兜底，宁可短暂放开这一层也不撑爆堆。 */
    private static final int MAX_TRACKED_KEYS = 10_000;

    private final UserMapper userMapper;
    private final BCryptPasswordEncoder encoder;
    private final JwtService jwtService;
    private final long ttlSeconds;
    private final StringRedisTemplate redis;
    /** Redis 故障时的进程内兜底窗口；常态下计数以 Redis 为准。 */
    private final Map<String, Window> failures = new ConcurrentHashMap<>();

    public AuthService(UserMapper userMapper, BCryptPasswordEncoder encoder,
                       JwtService jwtService, StringRedisTemplate redis,
                       @org.springframework.beans.factory.annotation.Value(
                               "${agentflow.jwt.ttl-seconds:900}") long ttlSeconds) {
        this.userMapper = userMapper;
        this.encoder = encoder;
        this.jwtService = jwtService;
        this.redis = redis;
        this.ttlSeconds = ttlSeconds;
    }

    public record LoginResult(String userId, String accessToken, long expiresIn) {
    }

    /** 为已认证用户直接签发（refresh 路径，不走登录限流）。 */
    public LoginResult issueFor(UserMapper.UserRow user) {
        List<String> roles = "ADMIN".equals(user.platformRole())
                ? List.of("USER", "ADMIN") : List.of("USER");
        return new LoginResult(user.id(), jwtService.issue(user.id(), roles), ttlSeconds);
    }

    public LoginResult login(String email, String password, String remoteKey) {
        checkRateLimit(remoteKey);
        UserMapper.UserRow user = userMapper.findByEmail(email);
        // 恒定时间：账号不存在也比对一次 dummy，不产生用户枚举信号
        boolean ok = encoder.matches(password,
                user != null ? user.passwordHash() : DUMMY_HASH);
        if (user == null || !ok || !"ACTIVE".equals(user.status())) {
            recordFailure(remoteKey);
            throw new BusinessException(ErrorCode.USR_AUTH_001, "invalid credentials");
        }
        failures.remove(remoteKey);
        try {
            redis.delete(FAIL_KEY_PREFIX + remoteKey);
        } catch (RuntimeException e) {
            // 成功登录已证明凭据正确；清计数失败只影响下一次失败窗口的起点。
            log.warn("login failure counter cleanup failed: {}", e.toString());
        }
        return issueFor(user);
    }

    private void checkRateLimit(String key) {
        try {
            String count = redis.opsForValue().get(FAIL_KEY_PREFIX + key);
            if (count != null && Long.parseLong(count) >= MAX_FAILURES) {
                throw new BusinessException(ErrorCode.USR_RATE_LIMIT_001, "too many attempts");
            }
            return;
        } catch (BusinessException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("login rate limit redis unavailable, falling back to in-process: {}",
                    e.toString());
        }
        Window w = failures.get(key);
        if (w != null && w.inWindow() && w.count.get() >= MAX_FAILURES) {
            throw new BusinessException(ErrorCode.USR_RATE_LIMIT_001, "too many attempts");
        }
    }

    private void recordFailure(String key) {
        try {
            redis.execute(FAIL_COUNT_SCRIPT, List.of(FAIL_KEY_PREFIX + key),
                    String.valueOf(WINDOW_MS / 1000));
            return;
        } catch (RuntimeException e) {
            log.warn("login failure counter redis unavailable, falling back to in-process: {}",
                    e.toString());
        }
        pruneExpired();
        failures.compute(key, (k, w) -> {
            if (w == null || !w.inWindow()) {
                return new Window();
            }
            w.count.incrementAndGet();
            return w;
        });
    }

    /**
     * 过期窗口回收：key 含调用方可控的 email 前缀，若只增不删，攻击者用不同邮箱
     * 慢慢刷就能让堆无限涨。常态下只清理过期项；真被活跃 key 撑到硬上限时整表清空兜底
     * （网关还有第二层限流，短暂放开这一层可接受）。
     */
    private void pruneExpired() {
        if (failures.size() < PRUNE_THRESHOLD) {
            return;
        }
        failures.entrySet().removeIf(e -> !e.getValue().inWindow());
        if (failures.size() >= MAX_TRACKED_KEYS) {
            failures.clear();
            log.warn("login failure map hit cap {}; cleared to bound memory", MAX_TRACKED_KEYS);
        }
    }

    private static final class Window {
        private final long startedAt = System.currentTimeMillis();
        private final AtomicInteger count = new AtomicInteger(1);

        boolean inWindow() {
            return System.currentTimeMillis() - startedAt < WINDOW_MS;
        }
    }
}
