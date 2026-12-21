package com.agentflow.workflow.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.tenant.TenantTreePort;
import com.agentflow.workflow.workflow.WorkflowDefinitionMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 *  预算预占：并发边界（正好卡在额度上只有 N 个成功）、父子空间汇总、
 * 结算释放不重复扣减、修改限额同步当月账本。
 *
 * <p>用内存账本模拟 MySQL 条件 UPDATE 的原子性（synchronized reserve），验证服务层
 * 「预占 + 失败回滚 + 结算释放」的口径与租户链计算。
 */
class BudgetServiceTest {

    private static final String PERIOD = BudgetLedgerMapper.currentPeriod();

    private final Map<String, long[]> ledger = new ConcurrentHashMap<>();
    private final Map<String, long[]> limits = new ConcurrentHashMap<>();
    private final Map<String, BudgetReservationMapper.ReservationRow> reservations =
            new ConcurrentHashMap<>();
    private BudgetLedgerMapper budgets;
    private BudgetReservationMapper reservationMapper;
    private TenantTreePort tree;
    private BudgetService service;

    @BeforeEach
    void setUp() {
        budgets = mock(BudgetLedgerMapper.class);
        reservationMapper = mock(BudgetReservationMapper.class);
        tree = mock(TenantTreePort.class);
        when(tree.find("org")).thenReturn(new TenantTreePort.TenantNode("org", null, "ORG"));
        when(tree.find("space")).thenReturn(new TenantTreePort.TenantNode("space", "org", "SPACE"));
        when(tree.find("child")).thenReturn(new TenantTreePort.TenantNode("child", "space", "SPACE"));
        stubBudgetMapper();
        stubReservationMapper();
        service = new BudgetService(budgets, reservationMapper, tree, 10_000, 50_000L, 100L);
    }

    /** 内存账本：key = tenant|period，long[]{callsUsed, tokensUsed, reservedCalls, reservedTokens, limitCalls, limitTokens}。 */
    private void stubBudgetMapper() {
        when(budgets.ensureRow(anyString(), anyString(), anyInt(), anyLong())).thenAnswer(inv -> {
            String tenant = inv.getArgument(0);
            String period = inv.getArgument(1);
            long[] limit = limits.get(tenant);
            ledger.computeIfAbsent(tenant + "|" + period, k -> new long[] {
                    0, 0, 0, 0,
                    limit == null ? ((Number) inv.getArgument(2)).longValue() : limit[0],
                    limit == null ? ((Number) inv.getArgument(3)).longValue() : limit[1]});
            return 1;
        });
        when(budgets.reserve(anyString(), anyString(), anyInt(), anyLong())).thenAnswer(inv -> {
            String tenant = inv.getArgument(0);
            String period = inv.getArgument(1);
            int calls = inv.getArgument(2);
            long tokens = inv.getArgument(3);
            synchronized (ledger) {
                long[] row = ledger.get(tenant + "|" + period);
                if (row == null) {
                    return 0;
                }
                if (row[4] > 0 && row[0] + row[2] + calls > row[4]) {
                    return 0;
                }
                if (row[5] > 0 && row[1] + row[3] + tokens > row[5]) {
                    return 0;
                }
                row[2] += calls;
                row[3] += tokens;
                return 1;
            }
        });
        when(budgets.release(anyString(), anyString(), anyInt(), anyLong())).thenAnswer(inv -> {
            String tenant = inv.getArgument(0);
            String period = inv.getArgument(1);
            int calls = inv.getArgument(2);
            long tokens = inv.getArgument(3);
            synchronized (ledger) {
                long[] row = ledger.get(tenant + "|" + period);
                if (row != null) {
                    row[2] = Math.max(0, row[2] - calls);
                    row[3] = Math.max(0, row[3] - tokens);
                }
            }
            return 1;
        });
        when(budgets.accrueByTenant(anyString(), anyString(), anyInt(), anyInt(), anyInt(),
                anyLong())).thenAnswer(inv -> {
            String tenant = inv.getArgument(0);
            String period = inv.getArgument(1);
            int calls = inv.getArgument(2);
            int tokens = inv.getArgument(3);
            synchronized (ledger) {
                ledger.computeIfAbsent(tenant + "|" + period, k -> new long[] {
                        0, 0, 0, 0, ((Number) inv.getArgument(4)).longValue(),
                        ((Number) inv.getArgument(5)).longValue()});
                long[] row = ledger.get(tenant + "|" + period);
                row[0] += calls;
                row[1] += tokens;
            }
            return 1;
        });
        when(budgets.upsertTenantLimit(anyString(), anyInt(), anyLong(), anyString()))
                .thenAnswer(inv -> {
                    limits.put(inv.getArgument(0), new long[] {
                            ((Number) inv.getArgument(1)).longValue(),
                            ((Number) inv.getArgument(2)).longValue()});
                    return 1;
                });
        when(budgets.syncPeriodLimit(anyString(), anyString(), anyInt(), anyLong()))
                .thenAnswer(inv -> {
                    synchronized (ledger) {
                        long[] row = ledger.get(inv.getArgument(0) + "|" + inv.getArgument(1));
                        if (row != null) {
                            row[4] = ((Number) inv.getArgument(2)).longValue();
                            row[5] = ((Number) inv.getArgument(3)).longValue();
                        }
                    }
                    return 1;
                });
        when(budgets.find(anyString(), anyString())).thenAnswer(inv -> {
            long[] row = ledger.get(inv.getArgument(0) + "|" + inv.getArgument(1));
            if (row == null) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(new BudgetLedgerMapper.BudgetLedgerRow(
                    inv.getArgument(0), inv.getArgument(1), (int) row[0], row[1],
                    (int) row[4], row[5]));
        });
    }

