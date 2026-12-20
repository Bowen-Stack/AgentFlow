package com.agentflow.workflow.execution;

import com.agentflow.common.cache.RedisCircuitGuard;
import com.agentflow.common.error.BusinessException;
import com.agentflow.workflow.audit.AuditMessage;
import com.agentflow.workflow.audit.AuditPublisher;
import com.agentflow.workflow.engine.EngineGatewayClient;
import com.agentflow.workflow.lease.RedisLease;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 执行看护：把「永远停在运行中」的执行收口，并修正投影漂移。
 *
 * <p>引擎是事件真相源、控制面只是投影。引擎未发终态事件时（崩溃、派发中断），投影会永远
 * 停在 PENDING/RUNNING。本类以引擎状态为准做两件事：
 * <ol>
 * <li>引擎已终态而投影滞后 → 补齐投影，记 EXECUTION_RECONCILED；</li>
 * <li>引擎不认识该执行且已过 deadline/派发宽限 → 落终态，记 EXECUTION_REAPED。</li>
 * </ol>
 *
 * <p>安全措施：只在 deadline 后动手（避开正常收尾）、落终态前先查引擎（避免投影延迟被
 * 误判为执行死亡）、引擎仍持有租约则重新计时、连续 N 轮不可达才收口（404 可立即收口）。
 */
@Component
public class ExecutionReaper {

    private static final Logger log = LoggerFactory.getLogger(ExecutionReaper.class);

    private static final String LEASE_KEY = "af:reap:leader";
    /** 租约覆盖整轮扫描（候选最多 200 条，每条一次引擎调用）。 */
    private static final Duration LEASE_TTL = Duration.ofSeconds(120);
    private static final Set<String> TERMINAL =
            Set.of("SUCCEEDED", "FAILED", "CANCELLED", "TIMED_OUT");

    /** 引擎连不上时按执行维度记「连续不可达」轮数，不把一次抖动当死亡证明。 */
    private static final String UNREACHABLE_PREFIX = "af:reap:unreachable:";
    /** 引擎与 workflow-service 共用 Redis，租约键可以当作「本实例有活任务」的弱信号。 */
    private static final String ENGINE_LEASE_PREFIX = "af:lease:";
    private static final Duration UNREACHABLE_TTL = Duration.ofMinutes(15);

    /** 派发丢失：行已插入，引擎从没收到过。 */
    static final String DISPATCH_LOST = "EXEC-DISPATCH-LOST";
    /** 超过 deadline 仍未收口：与引擎侧超时用同一个码，界面不必区分来源。 */
    static final String DEADLINE_EXCEEDED = "EXEC-DEADLINE_EXCEEDED";

    /** 看护者自己的审计身份：不是某个用户做的，别冒充。 */
    static final String ACTOR = "system:reaper";

    private final WorkflowExecutionMapper executions;
    private final EngineGatewayClient engine;
    private final AuditPublisher audit;
    private final RedisLease lease;
    private final StringRedisTemplate redis;
    private ProjectionSideEffects projector;
    private final boolean enabled;
    private final long graceMs;
    private final long pendingGraceMs;
    private final int batch;
    private final int confirmations;

    public ExecutionReaper(WorkflowExecutionMapper executions, EngineGatewayClient engine,
                           AuditPublisher audit, StringRedisTemplate redis,
                           @Value("${agentflow.execution.reap.enabled:true}") boolean enabled,
                           @Value("${agentflow.execution.reap.grace-ms:120000}") long graceMs,
                           @Value("${agentflow.execution.reap.pending-grace-ms:180000}")
                           long pendingGraceMs,
                           @Value("${agentflow.execution.reap.batch:50}") int batch,
                           @Value("${agentflow.execution.reap.unreachable-confirmations:3}")
                           int confirmations) {
        this.executions = executions;
        this.engine = engine;
        this.audit = audit;
        this.lease = new RedisLease(redis);
        this.redis = redis;
        this.enabled = enabled;
        this.graceMs = graceMs;
        this.pendingGraceMs = pendingGraceMs;
        this.batch = batch;
        this.confirmations = Math.max(1, confirmations);
    }

    /** Spring 注入：对账到终态/挂起时复用投影器的幂等副作用（撤回待办、建审批任务、结算额度）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setProjector(ProjectionSideEffects projector) {
        this.projector = projector;
    }

    /** 一轮扫描的结果。数字都进日志与管理端，出问题时能回答「看护到底做了什么」。 */
    public record SweepReport(int scanned, int reconciled, int reaped, int alive, int failed) {

