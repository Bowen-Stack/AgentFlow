package com.agentflow.connector.service;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.connector.domain.ConnectorRepository;
import com.agentflow.connector.dto.ConnectorDtos.SideEffectView;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 管理端外部调用记录：web 层经服务层访问仓储，保持 web 不依赖 domain。
 *
 * <p>标记未知/删除记录会改变外部副作用的可重放性（删除意味着同一幂等键可以再次出网，
 * 可能造成重复扣款/发消息），因此两个动作都写审计（操作人、目标记录原状态、原因）。
 */
@Service
public class SideEffectAdminService {

    private final ConnectorRepository repo;
    private final ConnectorAudit audit;

    /** 兼容旧单测：不写审计。 */
    public SideEffectAdminService(ConnectorRepository repo) {
        this(repo, null);
    }

    @Autowired
    public SideEffectAdminService(ConnectorRepository repo, ConnectorAudit audit) {
        this.repo = repo;
        this.audit = audit;
    }

    public List<SideEffectView> list(String tenantId, String status, int limit) {
        return repo.listSideEffects(tenantId, status, Math.min(Math.max(limit, 1), 500)).stream()
                .map(row -> new SideEffectView(row.idempotencyKey(), row.tenantId(),
                        row.connectorId(), row.operation(), row.status(), row.errorCode(),
                        row.createdAt(), row.updatedAt(), row.leaseExpiresAt()))
                .toList();
    }

    public void markUnknown(String key, String actorId, String reason) {
        var row = repo.findSideEffect(key).orElseThrow(SideEffectAdminService::notFound);
        if (repo.markSideEffectUnknownByAdmin(key) == 0) {
            throw notFound();
        }
        recordAudit("ADMIN_SIDE_EFFECT_MARK_UNKNOWN", row, actorId, reason);
    }

    public void delete(String key, String actorId, String reason) {
        var row = repo.findSideEffect(key).orElseThrow(SideEffectAdminService::notFound);
        if (repo.deleteSideEffect(key) == 0) {
            throw notFound();
        }
        recordAudit("ADMIN_SIDE_EFFECT_DELETED", row, actorId, reason);
    }

    /** 兼容旧调用：以 system 身份执行（旧测试/脚本）。 */
    public void markUnknown(String key) {
        markUnknown(key, "system", null);
    }

    public void delete(String key) {
        delete(key, "system", null);
    }

    private void recordAudit(String eventType, ConnectorRepository.SideEffectRow row,
                             String actorId, String reason) {
        if (audit == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("idempotencyKey", row.idempotencyKey());
        payload.put("targetTenantId", row.tenantId());
        payload.put("connectorId", row.connectorId());
        payload.put("operation", row.operation());
        payload.put("previousStatus", row.status());
        payload.put("reason", reason == null || reason.isBlank() ? "not-provided" : reason.trim());
        payload.put("actorId", actorId == null ? "unknown" : actorId);
        audit.recordActor(row.tenantId(), actorId, eventType, payload);
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.WF_NOT_FOUND_001, "resource not found");
    }
}
