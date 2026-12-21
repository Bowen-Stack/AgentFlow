package com.agentflow.workflow.execution;

import com.agentflow.common.billing.BillingPeriod;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.tenant.TenantTreePort;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 月度额度预占与结算。
 *
 * <p>口径：
 * <ul>
 *   <li>租户链 = 当前空间 → 父 → … → 根（最多 8 层）。预占、结算与实际累加都作用到链上
 *       每一层，因此子空间的执行计入所有上级空间，上级空间的限额对它生效。</li>
 *   <li>预占在创建执行的同一个数据库事务里完成（{@link ExecutionSlotClaimer} 的短事务），
 *       任何一层额度不足就抛 {@code WF-BUDGET-001}，事务整体回滚，不会留下半条预占或执行行。</li>
 *   <li>结算只释放预占（{@code reserved_*}），真实用量由 NodeCompleted / 试跑明细照常累加进
 *       {@code calls_used / tokens_used}，两组数字互不重叠，不会重复扣减。</li>
 *   <li>{@link BudgetReservationMapper#settle} 是带 {@code status='ACTIVE'} 条件的原子更新，
 *       重复终态事件或并发结算最多只有一次生效。</li>
 * </ul>
 */
@Service
public class BudgetService {

    private static final Logger log = LoggerFactory.getLogger(BudgetService.class);
    private static final int MAX_DEPTH = 8;
    /** 预占时每个执行至少占用 1 次调用。 */
    static final int RESERVED_CALLS = 1;

    private final BudgetLedgerMapper budgets;
    private final BudgetReservationMapper reservations;
    private final TenantTreePort tenantTree;
    private final int defaultCallLimit;
    private final long defaultTokenLimit;
    private final long reserveTokensPerCall;

    @Autowired
    public BudgetService(BudgetLedgerMapper budgets, BudgetReservationMapper reservations,
                         TenantTreePort tenantTree,
                         @Value("${agentflow.tenant.monthly-call-limit:10000}") int callLimit,
                         @Value("${agentflow.tenant.monthly-token-limit:50000}")
                         long tokenLimit,
                         @Value("${agentflow.tenant.reserve-tokens-per-execution:1000}")
                         long reserveTokensPerCall) {
        this.budgets = budgets;
        this.reservations = reservations;
        this.tenantTree = tenantTree;
        this.defaultCallLimit = callLimit;
        this.defaultTokenLimit = tokenLimit;
        this.reserveTokensPerCall = Math.max(0L, reserveTokensPerCall);
    }

    /** 试跑/单测友好：默认预占 token 与全局默认。 */
    public BudgetService(BudgetLedgerMapper budgets, BudgetReservationMapper reservations,
                         TenantTreePort tenantTree, int callLimit, long tokenLimit) {
        this(budgets, reservations, tenantTree, callLimit, tokenLimit, 1_000);
    }

    /** 一次预占的句柄。{@code tokens} 是本次执行实际拿到的 token 预算上限（已按剩余额度钳制）。 */
    public record Reservation(String id, String tenantId, String period, int calls, long tokens) {
    }

    /**
     * 为正式执行预占额度。必须在创建执行行的同一事务内调用。
     *
     * @param executionId 执行 id（预占 id 派生为 {@code exec:<executionId>}）
     * @throws BusinessException {@code WF-BUDGET-001} 当任一作用域额度不足
     */
    @Transactional
    public Reservation reserveExecution(String tenantId, String executionId, String period) {
        return reserve(tenantId, "exec:" + executionId, "EXECUTION", executionId, period,
                reserveTokensPerCall, false);
    }

    /**
     * 为正式执行按「本次执行的最大 token 预算」预占额度。
     *
     * <p>与旧口径的区别：旧实现无论执行预算多大都只预占固定 {@code reserveTokensPerCall}
     * （默认 1000），导致「预占 + 已用」远小于实际可发生的消耗，并发或临界的单次执行都能
     * 突破月度上限。新口径把 {@code requestedTokenBudget} 钳制到租户链上最小剩余额度后
     * 整额预占；引擎下发的 {@code policy.tokenBudget} 也使用同一数值，因此任何时刻
     * 「已结算 + 在途预占」都不会超过限额。
     *
     * @return 预占句柄；{@code tokens} 即本次执行生效的 token 预算上限（可能小于请求值）
     * @throws BusinessException {@code WF-BUDGET-001} 当任一作用域额度不足或剩余额度为 0
     */
    @Transactional
    public Reservation reserveExecution(String tenantId, String executionId, String period,
                                        long requestedTokenBudget) {
        return reserve(tenantId, "exec:" + executionId, "EXECUTION", executionId, period,
                requestedTokenBudget, true);
    }

    /** 为单节点试跑预占额度（试跑没有执行行，用独立预占 id）。 */
    @Transactional
    public Reservation reservePreview(String tenantId, String reservationId, String period) {
        return reserve(tenantId, "preview:" + reservationId, "PREVIEW", null, period,
                reserveTokensPerCall, false);
    }

    /** 为单节点试跑按 agent 授权使用的 token 预算整额预占（与正式执行同口径）。 */
    @Transactional
    public Reservation reservePreview(String tenantId, String reservationId, String period,
                                      long requestedTokenBudget) {
        return reserve(tenantId, "preview:" + reservationId, "PREVIEW", null, period,
                requestedTokenBudget, true);
    }

    private Reservation reserve(String tenantId, String id, String kind, String executionId,
                                String period, long requestedTokens, boolean clampToRemaining) {
        long tokens = Math.max(0L, requestedTokens);
        List<String> chain = scopeChain(tenantId);
        if (clampToRemaining) {
            if (chain.isEmpty()) {
                throw new BusinessException(ErrorCode.WF_BUDGET_001, "monthly budget exhausted");
            }
            long remainingCap = Long.MAX_VALUE;
            for (String scope : chain) {
                budgets.ensureRow(scope, period, defaultCallLimit, defaultTokenLimit);
                var row = budgets.find(scope, period).orElse(null);
                if (row != null && row.limitTokens() >= 0) {
                    long remaining = row.limitTokens() - row.tokensUsed() - row.reservedTokens();
                    remainingCap = Math.min(remainingCap, remaining);
                }
            }
            tokens = Math.min(tokens, remainingCap);
            if (tokens <= 0) {
                throw new BusinessException(ErrorCode.WF_BUDGET_001, "monthly token budget exhausted");
            }
        }
        List<String> reserved = new ArrayList<>();
        for (String scope : chain) {
            // 行不存在时按「租户独立限额 → 全局默认」初始化；并发首占只有一个插入成功。
            if (!clampToRemaining) {
                budgets.ensureRow(scope, period, defaultCallLimit, defaultTokenLimit);
            }
            int updated = budgets.reserve(scope, period, RESERVED_CALLS, tokens);
            if (updated == 0) {
                // 显式补偿已预占的其它作用域，再抛出运行时异常让外层 @Transactional 回滚
                // 整个事务（包括已放行的执行行/其它写入）。
                for (String done : reserved) {
                    budgets.release(done, period, RESERVED_CALLS, tokens);
                }
                throw new BusinessException(ErrorCode.WF_BUDGET_001,
                        "monthly budget exhausted");
            }
            reserved.add(scope);
        }
        reservations.insert(new BudgetReservationMapper.ReservationRow(
                id, tenantId, period, kind, executionId, RESERVED_CALLS, tokens, "ACTIVE"));
        return new Reservation(id, tenantId, period, RESERVED_CALLS, tokens);
    }

    /** 释放预占（试跑结束用）。重复调用幂等。 */
    @Transactional
    public void settle(String reservationId) {
        if (reservationId == null) {
            return;
        }
        var row = reservations.findById(reservationId);
        if (row != null && "ACTIVE".equals(row.status())) {
            settleRow(row);
        }
    }

    /** 释放某次执行的全部在途预占（终态投影 / 派发失败 / 看护收口调用）。幂等。 */
    @Transactional
    public void settleExecution(String executionId) {
        if (executionId == null) {
            return;
        }
        var row = reservations.findActiveByExecution(executionId);
        if (row != null) {
            settleRow(row);
        }
    }

    private void settleRow(BudgetReservationMapper.ReservationRow row) {
        if (reservations.settle(row.id()) != 1) {
            return; // 另一个请求已经结算过
        }
        for (String scope : scopeChain(row.tenantId())) {
            budgets.release(scope, row.period(), row.reservedCalls(), row.reservedTokens());
        }
    }

    /**
     * 结算真实用量：按租户链每一层累加。
     *
     * @return false 当链解析失败（租户不存在），调用方决定是否忽略
     */
    @Transactional
    public boolean accrue(String tenantId, String period, int calls, int tokens) {
        int safeCalls = Math.max(calls, 0);
        int safeTokens = Math.max(tokens, 0);
        List<String> chain = scopeChain(tenantId);
        if (chain.isEmpty()) {
            log.warn("budget accrue skipped: tenant {} not found", tenantId);
            return false;
        }
        for (String scope : chain) {
            budgets.accrueByTenant(scope, period, safeCalls, safeTokens,
                    defaultCallLimit, defaultTokenLimit);
        }
        return true;
    }

    /** 释放超过 {@code ageHours} 仍未结算的孤儿预占（进程崩溃/事件丢失后的自愈）。 */
    @Transactional
    public int releaseStaleReservations(int ageHours, int batch) {
        Timestamp cutoff = Timestamp.from(Instant.now().minus(
                Math.max(ageHours, 1), ChronoUnit.HOURS));
        int released = 0;
        for (var row : reservations.findStaleActive(cutoff, Math.max(1, Math.min(batch, 500)))) {
            settleRow(row);
            released++;
        }
        return released;
    }

    /** 当前空间及所有祖先（去重、有界）。租户不存在时返回空表。 */
    public List<String> scopeChain(String tenantId) {
        List<String> chain = new ArrayList<>();
        String cursor = tenantId;
        java.util.Set<String> seen = new java.util.HashSet<>();
        while (cursor != null && !cursor.isBlank() && seen.add(cursor)
                && chain.size() < MAX_DEPTH) {
            TenantTreePort.TenantNode node = tenantTree.find(cursor);
            if (node == null) {
                if (chain.isEmpty()) {
                    return List.of();
                }
                break;
            }
            chain.add(node.id());
            cursor = node.parentId();
        }
        return Collections.unmodifiableList(chain);
    }

    public String currentPeriod() {
        return BillingPeriod.currentPeriod();
    }

    /** 管理员修改租户限额：写 tenant_limit，并同步当月已存在的账本行。 */
    @Transactional
    public void updateLimit(String tenantId, int callLimit, long tokenLimit, String actorId,
                            String period) {
        if (callLimit < -1 || tokenLimit < -1) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001,
                    "callLimit and tokenLimit must be >= -1 (-1 = unlimited, 0 = blocked)");
        }
        budgets.upsertTenantLimit(tenantId, callLimit, tokenLimit, actorId);
        budgets.ensureRow(tenantId, period, defaultCallLimit, defaultTokenLimit);
        budgets.syncPeriodLimit(tenantId, period, callLimit, tokenLimit);
    }
}