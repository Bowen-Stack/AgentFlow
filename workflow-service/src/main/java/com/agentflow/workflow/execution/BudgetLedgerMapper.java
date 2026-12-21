package com.agentflow.workflow.execution;

import com.agentflow.common.billing.BillingPeriod;
import java.util.List;
import java.util.Optional;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 成本中心账本（budget_ledger）：按租户 + 账期累加调用数与 token 消耗。
 *
 * <p> 起账本分两组数字：
 * <ul>
 *   <li>{@code calls_used / tokens_used}：已经结算的真实消耗（投影器按 NodeCompleted 累加）；</li>
 *   <li>{@code reserved_calls / reserved_tokens}：创建执行/试跑时在同一事务里原子预占的额度，
 *       执行落终态或派发失败后释放。额度判定一律看「已结算 + 在途预占」。</li>
 * </ul>
 * 每次预占/累加都会为租户及其所有祖先空间各更新一行，因此子空间的消耗计入上级空间的额度，
 * 上级空间的限额对子空间生效。
 */
@Mapper
public interface BudgetLedgerMapper {

    /**
     * 账期唯一来源（/ 不变量 I5）：默认 Asia/Shanghai 的 yyyy-MM，时区由
     * {@code agentflow.billing.timezone} 统一配置。
     *
     * <p>SQL 里的 {@code DATE_FORMAT(NOW(3),'%Y-%m')} 按数据库时区算，与 Java 侧
     * 在跨月边界会分裂成两个月账本：月度额度硬约束查空账本失效、用量少算。因此
     * period 一律由 Java 算好后作为参数传给 SQL，禁止 SQL 再碰 NOW。
     */
    static String currentPeriod() {
        return BillingPeriod.currentPeriod();
    }

    /**
     * 兼容旧调用：按执行所属租户累加（只更新该租户一行，不含祖先）。
     * 新代码请使用 {@link BudgetService#accrueNode} 走完整租户链。
     */
    @Update("INSERT INTO budget_ledger (tenant_id, period, calls_used, tokens_used,"
            + " limit_calls, limit_tokens)"
            + " SELECT e.tenant_id, #{period}, 1, #{tokens},"
            + " COALESCE((SELECT tl.call_limit FROM tenant_limit tl WHERE tl.tenant_id = e.tenant_id),"
            + " #{limitCalls}),"
            + " COALESCE((SELECT tl.token_limit FROM tenant_limit tl WHERE tl.tenant_id = e.tenant_id),"
            + " #{limitTokens})"
            + " FROM workflow_execution e WHERE e.id = #{executionId}"
            + " ON DUPLICATE KEY UPDATE calls_used = calls_used + 1,"
            + " tokens_used = tokens_used + #{tokens}")
    int accrue(@Param("executionId") String executionId, @Param("period") String period,
               @Param("tokens") int tokens, @Param("limitCalls") int limitCalls,
               @Param("limitTokens") long limitTokens);

    /**
     * 按租户直接累加（结算实际用量）：无误时初始化账本行。
     * 限额优先取 tenant_limit（管理员为该租户设置的独立限额），否则用全局默认配置。
     */
    @Update("INSERT INTO budget_ledger (tenant_id, period, calls_used, tokens_used,"
            + " reserved_calls, reserved_tokens, limit_calls, limit_tokens)"
            + " VALUES (#{tenantId}, #{period}, #{calls}, #{tokens}, 0, 0,"
            + " COALESCE((SELECT tl.call_limit FROM tenant_limit tl WHERE tl.tenant_id = #{tenantId}),"
            + " #{limitCalls}),"
            + " COALESCE((SELECT tl.token_limit FROM tenant_limit tl WHERE tl.tenant_id = #{tenantId}),"
            + " #{limitTokens}))"
            + " ON DUPLICATE KEY UPDATE calls_used = calls_used + #{calls},"
            + " tokens_used = tokens_used + #{tokens}")
    int accrueByTenant(@Param("tenantId") String tenantId, @Param("period") String period,
                       @Param("calls") int calls, @Param("tokens") int tokens,
                       @Param("limitCalls") int limitCalls,
                       @Param("limitTokens") long limitTokens);

    /**
     * 无记录时按「租户独立限额 → 全局默认」初始化当月账本行。
     * 用 INSERT IGNORE：并发首次预占只有一个插入成功，其余看到已存在的行。
     */
    @Insert("INSERT IGNORE INTO budget_ledger (tenant_id, period, calls_used, tokens_used,"
            + " reserved_calls, reserved_tokens, limit_calls, limit_tokens)"
            + " VALUES (#{tenantId}, #{period}, 0, 0, 0, 0,"
            + " COALESCE((SELECT tl.call_limit FROM tenant_limit tl WHERE tl.tenant_id = #{tenantId}),"
            + " #{defaultCallLimit}),"
            + " COALESCE((SELECT tl.token_limit FROM tenant_limit tl WHERE tl.tenant_id = #{tenantId}),"
            + " #{defaultTokenLimit}))")
    int ensureRow(@Param("tenantId") String tenantId, @Param("period") String period,
                  @Param("defaultCallLimit") int defaultCallLimit,
                  @Param("defaultTokenLimit") long defaultTokenLimit);

