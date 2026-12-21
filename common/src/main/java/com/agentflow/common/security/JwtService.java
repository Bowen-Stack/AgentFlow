package com.agentflow.common.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import javax.crypto.SecretKey;

/**
 * JWT 无状态认证（HS256）。claim：sub=userId, iss, aud, iat, exp, jti, roles, epoch。
 * epoch 与 app_user.token_epoch 对应：注销/封禁时自增，旧令牌立即失效。
 * 密钥 ≥32 字节，经环境变量注入。
 */
public class JwtService {

    public static final String ISSUER = "agentflow";
    public static final String AUDIENCE = "agentflow-api";

    private final SecretKey key;
    private final long ttlMillis;

    public JwtService(String secret, long ttlMillis) {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException("jwt secret must be >= 32 bytes");
        }
        this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.ttlMillis = ttlMillis;
    }

    /** 令牌 epoch claim 名。 */
    public static final String CLAIM_EPOCH = "epoch";

    /** 旧签名兼容：不带 epoch（按 0 处理）；新代码请使用带 epoch 的重载。 */
    public String issue(String userId, List<String> roles) {
        return issue(userId, roles, 0);
    }

    public String issue(String userId, List<String> roles, int tokenEpoch) {
        Date now = new Date();
        return Jwts.builder()
                .subject(userId)
                .issuer(ISSUER)
                .audience().add(AUDIENCE).and()
                .id(UUID.randomUUID().toString())
                .issuedAt(now)
                .expiration(new Date(now.getTime() + ttlMillis))
                .claim("roles", roles)
                .claim(CLAIM_EPOCH, tokenEpoch)
                .signWith(key, Jwts.SIG.HS256)
                .compact();
    }

    /** 读取令牌中的 epoch claim；缺省（旧令牌）按 0。 */
    public static int tokenEpochOf(Claims claims) {
        Object raw = claims.get(CLAIM_EPOCH);
        return raw instanceof Number number ? number.intValue() : 0;
    }

    /** 验签 + iss/aud/过期校验；失败抛 io.jsonwebtoken.JwtException。 */
    public AuthenticatedUser verify(String token) {
        return authenticatedUser(verifyClaims(token));
    }

    /** 需要 jti/exp 做吊销或审计时使用同一套验签路径，避免两条校验口径漂移。 */
    public Claims verifyClaims(String token) {
        return Jwts.parser()
                .verifyWith(key)
                .requireIssuer(ISSUER)
                .requireAudience(AUDIENCE)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    @SuppressWarnings("unchecked")
    public AuthenticatedUser authenticatedUser(Claims claims) {
        Object roles = claims.get("roles");
        List<String> roleList = roles instanceof List<?> list
                ? list.stream().map(String::valueOf).toList()
                : List.<String>of();
        return new AuthenticatedUser(claims.getSubject(), roleList);
    }
}