        public String describe() {
            return "扫描 " + scanned + " 条：自愈 " + reconciled + "、收口 " + reaped
                    + "、仍在运行 " + alive + "、异常 " + failed;
        }
    }

    /**
     * 管理端预览用的一行：与看护实际会处理的候选同一套口径（同样的宽限、同样的排序），
     * 只多算了「超期多久」这类给人看的字段。
     */
    public record StaleView(String executionId, String tenantId, String definitionId,
                            String status, String createdAt, String deadlineAt,
                            long overdueSeconds, boolean neverStarted) {
    }

    private enum Outcome { RECONCILED, REAPED, ALIVE }

    @Scheduled(fixedDelayString = "${agentflow.execution.reap.interval-ms:60000}",
            initialDelayString = "${agentflow.execution.reap.initial-delay-ms:45000}")
    public void poll() {
        if (!enabled || !lease.hold(LEASE_KEY, LEASE_TTL)) {
            return;
        }
        try {
            sweep();
        } catch (Exception e) {
            // 看护本身失败不该让进程不安：下一轮再来
            log.warn("execution reap round failed: {}", e.toString());
            log.debug("execution reap round failed", e);
        }
    }

    public SweepReport sweep() {
        Instant now = Instant.now();
        List<WorkflowExecutionMapper.ExecutionRow> candidates = stale(now, batch);
        int reconciled = 0;
        int reaped = 0;
        int alive = 0;
        int failed = 0;
        for (WorkflowExecutionMapper.ExecutionRow row : candidates) {
            try {
                switch (inspect(row)) {
                    case RECONCILED -> reconciled++;
                    case REAPED -> reaped++;
                    default -> alive++;
                }
            } catch (Exception e) {
                // 一条坏行不该让整轮停下：剩下的候选下一轮还在（它们不会自己消失）
                failed++;
                log.warn("reap candidate {} failed: {}", row.id(), e.toString());
                log.debug("reap candidate failed", e);
            }
        }
        if (reconciled + reaped > 0) {
            log.info("execution reap: {}", new SweepReport(candidates.size(), reconciled, reaped,
                    alive, failed).describe());
        }
        return new SweepReport(candidates.size(), reconciled, reaped, alive, failed);
    }

    /** 当前会被看护处理的候选（只读，不改任何状态）。 */
    public List<StaleView> staleViews(int limit) {
        return stale(Instant.now(), limit).stream().map(ExecutionReaper::view).toList();
    }

    private List<WorkflowExecutionMapper.ExecutionRow> stale(Instant now, int limit) {
        return executions.findStale(
                Timestamp.from(now.minusMillis(graceMs)),
                Timestamp.from(now.minusMillis(pendingGraceMs)),
                Math.min(Math.max(limit, 1), 200));
    }

    /** 候选 → 对外视图：超期秒数按「离 deadline 多久」算，派发未确认按创建时间算。 */
    private static StaleView view(WorkflowExecutionMapper.ExecutionRow row) {
        boolean neverStarted = "PENDING".equals(row.status())
                || "DISPATCH_UNKNOWN".equals(row.status());
        Instant since = neverStarted || row.deadlineAt() == null
                ? (row.createdAt() == null ? Instant.now() : row.createdAt().toInstant())
                : row.deadlineAt().toInstant();
        return new StaleView(row.id(), row.tenantId(), row.definitionId(), row.status(),
                row.createdAt() == null ? null : row.createdAt().toInstant().toString(),
                row.deadlineAt() == null ? null : row.deadlineAt().toInstant().toString(),
                Math.max(0, Duration.between(since, Instant.now()).getSeconds()), neverStarted);
    }

    private Outcome inspect(WorkflowExecutionMapper.ExecutionRow row) {
        final Optional<Map<String, Object>> state;
        try {
            state = engine.findExecutionState(row.id());
        } catch (BusinessException e) {
            // 连不上不等于死了：一次 502、GC 停顿或网关重启都只是抖动。
            // 旧实现在这里立刻收口，与 EngineGatewayClient 注释里「得再看一轮」
            // 的承诺相反；现在要求连续 N 轮确认，404 仍保持立即收口。
            return deferOrReap(row, "engine-unreachable");
        }
        // 问得通就说明这一路恢复了，连续不可达计数重新来过
        clearUnreachable(row.id());
        if (state.isEmpty()) {
            return postMortem(row, "engine-unknown");
        }
        return reconcile(row, state.get());
    }

