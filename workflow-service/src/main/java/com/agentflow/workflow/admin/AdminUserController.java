package com.agentflow.workflow.admin;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.security.AuthenticatedUser;
import com.agentflow.workflow.audit.AuditMessage;
import com.agentflow.workflow.audit.AuditPublisher;
import com.agentflow.workflow.auth.RefreshTokenService;
import com.agentflow.workflow.auth.UserMapper;
import com.agentflow.workflow.security.JwtAuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 平台管理员用户治理（AF4-03）：用户列表与封禁/解封。
 *
 * <p>封禁立即生效：状态置为 DISABLED 的同事务自增 {@code token_epoch} 并吊销该用户全部
 * 刷新令牌，因此已签发的 access token 在下一次请求就被各服务的 JWT 过滤器拒绝。
 * 高风险动作写审计（actor、目标用户、动作）。
 */
@RestController
@RequestMapping("/api/v1/admin/users")
public class AdminUserController {

    private final UserMapper users;
    private final RefreshTokenService refreshTokens;
    private final AuditPublisher audit;

    public AdminUserController(UserMapper users, RefreshTokenService refreshTokens,
                               AuditPublisher audit) {
        this.users = users;
        this.refreshTokens = refreshTokens;
        this.audit = audit;
    }

    public record UpdateStatusRequest(String status) {
    }

    @GetMapping
    public Map<String, Object> list(HttpServletRequest request) {
        requirePlatformAdmin(request);
        List<Map<String, Object>> items = users.listUsers().stream().map(row -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", row.id());
            item.put("email", row.email());
            item.put("displayName", row.displayName());
            item.put("platformRole", row.platformRole());
            item.put("status", row.status());
            item.put("tokenEpoch", row.tokenEpoch());
            item.put("createdAt", row.createdAt());
            return item;
        }).toList();
        return Map.of("items", items);
    }

    @PatchMapping("/{id}")
    public Map<String, Object> updateStatus(HttpServletRequest request, @PathVariable String id,
                                            @RequestBody UpdateStatusRequest body) {
        AuthenticatedUser actor = requirePlatformAdmin(request);
        String target = body == null ? null : body.status();
        if (!"ACTIVE".equals(target) && !"DISABLED".equals(target)) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001,
                    "status must be ACTIVE or DISABLED");
        }
        var row = users.findById(id);
        if (row == null) {
            throw new BusinessException(ErrorCode.WF_NOT_FOUND_001, "resource not found");
        }
        if (row.id().equals(actor.userId()) && "DISABLED".equals(target)) {
            throw new BusinessException(ErrorCode.COM_CONFLICT_001,
                    "cannot disable your own account");
        }
        if ("ADMIN".equals(row.platformRole()) && "DISABLED".equals(target)
                && "ACTIVE".equals(row.status()) && users.countActiveAdmins() <= 1) {
            throw new BusinessException(ErrorCode.COM_CONFLICT_001,
                    "cannot disable the only active platform administrator");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.id());
        if (row.status().equals(target)) {
            out.put("status", target);
            out.put("changed", false);
            return out;
        }
        if (users.transitionStatus(id, target, row.status()) != 1) {
            // 并发修改：另一请求已改变状态
            throw new BusinessException(ErrorCode.COM_CONFLICT_001,
                    "user status was modified concurrently");
        }
        if ("DISABLED".equals(target)) {
            users.bumpTokenEpoch(id);
            refreshTokens.revokeAllForUser(id);
        }
        out.put("status", target);
        out.put("changed", true);
        audit.publish(AuditMessage.of(null, null, actor.userId(),
                "DISABLED".equals(target) ? "USER_DISABLED" : "USER_ENABLED",
                Map.of("targetUserId", id, "actorId", actor.userId(), "status", target)));
        return out;
    }

    private static AuthenticatedUser requirePlatformAdmin(HttpServletRequest request) {
        var user = (AuthenticatedUser) request.getAttribute(JwtAuthFilter.ATTR_USER);
        if (user == null || !user.isAdmin()) {
            throw new BusinessException(ErrorCode.WF_FORBIDDEN_001, "platform admin required");
        }
        return user;
    }
}
