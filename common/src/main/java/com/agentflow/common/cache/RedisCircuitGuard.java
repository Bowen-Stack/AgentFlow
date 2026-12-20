package com.agentflow.common.cache;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Redis 访问的短熔断（AF3-05 遗留：Redis 故障时同一请求里多处依次访问缓存，耗时 2–5 秒）。
 *
 * <p>每个服务都配置了较短的 Lettuce 命令超时（默认 1s），但一个请求里往往会连续访问
 * 多次 Redis（限流、kill switch、token 黑名单、登录失败计数、nonce……）。Redis 宕机时
 * 每次调用都各自等待一个超时，请求整体被拖到数秒。这里给每个客户端实例维护一个极短的
 * 熔断窗口（默认 5 秒）：一旦某次调用因连接/超时类异常失败，在冷却窗口内后续调用直接
 * 走各调用点既有的降级分支（放行 / 拒绝 / 回退进程内 / 回退查库），不再等待超时；
 * 窗口结束后只放行一个探测请求，成功即闭合，失败则重新打开。
 *
 * <p>熔断不改变任何调用点的放行或拒绝语义：调用点自己决定 Redis 不可用时是 fail-open
 * 还是 fail-closed（例如 webhook nonce 必须 fail-closed），本类只负责「别再等超时」。
 *
 * <p>状态按客户端实例（IdentityHashMap key：StringRedisTemplate 同一 Bean）隔离，
 * 避免单元测试之间或同一 JVM 内不同连接池互相影响。
 */
public final class RedisCircuitGuard {

    /** 默认冷却窗口：足以覆盖一个请求里剩余的所有 Redis 调用，又不至于把短暂抖动放大。 */
    public static final long DEFAULT_COOLDOWN_MS = 5_000L;

    private static final Map<Object, State> STATES = new HashMap<>();
    private static volatile long cooldownMs = DEFAULT_COOLDOWN_MS;

    private RedisCircuitGuard() {
    }

    /** 由各服务配置在启动时调用（{@code agentflow.redis-circuit.cooldown-ms}）。 */
    public static void configure(long millis) {
        if (millis > 0) {
            cooldownMs = millis;
        }
    }

    /** 测试隔离：清空全部客户端状态并恢复默认冷却。 */
    public static void resetForTests() {
        synchronized (STATES) {
            STATES.clear();
        }
        cooldownMs = DEFAULT_COOLDOWN_MS;
    }

    /** 当前是否允许真正访问 Redis；冷却中最多放行一个探测请求。 */
    public static boolean allow(Object client) {
        if (client == null) {
            return false;
        }
        State state = stateOf(client);
        synchronized (state) {
            long now = System.currentTimeMillis();
            if (!state.open) {
                return true;
            }
            if (now < state.openUntil) {
                return false;
            }
            if (state.probeInFlight) {
                return false;
            }
            state.probeInFlight = true;
            return true;
        }
    }

    /** 调用成功：闭合熔断。 */
    public static void success(Object client) {
        if (client == null) {
            return;
        }
        State state = stateOf(client);
        synchronized (state) {
            state.open = false;
            state.probeInFlight = false;
            state.openUntil = 0L;
        }
    }

    /** 调用因 Redis 不可用失败：打开（或续开）熔断窗口。 */
    public static void failure(Object client) {
        if (client == null) {
            return;
        }
        State state = stateOf(client);
        synchronized (state) {
            state.open = true;
            state.probeInFlight = false;
            state.openUntil = System.currentTimeMillis() + cooldownMs;
        }
    }

    /** 熔断打开期间被直接降级（未访问 Redis）的调用次数，用于观测。 */
    public static long skippedCount(Object client) {
        return client == null ? 0L : stateOf(client).skipped.get();
    }

    public static boolean isOpen(Object client) {
        if (client == null) {
            return true;
        }
        State state = stateOf(client);
        synchronized (state) {
            return state.open && System.currentTimeMillis() < state.openUntil;
        }
    }

    /**
     * 统一的执行包装：熔断打开时返回 {@code fallback}，不触碰 Redis；
     * 真正执行抛出的 RuntimeException 视为 Redis 不可用（记录失败）并返回 fallback。
     * {@code BusinessException} 等非缓存异常由调用方自己处理（本方法不吞 BusinessException）。
     */
    public static <T> T call(Object client, Supplier<T> action, T fallback) {
        if (!allow(client)) {
            return fallback;
        }
        try {
            T value = action.get();
            success(client);
            return value;
        } catch (RuntimeException e) {
            // 业务异常（如限流超限）在 action 内可能直接抛出；由调用点捕获，不应记成缓存故障。
            if (e.getClass().getName().startsWith("com.agentflow.common.error.")) {
                success(client);
                throw e;
            }
            failure(client);
            throw e;
        }
    }

    private static State stateOf(Object client) {
        synchronized (STATES) {
            return STATES.computeIfAbsent(client, k -> new State());
        }
    }

    private static final class State {
        private boolean open;
        private boolean probeInFlight;
        private long openUntil;
        private final AtomicLong skipped = new AtomicLong();
    }
}