    /**
     * 引擎不可达时的处置：先看它是否还持有执行租约，再看连续不可达轮数。
     *
     * <p>租约只做冲突降级，不是「一定活着」的证据，所以这里只用来暂缓，不作为
     * 永久免死的理由；Redis 自己也不可用时一律不动手（保守方向）。
     */
    private Outcome deferOrReap(WorkflowExecutionMapper.ExecutionRow row, String cause) {
        if (engineLeaseHeld(row.id())) {
            clearUnreachable(row.id());
            log.info("execution {} engine unreachable but lease held; defer", row.id());
            return Outcome.ALIVE;
        }
        String key = UNREACHABLE_PREFIX + row.id();
        long streak;
        if (!RedisCircuitGuard.allow(redis)) {
            return Outcome.ALIVE;
        }
        try {
            Long count = redis.opsForValue().increment(key);
            streak = count == null ? 1L : count;
            if (streak == 1L) {
                redis.expire(key, UNREACHABLE_TTL);
            }
            RedisCircuitGuard.success(redis);
        } catch (RuntimeException e) {
            RedisCircuitGuard.failure(redis);
            // 计数写不进去时宁可多等几轮，也不要在 Redis 抖动时误杀
            log.warn("execution reap unreachable counter unavailable: {}", e.toString());
            return Outcome.ALIVE;
        }
        if (streak < confirmations) {
            log.info("execution {} engine unreachable ({}/{}); awaiting confirmation",
                    row.id(), streak, confirmations);
            return Outcome.ALIVE;
        }
        clearUnreachable(row.id());
        return postMortem(row, cause);
    }

    private boolean engineLeaseHeld(String executionId) {
        if (!RedisCircuitGuard.allow(redis)) {
            return false;
        }
        try {
            boolean held = Boolean.TRUE.equals(redis.hasKey(ENGINE_LEASE_PREFIX + executionId));
            RedisCircuitGuard.success(redis);
            return held;
        } catch (RuntimeException e) {
            RedisCircuitGuard.failure(redis);
            return false;
        }
    }

    private void clearUnreachable(String executionId) {
        if (!RedisCircuitGuard.allow(redis)) {
            return;
        }
        try {
            redis.delete(UNREACHABLE_PREFIX + executionId);
            RedisCircuitGuard.success(redis);
        } catch (RuntimeException e) {
            RedisCircuitGuard.failure(redis);
            log.debug("execution reap counter cleanup failed: {}", e.toString());
        }
    }

    /** 引擎的状态与投影不一致：把引擎的事实抄到投影上。 */
    private Outcome reconcile(WorkflowExecutionMapper.ExecutionRow row, Map<String, Object> state) {
        String status = text(state.get("status"));
        if (status == null || status.equals(row.status())) {
            return Outcome.ALIVE;
        }
        if (!TERMINAL.contains(status) && !"RUNNING".equals(status) && !"SUSPENDED".equals(status)) {
            // 未知状态：不动投影，等事件。宁可多跑一轮，也不要按猜测写状态
            log.debug("execution {} reports unknown status {}; leave projection", row.id(), status);
            return Outcome.ALIVE;
        }
        apply(row.id(), row.status(), status, asInt(state.get("tokenUsed")),
                asInt(state.get("stepsUsed")), text(state.get("errorCode")));
        audit.publish(AuditMessage.of(row.tenantId(), row.id(), ACTOR, "EXECUTION_RECONCILED",
                Map.of("from", row.status(), "to", status, "cause", "projection-drift")));
        log.info("reconciled execution {} {} → {} from engine state", row.id(), row.status(), status);
        return Outcome.RECONCILED;
    }

    private void apply(String executionId, String from, String to, int tokenUsed, int stepsUsed,
                       String errorCode) {
        switch (to) {
            case "RUNNING" -> executions.markRunning(executionId, "RUNNING");
            case "SUSPENDED" -> {
                // 挂起必然由运行而来：投影还停在 PENDING 时先补上 RUNNING，
                // 否则 markSuspended 的状态守卫会把这行挡掉，状态链条就断在这里。
                // DISPATCH_UNKNOWN 可被 markSuspended 直接接纳（同样先补 started_at）。
                if ("PENDING".equals(from)) {
                    executions.markRunning(executionId, "RUNNING");
                }
                reconcileSuspendedGates(executionId);
            }
            default -> {
                executions.markTerminal(executionId, to, tokenUsed, stepsUsed, errorCode);
                if (projector != null) {
                    projector.onTerminalSideEffects(executionId);
                }
            }
        }
    }

