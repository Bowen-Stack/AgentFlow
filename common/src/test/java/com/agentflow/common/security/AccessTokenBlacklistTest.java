package com.agentflow.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.jsonwebtoken.Claims;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

/** jti 吊销账本：TTL 对齐剩余有效期、缺 jti fail-closed、Redis 断连的取舍。 */
class AccessTokenBlacklistTest {

    private static final String SECRET = "blacklist-test-secret-0123456789abcdef";

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> valueOps = mock(ValueOperations.class);
    private final AccessTokenBlacklist blacklist = new AccessTokenBlacklist(redis);

    private void stubValueOps() {
        when(redis.opsForValue()).thenReturn(valueOps);
    }

    @Test
    void revokeStoresJtiWithTtlMatchingRemainingLifetime() {
        stubValueOps();
        Instant expiry = Instant.now().plusSeconds(600);

        blacklist.revoke("jti-1", expiry);

        ArgumentCaptor<Duration> ttl = ArgumentCaptor.forClass(Duration.class);
        verify(valueOps).setIfAbsent(eq("af:jwt:blacklist:jti-1"), eq("1"), ttl.capture());
        // TTL 只能是剩余有效期（允许测试执行的秒级误差），不能是固定长窗口。
        assertThat(ttl.getValue()).isBetween(Duration.ofSeconds(590), Duration.ofSeconds(600));
    }

    @Test
    void revokeSkipsAlreadyExpiredToken() {
        blacklist.revoke("jti-old", Instant.now().minusSeconds(1));
        verifyNoInteractions(redis);
    }

    @Test
    void revokeSkipsBlankJti() {
        blacklist.revoke(" ", Instant.now().plusSeconds(60));
        blacklist.revoke((String) null, Instant.now().plusSeconds(60));
        verifyNoInteractions(redis);
    }

    @Test
    void revokeClaimsUsesJtiAndExpirationFromVerifiedToken() {
        stubValueOps();
        JwtService jwt = new JwtService(SECRET, 900_000);
        Claims claims = jwt.verifyClaims(jwt.issue("user-1", List.of("USER")));

        blacklist.revoke(claims);

        verify(valueOps).setIfAbsent(eq("af:jwt:blacklist:" + claims.getId()), eq("1"),
                any(Duration.class));
    }

    @Test
    void isRevokedReflectsRedisKeyPresence() {
        when(redis.hasKey("af:jwt:blacklist:jti-1")).thenReturn(true);
        when(redis.hasKey("af:jwt:blacklist:jti-2")).thenReturn(false);
        assertThat(blacklist.isRevoked("jti-1")).isTrue();
        assertThat(blacklist.isRevoked("jti-2")).isFalse();
    }

    @Test
    void missingJtiIsFailClosed() {
        // 无法定位吊销记录时宁可拒绝，也不能给「无 jti 的旧 token」留绕过通道。
        assertThat(blacklist.isRevoked(null)).isTrue();
        assertThat(blacklist.isRevoked("")).isTrue();
        verifyNoInteractions(redis);
    }

    @Test
    void redisOutageFailsOpenForVerificationButNeverThrows() {
        when(redis.hasKey(anyString()))
                .thenThrow(new RedisConnectionFailureException("redis down"));
        assertThat(blacklist.isRevoked("jti-1")).isFalse();
    }

    @Test
    void redisOutageDoesNotBreakLogoutRevocation() {
        stubValueOps();
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new RedisConnectionFailureException("redis down"));
        assertThatCode(() -> blacklist.revoke("jti-1", Instant.now().plusSeconds(60)))
                .doesNotThrowAnyException();
    }

    @Test
    void commandTimeoutFailsOpenAndNeverEscapesAs500() {
        when(redis.hasKey(anyString())).thenThrow(
                new RedisSystemException("command timed out", new RuntimeException("timeout")));
        assertThat(blacklist.isRevoked("jti-timeout")).isFalse();

        stubValueOps();
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new RedisSystemException("command timed out",
                        new RuntimeException("timeout")));
        assertThatCode(() -> blacklist.revoke("jti-1", Instant.now().plusSeconds(60)))
                .doesNotThrowAnyException();
    }
}