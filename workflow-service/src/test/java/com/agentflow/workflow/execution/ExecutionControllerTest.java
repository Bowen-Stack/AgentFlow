package com.agentflow.workflow.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.common.api.ApiResponse;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.tenant.TenantContext;
import com.agentflow.workflow.engine.EngineGatewayClient;
import com.agentflow.workflow.sse.SseHub;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskExecutor;

/** 追踪链接是运行时配置下发：未配置时详情响应不得多出任何键。 */
class ExecutionControllerTest {

    private WorkflowExecutionMapper executions;
    private NodeExecutionMapper nodes;
    private EngineGatewayClient engine;

    @BeforeEach
    void setUp() {
        executions = mock(WorkflowExecutionMapper.class);
        nodes = mock(NodeExecutionMapper.class);
        engine = mock(EngineGatewayClient.class);
        TenantContext.set(new TenantContext.TenantInfo("tenant-a", "user-1", "EDITOR"));
        var row = new WorkflowExecutionMapper.ExecutionRow(
                1L, "exec-1", "def-1", "ver-1", "tenant-a", "user-1", "RUNNING",
                "idem-1", "a".repeat(32), null, null, null, 0, 0, null, null, null, null);
        when(executions.findByIdAndTenant("exec-1", "tenant-a")).thenReturn(row);
        when(nodes.listByExecution("exec-1")).thenReturn(List.of());
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private ExecutionController controller(String langfuseBaseUrl) {
        return new ExecutionController(mock(ExecutionService.class), executions, nodes,
                engine, mock(SseHub.class), mock(TaskExecutor.class), langfuseBaseUrl);
    }

    @Test
    void detailCarriesLangfuseBaseUrlWhenConfigured() {
        ApiResponse<Map<String, Object>> resp =
                controller("http://127.0.0.1:13000/project/p1/traces").detail("exec-1");
        assertEquals("OK", resp.code());
        assertEquals("http://127.0.0.1:13000/project/p1/traces", resp.data().get("langfuseBaseUrl"));
    }

    @Test
    void detailOmitsLangfuseBaseUrlWhenUnconfigured() {
        ApiResponse<Map<String, Object>> resp = controller("").detail("exec-1");
        assertEquals("OK", resp.code());
        assertFalse(resp.data().containsKey("langfuseBaseUrl"));
        assertEquals(3, resp.data().size());
    }

    @Test
    void viewerCannotCancelOwnedExecution() {
        TenantContext.set(new TenantContext.TenantInfo("tenant-a", "viewer", "VIEWER"));

        BusinessException error = assertThrows(BusinessException.class,
                () -> controller("").cancel("exec-1"));

        assertEquals(ErrorCode.WF_FORBIDDEN_001, error.errorCode());
        verify(engine, never()).cancelExecution(anyString());
    }

    @Test
    void editorAndAdminCanCancelOwnedExecution() {
        when(engine.cancelExecution("exec-1")).thenReturn(Map.of("status", "CANCELLED"));
        assertEquals("OK", controller("").cancel("exec-1").code());

        TenantContext.set(new TenantContext.TenantInfo("tenant-a", "admin", "ADMIN"));
        assertEquals("OK", controller("").cancel("exec-1").code());
        verify(engine, org.mockito.Mockito.times(2)).cancelExecution("exec-1");
    }

    @Test
    void editorCannotCancelExecutionFromAnotherSpace() {
        TenantContext.set(new TenantContext.TenantInfo("tenant-b", "user-1", "EDITOR"));

        BusinessException error = assertThrows(BusinessException.class,
                () -> controller("").cancel("exec-1"));

        assertEquals(ErrorCode.WF_NOT_FOUND_001, error.errorCode());
        verify(engine, never()).cancelExecution(anyString());
    }

    @Test
    void nodeIoReturnsEnginePayloadForOwnedExecution() {
        Map<String, Object> payload = Map.of(
                "in", Map.of("payload", Map.of("prompt", "p"), "contentHash", "h-in"),
                "out", Map.of("payload", Map.of("output", Map.of("text", "ok")),
                        "contentHash", "h-out"));
        when(engine.nodeIo("exec-1", "draft")).thenReturn(payload);

        ApiResponse<Map<String, Object>> resp = controller("").nodeIo("exec-1", "draft");

        assertEquals("OK", resp.code());
        assertEquals(payload, resp.data());
        verify(engine).nodeIo("exec-1", "draft");
    }

    @Test
    void nodeIoHidesExecutionFromAnotherSpace() {
        TenantContext.set(new TenantContext.TenantInfo("tenant-b", "user-1", "EDITOR"));

        BusinessException error = assertThrows(BusinessException.class,
                () -> controller("").nodeIo("exec-1", "draft"));

        assertEquals(ErrorCode.WF_NOT_FOUND_001, error.errorCode());
        verify(engine, never()).nodeIo(anyString(), anyString());
    }

    @Test
    void viewerCanReadOwnedNodeIo() {
        TenantContext.set(new TenantContext.TenantInfo("tenant-a", "viewer", "VIEWER"));
        when(engine.nodeIo("exec-1", "draft"))
                .thenReturn(Map.of("in", Map.of(), "out", Map.of()));

        ApiResponse<Map<String, Object>> resp = controller("").nodeIo("exec-1", "draft");

        assertEquals("OK", resp.code());
        verify(engine).nodeIo("exec-1", "draft");
    }

    @Test
    void viewerCannotCancelTerminalExecution() {
        var terminal = new WorkflowExecutionMapper.ExecutionRow(
                2L, "terminal-exec", "def-1", "ver-1", "tenant-a", "user-1", "SUCCEEDED",
                "idem-2", "b".repeat(32), null, null, null, 0, 0, null, null, null, null);
        when(executions.findByIdAndTenant("terminal-exec", "tenant-a")).thenReturn(terminal);
        TenantContext.set(new TenantContext.TenantInfo("tenant-a", "viewer", "VIEWER"));

        BusinessException error = assertThrows(BusinessException.class,
                () -> controller("").cancel("terminal-exec"));

        assertEquals(ErrorCode.WF_FORBIDDEN_001, error.errorCode());
        verify(engine, never()).cancelExecution(anyString());
    }
}
