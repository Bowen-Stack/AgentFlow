package com.agentflow.workflow.admin;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.workflow.audit.AuditMessage;
import com.agentflow.workflow.audit.AuditPublisher;
import com.agentflow.workflow.execution.BudgetLedgerMapper;
import com.agentflow.workflow.execution.BudgetService;
import com.agentflow.workflow.tenant.TenantMapper;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * 管理端租户限额修改。
 *
 * <p>限额写入 tenant_limit（下个月新账本行也生效），同时同步当前账期已存在的
 * budget_ledger 行；没有当月行时以 0 用量建一行，避免「改了限额但页面还是旧数字」。
 * 限额语义：{@code -1} = 不限额，{@code 0} = 禁止（额度为零），{@code >0} = 上限。
 */
@Service
public class AdminLimitService {

    private final BudgetService budgetService;
    private final BudgetLedgerMapper budgets;
    private final TenantMapper tenants;
    private final AuditPublisher audit;

    public AdminLimitService(BudgetService budgetService, BudgetLedgerMapper budgets,
                             TenantMapper tenants, AuditPublisher audit) {
        this.budgetService = budgetService;
        this.budgets = budgets;
        this.tenants = tenants;
        this.audit = audit;
    }

    public Map<String, Object> update(String tenantId, Integer callLimit, Long tokenLimit,
                                      String actorId) {
        if (tenantId == null || tenantId.isBlank()
                || tenants.findActiveTenantId(tenantId) == null) {
            throw new BusinessException(ErrorCode.WF_NOT_FOUND_001, "resource not found");
        }
        if (callLimit == null || tokenLimit == null || callLimit < -1 || tokenLimit < -1) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001,
                    "callLimit and tokenLimit are required; -1 = unlimited, >= 0 = cap");
        }
        String period = BudgetLedgerMapper.currentPeriod();
        budgetService.updateLimit(tenantId, callLimit, tokenLimit, actorId, period);
        var row = budgets.find(tenantId, period).orElse(null);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tenantId", tenantId);
        payload.put("callLimit", callLimit);
        payload.put("tokenLimit", tokenLimit);
        payload.put("period", period);

        Map<String, Object> out = new LinkedHashMap<>(payload);
        if (row != null) {
            out.put("callsUsed", row.callsUsed());
            out.put("tokensUsed", row.tokensUsed());
            out.put("limitCalls", row.limitCalls());
            out.put("limitTokens", row.limitTokens());
        }
        audit.publish(AuditMessage.of(tenantId, null, actorId, "TENANT_LIMIT_UPDATED", payload));
        return out;
    }
}