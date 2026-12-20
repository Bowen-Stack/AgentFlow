package com.agentflow.common.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Redis 短熔断（AF3-05 遗留）：故障后冷却窗口内不再重复等待超时，窗口结束后单探测恢复。 */
class RedisCircuitGuardTest {

    @AfterEach
    void reset() {
        RedisCircuitGuard.resetForTests();
    }

    @Test
    void opensAfterFailureAndSkipsDuringCooldown() {
        Object client = new Object();
        RedisCircuitGuard.configure(5_000);
        assertTrue(RedisCircuitGuard.allow(client));
        RedisCircuitGuard.failure(client);

        for (int i = 0; i < 10; i++) {
            assertFalse(RedisCircuitGuard.allow(client), "冷却窗口内必须直接走降级");
        }
        assertEquals(0L, RedisCircuitGuard.skippedCount(client));
    }

    @Test
    void halfOpensAfterCooldownAndAllowsSingleProbe() throws Exception {
        Object client = new Object();
        RedisCircuitGuard.configure(50);
        RedisCircuitGuard.failure(client);
        Thread.sleep(80);

        assertTrue(RedisCircuitGuard.allow(client), "冷却结束后放行一个探测");
        assertFalse(RedisCircuitGuard.allow(client), "探测在途时其它请求仍然快速失败");

        RedisCircuitGuard.success(client);
        assertTrue(RedisCircuitGuard.allow(client), "探测成功即闭合");
        assertTrue(RedisCircuitGuard.allow(client));
    }

    @Test
    void failedProbeReopensCircuit() throws Exception {
        Object client = new Object();
        RedisCircuitGuard.configure(50);
        RedisCircuitGuard.failure(client);
        Thread.sleep(80);
        assertTrue(RedisCircuitGuard.allow(client));
        RedisCircuitGuard.failure(client);

        assertFalse(RedisCircuitGuard.allow(client), "探测失败重新打开冷却窗口");
    }

    @Test
    void stateIsIsolatedPerClientInstance() {
        Object healthy = new Object();
        Object broken = new Object();
        RedisCircuitGuard.failure(broken);

        assertFalse(RedisCircuitGuard.allow(broken));
        assertTrue(RedisCircuitGuard.allow(healthy), "不同客户端实例互不影响");
    }

    @Test
    void callReturnsFallbackWhenOpenWithoutInvokingAction() {
        Object client = new Object();
        RedisCircuitGuard.failure(client);
        int[] invoked = {0};

        String value = RedisCircuitGuard.call(client, () -> {
            invoked[0]++;
            return "from-redis";
        }, "fallback");

        assertEquals("fallback", value);
        assertEquals(0, invoked[0]);
    }
}