package com.agentflow.gateway.security;

import com.agentflow.common.security.AuthenticatedUser;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 把 OAuth2 Resource Server 认证出的 JWT 映射为既有的 {@link AuthenticatedUser}
 * 请求属性，供限流等下游 Servlet 过滤器读取，避免它们耦合 Spring Security 类型。
 */
public class CurrentUserAttributeFilter extends OncePerRequestFilter {

    public static final String ATTR_USER = "af.user";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication instanceof JwtAuthenticationToken jwtAuth) {
            List<String> roles = jwtAuth.getToken().getClaimAsStringList("roles");
            request.setAttribute(ATTR_USER, new AuthenticatedUser(
                    jwtAuth.getToken().getSubject(), roles == null ? List.of() : roles));
        }
        chain.doFilter(request, response);
    }
}
