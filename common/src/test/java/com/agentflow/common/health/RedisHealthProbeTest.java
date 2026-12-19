package com.agentflow.common.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

/** Redis 健康探针：故障时快速降级为 down，不能把 /health 拖到分钟级。 */
class RedisHealthProbeTest {

    @Test
    void returnsUpWhenPingReplies() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisCallback.class), eq(true))).thenReturn("PONG");

        var health = new RedisHealthProbe(redis).check();

        assertThat(health.up()).isTrue();
        assertThat(health.name()).isEqualTo("redis");
    }

    @Test
    void returnsDownOnUnexpectedReply() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisCallback.class), eq(true))).thenReturn("NOPE");

        var health = new RedisHealthProbe(redis).check();

        assertThat(health.up()).isFalse();
        assertThat(health.detail()).contains("unexpected");
    }

    @Test
    void returnsDownWithShortReasonWhenRedisThrows() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisCallback.class), eq(true)))
                .thenThrow(new RedisConnectionFailureException("redis down"));
        var health = new RedisHealthProbe(redis).check();
        assertThat(health.up()).isFalse();
        assertThat(health.detail()).contains("redis down");
    }

    @Test
    void returnsDownQuicklyWhenDriverCallBlocks() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisCallback.class), eq(true))).thenAnswer(inv -> {
            Thread.sleep(10_000);
            return "PONG";
        });
        long start = System.nanoTime();
        var health = new RedisHealthProbe(redis, Duration.ofMillis(100)).check();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(health.up()).isFalse();
        assertThat(health.detail()).contains("timeout");
        assertThat(elapsedMs).isLessThan(2_000);
    }
}
