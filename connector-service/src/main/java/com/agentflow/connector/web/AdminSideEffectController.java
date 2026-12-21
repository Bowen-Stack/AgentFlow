package com.agentflow.connector.web;

import com.agentflow.common.api.ApiResponse;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.security.AuthenticatedUser;
import com.agentflow.connector.dto.ConnectorDtos.SideEffectActionRequest;
import com.agentflow.connector.dto.ConnectorDtos.SideEffectView;
import com.agentflow.connector.service.SideEffectAdminService;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理端：连接器外部调用记录查询与处置。
 *
 * <p>网关对 {@code /api/v1/admin/**} 强制平台 ADMIN，这里再做一次防御性校验。
 * 处置动作：
 * <ul>
 *   <li>{@code POST /mark-unknown}：把在途/未知记录明确标为 UNKNOWN（结果未知，禁止自动重放）；</li>
 *   <li>{@code POST /delete}：删除记录以允许重新调用——外部副作用可能重复执行，仅在人工确认后使用。</li>
 * </ul>
 *
 * <p>幂等键真实值形如 {@code executionId/nodeKey#fingerprint}，含 {@code /} 与 {@code #}，
 * 不能安全放在路径参数里；两个处置动作统一用 JSON 请求体
 * {@code {"idempotencyKey": "..."}} 传递。
 */
@RestController
@RequestMapping("/api/v1/admin/connectors/side-effects")
public class AdminSideEffectController {

    private final SideEffectAdminService service;

    public AdminSideEffectController(SideEffectAdminService service) {
        this.service = service;
    }

    @Operation(operationId = "adminSideEffectList")
    @GetMapping
    public ApiResponse<List<SideEffectView>> list(
            HttpServletRequest request,
            @RequestParam(required = false) String tenantId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "100") int limit) {
        requireAdmin(request);
        return ApiResponse.ok(service.list(tenantId, status, limit));
    }

    @Operation(operationId = "adminSideEffectMarkUnknown")
    @PostMapping("/mark-unknown")
    public ApiResponse<Map<String, Object>> markUnknown(
            HttpServletRequest request, @RequestBody(required = false) SideEffectActionRequest body) {
        var admin = requireAdmin(request);
        String key = requireKey(body);
        service.markUnknown(key, admin.userId(), body.reason());
        return ApiResponse.ok(Map.of("idempotencyKey", key, "status", "UNKNOWN"));
    }

    @Operation(operationId = "adminSideEffectDelete")
    @PostMapping("/delete")
    public ApiResponse<Map<String, Object>> delete(
            HttpServletRequest request, @RequestBody(required = false) SideEffectActionRequest body) {
        var admin = requireAdmin(request);
        String key = requireKey(body);
        if (body == null || !"DELETE".equals(body.confirmText())) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001,
                    "confirmText must be DELETE to delete a side-effect record");
        }
        service.delete(key, admin.userId(), body.reason());
        return ApiResponse.ok(Map.of("idempotencyKey", key, "deleted", true));
    }

    private static String requireKey(SideEffectActionRequest body) {
        if (body == null || body.idempotencyKey() == null || body.idempotencyKey().isBlank()) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001, "idempotencyKey is required");
        }
        return body.idempotencyKey();
    }

    private static AuthenticatedUser requireAdmin(HttpServletRequest request) {
        var user = (AuthenticatedUser) request.getAttribute(JwtAuthFilter.ATTR_USER);
        if (user == null || !user.isAdmin()) {
            throw new BusinessException(ErrorCode.WF_FORBIDDEN_001, "platform admin required");
        }
        return user;
    }
}
