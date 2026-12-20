package com.agentflow.connector.service;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.connector.domain.ConnectorRepository;
import com.agentflow.connector.dto.ConnectorDtos.SideEffectView;
import java.util.List;
import org.springframework.stereotype.Service;

/** 管理端外部调用记录（AF3-19）：web 层经服务层访问仓储，保持 web 不依赖 domain。 */
@Service
public class SideEffectAdminService {

    private final ConnectorRepository repo;

    public SideEffectAdminService(ConnectorRepository repo) {
        this.repo = repo;
    }

    public List<SideEffectView> list(String tenantId, String status, int limit) {
        return repo.listSideEffects(tenantId, status, Math.min(Math.max(limit, 1), 500)).stream()
                .map(row -> new SideEffectView(row.idempotencyKey(), row.tenantId(),
                        row.connectorId(), row.operation(), row.status(), row.errorCode(),
                        row.createdAt(), row.updatedAt(), row.leaseExpiresAt()))
                .toList();
    }

    public void markUnknown(String key) {
        if (repo.markSideEffectUnknownByAdmin(key) == 0) {
            throw new BusinessException(ErrorCode.WF_NOT_FOUND_001, "resource not found");
        }
    }

    public void delete(String key) {
        if (repo.deleteSideEffect(key) == 0) {
            throw new BusinessException(ErrorCode.WF_NOT_FOUND_001, "resource not found");
        }
    }
}
