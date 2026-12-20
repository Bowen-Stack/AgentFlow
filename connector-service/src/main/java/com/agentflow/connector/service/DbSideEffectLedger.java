package com.agentflow.connector.service;

import com.agentflow.connector.domain.ConnectorRepository;
import com.agentflow.connector.domain.ConnectorRepository.SideEffectRow;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 数据库持久化账本：以 {@code connector_side_effect} 的主键唯一约束为最终去重闸门。
 *
 * <p>Redis 故障时本类仍可独立工作（fail-open 保守化：宁可返回瞬时错误让调用方退避，
 * 也绝不静默放行一次结果未知的重复出网）。
 */
@Service
public class DbSideEffectLedger implements SideEffectLedger {

    private static final Logger log = LoggerFactory.getLogger(DbSideEffectLedger.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ConnectorRepository repo;

    public DbSideEffectLedger(ConnectorRepository repo) {
        this.repo = repo;
    }

    @Override
    public LedgerResult acquire(String key, String tenantId, String connectorId, String operation) {
        SideEffectRow existing;
        try {
            existing = repo.findSideEffect(key).orElse(null);
        } catch (Exception e) {
            // DB 不可读：保守返回瞬时错误，绝不静默出网（fail-closed on uncertainty）。
            log.warn("side-effect ledger read failed for {}; refusing to replay: {}", key, e);
            return LedgerResult.of(Decision.IN_FLIGHT);
        }
        if (existing != null) {
            if ("IN_PROGRESS".equals(existing.status())) {
                // AF3-19：租约过期的在途记录原子转为 UNKNOWN（结果未知），不再永久 IN_FLIGHT
                int expired = repo.expireStaleInProgress(key);
                if (expired == 1) {
                    log.warn("side-effect in-flight lease expired, marked UNKNOWN: {}", key);
                    return LedgerResult.of(Decision.UNKNOWN_NEEDS_RECONCILIATION);
                }
            }
            return decide(existing);
        }
        // 原子占位：插入成功说明拿到执行权；并发下另一个执行者先插入时返回 false，
        // 重新读一条（此时必然已存在）并按其状态决策。
        boolean claimed;
        try {
            claimed = repo.claimSideEffect(key, tenantId, connectorId, operation);
        } catch (Exception e) {
            log.warn("side-effect ledger claim failed for {}; refusing to replay: {}", key, e);
            return LedgerResult.of(Decision.IN_FLIGHT);
        }
        if (claimed) {
            return LedgerResult.proceed();
        }
        try {
            existing = repo.findSideEffect(key).orElse(null);
        } catch (Exception e) {
            log.warn("side-effect ledger re-read failed for {}; refusing to replay: {}", key, e);
            return LedgerResult.of(Decision.IN_FLIGHT);
        }
        if (existing == null) {
            return LedgerResult.of(Decision.IN_FLIGHT);
        }
        if ("IN_PROGRESS".equals(existing.status())
                && repo.expireStaleInProgress(key) == 1) {
            return LedgerResult.of(Decision.UNKNOWN_NEEDS_RECONCILIATION);
        }
        return decide(existing);
    }

    private static LedgerResult decide(SideEffectRow row) {
        return switch (row.status()) {
            case "COMPLETED" -> {
                Map<String, Object> result = parseResult(row.resultJson());
                yield result == null
                        ? LedgerResult.of(Decision.UNKNOWN_NEEDS_RECONCILIATION)
                        : LedgerResult.reuse(result);
            }
            case "UNKNOWN" -> LedgerResult.of(Decision.UNKNOWN_NEEDS_RECONCILIATION);
            default -> LedgerResult.of(Decision.IN_FLIGHT); // IN_PROGRESS
        };
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseResult(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonNode node = JSON.readTree(json);
            return node.isObject()
                    ? (Map<String, Object>) JSON.convertValue(node, Map.class)
                    : null;
        } catch (Exception e) {
            log.warn("corrupt side-effect result json; treating as unknown: {}", e.toString());
            return null;
        }
    }

    @Override
    public void complete(String key, String resultJson) {
        try {
            repo.completeSideEffect(key, resultJson);
        } catch (Exception e) {
            // 结果已出网且成功：此时唯一约束记录仍是 IN_PROGRESS。绝不因写账本失败
            // 而重放（重放会造成重复副作用）；留 UNKNOWN 让下一轮转人工对账。
            log.warn("side-effect ledger complete failed for {}; leaving record for reconciliation: {}",
                    key, e);
        }
    }

    @Override
    public void markUnknown(String key, String errorCode) {
        try {
            repo.markSideEffectUnknown(key, errorCode);
        } catch (Exception e) {
            log.warn("side-effect ledger markUnknown failed for {}: {}", key, e);
        }
    }
}
