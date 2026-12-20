package com.agentflow.connector.service;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.agentflow.connector.tenant.JdbcTenantTreePort;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/** AF3-23：MCP sampling 反向调用模型计入调用方及祖先空间的预算账本。 */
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
    void recordsCallsAndTokensToTenantAndAllAncestors() {
        when(tree.find("space")).thenReturn(node("space", "org"));
        when(tree.find("org")).thenReturn(node("org", null));

        recorder.record("space", 1, 320);

        verify(jdbc).update(contains("INSERT INTO budget_ledger"), eq("space"), anyString(),
                eq(1), eq(320), eq("space"), eq(10_000), eq("space"), eq(50_000L), eq(1),
                eq(320));
        verify(jdbc).update(contains("INSERT INTO budget_ledger"), eq("org"), anyString(),
                eq(1), eq(320), eq("org"), eq(10_000), eq("org"), eq(50_000L), eq(1),
                eq(320));
        verify(jdbc, times(2)).update(contains("ON DUPLICATE KEY UPDATE calls_used"), anyString(),
                anyString(), eq(1), eq(320), anyString(), eq(10_000), anyString(),
                eq(50_000L), eq(1), eq(320));
    }

    @Test
    void ignoresEmptyTenantOrZeroUsage() {
        recorder.record(null, 1, 10);
        recorder.record(" ", 1, 10);
        recorder.record("space", 0, 0);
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