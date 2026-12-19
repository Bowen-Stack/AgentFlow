package com.agentflow.workflow.auth;

import com.agentflow.common.api.ApiResponse;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.security.AuthenticatedUser;
import com.agentflow.workflow.security.JwtAuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理端：邀请码生成 / 列表 / 吊销。
 *
 * <p>权限由 {@link InviteService} 按目标空间的角色解析判定（平台管理员或空间 OWNER/ADMIN），
 * 因此本路径在网关层只要求已认证，不套用仅平台 ADMIN 可进的通用 /admin 规则。
 */
@RestController
@RequestMapping("/api/v1/admin/invites")
public class InviteController {

    private final InviteService invites;

    public InviteController(InviteService invites) {
        this.invites = invites;
    }

    public record InviteCreateRequest(@NotBlank @Size(max = 36) String spaceId,
                                @NotBlank @Size(max = 16) String role,
                                @Min(1) @Max(InviteService.MAX_USES_LIMIT) int maxUses,
                                @Min(1) @Max(InviteService.MAX_EXPIRES_DAYS) int expiresInDays) {
    }

    @PostMapping
    public ApiResponse<InviteService.InviteCreateResult> create(
            HttpServletRequest request, @Validated @RequestBody InviteCreateRequest body) {
        String actorId = requireActor(request);
        return ApiResponse.ok(invites.create(actorId, body.spaceId(), body.role(),
                body.maxUses(), body.expiresInDays()));
    }

    @GetMapping
    public ApiResponse<List<InviteService.InviteView>> list(
            HttpServletRequest request,
            @RequestParam(required = false) String spaceId) {
        String actorId = requireActor(request);
        return ApiResponse.ok(invites.list(actorId, spaceId));
    }

    @PostMapping("/{id}/revoke")
    public ApiResponse<InviteService.InviteView> revoke(
            HttpServletRequest request, @PathVariable String id) {
        String actorId = requireActor(request);
        return ApiResponse.ok(invites.revoke(actorId, id));
    }

    private static String requireActor(HttpServletRequest request) {
        var user = (AuthenticatedUser) request.getAttribute(JwtAuthFilter.ATTR_USER);
        if (user == null) {
            throw new BusinessException(ErrorCode.WF_FORBIDDEN_001, "authentication required");
        }
        return user.userId();
    }
}