    /**
     * 原子预占：一条 UPDATE 同时完成「检查限额 + 扣减可用额度」。
     * 返回 0 说明行不存在或已到顶；调用方先 ensureRow 再重试（行不存在与额度不足分开判断）。
     * 限额语义：{@code -1} 表示该维度不限额；{@code 0} 表示额度为零（禁止）。
     * 旧口径把 0 当不限，管理员“清零止血”反而放开额度，故改为只有负数是不限。
     */
    @Update("UPDATE budget_ledger"
            + " SET reserved_calls = reserved_calls + #{calls},"
            + " reserved_tokens = reserved_tokens + #{tokens}"
            + " WHERE tenant_id = #{tenantId} AND period = #{period}"
            + " AND (limit_calls < 0 OR calls_used + reserved_calls + #{calls} <= limit_calls)"
            + " AND (limit_tokens < 0 OR tokens_used + reserved_tokens + #{tokens} <= limit_tokens)")
    int reserve(@Param("tenantId") String tenantId, @Param("period") String period,
                @Param("calls") int calls, @Param("tokens") long tokens);

    /** 释放预占（结算/派发失败/试跑结束）；GREATEST 防止异常路径把预占减成负数。 */
    @Update("UPDATE budget_ledger"
            + " SET reserved_calls = GREATEST(0, reserved_calls - #{calls}),"
            + " reserved_tokens = GREATEST(0, reserved_tokens - #{tokens})"
            + " WHERE tenant_id = #{tenantId} AND period = #{period}")
    int release(@Param("tenantId") String tenantId, @Param("period") String period,
                @Param("calls") int calls, @Param("tokens") long tokens);

    /** 管理员设置/修改租户独立限额（-1 表示不限，0 表示禁止）；下一次建账本行与当月已有行都使用它。 */
    @Insert("INSERT INTO tenant_limit (tenant_id, call_limit, token_limit, updated_by)"
            + " VALUES (#{tenantId}, #{callLimit}, #{tokenLimit}, #{updatedBy})"
            + " ON DUPLICATE KEY UPDATE call_limit = VALUES(call_limit),"
            + " token_limit = VALUES(token_limit), updated_by = VALUES(updated_by)")
    int upsertTenantLimit(@Param("tenantId") String tenantId, @Param("callLimit") int callLimit,
                          @Param("tokenLimit") long tokenLimit,
                          @Param("updatedBy") String updatedBy);

    /** 修改限额后同步当月已存在的账本行（0 行由调用方决定是否补建）。 */
    @Update("UPDATE budget_ledger SET limit_calls = #{callLimit}, limit_tokens = #{tokenLimit}"
            + " WHERE tenant_id = #{tenantId} AND period = #{period}")
    int syncPeriodLimit(@Param("tenantId") String tenantId, @Param("period") String period,
                        @Param("callLimit") int callLimit,
                        @Param("tokenLimit") long tokenLimit);

    @Select("SELECT tenant_id AS tenantId, period, calls_used AS callsUsed,"
            + " tokens_used AS tokensUsed, limit_calls AS limitCalls,"
            + " limit_tokens AS limitTokens, reserved_calls AS reservedCalls,"
            + " reserved_tokens AS reservedTokens FROM budget_ledger WHERE period = #{period}"
            + " ORDER BY tenant_id")
    List<BudgetLedgerRow> listByPeriod(@Param("period") String period);

    @Select("SELECT tenant_id AS tenantId, period, calls_used AS callsUsed,"
            + " tokens_used AS tokensUsed, limit_calls AS limitCalls,"
            + " limit_tokens AS limitTokens, reserved_calls AS reservedCalls,"
            + " reserved_tokens AS reservedTokens FROM budget_ledger"
            + " WHERE tenant_id = #{tenantId} AND period = #{period}")
    Optional<BudgetLedgerRow> find(@Param("tenantId") String tenantId,
                                   @Param("period") String period);

    record BudgetLedgerRow(String tenantId, String period, int callsUsed, long tokensUsed,
                           int limitCalls, long limitTokens, int reservedCalls,
                           long reservedTokens) {
        /** 兼容旧构造（测试/历史调用）：reserved 视为 0。 */
        public BudgetLedgerRow(String tenantId, String period, int callsUsed, long tokensUsed,
                               int limitCalls, long limitTokens) {
            this(tenantId, period, callsUsed, tokensUsed, limitCalls, limitTokens, 0, 0L);
        }
    }
}