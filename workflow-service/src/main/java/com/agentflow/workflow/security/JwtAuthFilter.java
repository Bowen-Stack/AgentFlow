package com.agentflow.workflow.security;

import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.security.AccessTokenBlacklist;
import com.agentflow.common.security.AuthenticatedUser;
import com.agentflow.common.security.JwtService;
import com.agentflow.common.web.FilterExceptionWriter;
import com.agentflow.common.web.PublicPaths;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** JWT 认证过滤器：验签 Bearer，注入 userId 请求属性。 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class JwtAuthFilter extends OncePerRequestFilter {

    public static final String ATTR_USER_ID = "af.userId";
    public static final String ATTR_USER = "af.user";

    private final JwtService jwtService;
    private final AccessTokenBlacklist blacklist;

    public JwtAuthFilter(JwtService jwtService, AccessTokenBlacklist blacklist) {
        this.jwtService = jwtService;
        this.blacklist = blacklist;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return "OPTIONS".equalsIgnoreCase(request.getMethod())
                || PublicPaths.isPublic(path)
                || !path.startsWith("/api/v1/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            FilterExceptionWriter.write(response, ErrorCode.AGT_AUTH_001, "missing bearer token");
            return;
        }
        AuthenticatedUser user;
        try {
            var claims = jwtService.verifyClaims(header.substring(7));
            if (blacklist.isRevoked(claims.getId())) {
                FilterExceptionWriter.write(response, ErrorCode.USR_TOKEN_001, "token revoked");
                return;
            }
            user = jwtService.authenticatedUser(claims);
        } catch (JwtException | IllegalArgumentException e) {
            FilterExceptionWriter.write(
                    response, ErrorCode.USR_TOKEN_001, "token invalid or expired");
            return;
        }
        request.setAttribute(ATTR_USER_ID, user.userId());
        request.setAttribute(ATTR_USER, user);
        chain.doFilter(request, response);
    }
}
