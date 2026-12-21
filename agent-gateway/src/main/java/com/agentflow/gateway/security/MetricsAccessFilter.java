package com.agentflow.gateway.security;

import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.web.FilterExceptionWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 监控指标端点的访问控制（AF-15）。
 *
 * <p>网关的 {@code /actuator/prometheus} 此前未鉴权即可访问，暴露 JVM、路由与业务指标。
 * 默认只允许内网来源（可配置 CIDR）或持有平台 ADMIN 角色的 JWT 访问；健康检查
 * {@code /actuator/health} 不受此过滤器影响，保持匿名可用。
 *
 * <p>配置项：
 * <ul>
 *   <li>{@code agentflow.metrics.expose-public}（默认 false）：显式放开为公开；</li>
 *   <li>{@code agentflow.metrics.allowed-cidrs}（默认 RFC1918 + 环回 + IPv6 ULA）。</li>
 * </ul>
 */
public class MetricsAccessFilter extends OncePerRequestFilter {

    private final boolean exposePublic;
    private final List<Cidr> allowed;
    private final List<Cidr> trusted;
    private final JwtDecoder jwtDecoder;

    public MetricsAccessFilter(boolean exposePublic, String allowedCidrs,
                               String trustedProxies, JwtDecoder jwtDecoder) {
        this.exposePublic = exposePublic;
        this.allowed = parseCidrs(allowedCidrs);
        this.trusted = parseCidrs(trustedProxies);
        this.jwtDecoder = jwtDecoder;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (exposePublic || isInternal(clientAddr(request)) || isPlatformAdmin(request)) {
            chain.doFilter(request, response);
            return;
        }
        String authorization = request.getHeader("Authorization");
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            FilterExceptionWriter.write(response, ErrorCode.AGT_AUTH_001,
                    "metrics endpoint requires an internal network or an admin token");
            return;
        }
        FilterExceptionWriter.write(response, ErrorCode.WF_FORBIDDEN_001,
                "platform admin required for metrics endpoint");
    }

    /**
     * 内网判断的客户端地址：remoteAddr 命中可信代理 CIDR 时，取
     * X-Forwarded-For 的最右一跳（可信代理追加的真实客户端）——否则反代部署下
     * remoteAddr 恒为代理内网地址，会被 RFC1918 误判为内网而对所有公网流量放行。
     * 未配置可信代理时回退 remoteAddr（直连部署）。
     */
    private String clientAddr(HttpServletRequest request) {
        String remoteAddr = request.getRemoteAddr();
        if (trusted.isEmpty() || !isInternal(remoteAddr)) {
            return remoteAddr;
        }
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            String[] parts = xff.split(",");
            for (int i = parts.length - 1; i >= 0; i--) {
                String candidate = parts[i].trim();
                if (!candidate.isEmpty()) {
                    return candidate;
                }
            }
        }
        return remoteAddr;
    }

    private boolean isInternal(String remoteAddr) {
        if (remoteAddr == null || remoteAddr.isBlank()) {
            return false;
        }
        try {
            InetAddress address = InetAddress.getByName(remoteAddr);
            byte[] raw = normalize(address.getAddress());
            for (Cidr cidr : allowed) {
                if (cidr.matches(raw)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
            // 解析不了按非内网处理
        }
        return false;
    }

    private boolean isPlatformAdmin(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        if (authorization == null || !authorization.startsWith("Bearer ") || jwtDecoder == null) {
            return false;
        }
        try {
            Jwt jwt = jwtDecoder.decode(authorization.substring(7));
            List<String> roles = jwt.getClaimAsStringList("roles");
            return roles != null && roles.contains("ADMIN");
        } catch (JwtException | IllegalArgumentException e) {
            return false;
        }
    }

    private static byte[] normalize(byte[] raw) {
        // IPv4-mapped IPv6 (::ffff:a.b.c.d) 归一成 4 字节，才能匹配 IPv4 CIDR
        if (raw.length == 16) {
            boolean mapped = true;
            for (int i = 0; i < 10; i++) {
                if (raw[i] != 0) {
                    mapped = false;
                    break;
                }
            }
            if (mapped && raw[10] == (byte) 0xff && raw[11] == (byte) 0xff) {
                return new byte[] {raw[12], raw[13], raw[14], raw[15]};
            }
        }
        return raw;
    }

    private static List<Cidr> parseCidrs(String raw) {
        List<Cidr> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        for (String item : raw.split(",")) {
            String value = item.trim();
            if (value.isEmpty()) {
                continue;
            }
            try {
                out.add(Cidr.parse(value));
            } catch (RuntimeException ignored) {
                // 单个非法 CIDR 忽略，不影响其余规则
            }
        }
        return out;
    }

    private record Cidr(byte[] network, int prefix) {
        static Cidr parse(String text) {
            try {
                String[] parts = text.split("/");
                InetAddress address = InetAddress.getByName(parts[0]);
                byte[] bytes = normalize(address.getAddress());
                int bits = bytes.length * 8;
                int prefix = parts.length > 1 ? Integer.parseInt(parts[1]) : bits;
                if (prefix < 0 || prefix > bits) {
                    throw new IllegalArgumentException("invalid prefix: " + text);
                }
                return new Cidr(bytes, prefix);
            } catch (java.net.UnknownHostException e) {
                throw new IllegalArgumentException("invalid CIDR: " + text, e);
            }
        }

        boolean matches(byte[] candidate) {
            if (candidate.length != network.length) {
                return false;
            }
            int full = prefix / 8;
            for (int i = 0; i < full; i++) {
                if (candidate[i] != network[i]) {
                    return false;
                }
            }
            int remainder = prefix % 8;
            if (remainder == 0) {
                return true;
            }
            int mask = 0xFF << (8 - remainder);
            return (candidate[full] & mask) == (network[full] & mask);
        }
    }
}