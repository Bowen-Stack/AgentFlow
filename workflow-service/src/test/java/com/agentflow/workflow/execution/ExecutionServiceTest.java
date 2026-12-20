package com.agentflow.workflow.execution;

import com.agentflow.workflow.engine.EngineGatewayClient;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.tenant.TenantContext.TenantInfo;
import com.agentflow.workflow.audit.AuditMessage;
import com.agentflow.workflow.audit.AuditPublisher;
import com.agentflow.workflow.workflow.WorkflowDefinitionMapper;
import com.agentflow.workflow.workflow.WorkflowVersionMapper;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

class ExecutionServiceTest {

    private WorkflowExecutionMapper executions;
    private WorkflowDefinitionMapper definitions;
    private WorkflowVersionMapper versions;
    private EngineGatewayClient engine;
    private AuditPublisher audit;
    private UsageService usage;
    private BudgetLedgerMapper budgets;
    private ExecutionSlotClaimer slotClaimer;
    private ExecutionService service;

    private final TenantInfo editor = new TenantInfo("space-1", "user-1", "EDITOR");
    private final TenantInfo viewer = new TenantInfo("space-1", "user-2", "VIEWER");

    @org.junit.jupiter.api.BeforeEach
    void setUp() {
        executions = Mockito.mock(WorkflowExecutionMapper.class);
        definitions = Mockito.mock(WorkflowDefinitionMapper.class);
        versions = Mockito.mock(WorkflowVersionMapper.class);
        engine = Mockito.mock(EngineGatewayClient.class);
        audit = Mockito.mock(AuditPublisher.class);
        CanaryService canary = Mockito.mock(CanaryService.class); // route() 默认 null → 走 current
        usage = Mockito.mock(UsageService.class);
        // 用真实的 claimer 接同一组 mock mapper：既保留 insert/countActive 的断言，
        // 又实际覆盖短事务领取逻辑（lock → 重查幂等 → count → insert）。
        slotClaimer = new ExecutionSlotClaimer(definitions, executions);
        budgets = Mockito.mock(BudgetLedgerMapper.class);
        service = new ExecutionService(executions, definitions, versions, engine, audit, canary,
                usage, budgets, slotClaimer, 50_000, 50, 120_000,
                "mock.search,mock.echo,mock.flaky");
    }

    private void givenDefinitionAndVersion() {
        when(definitions.findByIdAndTenant("d1", "space-1"))
                .thenReturn(new WorkflowDefinitionMapper.DefinitionRow(
                        1L, "d1", "space-1", "wf", null, "PUBLISHED", "v1", 0, "{}", null,
                        "user-1", null, null));
        when(versions.findById("v1")).thenReturn(new WorkflowVersionMapper.VersionRow(
                "v1", "d1", 1, "{\"dslVersion\":\"1.0\"}", "c", null, null, "user-1", null));
    }

    @Test
    void happyPathDispatchesToEngine() {
        givenDefinitionAndVersion();
        var result = service.trigger(editor, "d1", null, "idem-12345678",
                Map.of("question", "q"), null, "trace-1");
        assertEquals("PENDING", result.status());
        verify(executions).insert(any());
        verify(engine).submitExecution(any());
        verify(audit).publish(any());
    }

    @Test
    void idempotentReplayReturnsExistingWithoutDispatch() {
        givenDefinitionAndVersion(); // 定义存在是前置校验
        when(executions.findByIdempotency("space-1", "d1", "idem-12345678"))
                .thenReturn(new WorkflowExecutionMapper.ExecutionRow(
                        7L, "exec-existing", "d1", "v1", "space-1", "user-1", "RUNNING",
                        "idem-12345678", "t", 8000, 30, null, 0, 0, null, null, null, null));
        var result = service.trigger(editor, "d1", null, "idem-12345678",
                Map.of(), null, "trace-1");
        assertTrue(result.idempotentReplay());
        assertEquals("exec-existing", result.executionId());
        verify(engine, never()).submitExecution(any());
        verify(executions, never()).insert(any());
    }

