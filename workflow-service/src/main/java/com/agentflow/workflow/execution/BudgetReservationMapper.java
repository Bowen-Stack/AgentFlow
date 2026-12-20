package com.agentflow.workflow.execution;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** budget_reservation：执行/试跑的额度预占记录（V029）。 */
@Mapper
public interface BudgetReservationMapper {

    @Insert("INSERT INTO budget_reservation (id, tenant_id, period, kind, execution_id,"
            + " reserved_calls, reserved_tokens, status)"
            + " VALUES (#{id}, #{tenantId}, #{period}, #{kind}, #{executionId},"
            + " #{reservedCalls}, #{reservedTokens}, 'ACTIVE')")
    int insert(ReservationRow row);

    @Select("SELECT id, tenant_id AS tenantId, period, kind, execution_id AS executionId,"
            + " reserved_calls AS reservedCalls, reserved_tokens AS reservedTokens, status"
            + " FROM budget_reservation WHERE id = #{id}")
    ReservationRow findById(@Param("id") String id);

    @Select("SELECT id, tenant_id AS tenantId, period, kind, execution_id AS executionId,"
            + " reserved_calls AS reservedCalls, reserved_tokens AS reservedTokens, status"
            + " FROM budget_reservation WHERE execution_id = #{executionId}"
            + " AND status = 'ACTIVE' ORDER BY created_at LIMIT 1")
    ReservationRow findActiveByExecution(@Param("executionId") String executionId);

    /** 原子置为已结算：重复终态/重复释放最多只有一次返回 1。 */
    @Update("UPDATE budget_reservation SET status = 'SETTLED', settled_at = NOW(3)"
            + " WHERE id = #{id} AND status = 'ACTIVE'")
    int settle(@Param("id") String id);

    /** 清理长时间未结算的孤儿预占（进程崩溃 / 事件丢失）。 */
    @Select("SELECT id, tenant_id AS tenantId, period, kind, execution_id AS executionId,"
            + " reserved_calls AS reservedCalls, reserved_tokens AS reservedTokens, status"
            + " FROM budget_reservation WHERE status = 'ACTIVE' AND created_at < #{cutoff}"
            + " ORDER BY created_at LIMIT #{limit}")
    java.util.List<ReservationRow> findStaleActive(@Param("cutoff") java.sql.Timestamp cutoff,
                                                   @Param("limit") int limit);

    record ReservationRow(String id, String tenantId, String period, String kind,
                          String executionId, int reservedCalls, long reservedTokens,
                          String status) {
    }
}