package com.agentflow.gateway.config;

import com.agentflow.common.security.AccessTokenBlacklist;
import com.agentflow.common.security.JwtService;
import com.agentflow.common.web.PublicPaths;
import com.agentflow.gateway.security.CurrentUserAttributeFilter;
import com.agentflow.gateway.security.EngineInternalTokenFilter;
import com.agentflow.gateway.security.MetricsAccessFilter;
import com.agentflow.gateway.security.ProblemAccessDeniedHandler;
import com.agentflow.gateway.security.ProblemAuthenticationEntryPoint;
import java.nio.charset.StandardCharsets;
import java.util.List;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;

/**
 * 边缘安全链（Spring Security + OAuth2 Resource Server）。
 *
 * <p>三段独立链：
 * <ol>
 * <li>{@code /engine/**}：服务间内部入口，白名单 + 内部令牌，不满足统一 404 隐藏路由；</li>
 * <li>{@code /api/v1/**}：面向用户的 Bearer JWT（HS256），公开路径放行，
 * {@code /admin/**} 要求 ADMIN 角色，其余要求已认证；</li>
 * <li>其余路径（actuator/health 等）放行。</li>
 * </ol>
 *
 * <p>JWT 校验口径与 {@link JwtService} 签发端保持一致：HS256、iss=agentflow、
 * aud=agentflow-api、必须未过期，roles 声明转为 {@code ROLE_*} 权限。
 * 401/403 的 ProblemDetail 错误码保持原契约（AGT-AUTH-001 / USR-TOKEN-001 /
 * WF-FORBIDDEN-001），避免前端与 E2E 断言漂移。
 */
@Configuration
public class GatewaySecurityConfiguration {

    /**
     * 监控指标端点（AF-15）：默认只允许内网或平台 ADMIN 访问；健康检查不在本链内，保持匿名可用。
     */
    @Bean
    @Order(0)
    public SecurityFilterChain metricsRoutes(
            HttpSecurity http, JwtDecoder gatewayJwtDecoder,
            @Value("${agentflow.metrics.expose-public:false}") boolean exposePublic,
            // 默认只信任环回 + ADMIN JWT，不再默认放行全部 RFC1918——反代部署下
            // remoteAddr 恒为代理内网地址，会被 RFC1918 误判为内网而对所有公网流量放行。
            // 内网监控采集器需显式配置 allowed-cidrs；经可信反代时配置 trusted-proxies。
            @Value("${agentflow.metrics.allowed-cidrs:127.0.0.1/32,::1/128}")
            String allowedCidrs,
            @Value("${agentflow.metrics.trusted-proxies:}")
            String trustedProxies) throws Exception {
        http.securityMatcher("/actuator/prometheus", "/actuator/prometheus/**")
                // Stateless bearer API: the same request-matcher exemption the other chains use,
                // rather than switching CSRF handling off for the whole filter chain.
                .csrf(csrf -> csrf.ignoringRequestMatchers("/actuator/prometheus", "/actuator/prometheus/**"))
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                .addFilterBefore(new MetricsAccessFilter(exposePublic, allowedCidrs,
                        trustedProxies, gatewayJwtDecoder), AuthorizationFilter.class);
        return http.build();
    }

    @Bean
    @Order(1)
    public SecurityFilterChain engineRoutes(HttpSecurity http,
            @Value("${agentflow.internal-token}") String controlPlaneToken) throws Exception {
        // 内部服务间调用使用请求头令牌，不依赖 Cookie/Session，该链免除 CSRF 令牌校验。
        http.securityMatcher("/engine/**")
                .csrf(csrf -> csrf.ignoringRequestMatchers("/engine/**"))
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                .addFilterBefore(new EngineInternalTokenFilter(controlPlaneToken),
                        AuthorizationFilter.class);
        return http.build();
    }

    @Bean
    @Order(2)
    public SecurityFilterChain apiRoutes(HttpSecurity http, JwtDecoder gatewayJwtDecoder)
            throws Exception {
        ProblemAuthenticationEntryPoint entryPoint = new ProblemAuthenticationEntryPoint();
        ProblemAccessDeniedHandler deniedHandler = new ProblemAccessDeniedHandler();
        // 无状态 Bearer JWT 由前端显式放在 Authorization 头，跨站表单无法携带该头，API 链免除 CSRF 令牌校验。
        http.securityMatcher("/api/v1/**")
                .csrf(csrf -> csrf.ignoringRequestMatchers("/api/v1/**"))
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .requestMatchers(request -> PublicPaths.isPublic(request.getRequestURI()))
                        .permitAll()
                        // 邀请码管理允许空间 OWNER/ADMIN 使用，细粒度权限由 workflow-service 按空间角色判定
                        .requestMatchers("/api/v1/admin/invites", "/api/v1/admin/invites/**")
                        .authenticated()
                        .requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
                        .anyRequest().authenticated())
                .oauth2ResourceServer(oauth -> oauth
                        .jwt(jwt -> jwt.decoder(gatewayJwtDecoder)
                                .jwtAuthenticationConverter(jwtAuthenticationConverter()))
                        .authenticationEntryPoint(entryPoint))
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler(deniedHandler))
                .addFilterAfter(new CurrentUserAttributeFilter(),
                        BearerTokenAuthenticationFilter.class);
        return http.build();
    }

    @Bean
    @Order(3)
    public SecurityFilterChain nonApiRoutes(HttpSecurity http) throws Exception {
        // /internal/** 为服务间调用（X-Internal-Token 请求头，无 Cookie/Session），
        // 与其他两条链同一口径：仅对内部路径免除 CSRF 令牌校验。
        http.csrf(csrf -> csrf.ignoringRequestMatchers("/internal/**"))
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(a -> a.anyRequest().permitAll());
        return http.build();
    }

    /**
     * HS256 验签器。Nimbus 自带 exp/nbf 校验；iss 与 aud 由显式校验器补齐，
     * {@code JwtService.verify} 的 {@code requireIssuer/requireAudience} 一一对应。
     */
    @Bean
    public AccessTokenBlacklist accessTokenBlacklist(StringRedisTemplate redis) {
        return new AccessTokenBlacklist(redis);
    }

    @Bean
    public JwtDecoder gatewayJwtDecoder(@Value("${agentflow.jwt.secret}") String secret,
                                        AccessTokenBlacklist blacklist) {
        SecretKeySpec key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8),
                "HmacSHA256");
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(key)
                .macAlgorithm(org.springframework.security.oauth2.jose.jws.MacAlgorithm.HS256)
                .build();
        OAuth2TokenValidator<Jwt> audience = jwt -> {
            List<String> audienceClaim = jwt.getAudience();
            if (audienceClaim != null && audienceClaim.contains(JwtService.AUDIENCE)) {
                return OAuth2TokenValidatorResult.success();
            }
            return OAuth2TokenValidatorResult.failure(new OAuth2Error(
                    "invalid_token", "missing required audience", null));
        };
        OAuth2TokenValidator<Jwt> revocation = jwt -> blacklist.isRevoked(jwt.getId())
                ? OAuth2TokenValidatorResult.failure(new OAuth2Error(
                        "invalid_token", "token revoked", null))
                : OAuth2TokenValidatorResult.success();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(JwtService.ISSUER), audience, revocation));
        return decoder;
    }

    private static JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(jwt -> {
            List<String> roles = jwt.getClaimAsStringList("roles");
            if (roles == null) {
                return List.of();
            }
            return roles.stream()
                    .map(role -> (GrantedAuthority) new SimpleGrantedAuthority("ROLE_" + role))
                    .toList();
        });
        return converter;
    }
}