    private void stubReservationMapper() {
        when(reservationMapper.insert(any())).thenAnswer(inv -> {
            var row = (BudgetReservationMapper.ReservationRow) inv.getArgument(0);
            reservations.put(row.id(), row);
            return 1;
        });
        when(reservationMapper.findById(anyString())).thenAnswer(inv ->
                reservations.get(inv.getArgument(0)));
        when(reservationMapper.findActiveByExecution(anyString())).thenAnswer(inv ->
                reservations.values().stream()
                        .filter(r -> "ACTIVE".equals(r.status())
                                && inv.getArgument(0).equals(r.executionId()))
                        .findFirst().orElse(null));
        when(reservationMapper.settle(anyString())).thenAnswer(inv -> {
            var row = reservations.get(inv.getArgument(0));
            if (row == null || !"ACTIVE".equals(row.status())) {
                return 0;
            }
            reservations.put(row.id(), new BudgetReservationMapper.ReservationRow(
                    row.id(), row.tenantId(), row.period(), row.kind(), row.executionId(),
                    row.reservedCalls(), row.reservedTokens(), "SETTLED"));
            return 1;
        });
    }

    private long[] row(String tenant) {
        return ledger.get(tenant + "|" + PERIOD);
    }

    /** 直接在账本里设置额度（模拟管理员已配置）。 */
    private void setLimit(String tenant, int calls, long tokens) {
        limits.put(tenant, new long[] {calls, tokens});
    }

