package com.agentflow.gateway.security;

import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.web.FilterExceptionWriter;
import com.agentflow.gateway.proxy.EnginePathPolicy;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 内部引擎路由守卫：先按控制面真实用到的「方法 + 路径」白名单收敛可达面，
 * 再校验服务间令牌；两者任一不满足都回 404（不暴露路由存在性）。
 *
 * <p>只挂在 {@code /engine/**} 的独立 SecurityFilterChain 上，与面向浏览器的
 * OAuth2 Resource Server 链互不共享状态。
 */
public class EngineInternalTokenFilter extends OncePerRequestFilter {

    private final String internalToken;

    public EngineInternalTokenFilter(String internalToken) {
        this.internalToken = internalToken;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return "OPTIONS".equalsIgnoreCase(request.getMethod());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (!EnginePathPolicy.isAllowed(request.getMethod(), request.getRequestURI())) {
            reject(response);
            return;
        }
        String token = request.getHeader("X-Internal-Token");
        if (token == null || !MessageDigest.isEqual(
                token.getBytes(StandardCharsets.UTF_8),
                internalToken.getBytes(StandardCharsets.UTF_8))) {
            reject(response);
            return;
        }
        chain.doFilter(request, response);
    }

    private static void reject(HttpServletResponse response) throws IOException {
        FilterExceptionWriter.write(response, ErrorCode.WF_NOT_FOUND_001, "resource not found");
    }
}
