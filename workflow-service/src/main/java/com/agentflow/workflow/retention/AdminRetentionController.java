package com.agentflow.workflow.retention;

import com.agentflow.common.api.ApiResponse;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.security.AuthenticatedUser;
import com.agentflow.workflow.security.JwtAuthFilter;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 管理端：手动触发一轮保留期归档/清理（AF3-38），运维排查/演练用。 */
@RestController
@RequestMapping("/api/v1/admin/retention")
public class AdminRetentionController {

    private final RetentionService retention;

    public AdminRetentionController(RetentionService retention) {
        this.retention = retention;
    }

    @Operation(operationId = "adminRetentionRun")
    @PostMapping("/run")
    public ApiResponse<Map<String, Object>> run(HttpServletRequest request) {
        var user = (AuthenticatedUser) request.getAttribute(JwtAuthFilter.ATTR_USER);
        if (user == null || !user.isAdmin()) {
            throw new BusinessException(ErrorCode.WF_FORBIDDEN_001, "platform admin required");
        }
        return ApiResponse.ok(retention.runOnce());
    }
}