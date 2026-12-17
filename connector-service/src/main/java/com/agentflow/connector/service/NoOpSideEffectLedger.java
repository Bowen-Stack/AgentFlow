package com.agentflow.connector.service;

import java.util.Map;

/** 空账本：仅用于未注入持久化账本的测试场景，始终放行，不写任何状态。 */
final class NoOpSideEffectLedger implements SideEffectLedger {

    @Override
    public LedgerResult acquire(String key, String tenantId, String connectorId, String operation) {
        return LedgerResult.proceed();
    }

    @Override
    public void complete(String key, String resultJson) {
        // no-op
    }

    @Override
    public void markUnknown(String key, String errorCode) {
        // no-op
    }
}
