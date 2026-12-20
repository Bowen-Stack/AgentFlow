package com.agentflow.workflow.sse;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * SSE 扇出：消息投递、畸形输入静默丢弃、失效订阅者剔除。
 *
 * <p>回归护栏：容器曾用手工构造的 MessageListenerAdapter 注册，其反射 invoker
 * 从未初始化，导致每条事件都抛 NPE、实时推送整体失效。此处直接驱动 dispatch，
 * 锁定「消息一定能到达已注册的 emitter」这一行为。
 */
class SseHubTest {

    private static String payload(String executionId) {
        return "{\"executionId\":\"" + executionId + "\",\"eventType\":\"NodeCompleted\"}";
    }

    @Test
    void deliversEventToSubscriber() throws Exception {
        SseHub hub = new SseHub();
        SseEmitter emitter = mock(SseEmitter.class);
        hub.register("exec-1", emitter);

        hub.dispatch(payload("exec-1"));

        verify(emitter, times(1)).send(any(SseEmitter.SseEventBuilder.class));
    }

    @Test
    void ignoresExecutionWithoutSubscriber() throws Exception {
        SseHub hub = new SseHub();
        SseEmitter emitter = mock(SseEmitter.class);
        hub.register("exec-1", emitter);

        assertDoesNotThrow(() -> hub.dispatch(payload("exec-other")));

        verify(emitter, never()).send(any(SseEmitter.SseEventBuilder.class));
    }

    @Test
    void dropsMalformedPayloadWithoutThrowing() {
        SseHub hub = new SseHub();

        assertDoesNotThrow(() -> {
            hub.dispatch("not-json");
        });
        assertDoesNotThrow(() -> {
            hub.dispatch("{}");
        });
    }

    @Test
    void perUserConnectionLimitRejectsExtraConnections() {
        SseHub hub = new SseHub(2);
        SseEmitter first = mock(SseEmitter.class);
        SseEmitter second = mock(SseEmitter.class);
        var c1 = hub.open("user-1", first);
        var c2 = hub.open("user-1", second);
        c1.attach("exec-1");
        c2.attach("exec-2");

        var error = assertThrows(BusinessException.class,
                () -> hub.open("user-1", mock(SseEmitter.class)));
        assertEquals(ErrorCode.AGT_RATE_LIMIT_001, error.errorCode());
        assertEquals(2, hub.connectionsForUser("user-1"));

        // 另一个用户不受影响
        var other = hub.open("user-2", mock(SseEmitter.class));
        assertEquals(1, hub.connectionsForUser("user-2"));
        other.close();
        assertEquals(0, hub.connectionsForUser("user-2"));

        c1.close();
        assertEquals(1, hub.connectionsForUser("user-1"));
        // 释放后可以重新占位
        var c3 = hub.open("user-1", mock(SseEmitter.class));
        c3.close();
    }

    @Test
    void evictsSubscriberThatFailsToSend() throws Exception {
        SseHub hub = new SseHub();
        SseEmitter emitter = mock(SseEmitter.class);
        // send 返回 void，桩必须用 doThrow 形式
        doThrow(new IOException("client gone"))
                .when(emitter).send(any(SseEmitter.SseEventBuilder.class));
        hub.register("exec-1", emitter);

        hub.dispatch(payload("exec-1"));
        hub.dispatch(payload("exec-1"));

        // 首次投递失败即从订阅表移除，后续不再尝试
        verify(emitter, times(1)).send(any(SseEmitter.SseEventBuilder.class));
    }

    @Test
    void failedHeartbeatReleasesUserQuota() throws Exception {
        SseHub hub = new SseHub(1);
        SseEmitter emitter = mock(SseEmitter.class);
        doThrow(new IOException("client gone"))
                .when(emitter).send(any(SseEmitter.SseEventBuilder.class));
        var conn = hub.open("user-1", emitter);
        conn.attach("exec-1");
        assertEquals(1, hub.connectionsForUser("user-1"));

        hub.heartbeat();

        assertEquals(0, hub.connectionsForUser("user-1"));
        // 配额已归还：同一用户可重新占位
        assertDoesNotThrow(() -> hub.open("user-1", mock(SseEmitter.class)));
    }

    @Test
    void failedDispatchReleasesUserQuota() throws Exception {
        SseHub hub = new SseHub(1);
        SseEmitter emitter = mock(SseEmitter.class);
        doThrow(new IOException("client gone"))
                .when(emitter).send(any(SseEmitter.SseEventBuilder.class));
        var conn = hub.open("user-1", emitter);
        conn.attach("exec-1");

        hub.dispatch(payload("exec-1"));

        assertEquals(0, hub.connectionsForUser("user-1"));
        assertEquals(0, hub.activeConnections());
    }
}
