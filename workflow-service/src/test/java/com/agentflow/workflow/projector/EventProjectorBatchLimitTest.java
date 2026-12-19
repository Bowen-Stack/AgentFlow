package com.agentflow.workflow.projector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.workflow.engine.EngineGatewayClient;
import com.agentflow.workflow.engine.EngineGatewayClient.EngineEvent;
import com.agentflow.workflow.engine.EngineGatewayClient.EventsPage;
import com.agentflow.workflow.lease.LeaderLease;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** AF3-05：投影单轮必须有页数/耗时上限，积压时分多轮继续追，不能独占调度线程。 */
class EventProjectorBatchLimitTest {

    private final EngineGatewayClient engine = mock(EngineGatewayClient.class);
    private final ProjectorWriter writer = mock(ProjectorWriter.class);
    private final LeaderLease lease = mock(LeaderLease.class);

    private static EventsPage fullPage(long startSeq) {
        List<EngineEvent> events = new java.util.ArrayList<>();
        for (int i = 0; i < 500; i++) {
            long seq = startSeq + i;
            events.add(new EngineEvent(seq, "exec-1", "NodeStarted", "n", Map.of(), (int) seq,
                    null));
        }
        return new EventsPage(events, startSeq + 499);
    }

    @Test
    void stopsAfterMaxBatchesAndMarksBacklog() {
        when(lease.hold(anyString(), any(Duration.class))).thenReturn(true);
        when(writer.currentCursor()).thenReturn(0L);
        long[] cursor = {0L};
        when(engine.tailEvents(anyLong(), anyInt(), anyString()))
                .thenAnswer(inv -> fullPage(cursor[0] + 1));
        when(writer.writeBatch(any())).thenAnswer(inv -> {
            List<EngineEvent> events = inv.getArgument(0);
            cursor[0] = events.get(events.size() - 1).seq();
            return cursor[0];
        });
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        EventProjector projector = new EventProjector(engine, writer, lease, 500, "", registry,
                2, 5_000);

        projector.poll();

        verify(engine, times(2)).tailEvents(anyLong(), anyInt(), anyString());
        assertEquals(1.0, registry.find("af_projector_backlog_suspected").gauge().value());
    }

    @Test
    void stopsWhenRoundDurationBudgetExhausted() {
        when(lease.hold(anyString(), any(Duration.class))).thenReturn(true);
        when(writer.currentCursor()).thenReturn(0L);
        AtomicLong seq = new AtomicLong(0);
        when(engine.tailEvents(anyLong(), anyInt(), anyString()))
                .thenAnswer(inv -> fullPage(seq.get() + 1));
        when(writer.writeBatch(any())).thenAnswer(inv -> {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            List<EngineEvent> events = inv.getArgument(0);
            seq.set(events.get(events.size() - 1).seq());
            return seq.get();
        });
        EventProjector projector = new EventProjector(engine, writer, lease, 500, "",
                new SimpleMeterRegistry(), 100, 5);

        projector.poll();

        verify(engine, times(1)).tailEvents(anyLong(), anyInt(), anyString());
    }
}
