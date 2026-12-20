package com.agentflow.workflow.eval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.common.tenant.TenantContext.TenantInfo;
import com.agentflow.workflow.audit.AuditMessage;
import com.agentflow.workflow.audit.AuditPublisher;
import com.agentflow.workflow.engine.EngineGatewayClient;
import com.agentflow.workflow.execution.ExecutionService;
import com.agentflow.workflow.execution.WorkflowExecutionMapper;
import com.agentflow.workflow.lease.LeaderLease;
import com.agentflow.workflow.workflow.WorkflowDefinitionMapper;
import com.agentflow.workflow.workflow.WorkflowVersionMapper;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** AF3-22：评测轮询选主、先占位后派发、超时运行落为失败。 */
class EvalServiceTest {

    private final EvalMapper evals = mock(EvalMapper.class);
    private final WorkflowDefinitionMapper definitions = mock(WorkflowDefinitionMapper.class);
    private final WorkflowVersionMapper versions = mock(WorkflowVersionMapper.class);
    private final WorkflowExecutionMapper executions = mock(WorkflowExecutionMapper.class);
    private final ExecutionService executionService = mock(ExecutionService.class);
    private final EngineGatewayClient engine = mock(EngineGatewayClient.class);
    private final AuditPublisher audit = mock(AuditPublisher.class);
    private final LeaderLease lease = mock(LeaderLease.class);
    private EvalService service;

    private final TenantInfo tenant = new TenantInfo("space-1", "user-1", "EDITOR");

    @BeforeEach
    void setUp() {
        service = new EvalService(evals, definitions, versions, executions, executionService,
                engine, audit, lease, 60_000L);
    }

    private static EvalMapper.RunRow run(String id, String status) {
        Timestamp now = Timestamp.from(Instant.now());
        return new EvalMapper.RunRow(id, "ds-1", "space-1", "d-1", "v-1", status, 2, 0, 0,
                null, null, null, "user-1", now, null, now);
    }

    @Test
    void pollIsSkippedWhenAnotherReplicaHoldsTheLease() {
        when(lease.hold(anyString(), any(Duration.class))).thenReturn(false);

        service.poll();

        verify(evals, never()).runningRuns(anyInt());
        verify(evals, never()).staleRunningRuns(any(), anyInt());
    }

    @Test
    void timedOutRunIsMarkedFailedAndOpenResultsBecomeErrors() {
        when(lease.hold(anyString(), any(Duration.class))).thenReturn(true);
        when(evals.runningRuns(anyInt())).thenReturn(List.of());
        when(evals.staleRunningRuns(any(), anyInt())).thenReturn(List.of(run("run-old", "RUNNING")));
        when(evals.failRunIfRunning(eq("run-old"), anyString())).thenReturn(1);

        service.poll();

        verify(evals).failRunIfRunning(eq("run-old"), anyString());
        verify(evals).failOpenResults(eq("run-old"), anyString());
        var captor = ArgumentCaptor.forClass(AuditMessage.class);
        verify(audit).publish(captor.capture());
        assertEquals("EVAL_RUN_TIMED_OUT", captor.getValue().eventType());
    }

    @Test
    void createRunWritesResultPlaceholdersBeforeDispatching() {
        when(evals.findDataset("ds-1", "space-1")).thenReturn(
                new EvalMapper.DatasetRow("ds-1", "space-1", "ds", null, "user-1", null));
        when(evals.listCases("ds-1", "space-1")).thenReturn(List.of(
                new EvalMapper.CaseRow("case-1", "ds-1", "space-1", "c1", "{}", null,
                        "{\"mode\":\"equals\"}", true, null),
                new EvalMapper.CaseRow("case-2", "ds-1", "space-1", "c2", "{}", null,
                        "{\"mode\":\"equals\"}", true, null)));
        when(definitions.findByIdAndTenant("d-1", "space-1")).thenReturn(
                new WorkflowDefinitionMapper.DefinitionRow(1L, "d-1", "space-1", "wf", null,
                        "PUBLISHED", "v-1", 0, null, null, "user-1", null, null));
        when(versions.findById("v-1")).thenReturn(new WorkflowVersionMapper.VersionRow(
                "v-1", "d-1", 1, "{}", "c", null, null, "user-1", null));
        when(executionService.trigger(any(), anyString(), anyString(), anyString(), any(),
                any(), anyString()))
                .thenReturn(new ExecutionService.TriggerResult("exec-1", "PENDING", false));
        when(evals.findRun(anyString(), eq("space-1"))).thenReturn(run("run-1", "RUNNING"));
        when(evals.listResults(anyString())).thenReturn(List.of());

        service.createRun(tenant, "ds-1", "d-1", null);

        var order = inOrder(evals, executionService);
        order.verify(evals, org.mockito.Mockito.times(2)).insertResult(any());
        order.verify(executionService).trigger(any(), anyString(), anyString(), anyString(),
                any(), any(), anyString());
        order.verify(evals).bindDispatch(anyString(), anyString(), anyString(),
                org.mockito.ArgumentMatchers.nullable(String.class));
        order.verify(executionService).trigger(any(), anyString(), anyString(), anyString(),
                any(), any(), anyString());
        order.verify(evals).bindDispatch(anyString(), anyString(), anyString(),
                org.mockito.ArgumentMatchers.nullable(String.class));
        assertTrue(true);
    }
}