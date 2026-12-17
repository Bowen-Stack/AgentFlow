package com.agentflow.workflow.execution;

import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 成本中心账本（budget_ledger）：按租户 + 账期累加调用数与 token 消耗。
 * 累加由投影器在 NodeCompleted 事件上驱动，与游标推进同事务，故事件重放不会重复计数。
 */
@Mapper
public interface BudgetLedgerMapper {

    /**
     * 账期唯一来源（/ 不变量 I5）：Asia/Shanghai 的 yyyy-MM。
     *
     * <p>SQL 里的 {@code DATE_FORMAT(NOW(3),'%Y-%m')} 按数据库时区算，与 Java 侧
     * （Asia/Shanghai）在跨月边界会分裂成两个月账本：月度额度硬约束查空账本失效、
     * 用量少算。因此 period 一律由 Java 算好后作为参数传给 SQL，禁止 SQL 再碰 NOW。
     */
    static String currentPeriod() {
        return YearMonth.now(ZoneId.of("Asia/Shanghai")).toString();
    }

    @Update("INSERT INTO budget_ledger (tenant_id, period, calls_used, tokens_used,"
            + " limit_calls, limit_tokens)"
            + " SELECT e.tenant_id, #{period}, 1, #{tokens},"
            + " #{limitCalls}, #{limitTokens}"
            + " FROM workflow_execution e WHERE e.id = #{executionId}"
            + " ON DUPLICATE KEY UPDATE calls_used = calls_used + 1,"
            + " tokens_used = tokens_used + #{tokens}")
    int accrue(@Param("executionId") String executionId, @Param("period") String period,
               @Param("tokens") int tokens, @Param("limitCalls") int limitCalls,
               @Param("limitTokens") long limitTokens);

    /**
     * 按租户直接累加（试跑用）：试跑没有 workflow_execution 行，{@link #accrue} 会静默插不进任何东西。
     *
     * <p>仍然走同一个账本与同一个账期口径，所以「本月已用」是执行 + 试跑的真实合计。
     */
    @Update("INSERT INTO budget_ledger (tenant_id, period, calls_used, tokens_used,"
            + " limit_calls, limit_tokens)"
            + " VALUES (#{tenantId}, #{period}, #{calls}, #{tokens},"
            + " #{limitCalls}, #{limitTokens})"
            + " ON DUPLICATE KEY UPDATE calls_used = calls_used + #{calls},"
            + " tokens_used = tokens_used + #{tokens}")
    int accrueByTenant(@Param("tenantId") String tenantId, @Param("period") String period,
                       @Param("calls") int calls, @Param("tokens") int tokens,
                       @Param("limitCalls") int limitCalls,
                       @Param("limitTokens") long limitTokens);

    @Select("SELECT tenant_id AS tenantId, period, calls_used AS callsUsed,"
            + " tokens_used AS tokensUsed, limit_calls AS limitCalls,"
            + " limit_tokens AS limitTokens FROM budget_ledger WHERE period = #{period}"
            + " ORDER BY tenant_id")
    List<BudgetLedgerRow> listByPeriod(@Param("period") String period);

    @Select("SELECT tenant_id AS tenantId, period, calls_used AS callsUsed,"
            + " tokens_used AS tokensUsed, limit_calls AS limitCalls,"
            + " limit_tokens AS limitTokens FROM budget_ledger"
            + " WHERE tenant_id = #{tenantId} AND period = #{period}")
    Optional<BudgetLedgerRow> find(@Param("tenantId") String tenantId,
                                   @Param("period") String period);

    record BudgetLedgerRow(String tenantId, String period, int callsUsed, long tokensUsed,
                           int limitCalls, long limitTokens) {
    }
}
