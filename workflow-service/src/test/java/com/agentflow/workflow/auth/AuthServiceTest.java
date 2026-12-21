package com.agentflow.workflow.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.security.JwtService;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

/**
 * 登录失败限流：Redis 主账本（多副本共享额度）+ Redis 故障时的进程内兜底。
 * 用真实递增计数验证「第 5 次失败后第 6 次拒绝」的边界，而不是固定返回值。
 */
class AuthServiceTest {

    private static final String SECRET = "auth-service-test-secret-0123456789abcdef";
    private static final String KEY = "a@b.c|10.0.0.7";

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> valueOps = mock(ValueOperations.class);
    private final UserMapper users = mock(UserMapper.class);
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
    private final AtomicLong counter = new AtomicLong();

    private AuthService service;

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(anyString())).thenAnswer(inv -> String.valueOf(counter.get()));
        when(redis.execute(any(), anyList(), any())).thenAnswer(inv -> counter.incrementAndGet());
        when(users.findByEmail("a@b.c")).thenReturn(new UserMapper.UserRow(
                "u-1", "a@b.c", encoder.encode("correct-password"), "Demo", "USER", "ACTIVE", 0));
        service = new AuthService(users, encoder, new JwtService(SECRET, 900_000), redis, 900);
    }

    private void failOnce() {
        assertThatThrownBy(() -> service.login("a@b.c", "wrong-password", KEY))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.USR_AUTH_001);
    }

    @Test
    void redisLedgerBlocksAfterFiveFailures() {
        for (int i = 0; i < 5; i++) {
            failOnce();
        }
        assertThatThrownBy(() -> service.login("a@b.c", "wrong-password", KEY))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.USR_RATE_LIMIT_001);
        assertThat(counter.get()).isEqualTo(5);
    }

    @Test
    void successfulLoginClearsRedisCounter() {
        failOnce();
        var result = service.login("a@b.c", "correct-password", KEY);
        assertThat(result.accessToken()).isNotBlank();
        verify(redis).delete("af:login:fail:" + KEY);
    }

    @Test
    void redisOutageFallsBackToInProcessWindow() {
        when(redis.execute(any(), anyList(), any()))
                .thenThrow(new RedisConnectionFailureException("redis down"));
        when(valueOps.get(anyString()))
                .thenThrow(new RedisConnectionFailureException("redis down"));

        // Redis 断连不能把限流整体打成失效：进程内窗口仍按 5 次/60s 拦截。
        for (int i = 0; i < 5; i++) {
            failOnce();
        }
        assertThatThrownBy(() -> service.login("a@b.c", "wrong-password", KEY))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.USR_RATE_LIMIT_001);
    }

    @Test
    void unknownAccountAlsoConsumesFailureQuota() {
        // 账号不存在与密码错误走同一条失败路径，不产生用户枚举信号。
        assertThatThrownBy(() -> service.login("ghost@b.c", "whatever", KEY))
                .isInstanceOf(BusinessException.class);
        Mockito.verify(redis).execute(any(), anyList(), any());
    }

    @Test
    void registrationRateLimitCountsAttemptsPerSource() {
        var perKey = new java.util.concurrent.ConcurrentHashMap<String, AtomicLong>();
        when(redis.execute(any(), anyList(), any())).thenAnswer(inv -> {
            java.util.List<String> keys = inv.getArgument(1);
            return perKey.computeIfAbsent(keys.get(0), k -> new AtomicLong())
                    .incrementAndGet();
        });
        for (int i = 0; i < 10; i++) {
            service.acquireRegistrationPermit("10.0.0.7");
        }
        assertThatThrownBy(() -> service.acquireRegistrationPermit("10.0.0.7"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.USR_RATE_LIMIT_001);
        // 另一个来源仍拥有独立额度
        service.acquireRegistrationPermit("10.0.0.8");
    }

    @Test
    void registrationRateLimitFallsBackToProcessWindowWhenRedisDown() {
        when(redis.execute(any(), anyList(), any()))
                .thenThrow(new RedisConnectionFailureException("redis down"));
        for (int i = 0; i < 10; i++) {
            service.acquireRegistrationPermit("10.0.0.7");
        }
        assertThatThrownBy(() -> service.acquireRegistrationPermit("10.0.0.7"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.USR_RATE_LIMIT_001);
    }
}