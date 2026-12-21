package com.agentflow.connector.service;

import java.util.Map;

/**
 * 外部副作用幂等账本：Redis 只做加速，DB 唯一约束兜底。
 *
 * <p>决策在真正出网前做出：已完成→复用结果不出网；结果未知→保守返回瞬时错误，
 * 由引擎按工具能力决定安全重放 / 先查后定 / 转人工；同键在途→瞬时让调用方退避。
 */
public interface SideEffectLedger {

    enum Decision {
        /** 拿到执行权，允许出网。 */
        PROCEED,
        /** 同键已完成：直接返回首次结果，不重复出网。 */
        REUSE_RESULT,
        /** 同键正在另一执行器在途：瞬时退避。 */
        IN_FLIGHT,
        /** 同键结果未知（UNKNOWN）：禁止盲目重放，转引擎能力判定。 */
        UNKNOWN_NEEDS_RECONCILIATION
    }

    record LedgerResult(Decision decision, Map<String, Object> result) {
        static LedgerResult proceed() {
            return new LedgerResult(Decision.PROCEED, null);
        }

        static LedgerResult reuse(Map<String, Object> result) {
            return new LedgerResult(Decision.REUSE_RESULT, result);
        }

        static LedgerResult of(Decision decision) {
            return new LedgerResult(decision, null);
        }
    }

    /** 出网前检查并占位（原子）：一步完成「查记录 + 抢执行权」。 */
    LedgerResult acquire(String key, String tenantId, String connectorId, String operation);

    /**
     * 带幂等能力的出网前检查。
     *
     * @param capability 引擎声明的幂等能力：KEY_BASED / IDEMPOTENT 允许对 UNKNOWN 记录
     *                   用同一稳定键安全重放；NONE / QUERYABLE / null 仍返回需人工对账
     */
    default LedgerResult acquire(String key, String tenantId, String connectorId,
                                 String operation, String capability) {
        return acquire(key, tenantId, connectorId, operation);
    }

    /** 出网成功：落结果并置 COMPLETED。 */
    void complete(String key, String resultJson);

    /** 瞬时失败 / 结果未知：置 UNKNOWN。 */
    void markUnknown(String key, String errorCode);
}
