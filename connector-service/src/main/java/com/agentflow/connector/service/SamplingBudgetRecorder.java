package com.agentflow.connector.service;

import com.agentflow.common.billing.BillingPeriod;
import com.agentflow.connector.tenant.JdbcTenantTreePort;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * MCP sampling 反向调用模型的预算记账（AF3-23）。
 *
 * <p>采样用的是租户自己的 LLM 连接器，真实消耗 token 与调用次数，旧实现只回传计量元数据、
 * 不写 budget_ledger，因此既不受月度限额约束也不出现在成本中心。这里按与 workflow-service
 * 相同的口径写入账本：租户当前空间及全部祖先空间各累加 calls/tokens；账期使用统一的
 * {@link BillingPeriod}。记账失败只告警，不影响 MCP 调用结果。
 */
@Service
public class SamplingBudgetRecorder implements SamplingUsageSink {

    private static final Logger log = LoggerFactory.getLogger(SamplingBudgetRecorder.class);
    private static final int MAX_DEPTH = 8;

    private final JdbcTemplate jdbc;
    private final JdbcTenantTreePort treePort;
    private final int defaultCallLimit;
    private final long defaultTokenLimit;

    public SamplingBudgetRecorder(
            JdbcTemplate jdbc, JdbcTenantTreePort treePort,
            @Value("${agentflow.tenant.monthly-call-limit:10000}") int callLimit,
            @Value("${agentflow.tenant.monthly-token-limit:50000}") long tokenLimit) {
        this.jdbc = jdbc;
        this.treePort = treePort;
        this.defaultCallLimit = callLimit;
        this.defaultTokenLimit = tokenLimit;
    }

    @Override
    public void record(String tenantId, int calls, int tokens) {
        if (tenantId == null || tenantId.isBlank() || (calls <= 0 && tokens <= 0)) {
            return;
        }
        try {
            String period = BillingPeriod.currentPeriod();
            for (String scope : scopeChain(tenantId)) {
                jdbc.update("INSERT INTO budget_ledger (tenant_id, period, calls_used,"
                                + " tokens_used, reserved_calls, reserved_tokens, limit_calls,"
                                + " limit_tokens) VALUES (?,?,?,?,0,0,"
                                + " COALESCE((SELECT tl.call_limit FROM tenant_limit tl"
                                + " WHERE tl.tenant_id = ?), ?),"
                                + " COALESCE((SELECT tl.token_limit FROM tenant_limit tl"
                                + " WHERE tl.tenant_id = ?), ?))"
                                + " ON DUPLICATE KEY UPDATE calls_used = calls_used + ?,"
                                + " tokens_used = tokens_used + ?",
                        scope, period, Math.max(calls, 0), Math.max(tokens, 0),
                        scope, defaultCallLimit, scope, defaultTokenLimit,
                        Math.max(calls, 0), Math.max(tokens, 0));
            }
        } catch (RuntimeException e) {
            log.warn("sampling usage budget accrual failed tenant={} calls={} tokens={}: {}",
                    tenantId, calls, tokens, e.toString());
        }
    }

    private List<String> scopeChain(String tenantId) {
        List<String> chain = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String cursor = tenantId;
        while (cursor != null && !cursor.isBlank() && seen.add(cursor)
                && chain.size() < MAX_DEPTH) {
            var node = treePort.find(cursor);
            if (node == null) {
                break;
            }
            chain.add(node.id());
            cursor = node.parentId();
        }
        return chain;
    }
}