    @Test
    void viewerTriggerIs403AndAudited() {
        var ex = assertThrows(BusinessException.class, () -> service.trigger(
                viewer, "d1", null, "idem-12345678", Map.of(), null, "trace-1"));
        assertEquals(ErrorCode.WF_FORBIDDEN_001, ex.errorCode());
        var captor = ArgumentCaptor.forClass(AuditMessage.class);
        verify(audit).publish(captor.capture());
        assertEquals("WF_FORBIDDEN_ATTEMPT", captor.getValue().eventType());
        verify(engine, never()).submitExecution(any());
    }

    @Test
    void crossTenantDefinitionIs404() {
        when(definitions.findByIdAndTenant("d1", "space-1")).thenReturn(null);
        var ex = assertThrows(BusinessException.class, () -> service.trigger(
                editor, "d1", null, "idem-12345678", Map.of(), null, "trace-1"));
        assertEquals(ErrorCode.WF_NOT_FOUND_001, ex.errorCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void policyClampedToTenantLimitAndAudited() {
        givenDefinitionAndVersion();
        service.trigger(editor, "d1", null, "idem-12345678", Map.of(),
                new ExecutionService.PolicyRequest(9_999_999, null, null), "trace-1");
        var captor = ArgumentCaptor.forClass(Map.class);
        verify(engine).submitExecution(captor.capture());
        Map<String, Object> policy =
                (Map<String, Object>) captor.getValue().get("policy");
        assertEquals(50_000, policy.get("tokenBudget"));
        var auditCaptor = ArgumentCaptor.forClass(AuditMessage.class);
        verify(audit, Mockito.atLeastOnce()).publish(auditCaptor.capture());
        assertTrue(auditCaptor.getAllValues().stream()
                .anyMatch(m -> "WF_POLICY_CLAMPED".equals(m.eventType())));
    }

    @Test
    void negativePolicyValuesAreRejectedInsteadOfSilentlyClamped() {
        givenDefinitionAndVersion();
        for (ExecutionService.PolicyRequest policy : java.util.List.of(
                new ExecutionService.PolicyRequest(-5, null, null),
                new ExecutionService.PolicyRequest(0, null, null),
                new ExecutionService.PolicyRequest(null, 0, null),
                new ExecutionService.PolicyRequest(null, null, -1))) {
            var error = assertThrows(BusinessException.class, () -> service.trigger(
                    editor, "d1", null, "idem-12345678", Map.of(), policy, "trace-1"));

            assertEquals(ErrorCode.COM_VALIDATION_001, error.errorCode());
        }
        verify(engine, never()).submitExecution(any());
        verify(executions, never()).insert(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void piiMaskedBeforeDispatch() {
        givenDefinitionAndVersion();
        service.trigger(editor, "d1", null, "idem-12345678",
                Map.of("question", "我的手机 13812345678 怎么了"), null, "trace-1");
        var captor = ArgumentCaptor.forClass(Map.class);
        verify(engine).submitExecution(captor.capture());
        Map<String, Object> vars =
                (Map<String, Object>) captor.getValue().get("initialVariables");
        String question = (String) vars.get("question");
        assertTrue(question.contains("[PHONE]"));
        assertTrue(question.indexOf("13812345678") < 0);
    }

    @Test
    void engineDispatchFailureMarksExecutionFailed() {
        givenDefinitionAndVersion();
        Mockito.doThrow(new BusinessException(ErrorCode.AGT_UPSTREAM_001, "down"))
                .when(engine).submitExecution(any());
        var ex = assertThrows(BusinessException.class, () -> service.trigger(
                editor, "d1", null, "idem-12345678", Map.of(), null, "trace-1"));
        assertEquals(ErrorCode.AGT_UPSTREAM_001, ex.errorCode());
        verify(executions).markFailedDispatch(anyString(), eq("FAILED"),
                eq("AGT-UPSTREAM-001"));
    }

    @Test
    void engineAcceptsButDoesNotDispatchIsNotRecordedAsTriggered() {
        givenDefinitionAndVersion();
        // 租约被占：引擎返回 200/202 带 note，但根本没建任务、没落事件
        when(engine.submitExecution(any())).thenReturn(Map.of(
                "status", "RUNNING", "note", "lease held by another worker"));

        var ex = assertThrows(BusinessException.class, () -> service.trigger(
                editor, "d1", null, "idem-12345678", Map.of(), null, "trace-1"));

        assertEquals(ErrorCode.AGT_UPSTREAM_001, ex.errorCode());
        verify(executions).markFailedDispatch(anyString(), eq("FAILED"),
                eq("AGT-UPSTREAM-001"));
        var captor = ArgumentCaptor.forClass(AuditMessage.class);
        verify(audit, Mockito.atLeastOnce()).publish(captor.capture());
        assertTrue(captor.getAllValues().stream()
                .noneMatch(m -> "EXECUTION_TRIGGERED".equals(m.eventType())));
        assertTrue(captor.getAllValues().stream()
                .anyMatch(m -> "DISPATCH_REJECTED".equals(m.eventType())));
    }

    @Test
    void noPublishedVersionIs409() {
        when(definitions.findByIdAndTenant("d1", "space-1"))
                .thenReturn(new WorkflowDefinitionMapper.DefinitionRow(
                        1L, "d1", "space-1", "wf", null, "DRAFT", null, 0, "{}", null,
                        "user-1", null, null));
        var ex = assertThrows(BusinessException.class, () -> service.trigger(
                editor, "d1", null, "idem-12345678", Map.of(), null, "trace-1"));
        assertEquals(ErrorCode.WF_STATE_001, ex.errorCode());
    }

    @Test
    void concurrencyLimitRejectsBeforeInsertingAnything() {
        when(definitions.findByIdAndTenant("d1", "space-1"))
                .thenReturn(new WorkflowDefinitionMapper.DefinitionRow(
                        1L, "d1", "space-1", "wf", null, "PUBLISHED", "v1", 2, "{}", null,
                        "user-1", null, null));
        when(executions.countActive("d1")).thenReturn(2);

        var ex = assertThrows(BusinessException.class, () -> service.trigger(
                editor, "d1", null, "idem-12345678", Map.of(), null, "trace-1"));

        assertEquals(ErrorCode.WF_CONCURRENCY_001, ex.errorCode());
        // 先挡住再派发：不能插一条 PENDING 再失败，那会留下一个永远不会开始的执行
        verify(executions, never()).insert(any());
        verify(engine, never()).submitExecution(any());
        var captor = ArgumentCaptor.forClass(AuditMessage.class);
        verify(audit).publish(captor.capture());
        assertEquals("EXECUTION_REJECTED", captor.getValue().eventType());
        assertEquals("CONCURRENCY_LIMIT", captor.getValue().payloadRedacted().get("reason"));
    }

    @Test
    void concurrencyRaceClosedWhenSlotTakenBetweenDoorCheckAndClaim() {
        // 竞态重现：门口 countActive 看到 0（放行），等锁期间别的派发占满，
        // claimer 锁内重数变成 2（=max）。必须在 insert 前以 WF_CONCURRENCY_001 收口。
        when(definitions.findByIdAndTenant("d1", "space-1"))
                .thenReturn(new WorkflowDefinitionMapper.DefinitionRow(
                        1L, "d1", "space-1", "wf", null, "PUBLISHED", "v1", 2, "{}", null,
                        "user-1", null, null));
        when(versions.findById("v1")).thenReturn(new WorkflowVersionMapper.VersionRow(
                "v1", "d1", 1, "{\"dslVersion\":\"1.0\"}", "c", null, null, "user-1", null));
        when(executions.countActive("d1")).thenReturn(0, 2);

        var ex = assertThrows(BusinessException.class, () -> service.trigger(
                editor, "d1", null, "idem-12345678", Map.of(), null, "trace-1"));

        assertEquals(ErrorCode.WF_CONCURRENCY_001, ex.errorCode());
        // 串行化点必须被走到：同一 definition 的派发在定义行锁上排队。
        verify(definitions).lockForUpdate("d1");
        verify(executions, never()).insert(any());
        verify(engine, never()).submitExecution(any());
        var captor = ArgumentCaptor.forClass(AuditMessage.class);
        verify(audit).publish(captor.capture());
        assertEquals("CONCURRENCY_LIMIT", captor.getValue().payloadRedacted().get("reason"));
    }

    @Test
    void claimerReplaysSameKeyInsertedWhileWaitingForLock() {
        // 等锁期间同幂等键已被插入：claimer 锁内重查幂等命中，不得重复 insert/派发。
        givenDefinitionAndVersion(); // maxConcurrent=0
        var existing = new WorkflowExecutionMapper.ExecutionRow(
                7L, "exec-other", "d1", "v1", "space-1", "user-1", "PENDING",
                "idem-12345678", "t", 8000, 30, null, 0, 0, null, null, null, null);
        // 门口那次为 null（放行），claimer 锁内重查命中已存在的行。
        when(executions.findByIdempotency("space-1", "d1", "idem-12345678"))
                .thenReturn(null, existing);

        var result = service.trigger(editor, "d1", null, "idem-12345678",
                Map.of(), null, "trace-1");

        assertTrue(result.idempotentReplay());
        assertEquals("exec-other", result.executionId());
        verify(definitions).lockForUpdate("d1");
        verify(executions, never()).insert(any());
        verify(engine, never()).submitExecution(any());
    }

    @Test
    void concurrencyLimitZeroMeansUnbounded() {
        givenDefinitionAndVersion();
        // 显式给一个「已经很多」的在跑数：上限为 0 时不该去看它
        when(executions.countActive("d1")).thenReturn(99);

        var result = service.trigger(editor, "d1", null, "idem-12345678",
                Map.of(), null, "trace-1");

        assertEquals("PENDING", result.status());
        verify(executions, never()).countActive(anyString());
        verify(engine).submitExecution(any());
    }

    @Test
    void idempotentReplayStillWorksWhenAtConcurrencyLimit() {
        givenDefinitionAndVersion();
        when(definitions.findByIdAndTenant("d1", "space-1"))
                .thenReturn(new WorkflowDefinitionMapper.DefinitionRow(
                        1L, "d1", "space-1", "wf", null, "PUBLISHED", "v1", 1, "{}", null,
                        "user-1", null, null));
        when(executions.countActive("d1")).thenReturn(1);
        when(executions.findByIdempotency("space-1", "d1", "idem-12345678"))
                .thenReturn(new WorkflowExecutionMapper.ExecutionRow(
                        7L, "exec-existing", "d1", "v1", "space-1", "user-1", "RUNNING",
                        "idem-12345678", "t", 8000, 30, null, 0, 0, null, null, null, null));

        // 重放不是「新占一个坑」：调用方重试时必须拿到原结果，而不是被自己的上一次执行挡住
        var result = service.trigger(editor, "d1", null, "idem-12345678",
                Map.of(), null, "trace-1");

        assertTrue(result.idempotentReplay());
        assertEquals("exec-existing", result.executionId());
    }

    @Test
    void sameKeyWithDifferentVariablesIs409Conflict() {
        givenDefinitionAndVersion();
        service.trigger(editor, "d1", null, "idem-12345678",
                Map.of("question", "first"), null, "trace-1");
        var inserted = ArgumentCaptor.forClass(WorkflowExecutionMapper.ExecutionRow.class);
        verify(executions).insert(inserted.capture());
        var existing = inserted.getValue();
        assertTrue(existing.requestDigest() != null && existing.requestDigest().length() == 64);
        Mockito.reset(executions);
        Mockito.clearInvocations(engine);
        givenDefinitionAndVersion();
        when(executions.findByIdempotency("space-1", "d1", "idem-12345678"))
                .thenReturn(existing);

        var error = assertThrows(BusinessException.class, () -> service.trigger(
                editor, "d1", null, "idem-12345678", Map.of("question", "second"), null,
                "trace-1"));

        assertEquals(ErrorCode.WF_IDEMPOTENCY_CONFLICT_001, error.errorCode());
        assertEquals(409, error.errorCode().status().value());
        verify(engine, never()).submitExecution(any());
        verify(executions, never()).insert(any());
    }

    @Test
    void sameKeyWithSameVariablesReplaysEvenAcrossKeyOrder() {
        givenDefinitionAndVersion();
        service.trigger(editor, "d1", null, "idem-12345678",
                Map.of("a", 1, "b", "x"), null, "trace-1");
        var inserted = ArgumentCaptor.forClass(WorkflowExecutionMapper.ExecutionRow.class);
        verify(executions).insert(inserted.capture());
        var existing = inserted.getValue();
        Mockito.reset(executions);
        Mockito.clearInvocations(engine);
        givenDefinitionAndVersion();
        when(executions.findByIdempotency("space-1", "d1", "idem-12345678"))
                .thenReturn(existing);
        var variables = new java.util.LinkedHashMap<String, Object>();
        variables.put("b", "x");
        variables.put("a", 1);

        var result = service.trigger(editor, "d1", null, "idem-12345678", variables, null,
                "trace-1");

        assertTrue(result.idempotentReplay());
        verify(engine, never()).submitExecution(any());
    }

    @Test
    void sameKeyOnAnotherWorkflowIsScopedToThatWorkflow() {
        givenDefinitionAndVersion();
        when(definitions.findByIdAndTenant("d2", "space-1"))
                .thenReturn(new WorkflowDefinitionMapper.DefinitionRow(
                        2L, "d2", "space-1", "wf2", null, "PUBLISHED", "v2", 0, "{}", null,
                        "user-1", null, null));
        when(versions.findById("v2")).thenReturn(new WorkflowVersionMapper.VersionRow(
                "v2", "d2", 1, "{\"dslVersion\":\"1.0\"}", "c", null, null, "user-1", null));
        when(executions.findByIdempotency("space-1", "d2", "idem-12345678")).thenReturn(null);

        var result = service.trigger(editor, "d2", null, "idem-12345678",
                Map.of("question", "q"), null, "trace-1");

        assertEquals("PENDING", result.status());
        verify(executions, Mockito.atLeastOnce())
                .findByIdempotency("space-1", "d2", "idem-12345678");
        verify(executions).insert(any());
        verify(engine).submitExecution(any());
    }

    private ExecutionService serviceWithPreviewLimit(int maxPerMinute) {
        return new ExecutionService(executions, definitions, versions, engine, audit,
                Mockito.mock(CanaryService.class), usage, budgets, slotClaimer, 50_000, 50,
                120_000, "mock.search,mock.echo,mock.flaky",
                new PreviewRateLimiter(maxPerMinute));
    }

    @Test
    void previewRejectedWhenMonthlyBudgetExhausted() {
        givenDefinitionAndVersion();
        when(budgets.find(eq("space-1"), anyString())).thenReturn(
                java.util.Optional.of(new BudgetLedgerMapper.BudgetLedgerRow(
                        "space-1", "2026-12", 10, 0, 10, 50_000)));

        var error = assertThrows(BusinessException.class, () -> service.preview(
                editor, "d1", "draft", Map.of("nodes", java.util.List.of()), Map.of()));

        assertEquals(ErrorCode.WF_BUDGET_001, error.errorCode());
        verify(engine, never()).previewNode(any());
        var captor = ArgumentCaptor.forClass(AuditMessage.class);
        verify(audit).publish(captor.capture());
        assertEquals("EXECUTION_REJECTED", captor.getValue().eventType());
        assertEquals("BUDGET_EXCEEDED", captor.getValue().payloadRedacted().get("reason"));
        assertEquals("PREVIEW", captor.getValue().payloadRedacted().get("action"));
    }

    @Test
    void previewIsRateLimitedPerUserPerMinute() {
        givenDefinitionAndVersion();
        when(engine.previewNode(any())).thenReturn(Map.of("status", "SUCCEEDED"));
        ExecutionService limited = serviceWithPreviewLimit(2);
        Map<String, Object> dsl = Map.of("nodes", java.util.List.of());

        limited.preview(editor, "d1", "draft", dsl, Map.of());
        limited.preview(editor, "d1", "draft", dsl, Map.of());
        var error = assertThrows(BusinessException.class,
                () -> limited.preview(editor, "d1", "draft", dsl, Map.of()));

        assertEquals(ErrorCode.AGT_RATE_LIMIT_001, error.errorCode());
        assertEquals(429, error.errorCode().status().value());
        verify(engine, Mockito.times(2)).previewNode(any());
    }

    @Test
    void previewRecordsUsageWithTargetNodeModel() {
        givenDefinitionAndVersion();
        when(engine.previewNode(any())).thenReturn(Map.of(
                "status", "SUCCEEDED", "totalTokens", 321, "latencyMs", 1200,
                "trace", java.util.List.of(Map.of("key", "start"), Map.of("key", "draft"))));
        Map<String, Object> dsl = Map.of("nodes", java.util.List.of(
                Map.of("key", "draft", "type", "llm",
                        "config", Map.of("model", "deepseek-chat"))));

        service.preview(editor, "d1", "draft", dsl, Map.of());

        var captor = ArgumentCaptor.forClass(UsageService.PreviewRecord.class);
        verify(usage).recordPreview(eq("space-1"), captor.capture());
        assertEquals(321, captor.getValue().tokenUsed());
        assertEquals("deepseek-chat", captor.getValue().model());
        assertEquals(2, captor.getValue().nodeCount());
        assertEquals("SUCCEEDED", captor.getValue().status());
        assertEquals(1200, captor.getValue().latencyMs());
    }

    @Test
    void previewExcludesSamplingTokensBookedByConnectorService() {
        givenDefinitionAndVersion();
        when(engine.previewNode(any())).thenReturn(Map.of(
                "status", "SUCCEEDED", "totalTokens", 321, "latencyMs", 1200,
                "executionId", "preview-exec-1",
                "trace", java.util.List.of(Map.of("key", "draft"))));
        when(engine.executionEvents(eq("preview-exec-1"), eq(0L), eq(500)))
                .thenReturn(new EngineGatewayClient.EventsPage(java.util.List.of(
                        new EngineGatewayClient.EngineEvent(1L, "preview-exec-1",
                                "NodeCompleted", "draft", Map.of(
                                "tokenUsed", 321, "samplingTokenUsed", 121), 2, null)),
                        1L));

        service.preview(editor, "d1", "draft", Map.of("nodes", java.util.List.of()), Map.of());

        var captor = ArgumentCaptor.forClass(UsageService.PreviewRecord.class);
        verify(usage).recordPreview(eq("space-1"), captor.capture());
        assertEquals(200, captor.getValue().tokenUsed(), "321 - 121 sampling tokens");
    }

    @Test
    void previewPrefersTopLevelSamplingTokenUsed() {
        givenDefinitionAndVersion();
        when(engine.previewNode(any())).thenReturn(Map.of(
                "status", "SUCCEEDED", "totalTokens", 321, "samplingTokenUsed", 21,
                "trace", java.util.List.of(Map.of("key", "draft"))));

        service.preview(editor, "d1", "draft", Map.of("nodes", java.util.List.of()), Map.of());

        var captor = ArgumentCaptor.forClass(UsageService.PreviewRecord.class);
        verify(usage).recordPreview(eq("space-1"), captor.capture());
        assertEquals(300, captor.getValue().tokenUsed());
        verify(engine, never()).executionEvents(anyString(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    void previewStillReturnsResultWhenAccountingFails() {
        givenDefinitionAndVersion();
        when(engine.previewNode(any())).thenReturn(Map.of(
                "status", "SUCCEEDED", "totalTokens", 10));
        Mockito.doThrow(new IllegalStateException("db down"))
                .when(usage).recordPreview(anyString(), any());

        Map<String, Object> result = service.preview(editor, "d1", "draft",
                Map.of("nodes", java.util.List.of()), Map.of());

        assertEquals("SUCCEEDED", result.get("status"));
        verify(usage).recordPreview(anyString(), any());
    }
}