    /**
     * 挂起状态对账的副作用（AF3-25）：复用投影器的幂等逻辑补建审批待办与通知。
     *
     * <p>优先从引擎事件流取最近的 GateSuspended 载荷（提示词、审批人规则、超时时间）；
     * 引擎事件不可达时退化为按当前状态、默认审批规则建待办——至少让审批人能处理，
     * 而不是执行显示挂起却没有待办入口。已有待办时 ensureGateSuspended 不会覆盖。
     */
    private void reconcileSuspendedGates(String executionId) {
        if (projector == null) {
            executions.markSuspended(executionId);
            return;
        }
        Map<String, Object> payload = findSuspendedGatePayload(executionId);
        String nodeKey = payload == null ? null : String.valueOf(payload.remove("_nodeKey"));
        if (nodeKey == null || nodeKey.isBlank() || "null".equals(nodeKey)) {
            nodeKey = findSuspendedNode(executionId);
        }
        if (nodeKey == null || nodeKey.isBlank()) {
            executions.markSuspended(executionId);
            return;
        }
        Map<String, Object> effective = payload == null ? new java.util.LinkedHashMap<>() : payload;
        if (!(effective.get("approversRule") instanceof Map<?, ?>)) {
            effective.putIfAbsent("approversRule", Map.of("type", "ROLE", "role", "ADMIN"));
        }
        effective.putIfAbsent("prompt", "等待人工审批");
        projector.ensureGateSuspended(executionId, nodeKey, effective);
    }

    private Map<String, Object> findSuspendedGatePayload(String executionId) {
        try {
            var page = engine.executionEvents(executionId, 0L, 500);
            if (page == null || page.events() == null) {
                return null;
            }
            Map<String, Object> found = null;
            for (var event : page.events()) {
                if ("GateSuspended".equals(event.eventType())) {
                    Map<String, Object> copy = new java.util.LinkedHashMap<>(
                            event.payload() == null ? Map.of() : event.payload());
                    copy.put("_nodeKey", event.nodeKey());
                    found = copy;
                } else if ("GateResolved".equals(event.eventType()) && found != null
                        && event.nodeKey() != null && event.nodeKey().equals(found.get("_nodeKey"))) {
                    found = null;
                }
            }
            return found;
        } catch (RuntimeException e) {
            log.debug("reaper could not load gate payload for {}: {}", executionId, e.toString());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private String findSuspendedNode(String executionId) {
        try {
            var state = engine.findExecutionState(executionId).orElse(null);
            if (state == null || !(state.get("nodes") instanceof Map<?, ?> nodes)) {
                return null;
            }
            for (var entry : nodes.entrySet()) {
                if (entry.getValue() instanceof Map<?, ?> node
                        && "SUSPENDED".equals(node.get("status"))) {
                    return String.valueOf(entry.getKey());
                }
            }
        } catch (RuntimeException e) {
            log.debug("reaper could not resolve suspended node for {}: {}", executionId, e.toString());
        }
        return null;
    }

    /** 不会再有事件来了：落终态。PENDING / DISPATCH_UNKNOWN 归因派发丢失，RUNNING 归因超时。 */
    private Outcome postMortem(WorkflowExecutionMapper.ExecutionRow row, String cause) {
        boolean neverStarted = "PENDING".equals(row.status())
                || "DISPATCH_UNKNOWN".equals(row.status());
        String code = neverStarted ? DISPATCH_LOST : DEADLINE_EXCEEDED;
        String status = neverStarted ? "FAILED" : "TIMED_OUT";
        executions.markTerminal(row.id(), status, row.tokenUsed(), row.stepsUsed(), code);
        if (projector != null) {
            projector.onTerminalSideEffects(row.id());
        }
        audit.publish(AuditMessage.of(row.tenantId(), row.id(), ACTOR, "EXECUTION_REAPED",
                Map.of("from", row.status(), "to", status, "errorCode", code, "cause", cause,
                        "deadlineAt", row.deadlineAt() == null ? ""
                                : row.deadlineAt().toInstant().toString())));
        log.warn("reaped execution {} ({} → {}) cause={} code={}",
                row.id(), row.status(), status, cause, code);
        return Outcome.REAPED;
    }

    private static String text(Object value) {
        return value instanceof String s && !s.isBlank() ? s : null;
    }

    private static int asInt(Object value) {
        return value instanceof Number n ? n.intValue() : 0;
    }
}
