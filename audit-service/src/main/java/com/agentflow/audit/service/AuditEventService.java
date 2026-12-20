package com.agentflow.audit.service;

import com.agentflow.audit.repo.AuditEventMapper;
import com.agentflow.common.cache.RedisCircuitGuard;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/** 审计摄取：Redis 幂等去重（eventId，7d）+ 追加写；重复消息静默吞掉。 */
@Service
public class AuditEventService {

    private static final Logger log = LoggerFactory.getLogger(AuditEventService.class);

    private final AuditEventMapper mapper;
    private final StringRedisTemplate redis;
    private final Duration dedupTtl;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public AuditEventService(
            AuditEventMapper mapper, StringRedisTemplate redis,
            @Value("${agentflow.audit.mq-idempotency-ttl-hours:168}") long dedupTtlHours) {
        this.mapper = mapper;
        this.redis = redis;
        this.dedupTtl = Duration.ofHours(dedupTtlHours);
    }

    /** 返回 true = 新写入；false = 重复。 */
    public boolean ingest(AuditMessageDto msg) {
        String dedupKey = "af:audit:seen:" + msg.id();
        // 标记值区分"已确认写库"(DONE) 与"占用中/可能崩溃残留"(PENDING)。
        // 后者不能当成重复丢弃：旧实现 SETNX 后崩溃会让事件永久丢失。
        // Redis 熔断/不可用时直接跳过缓存层，只靠 DB 主键（audit_event.id）去重：
        // 消费端不再把「缓存写不进去」当成消费失败而让 broker 反复重投。
        String seen = safeGet(dedupKey);
        if ("DONE".equals(seen)) {
            return false;
        }
        if (seen == null) {
            safeSetIfAbsent(dedupKey, "PENDING");
        }
        try {
            mapper.insert(new AuditEventMapper.AuditRow(
                    0L, msg.id(), msg.tenantId(), msg.traceId(), msg.executionId(),
                    msg.actorId(), msg.eventType(),
                    msg.payloadRedacted() == null ? null
                            : objectMapper.writeValueAsString(msg.payloadRedacted()),
                    msg.tokenUsed(), msg.latencyMs(), occurredAtOf(msg), null));
            // 写库确认成功，原子覆盖为 DONE（保留原 TTL）
            safeSet(dedupKey, "DONE");
            return true;
        } catch (DuplicateKeyException e) {
            // 主键兜底去重：事件已存在，标记为 DONE 收敛残留的 PENDING
            safeSet(dedupKey, "DONE");
            return false;
        } catch (Exception e) {
            // 写库失败：删除标记放行重试（若原本是 DONE 被并发覆盖，这里删除后重试仍由主键兜底）
            safeDelete(dedupKey);
            log.error("audit insert failed id={} type={}", msg.id(), msg.eventType(), e);
            throw new IllegalStateException("audit insert failed", e);
        }
    }

    /** 事件实际发生时间（消息 occurredAt）；老生产者未带时退回落库时间，至少不丢时间线。 */
    private static Timestamp occurredAtOf(AuditMessageDto msg) {
        if (msg.occurredAt() != null && !msg.occurredAt().isBlank()) {
            try {
                return Timestamp.from(Instant.parse(msg.occurredAt()));
            } catch (RuntimeException ignored) {
                // 非法时间串：落到当前时间
            }
        }
        return new Timestamp(System.currentTimeMillis());
    }

    /** Redis 去重只是加速层，DB 主键才是权威；故障时降级为直接写库并留痕。 */
    private String safeGet(String key) {
        if (!RedisCircuitGuard.allow(redis)) {
            return null;
        }
        try {
            String value = redis.opsForValue().get(key);
            RedisCircuitGuard.success(redis);
            return value;
        } catch (RuntimeException e) {
            RedisCircuitGuard.failure(redis);
            log.warn("audit dedup redis get unavailable, falling back to db: {}", e.toString());
            return null;
        }
    }

    private void safeSetIfAbsent(String key, String value) {
        if (!RedisCircuitGuard.allow(redis)) {
            return;
        }
        try {
            redis.opsForValue().setIfAbsent(key, value, dedupTtl);
            RedisCircuitGuard.success(redis);
        } catch (RuntimeException e) {
            RedisCircuitGuard.failure(redis);
            log.warn("audit dedup redis set unavailable: {}", e.toString());
        }
    }

    private void safeSet(String key, String value) {
        if (!RedisCircuitGuard.allow(redis)) {
            return;
        }
        try {
            redis.opsForValue().set(key, value, dedupTtl);
            RedisCircuitGuard.success(redis);
        } catch (RuntimeException e) {
            RedisCircuitGuard.failure(redis);
            log.warn("audit dedup redis mark unavailable: {}", e.toString());
        }
    }

    private void safeDelete(String key) {
        if (!RedisCircuitGuard.allow(redis)) {
            return;
        }
        try {
            redis.delete(key);
            RedisCircuitGuard.success(redis);
        } catch (RuntimeException e) {
            RedisCircuitGuard.failure(redis);
            log.warn("audit dedup redis cleanup unavailable: {}", e.toString());
        }
    }
}
