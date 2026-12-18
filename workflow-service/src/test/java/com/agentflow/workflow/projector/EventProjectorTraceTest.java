package com.agentflow.workflow.projector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.agentflow.common.trace.TraceIdContext;
import com.agentflow.workflow.engine.EngineGatewayClient;
import com.agentflow.workflow.engine.EngineGatewayClient.EventsPage;
import com.agentflow.workflow.lease.LeaderLease;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

/**
 * 投影器每轮必须自带 traceId。
 *
 * <p>定时任务没有入站请求，MDC 天然为空：不主动建一个的话，日志写成 {@code traceId=}（空）、
 * 出站 traceparent 每次现生成一个新值，日志与出站对不上，跨进程排查就断在投影器这一跳。
 */
class EventProjectorTraceTest {

    private final EngineGatewayClient engine = mock(EngineGatewayClient.class);
    private final ProjectorWriter writer = mock(ProjectorWriter.class);
    private final LeaderLease lease = mock(LeaderLease.class);
    private final EventProjector projector = new EventProjector(engine, writer, lease, 500, "");

    /** 每轮 poll 里 tailEvents 看到的 traceId。 */
    private final List<String> seen = new ArrayList<>();

    @BeforeEach
    void stubDependencies() {
        when(lease.hold(anyString(), any(Duration.class))).thenReturn(true);
        when(writer.currentCursor()).thenReturn(0L);
        when(engine.tailEvents(0L, 500, "")).thenAnswer(invocation -> {
            seen.add(MDC.get(TraceIdContext.MDC_KEY));
            return new EventsPage(List.of(), 0L);
        });
    }

    @Test
    void eachRoundCarriesItsOwnWellFormedTraceId() {
        projector.poll();
        projector.poll();

        assertEquals(2, seen.size(), "两轮都该真的去读了事件尾");
        for (String traceId : seen) {
            assertNotNull(traceId, "投影器轮询期间 MDC 必须有 traceId，否则日志写成 traceId=");
            assertTrue(traceId.matches("[0-9a-f]{32}"),
                    "必须是 W3C 认可的 32 位小写 hex，实际：" + traceId);
            assertTrue(!traceId.equals("0".repeat(32)), "全零 trace-id 会被下游当成无父上下文丢弃");
        }
        assertTrue(!seen.get(0).equals(seen.get(1)), "每轮独立 trace，便于按轮定位");
    }

    @Test
    void clearsTheTraceIdAfterTheRound() {
        projector.poll();

        assertNull(MDC.get(TraceIdContext.MDC_KEY),
                "轮询结束必须清理，否则线程池复用会把上一轮 traceId 带给下一轮");
    }

    @Test
    void restoresATraceIdThatWasAlreadyThere() {
        MDC.put(TraceIdContext.MDC_KEY, "b".repeat(32));
        try {
            projector.poll();

            assertEquals("b".repeat(32), MDC.get(TraceIdContext.MDC_KEY),
                    "已有上下文（例如由人工触发的轮询）必须原样恢复，不能被本轮的临时值覆盖");
            assertTrue(!seen.get(0).equals("b".repeat(32)), "单次轮询仍然用自己的 trace");
        } finally {
            MDC.remove(TraceIdContext.MDC_KEY);
        }
    }

    @Test
    void recordsProjectorLagAndHealthMetrics() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        EventProjector metered =
                new EventProjector(engine, writer, lease, 500, "", registry);
        metered.poll();
        assertNotNull(registry.find("af_projector_lag_seconds").gauge());
        assertNotNull(registry.find("af_projector_backlog_suspected").gauge());
        assertNotNull(registry.find("af_projector_last_success_timestamp_seconds").gauge());
        assertNotNull(registry.find("af_projector_projected_events_total").counter());
        assertTrue(
                registry.find("af_projector_last_success_timestamp_seconds").gauge().value() > 0,
                "成功轮询后必须刷新 last_success 时间戳");
    }
}
