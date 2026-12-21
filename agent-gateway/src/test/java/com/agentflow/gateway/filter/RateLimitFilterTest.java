package com.agentflow.gateway.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RateLimitFilterTest {

    private final StringRedisTemplate redis = Mockito.mock(StringRedisTemplate.class);

    /**
     * 模拟 Lua 脚本的 INCR 语义：同一组 key 连续调用返回递增计数。
     * 用真实递增而非固定值，才能验证「第 max 次通过、第 max+1 次拒绝」的边界。
     */
    private void stubRealCounters() {
        var counter = new AtomicLong();
        when(redis.execute(any(), anyList(), any())).thenAnswer(inv -> counter.incrementAndGet());
    }

    private static MockHttpServletResponse run(RateLimitFilter filter, String method, String uri)
            throws Exception {
        var request = new MockHttpServletRequest(method, uri);
        request.setRemoteAddr("10.0.0.7");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response,
                (req, res) -> ((MockHttpServletResponse) res).setStatus(200));
        return response;
    }

    @Test
    void allowsUpToLimitThenRejectsNext() throws Exception {
        stubRealCounters();
        var filter = new RateLimitFilter(redis, 3, 10);

        for (int i = 0; i < 3; i++) {
            assertEquals(200, run(filter, "POST", "/api/v1/workflows/w1/executions").getStatus(),
                    "request #" + (i + 1) + " should pass");
        }

        var rejected = run(filter, "POST", "/api/v1/workflows/w1/executions");
        assertEquals(429, rejected.getStatus());
        assertEquals("60", rejected.getHeader("Retry-After"));
        assertTrue(rejected.getContentAsString().contains("AGT-RATE_LIMIT-001"));
        assertTrue(rejected.getContentAsString().contains("3 requests per 60s"));
    }

    @Test
    void staysRejectedForEveryFurtherRequestInWindow() throws Exception {
        stubRealCounters();
        var filter = new RateLimitFilter(redis, 1, 10);

        assertEquals(200, run(filter, "POST", "/api/v1/workflows/w1/executions").getStatus());
        for (int i = 0; i < 3; i++) {
            assertEquals(429, run(filter, "POST", "/api/v1/workflows/w1/executions").getStatus());
        }
    }

    @Test
    void trailingSlashDoesNotBypassLimit() throws Exception {
        stubRealCounters();
        var filter = new RateLimitFilter(redis, 1, 10);

        assertEquals(200, run(filter, "POST", "/api/v1/workflows/w1/executions").getStatus());
        assertEquals(429, run(filter, "POST", "/api/v1/workflows/w1/executions/").getStatus());
    }

    @Test
    void loginUsesItsOwnStricterLimit() throws Exception {
        stubRealCounters();
        var filter = new RateLimitFilter(redis, 20, 2);

        assertEquals(200, run(filter, "POST", "/api/v1/auth/login").getStatus());
        assertEquals(200, run(filter, "POST", "/api/v1/auth/login").getStatus());
        assertEquals(429, run(filter, "POST", "/api/v1/auth/login").getStatus());
    }

    @Test
    void registerSharesLoginLimitAndCountsPerIp() throws Exception {
        stubPerKeyCounters();
        var filter = new RateLimitFilter(redis, 20, 2);

        assertEquals(200, run(filter, "POST", "/api/v1/auth/register").getStatus());
        assertEquals(200, run(filter, "POST", "/api/v1/auth/register").getStatus());
        assertEquals(429, run(filter, "POST", "/api/v1/auth/register").getStatus());
        // 独立的 bucket：登录额度不受注册耗尽影响
        assertEquals(200, run(filter, "POST", "/api/v1/auth/login").getStatus());
    }

    @Test
    void getRequestsAreNeverLimited() throws Exception {
        stubRealCounters();
        var filter = new RateLimitFilter(redis, 0, 0);
        assertEquals(200, run(filter, "GET", "/api/v1/workflows").getStatus());
    }

    @Test
    void unrelatedPostPathsAreNeverLimited() throws Exception {
        stubRealCounters();
        var filter = new RateLimitFilter(redis, 0, 0);
        assertEquals(200, run(filter, "POST", "/api/v1/connectors").getStatus());
    }

    @Test
    void nullCountFromRedisIsTreatedAsZero() throws Exception {
        when(redis.execute(any(), anyList(), any())).thenReturn(null);
        var filter = new RateLimitFilter(redis, 1, 1);
        assertEquals(200, run(filter, "POST", "/api/v1/workflows/w1/executions").getStatus());
    }

    @Test
    void redisCommandTimeoutAlsoPassesThrough() throws Exception {
        when(redis.execute(any(), anyList(), any()))
                .thenThrow(new RedisSystemException("command timed out",
                        new RuntimeException("timeout")));
        var filter = new RateLimitFilter(redis, 1, 1);
        var response = run(filter, "POST", "/api/v1/workflows/w1/executions");
        assertEquals(200, response.getStatus());
        assertNull(response.getHeader("Retry-After"));
    }

    @Test
    void redisFailurePassesThroughWithoutLimitHeaders() throws Exception {
        when(redis.execute(any(), anyList(), any()))
                .thenThrow(new RedisConnectionFailureException("redis down"));
        var filter = new RateLimitFilter(redis, 1, 1);
        var response = run(filter, "POST", "/api/v1/workflows/w1/executions");
        assertEquals(200, response.getStatus());
        assertNull(response.getHeader("Retry-After"));
    }

    // ---- X-Forwarded-For 首跳（可信反代开关）----

    /** 按 key 独立计数：验证不同来源各自拥有额度，而不是共享一个全局计数。 */
    private java.util.Map<String, AtomicLong> stubPerKeyCounters() {
        var counters = new java.util.concurrent.ConcurrentHashMap<String, AtomicLong>();
        when(redis.execute(any(), anyList(), any())).thenAnswer(inv -> {
            java.util.List<String> keys = inv.getArgument(1);
            return counters.computeIfAbsent(keys.get(0), k -> new AtomicLong())
                    .incrementAndGet();
        });
        return counters;
    }

    private static MockHttpServletResponse runWithXff(RateLimitFilter filter, String xff)
            throws Exception {
        var request = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        request.setRemoteAddr("10.0.0.7"); // 反代地址
        if (xff != null) {
            request.addHeader("X-Forwarded-For", xff);
        }
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response,
                (req, res) -> ((MockHttpServletResponse) res).setStatus(200));
        return response;
    }

    @Test
    void trustedProxyUsesRightmostXffHopAsLoginSubject() throws Exception {
        var counters = stubPerKeyCounters();
        var filter = new RateLimitFilter(redis, 20, 1);
        org.springframework.test.util.ReflectionTestUtils
                .setField(filter, "trustForwardedFor", true);

        // 可信代理后取 XFF 最右一跳（可信代理追加的真实客户端），最左跳是
        // 客户端可伪造的原始值。这里 remoteAddr=10.0.0.7，最右一跳=10.0.0.7。
        assertEquals(200, runWithXff(filter, "203.0.113.9, 10.0.0.7").getStatus());
        // 真实客户端（最右跳）用尽额度后拒绝；伪造首跳不同不影响、另一客户端不受牵连。
        assertEquals(429, runWithXff(filter, "203.0.113.9, 10.0.0.7").getStatus());
        assertEquals(200, runWithXff(filter, "203.0.113.10, 10.0.0.8").getStatus());
        assertTrue(counters.keySet().stream().anyMatch(k -> k.contains("ip:10.0.0.7")));
        assertTrue(counters.keySet().stream().noneMatch(k -> k.contains("ip:203.0.113.9")));
    }

    @Test
    void withoutTrustToggleXffIsIgnored() throws Exception {
        var counters = stubPerKeyCounters();
        var filter = new RateLimitFilter(redis, 20, 1);

        // 默认关闭：伪造的 XFF 不改变计数主体，仍是 TCP 对端地址。
        assertEquals(200, runWithXff(filter, "203.0.113.9").getStatus());
        assertEquals(429, runWithXff(filter, "203.0.113.10").getStatus());
        assertTrue(counters.keySet().stream().allMatch(k -> k.contains("ip:10.0.0.7")));
    }

    @Test
    void blankXffFallsBackToRemoteAddr() throws Exception {
        stubPerKeyCounters();
        var filter = new RateLimitFilter(redis, 20, 1);
        org.springframework.test.util.ReflectionTestUtils
                .setField(filter, "trustForwardedFor", true);
        assertEquals(200, runWithXff(filter, " , ").getStatus());
    }
}
