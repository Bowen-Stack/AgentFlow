package com.agentflow.connector.service;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.agentflow.connector.tenant.JdbcTenantTreePort;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * AF3-23：MCP sampling 反向调用模型只把 token 计入调用方及祖先空间的预算账本；
 * 调用次数统一按完成节点计，sampling 不再额外累加 calls。
 */
class SamplingBudgetRecorderTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final JdbcTenantTreePort tree = mock(JdbcTenantTreePort.class);
    private final SamplingBudgetRecorder recorder =
            new SamplingBudgetRecorder(jdbc, tree, 10_000, 50_000L);

    private static com.agentflow.common.tenant.TenantTreePort.TenantNode node(String id,
                                                                              String parent) {
        return new com.agentflow.common.tenant.TenantTreePort.TenantNode(id, parent, "SPACE");
    }

    @Test
    void recordsOnlyTokensToTenantAndAllAncestorsIgnoringCallCount() {
        when(tree.find("space")).thenReturn(node("space", "org"));
        when(tree.find("org")).thenReturn(node("org", null));

        // 即使调用方仍传入 calls=5，也只累计 token（calls_used 写入 0 且更新时不自增）
        recorder.record("space", 5, 320);

        String expectedUpdate = "ON DUPLICATE KEY UPDATE tokens_used = tokens_used + ?";
        verify(jdbc).update(argThat((String sql) -> sql.contains("INSERT INTO budget_ledger")
                        && sql.contains("VALUES (?,?,0,?,0,0,")
                        && sql.endsWith(expectedUpdate)
                        && !sql.contains("calls_used = calls_used")),
                eq("space"), anyString(), eq(320),
                eq("space"), eq(10_000), eq("space"), eq(50_000L), eq(320));
        verify(jdbc).update(argThat((String sql) -> sql.contains("INSERT INTO budget_ledger")
                        && sql.contains("VALUES (?,?,0,?,0,0,")
                        && sql.endsWith(expectedUpdate)
                        && !sql.contains("calls_used = calls_used")),
                eq("org"), anyString(), eq(320),
                eq("org"), eq(10_000), eq("org"), eq(50_000L), eq(320));
        verify(jdbc, times(2)).update(argThat((String sql) -> sql
                        .contains("ON DUPLICATE KEY UPDATE tokens_used = tokens_used + ?")
                        && !sql.contains("calls_used = calls_used")),
                anyString(), anyString(), eq(320), anyString(), eq(10_000), anyString(),
                eq(50_000L), eq(320));
    }

    @Test
    void ignoresEmptyTenantOrZeroUsage() {
        recorder.record(null, 1, 10);
        recorder.record(" ", 1, 10);
        recorder.record("space", 0, 0);
        verifyNoInteractions(jdbc, tree);
    }

    @Test
    void positiveCallsWithZeroTokensDoNotAccrueAnything() {
        // 没有 token 可记时也不必建账本行；更不应把 sampling 计成一次调用
        recorder.record("space", 3, 0);
        recorder.record("space", 3, -1);
        verifyNoInteractions(jdbc, tree);
    }

    @Test
    void databaseFailureIsSwallowedSoMcpCallStillSucceeds() {
        when(tree.find("space")).thenReturn(node("space", null));
        when(jdbc.update(anyString(), org.mockito.ArgumentMatchers.any(Object[].class)))
                .thenThrow(new RuntimeException("db down"));

        org.junit.jupiter.api.Assertions.assertDoesNotThrow(
                () -> recorder.record("space", 1, 10));
    }
}