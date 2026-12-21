package com.agentflow.workflow.execution;

import com.agentflow.workflow.workflow.WorkflowDefinitionMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 执行派发的并发上限领取器。
 *
 * <p>把「锁定义行 + 重查幂等 + 数活跃 + 原子预占预算 + 插入」收进一个短事务：先对
 * workflow_definition 行加 FOR UPDATE 锁，同一 definition 的并发派发因此在锁上串行——
 * 后到者拿到锁时前一事务已经提交，countActive 数到的是包含前一条 PENDING 的最新值，
 * 据此决定是否超限。这样 count 与 insert 之间不再有 check-then-act 窗口。
 *
 * <p> 起，月度预算也在同一事务里 {@link BudgetService#reserveExecution 原子预占}
 * （租户及其所有祖先空间各预占一次）：额度不足直接抛 {@code WF-BUDGET-001}，
 * 事务整体回滚，不会留下「检查通过但没额度」的执行行。派发引擎的网络调用仍留在事务外，
 * 避免长事务。
 *
 * <p>单独成 Bean 而非 {@code ExecutionService} 内部方法：Spring 的 {@code @Transactional}
 * 走代理，同类自调用会绕过事务（同 {@code OutboxClaimer} 的处理）。
 */
@Component
public class ExecutionSlotClaimer {

    private final WorkflowDefinitionMapper definitions;
    private final WorkflowExecutionMapper executions;
    /** 旧单测/手工构造不注入时退化为不检查预算；Spring 装配一定注入。 */
    private final BudgetService budgets;

    public ExecutionSlotClaimer(WorkflowDefinitionMapper definitions,
                                WorkflowExecutionMapper executions) {
        this(definitions, executions, null);
    }

    @Autowired
    public ExecutionSlotClaimer(WorkflowDefinitionMapper definitions,
                                WorkflowExecutionMapper executions,
                                BudgetService budgets) {
        this.definitions = definitions;
        this.executions = executions;
        this.budgets = budgets;
    }

    /** 领取结果：INSERTED=新占坑；REPLAY=幂等命中；CONFLICT=同键不同参数；LIMIT_REACHED=并发已满。 */
    public enum Outcome {
        INSERTED, REPLAY, CONFLICT, LIMIT_REACHED
    }

    public record ClaimResult(Outcome outcome, WorkflowExecutionMapper.ExecutionRow row,
                              Integer effectiveTokenBudget) {
        static ClaimResult inserted(int tokenBudget) {
            return new ClaimResult(Outcome.INSERTED, null, tokenBudget);
        }

        static ClaimResult replay(WorkflowExecutionMapper.ExecutionRow row) {
            return new ClaimResult(Outcome.REPLAY, row, null);
        }

        static ClaimResult limitReached() {
            return new ClaimResult(Outcome.LIMIT_REACHED, null, null);
        }

        static ClaimResult conflict() {
            return new ClaimResult(Outcome.CONFLICT, null, null);
        }
    }

    /**
     * 短事务：串行化地判定并发上限、预占月度预算并落一行 PENDING。
     *
     * @param candidate 待插入的执行行（id 已由调用方生成）
     * @param maxConcurrent 并发上限，0 = 不限
     * @throws com.agentflow.common.error.BusinessException {@code WF-BUDGET-001} 额度不足
     */
    @Transactional
    public ClaimResult claim(WorkflowExecutionMapper.ExecutionRow candidate, int maxConcurrent) {
        // 1. 锁定义行：同一工作流的派发在此排队，锁持有到本方法提交。
        definitions.lockForUpdate(candidate.definitionId());

        // 2. 锁内重查幂等：等锁期间同键请求可能已插入并提交，必须让位给原结果；
        //    同键但请求参数摘要不同则是冲突（409），不能把旧结果当成本次请求的结果。
        var replayed = executions.findByIdempotency(
                candidate.tenantId(), candidate.definitionId(), candidate.idempotencyKey());
        if (replayed != null) {
            return digestConflict(candidate, replayed)
                    ? ClaimResult.conflict() : ClaimResult.replay(replayed);
        }

        // 3. 锁内 count：此刻同一 definition 的其它派发都在锁外等待，数字稳定。
        if (maxConcurrent > 0
                && executions.countActive(candidate.definitionId()) >= maxConcurrent) {
            return ClaimResult.limitReached();
        }

        // 4. 原子预占月度预算（租户 + 全部祖先空间）。额度不足抛出并回滚整个事务。
        //    按本次执行的最大 token 预算整额预占，并钳制到链上最小剩余额度；
        //    effectiveBudget 同时用于执行行与下发给引擎的 policy.tokenBudget，口径一致。
        int requestedBudget = candidate.tokenBudget() == null ? 0 : candidate.tokenBudget();
        int effectiveBudget = requestedBudget;
        var row = candidate;
        if (budgets != null) {
            var reservation = budgets.reserveExecution(candidate.tenantId(), candidate.id(),
                    BudgetLedgerMapper.currentPeriod(), requestedBudget);
            effectiveBudget = (int) Math.min(Integer.MAX_VALUE, reservation.tokens());
            row = withTokenBudget(candidate, effectiveBudget);
        }

        // 5. 插入；唯一键 uq_we_tenant_def_idem（租户+工作流+幂等键）是并发同键的最后兜底。
        try {
            executions.insert(row);
        } catch (DuplicateKeyException e) {
            // 极少数绕过定义行锁的同键插入：释放刚才的预占并走幂等回放。
            if (budgets != null) {
                budgets.settle("exec:" + candidate.id());
            }
            var existing = executions.findByIdempotency(
                    candidate.tenantId(), candidate.definitionId(), candidate.idempotencyKey());
            if (existing == null) {
                throw e;
            }
            return digestConflict(candidate, existing)
                    ? ClaimResult.conflict() : ClaimResult.replay(existing);
        }
        return ClaimResult.inserted(effectiveBudget);
    }

    private static WorkflowExecutionMapper.ExecutionRow withTokenBudget(
            WorkflowExecutionMapper.ExecutionRow r, int tokenBudget) {
        return new WorkflowExecutionMapper.ExecutionRow(r.seq(), r.id(), r.definitionId(),
                r.versionId(), r.tenantId(), r.triggeredBy(), r.status(), r.idempotencyKey(),
                r.traceId(), tokenBudget, r.maxSteps(), r.deadlineAt(), r.tokenUsed(),
                r.stepsUsed(), r.errorCode(), r.startedAt(), r.finishedAt(), r.createdAt(),
                r.requestDigest());
    }

    /**
     * 迁移前的历史执行没有摘要（null），不能拿来判冲突，继续按幂等回放兼容；
     * 只有双方都有摘要且不一致才是同键不同参数。
     */
    static boolean digestConflict(WorkflowExecutionMapper.ExecutionRow candidate,
                                  WorkflowExecutionMapper.ExecutionRow existing) {
        return digestConflict(existing, candidate.requestDigest());
    }

    static boolean digestConflict(WorkflowExecutionMapper.ExecutionRow existing,
                                  String candidateDigest) {
        return candidateDigest != null && existing != null && existing.requestDigest() != null
                && !candidateDigest.equals(existing.requestDigest());
    }
}