package com.agentflow.common.security;

import com.agentflow.common.cache.RedisCircuitGuard;
import io.jsonwebtoken.Claims;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/** access token 的 jti 吊销账本；Redis TTL 与 token 剩余有效期一致。 */
public class AccessTokenBlacklist {

    private static final Logger log = LoggerFactory.getLogger(AccessTokenBlacklist.class);
    private static final String PREFIX = "af:jwt:blacklist:";

    private final StringRedisTemplate redis;

    public AccessTokenBlacklist(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public void revoke(Claims claims) {
        Date expiration = claims.getExpiration();
        revoke(claims.getId(), expiration == null ? Instant.EPOCH : expiration.toInstant());
    }

    public void revoke(String jti, Instant expiresAt) {
        if (jti == null || jti.isBlank()) {
            return;
        }
        Duration ttl = Duration.between(Instant.now(), expiresAt);
        // 已自然过期的 token 无需再占 Redis；尚未过期的记录只能活到 exp。
        // Java 17 没有 Duration.isPositive()（18+ 才有），用反向判断保持兼容。
        if (ttl.isNegative() || ttl.isZero()) {
            return;
        }
        if (!RedisCircuitGuard.allow(redis)) {
            log.error("jwt blacklist circuit open; access token NOT revoked: {}", jti);
            return;
        }
        try {
            redis.opsForValue().setIfAbsent(PREFIX + jti, "1", ttl);
            RedisCircuitGuard.success(redis);
        } catch (RuntimeException e) {
            RedisCircuitGuard.failure(redis);
            // 吊销尽力而为：Redis 断连/命令超时不能让 logout 整体失败（refresh 账本仍要吊销），
            // 但必须留痕——此时泄露的 access token 在剩余 TTL 内仍可用。
            // 捕获全部运行时数据访问异常：Lettuce 命令超时、序列化/脚本错误都不能漏成 500。
            log.error("jwt blacklist write failed; access token NOT revoked: {}", e.toString());
        }
    }

    public boolean isRevoked(String jti) {
        // 新签发的 token 必有 jti；缺失时 fail-closed，避免绕吊销路径。
        if (jti == null || jti.isBlank()) {
            return true;
        }
        if (!RedisCircuitGuard.allow(redis)) {
            return false;
        }
        try {
            boolean revoked = Boolean.TRUE.equals(redis.hasKey(PREFIX + jti));
            RedisCircuitGuard.success(redis);
            return revoked;
        } catch (RuntimeException e) {
            RedisCircuitGuard.failure(redis);
            // Redis 断连/命令超时时放行并留痕：吊销是 15 分钟窗口内的加固层，若 fail-closed
            // 会把整个 API 打成不可用（与限流过滤器同一取舍）；连接恢复后立即生效。
            log.warn("jwt blacklist unavailable, passing through: {}", e.toString());
            return false;
        }
    }
}
