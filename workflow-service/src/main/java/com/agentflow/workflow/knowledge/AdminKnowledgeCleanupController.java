package com.agentflow.workflow.knowledge;

import com.agentflow.common.api.ApiResponse;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.security.AuthenticatedUser;
import com.agentflow.workflow.security.JwtAuthFilter;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 管理端：知识库向量清理任务（AF3-16），可查询失败项并手动重试。 */
@RestController
@RequestMapping("/api/v1/admin/knowledge/cleanup")
public class AdminKnowledgeCleanupController {

    private final KnowledgeCleanupMapper cleanup;

    public AdminKnowledgeCleanupController(KnowledgeCleanupMapper cleanup) {
        this.cleanup = cleanup;
    }

    @Operation(operationId = "adminKnowledgeCleanupList")
    @GetMapping
    public ApiResponse<List<KnowledgeCleanupMapper.CleanupRow>> list(
            HttpServletRequest request,
            @RequestParam(required = false) String tenantId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "100") int limit) {
        requireAdmin(request);
        int size = Math.min(Math.max(limit, 1), 500);
        return ApiResponse.ok(cleanup.list(tenantId, status, size));
    }

    @Operation(operationId = "adminKnowledgeCleanupRetry")
    @PostMapping("/{id}/retry")
    public ApiResponse<java.util.Map<String, Object>> retry(HttpServletRequest request,
                                                            @PathVariable String id) {
        requireAdmin(request);
        int updated = cleanup.retry(id);
        if (updated == 0) {
            throw new BusinessException(ErrorCode.WF_NOT_FOUND_001, "resource not found");
        }
        return ApiResponse.ok(java.util.Map.of("id", id, "status", "PENDING"));
    }

    private static void requireAdmin(HttpServletRequest request) {
        var user = (AuthenticatedUser) request.getAttribute(JwtAuthFilter.ATTR_USER);
        if (user == null || !user.isAdmin()) {
            throw new BusinessException(ErrorCode.WF_FORBIDDEN_001, "platform admin required");
        }
    }
}