    @Test
    void concurrentReservationsAtBoundaryOnlyAllowExactlyTheQuota() throws Exception {
        setLimit("space", 3, 50_000);
        setLimit("org", 100, 50_000);
        int threads = 12;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            int index = i;
            futures.add(pool.submit(() -> {
                try {
                    start.await();
                    service.reserveExecution("space", "exec-" + index, PERIOD);
                    ok.incrementAndGet();
                } catch (BusinessException e) {
                    if (e.errorCode() == ErrorCode.WF_BUDGET_001) {
                        rejected.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
        }
        start.countDown();
        for (Future<?> f : futures) {
            f.get(10, TimeUnit.SECONDS);
        }
        pool.shutdownNow();

        assertEquals(3, ok.get(), "3 次额度并发下只能有 3 个预占成功");
        assertEquals(threads - 3, rejected.get());
        assertEquals(3, row("space")[2], "reserved_calls 必须正好等于成功数");
        assertEquals(3, row("org")[2], "父空间同样只计入 3 次");
    }

    @Test
    void childReservationCountsAgainstAncestorLimitAndSettlementReleasesBoth() {
        setLimit("org", 1, 50_000);       // 上级只有 1 次
        setLimit("space", 10, 50_000);
        setLimit("child", 10, 50_000);

        service.reserveExecution("child", "exec-1", PERIOD);

        assertEquals(1, row("child")[2]);
        assertEquals(1, row("space")[2]);
        assertEquals(1, row("org")[2], "子空间执行必须计入所有祖先空间");

        var second = assertThrows(BusinessException.class,
                () -> service.reserveExecution("child", "exec-2", PERIOD));
        assertEquals(ErrorCode.WF_BUDGET_001, second.errorCode(),
                "上级空间限额必须对子空间生效");

        service.settleExecution("exec-1");
        assertEquals(0, row("child")[2]);
        assertEquals(0, row("space")[2]);
        assertEquals(0, row("org")[2]);

        // 重复结算幂等：不会把预占减成负数或再次释放
        service.settleExecution("exec-1");
        assertEquals(0, row("child")[2]);

        // 释放后额度恢复，可再次预占
        service.reserveExecution("child", "exec-3", PERIOD);
        assertEquals(1, row("org")[2]);
    }

    @Test
    void actualUsageAccruesToEveryScopeAndDoesNotTouchReservation() {
        setLimit("org", 100, 50_000);
        service.reserveExecution("child", "exec-1", PERIOD);
        boolean ok = service.accrue("child", PERIOD, 2, 150);
        assertTrue(ok);

        assertEquals(2, row("child")[0]);
        assertEquals(2, row("space")[0]);
        assertEquals(2, row("org")[0]);
        assertEquals(150, row("child")[1]);
        assertEquals(150, row("org")[1]);
        assertEquals(1, row("child")[2], "真实用量与预占分开记，不重复扣减");

        service.settleExecution("exec-1");
        assertEquals(2, row("child")[0], "结算只释放预占，不回退实际用量");
        assertEquals(150, row("child")[1]);
    }

    @Test
    void samplingTokensWithoutCallAccrualStillEnforceCallQuota() {
        setLimit("space", 2, 50_000);
        setLimit("org", 2, 50_000);
        // 先建账本行（按租户限额初始化）；预占后立刻结算释放
        service.reserveExecution("child", "exec-seed", PERIOD);
        service.settleExecution("exec-seed");

        // 月度调用口径 = 完成的节点调用次数；sampling 只累计 token，不占用调用次数
        service.accrue("child", PERIOD, 0, 500);
        assertEquals(0, row("space")[0], "sampling token 不得增加 calls_used");
        assertEquals(500, row("space")[1]);
        assertEquals(500, row("org")[1]);

        // 节点调用仍按次累计并受月度调用上限约束（limit=2）
        service.accrue("child", PERIOD, 1, 10);
        service.accrue("child", PERIOD, 1, 10);
        assertEquals(2, row("space")[0]);
        assertEquals(2, row("org")[0]);

        // 已用满 2 次调用：在新的预占 +1 时被拒，按调用次数限额仍然成立
        var rejected = assertThrows(BusinessException.class,
                () -> service.reserveExecution("child", "exec-over-call-limit", PERIOD));
        assertEquals(ErrorCode.WF_BUDGET_001, rejected.errorCode());
    }

    @Test
    void previewReservesAndSettlesWithTheSameCheck() {
        setLimit("space", 1, 50_000);
        BudgetService.Reservation reservation =
                service.reservePreview("space", "preview-1", PERIOD);
        assertEquals("preview:preview-1", reservation.id());
        assertEquals(1, row("space")[2]);

        var rejected = assertThrows(BusinessException.class,
                () -> service.reservePreview("space", "preview-2", PERIOD));
        assertEquals(ErrorCode.WF_BUDGET_001, rejected.errorCode());

        service.settle("preview:preview-1");
        assertEquals(0, row("space")[2]);
        service.settle("preview:preview-1");
        assertEquals(0, row("space")[2]);
    }

    @Test
    void updatingLimitSyncsCurrentPeriodLedgerRow() {
        service.reserveExecution("space", "exec-1", PERIOD);
        assertEquals(10_000, row("space")[4]);

        service.updateLimit("space", 2, 4_000, "admin-1", PERIOD);

        assertEquals(2, row("space")[4]);
        assertEquals(4_000, row("space")[5]);
        // 新限额立即生效：已预占 1 次，再预占 1 次成功，第 3 次被拒
        service.reserveExecution("space", "exec-2", PERIOD);
        var rejected = assertThrows(BusinessException.class,
                () -> service.reserveExecution("space", "exec-3", PERIOD));
        assertEquals(ErrorCode.WF_BUDGET_001, rejected.errorCode());
    }

    @Test
    void claimerReservesInsideTransactionAndRejectsWithoutInsertWhenBudgetExhausted() {
        WorkflowDefinitionMapper definitions = mock(WorkflowDefinitionMapper.class);
        WorkflowExecutionMapper executions = mock(WorkflowExecutionMapper.class);
        BudgetService budget = mock(BudgetService.class);
        ExecutionSlotClaimer claimer = new ExecutionSlotClaimer(definitions, executions, budget);
        // 预占改为按「本次执行 token 预算」整额预占（4 参数）
        when(budget.reserveExecution(anyString(), anyString(), anyString(), anyLong()))
                .thenThrow(new BusinessException(ErrorCode.WF_BUDGET_001, "exhausted"));
        var candidate = new WorkflowExecutionMapper.ExecutionRow(0L, "exec-x", "def-1", "v1",
                "space", "user", "PENDING", "idem-12345678", "trace", 1000, 10, null,
                0, 0, null, null, null, null, null);

        var error = assertThrows(BusinessException.class,
                () -> claimer.claim(candidate, 0));

        assertEquals(ErrorCode.WF_BUDGET_001, error.errorCode());
        verify(executions, never()).insert(any());
        assertFalse(reservations.containsKey("exec:exec-x"));
        verify(budget).reserveExecution("space", "exec-x", PERIOD, 1000L);
    }
}