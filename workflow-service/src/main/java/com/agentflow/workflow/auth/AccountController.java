package com.agentflow.workflow.auth;

import com.agentflow.common.api.ApiResponse;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.security.AccessTokenBlacklist;
import com.agentflow.common.security.JwtService;
import com.agentflow.workflow.security.JwtAuthFilter;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 用户数据导出与账号注销（AF3-38）。均需要登录（不在 PublicPaths）。
 *
 * <p>路径挂在 /api/v1/auth 下，复用现有认证链路与网关路由；导出包含当前用户创建的
 * 工作流、执行记录、触发器、知识库、评测与试跑明细；注销成功后立即吊销当前 access token
 * 与全部刷新令牌，并清除刷新 Cookie。
 */
@RestController
@RequestMapping("/api/v1/auth/account")
public class AccountController {

    private final AccountService accountService;
    private final JwtService jwtService;
    private final AccessTokenBlacklist blacklist;
    private final boolean cookieSecure;

    public AccountController(AccountService accountService, JwtService jwtService,
                             AccessTokenBlacklist blacklist,
                             @Value("${agentflow.jwt.cookie-secure:true}") boolean cookieSecure) {
        this.accountService = accountService;
        this.jwtService = jwtService;
        this.blacklist = blacklist;
        this.cookieSecure = cookieSecure;
    }

    /** 导出自己的数据（JSON）。 */
    @Operation(operationId = "exportAccountData")
    @GetMapping("/export")
    public ApiResponse<Map<String, Object>> export(HttpServletRequest request) {
        return ApiResponse.ok(accountService.export(requireUserId(request)));
    }

    /** 注销账号：资源转给同空间其他管理员；唯一管理员时 409 并说明原因。 */
    @Operation(operationId = "deleteAccount")
    @DeleteMapping
    public ResponseEntity<ApiResponse<Map<String, Object>>> delete(HttpServletRequest request) {
        String userId = requireUserId(request);
        Map<String, Object> result = accountService.delete(userId);
        String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (authorization != null && authorization.startsWith("Bearer ")) {
            try {
                blacklist.revoke(jwtService.verifyClaims(authorization.substring(7)));
            } catch (RuntimeException ignored) {
                // 令牌已失效/吊销尽力而为，账号本身已软删除并吊销刷新令牌
            }
        }
        ResponseCookie clear = ResponseCookie.from(AuthController.REFRESH_COOKIE, "")
                .httpOnly(true).secure(cookieSecure).sameSite("Lax")
                .path("/api/v1/auth").maxAge(0).build();
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, clear.toString())
                .body(ApiResponse.ok(result));
    }

    private static String requireUserId(HttpServletRequest request) {
        String userId = (String) request.getAttribute(JwtAuthFilter.ATTR_USER_ID);
        if (userId == null || userId.isBlank()) {
            throw new BusinessException(ErrorCode.AGT_AUTH_001, "missing bearer token");
        }
        return userId;
    }
}