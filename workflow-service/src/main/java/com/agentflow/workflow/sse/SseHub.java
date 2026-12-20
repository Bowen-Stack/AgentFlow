package com.agentflow.workflow.sse;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * SSE 扇出：订阅 Redis 频道 af:exec-events，把事件推给本实例上的订阅者。
 * 断线重连由客户端带 afterSeq 追平，本组件只做 at-most-once 实时推送。
 *
 * <p>AF-13：每个用户最多同时持有 N 条实时连接（{@code agentflow.sse.max-connections-per-user}，
 * 默认 5），超过返回 429 {@code AGT-RATE-LIMIT-001}，防止一个浏览器标签/脚本开成百上千条
 * 长连接占满线程与内存。连接在补发完成前先占位（{@link #open}），补发失败/客户端断开时释放。
 *
 * <p>直接实现 {@link MessageListener}：容器注册即生效，不依赖
 * {@code MessageListenerAdapter} 的生命周期回调（后者在手工 new 时不会执行
 * {@code afterPropertiesSet}，导致反射 invoker 为空、每条消息都抛 NPE）。
 */
@Component
public class SseHub implements MessageListener {

    private static final Logger log = LoggerFactory.getLogger(SseHub.class);
    public static final String CHANNEL = "af:exec-events";

    private final Map<String, CopyOnWriteArrayList<SseEmitter>> emitters =
            new ConcurrentHashMap<>();
    /** emitter -> 连接句柄：剔除失效订阅者时一并释放每用户配额，避免配额泄漏。 */
    private final Map<SseEmitter, Connection> connections = new ConcurrentHashMap<>();
    /** 每用户当前连接数（含补发中的占位连接）。 */
    private final Map<String, AtomicInteger> perUser = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${agentflow.sse.max-connections-per-user:5}")
    private int maxConnectionsPerUser = 5;

    /** 测试/手工构造可指定上限。 */
    SseHub(int maxConnectionsPerUser) {
        this.maxConnectionsPerUser = Math.max(1, maxConnectionsPerUser);
    }

    public SseHub() {
    }

    /** 一个已占位的用户连接：先 open 占配额，补发完成后 attach 到执行频道。 */
    public final class Connection {
        private final String userId;
        private final SseEmitter emitter;
        private volatile String executionId;
        private volatile boolean registered;
        private volatile boolean closed;

        private Connection(String userId, SseEmitter emitter) {
            this.userId = userId;
            this.emitter = emitter;
        }

        /** 补发完成后挂到执行频道，开始接收实时事件。 */
        public void attach(String executionId) {
            if (closed) {
                return;
            }
            this.executionId = executionId;
            registered = true;
            emitters.computeIfAbsent(executionId, k -> new CopyOnWriteArrayList<>()).add(emitter);
            connections.put(emitter, this);
            emitter.onCompletion(() -> remove(executionId, emitter));
            emitter.onTimeout(() -> remove(executionId, emitter));
            emitter.onError(e -> remove(executionId, emitter));
        }

        /** 补发失败、取消或订阅者失效时释放配额（幂等）。 */
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            connections.remove(emitter, this);
            String exec = executionId;
            if (exec != null) {
                removeFromList(exec, emitter);
            }
            releaseUser(userId);
        }

        public SseEmitter emitter() {
            return emitter;
        }
    }

    /**
     * 为用户占一个连接名额。超过每用户上限抛 429；否则返回未挂频道的连接句柄。
     */
    public Connection open(String userId, SseEmitter emitter) {
        String key = userId == null || userId.isBlank() ? "anonymous" : userId;
        AtomicInteger counter = perUser.computeIfAbsent(key, k -> new AtomicInteger());
        int limit = Math.max(1, maxConnectionsPerUser);
        while (true) {
            int current = counter.get();
            if (current >= limit) {
                throw new BusinessException(ErrorCode.AGT_RATE_LIMIT_001,
                        "too many realtime connections for user (max " + limit + ")");
            }
            if (counter.compareAndSet(current, current + 1)) {
                break;
            }
        }
        return new Connection(key, emitter);
    }

    private void releaseUser(String userId) {
        AtomicInteger counter = perUser.get(userId);
        if (counter != null) {
            int left = counter.decrementAndGet();
            if (left <= 0) {
                perUser.remove(userId, counter);
            }
        }
    }

    /** 兼容旧调用（单测/匿名订阅）：匿名用户注册，不受用户配额影响。 */
    public SseEmitter register(String executionId, SseEmitter emitter) {
        emitters.computeIfAbsent(executionId, k -> new CopyOnWriteArrayList<>()).add(emitter);
        emitter.onCompletion(() -> remove(executionId, emitter));
        emitter.onTimeout(() -> remove(executionId, emitter));
        emitter.onError(e -> remove(executionId, emitter));
        return emitter;
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        dispatch(new String(message.getBody(), StandardCharsets.UTF_8));
    }

    /** 消息分发（独立出来便于单测直接投喂消息体）。 */
    void dispatch(String message) {
        String executionId;
        try {
            JsonNode node = objectMapper.readTree(message);
            executionId = node.path("executionId").asText(null);
        } catch (Exception e) {
            log.warn("dropping malformed event payload on {}: {}", CHANNEL, e.toString());
            return;
        }
        if (executionId == null) {
            return;
        }
        List<SseEmitter> list = emitters.get(executionId);
        if (list == null) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name("engine-event").data(message));
            } catch (IOException | IllegalStateException e) {
                // 剔除失效订阅者并释放其用户配额（只从 list 移除会让 perUser 永久泄漏）。
                remove(executionId, emitter);
            }
        }
    }

    private void remove(String executionId, SseEmitter emitter) {
        removeFromList(executionId, emitter);
        Connection connection = connections.remove(emitter);
        if (connection != null) {
            connection.close();
        }
    }

    private void removeFromList(String executionId, SseEmitter emitter) {
        var list = emitters.get(executionId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                emitters.remove(executionId);
            }
        }
    }

    /**
     * 心跳：默认 1s 一次注释帧，既防代理/中间设备断开空闲长连接，也让客户端断开后
     * 在下一次写入（≤1s）时立刻感知并释放名额。15s 的间隔会让直连断开后最多白占
     * 15s、经网关再多等若干个心跳周期，重连容易被误拒 429。
     */
    @Scheduled(fixedRateString = "${agentflow.sse.heartbeat-interval-ms:1000}")
    public void heartbeat() {
        emitters.forEach((id, list) -> {
            for (SseEmitter emitter : list) {
                try {
                    emitter.send(SseEmitter.event().comment("ka"));
                } catch (IOException | IllegalStateException e) {
                    // 写失败说明客户端已断开：摘除并释放配额，否则该用户名下名额永不归还。
                    remove(id, emitter);
                }
            }
        });
    }

    /** 当前连接数（测试/观测）。 */
    public int activeConnections() {
        int total = 0;
        for (var entry : emitters.entrySet()) {
            total += entry.getValue().size();
        }
        return total;
    }

    /** 某用户当前占用的连接数（测试/观测）。 */
    public int connectionsForUser(String userId) {
        AtomicInteger counter = perUser.get(userId == null ? "anonymous" : userId);
        return counter == null ? 0 : counter.get();
    }
}