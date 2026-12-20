package com.agentflow.gateway.config;

import java.util.Arrays;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 跨域策略：默认只放行本地前端开发端口，生产通过 AF_CORS_ALLOWED_ORIGINS 显式配置。
 *
 * <p>预检 OPTIONS 已由 Spring Security 链放行（不经 Bearer 认证），这里由 MVC 的 CORS 处理直接返回，
 * 不会转发到下游服务；通配符 "*" 与 allowCredentials 互斥，按规范关闭凭据。</p>
 */
@Configuration
public class CorsConfiguration {

    @Bean
    public WebMvcConfigurer agentflowCorsConfigurer(
            @Value("${agentflow.cors.allowed-origins:http://localhost:5173,http://127.0.0.1:5173}")
            String allowedOrigins) {
        List<String> origins = Arrays.stream(allowedOrigins.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        boolean wildcard = origins.contains("*");
        return new WebMvcConfigurer() {
            @Override
            public void addCorsMappings(CorsRegistry registry) {
                var mapping = registry.addMapping("/**")
                        .allowedMethods("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
                        .allowedHeaders(
                                "Authorization", "Content-Type", "X-Request-Id",
                                "Idempotency-Key", "traceparent", "X-Trace-Id", "X-Space-Id",
                                "If-Match", "X-AF-Signature", "X-AF-Timestamp", "X-AF-Nonce",
                                "X-AF-Idempotency-Key")
                        .exposedHeaders("X-Trace-Id")
                        .maxAge(3600);
                if (wildcard) {
                    mapping.allowedOriginPatterns("*").allowCredentials(false);
                } else {
                    mapping.allowedOrigins(origins.toArray(String[]::new)).allowCredentials(true);
                }
            }
        };
    }
}
