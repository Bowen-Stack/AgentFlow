package com.agentflow.connector.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.connector.domain.ConnectorRepository;
import com.agentflow.connector.domain.ConnectorRepository.SideEffectRow;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** DB 幂等账本状态机 + fail-open 保守化（Redis 失效不产生重复副作用）。 */
class SideEffectLedgerTest {

    private static final String KEY = "exec/node#fingerprint";

    private final ConnectorRepository repo = mock(ConnectorRepository.class);
    private final DbSideEffectLedger ledger = new DbSideEffectLedger(repo);

    @Test
    void firstCallClaimsExecution() {
        when(repo.findSideEffect(KEY)).thenReturn(Optional.empty());
        when(repo.claimSideEffect(anyString(), anyString(), anyString(), anyString())).thenReturn(true);

        SideEffectLedger.LedgerResult r =
                ledger.acquire(KEY, "tenant", "conn", "charge");

        assertThat(r.decision()).isEqualTo(SideEffectLedger.Decision.PROCEED);
        verify(repo).claimSideEffect(KEY, "tenant", "conn", "charge");
    }

    @Test
    void expiredInProgressLeaseIsMarkedUnknownInsteadOfBlockingForever() {
        // AF3-19：进程崩溃后 IN_PROGRESS 租约过期，原子回收为 UNKNOWN，不再永久 CONN-INFLIGHT
        when(repo.findSideEffect(KEY)).thenReturn(Optional.of(new SideEffectRow(
                KEY, "tenant", "conn", "charge", "IN_PROGRESS", null, null)));
        when(repo.expireStaleInProgress(KEY)).thenReturn(1);

        SideEffectLedger.LedgerResult r =
                ledger.acquire(KEY, "tenant", "conn", "charge");

        assertThat(r.decision()).isEqualTo(SideEffectLedger.Decision.UNKNOWN_NEEDS_RECONCILIATION);
        verify(repo).expireStaleInProgress(KEY);
    }

    @Test
    void liveInProgressLeaseStillReturnsInFlight() {
        when(repo.findSideEffect(KEY)).thenReturn(Optional.of(new SideEffectRow(
                KEY, "tenant", "conn", "charge", "IN_PROGRESS", null, null)));
        when(repo.expireStaleInProgress(KEY)).thenReturn(0);

        SideEffectLedger.LedgerResult r =
                ledger.acquire(KEY, "tenant", "conn", "charge");

        assertThat(r.decision()).isEqualTo(SideEffectLedger.Decision.IN_FLIGHT);
    }

    @Test
    void completedResultIsReusedWithoutNewExternalCall() {
        when(repo.findSideEffect(KEY)).thenReturn(Optional.of(new SideEffectRow(
                KEY, "tenant", "conn", "charge", "COMPLETED", "{\"txn\":\"T-1\"}", null)));

        SideEffectLedger.LedgerResult r =
                ledger.acquire(KEY, "tenant", "conn", "charge");

        assertThat(r.decision()).isEqualTo(SideEffectLedger.Decision.REUSE_RESULT);
        assertThat(r.result()).containsEntry("txn", "T-1");
        // 已完成：不得再次占位出网
        verify(repo, never()).claimSideEffect(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void unknownResultIsRejectedNotReplayed() {
        when(repo.findSideEffect(KEY)).thenReturn(Optional.of(new SideEffectRow(
                KEY, "tenant", "conn", "charge", "UNKNOWN", null, "CONN-TIMEOUT")));

        SideEffectLedger.LedgerResult r =
                ledger.acquire(KEY, "tenant", "conn", "charge");

        assertThat(r.decision())
                .isEqualTo(SideEffectLedger.Decision.UNKNOWN_NEEDS_RECONCILIATION);
        verify(repo, never()).claimSideEffect(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void inProgressByAnotherWorkerBacksOff() {
        when(repo.findSideEffect(KEY)).thenReturn(Optional.of(new SideEffectRow(
                KEY, "tenant", "conn", "charge", "IN_PROGRESS", null, null)));

        SideEffectLedger.LedgerResult r =
                ledger.acquire(KEY, "tenant", "conn", "charge");

        assertThat(r.decision()).isEqualTo(SideEffectLedger.Decision.IN_FLIGHT);
    }

    @Test
    void dbUnavailableFailsClosedWithoutReplay() {
        when(repo.findSideEffect(KEY)).thenThrow(new RuntimeException("db down"));

        SideEffectLedger.LedgerResult r =
                ledger.acquire(KEY, "tenant", "conn", "charge");

        // DB 不可用（对应 Redis 也失效的保守窗口）：宁可瞬时失败，绝不静默放行重放
        assertThat(r.decision()).isEqualTo(SideEffectLedger.Decision.IN_FLIGHT);
        verify(repo, never()).claimSideEffect(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void claimLostRaceReReadsWinnerResult() {
        when(repo.findSideEffect(KEY))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(new SideEffectRow(
                        KEY, "tenant", "conn", "charge", "COMPLETED", "{\"ok\":1}", null)));
        when(repo.claimSideEffect(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(false); // 另一个 worker 抢先占位

        SideEffectLedger.LedgerResult r =
                ledger.acquire(KEY, "tenant", "conn", "charge");

        assertThat(r.decision()).isEqualTo(SideEffectLedger.Decision.REUSE_RESULT);
        assertThat(r.result()).containsEntry("ok", 1);
    }

    @Test
    void completesAndMarksUnknown() {
        ledger.complete(KEY, "{\"txn\":\"T-2\"}");
        verify(repo).completeSideEffect(KEY, "{\"txn\":\"T-2\"}");

        ledger.markUnknown(KEY, "CONN-TIMEOUT");
        verify(repo).markSideEffectUnknown(KEY, "CONN-TIMEOUT");
    }

    @Test
    void noOpLedgerAlwaysProceedsForLegacyTests() {
        SideEffectLedger noop = new NoOpSideEffectLedger();
        assertThat(noop.acquire(KEY, "t", "c", "o").decision())
                .isEqualTo(SideEffectLedger.Decision.PROCEED);
        noop.complete(KEY, "{}");
        noop.markUnknown(KEY, "x");
        assertThat(Map.of()).isEmpty(); // 仅确保无异常
    }
}
