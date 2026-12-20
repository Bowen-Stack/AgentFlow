package com.agentflow.workflow.projector;

import com.agentflow.workflow.engine.EngineGatewayClient.EngineEvent;
import com.agentflow.workflow.execution.BudgetLedgerMapper;
import com.agentflow.workflow.execution.BudgetLedgerSeenMapper;
import com.agentflow.workflow.execution.BudgetService;
import com.agentflow.workflow.execution.NodeExecutionMapper;
import com.agentflow.workflow.execution.ProjectionSideEffects;
import com.agentflow.workflow.execution.ProjectorCursorMapper;
import com.agentflow.workflow.execution.WorkflowExecutionMapper;
import com.agentflow.workflow.gate.GateApprovers;
import com.agentflow.workflow.gate.GateTaskMapper;
import com.agentflow.workflow.notification.NotificationMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** 事件 → MySQL 执行索引的投影写入（与同事务推进游标，幂等可重放）。 */
@Service
public class ProjectorWriter implements ProjectionSideEffects {

    private static final Logger log = LoggerFactory.getLogger(ProjectorWriter.class);

    private final WorkflowExecutionMapper executions;
    private final NodeExecutionMapper nodes;
    private final ProjectorCursorMapper cursors;
    private final BudgetLedgerMapper budgets;
    private final BudgetLedgerSeenMapper budgetSeen;
    /** 真实 Spring 装配下用它按租户链记账与结算预占；旧单测不注入时退回单租户 accrue。 */
    private final BudgetService budgetService;
    private final GateTaskMapper gateTasks;
    private final NotificationMapper notifications;
    private final GateApprovers approvers;
    private final int monthlyCallLimit;
    private final long monthlyTokenLimit;
    private final String projectorKey;
    private final ObjectMapper json = new ObjectMapper();
    /** 运行时由 Spring 注入；旧单测不注入时 writeBatch 直接在当前线程执行。 */
    private TransactionTemplate txTemplate;
    private ProjectorDeadLetterMapper deadLetters;
    private Counter deadLetterCounter;

    public ProjectorWriter(WorkflowExecutionMapper executions, NodeExecutionMapper nodes,
                           ProjectorCursorMapper cursors, BudgetLedgerMapper budgets,
                           BudgetLedgerSeenMapper budgetSeen,
                           GateTaskMapper gateTasks, NotificationMapper notifications,
                           GateApprovers approvers,
                           @Value("${agentflow.tenant.monthly-call-limit:10000}") int callLimit,
                           @Value("${agentflow.tenant.monthly-token-limit:50000}")
                           long tokenLimit,
                           @Value("${agentflow.projector.space-id:}") String spaceId) {
        this(executions, nodes, cursors, budgets, budgetSeen, gateTasks, notifications,
                approvers, callLimit, tokenLimit, spaceId, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ProjectorWriter(WorkflowExecutionMapper executions, NodeExecutionMapper nodes,
                           ProjectorCursorMapper cursors, BudgetLedgerMapper budgets,
                           BudgetLedgerSeenMapper budgetSeen,
                           GateTaskMapper gateTasks, NotificationMapper notifications,
                           GateApprovers approvers,
                           @Value("${agentflow.tenant.monthly-call-limit:10000}") int callLimit,
                           @Value("${agentflow.tenant.monthly-token-limit:50000}")
                           long tokenLimit,
                           @Value("${agentflow.projector.space-id:}") String spaceId,
                           BudgetService budgetService) {
        this.executions = executions;
        this.nodes = nodes;
        this.cursors = cursors;
        this.budgets = budgets;
        this.budgetSeen = budgetSeen;
        this.gateTasks = gateTasks;
        this.notifications = notifications;
        this.approvers = approvers;
        this.monthlyCallLimit = callLimit;
        this.monthlyTokenLimit = tokenLimit;
        this.budgetService = budgetService;
        // 游标按 space 分区——分片部署时各 space 有独立游标，互不干扰
        this.projectorKey = spaceId.isEmpty() ? "engine-events" : "engine-events:" + spaceId;
    }

    @Autowired(required = false)
    public void setTransactionManager(PlatformTransactionManager transactionManager) {
        if (transactionManager != null) {
            this.txTemplate = new TransactionTemplate(transactionManager);
            this.txTemplate.setPropagationBehavior(
                    TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        }
    }

    @Autowired(required = false)
    public void setDeadLetters(ProjectorDeadLetterMapper deadLetters) {
        this.deadLetters = deadLetters;
    }

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry registry) {
        if (registry != null) {
            this.deadLetterCounter = Counter.builder("af_projector_dead_lettered_events_total")
                    .description("Events isolated to projector_dead_letter after projection failure")
                    .register(registry);
        }
    }

    public long currentCursor() {
        Long v = cursors.findLastSeq(projectorKey);
        return v == null ? 0L : v;
    }

    /**
     * 投影一批事件。
     *
     * <p>AF3-24：每条事件在独立事务里「投影 + 推进游标」；任意一条失败只回滚它自己的
     * 写入并落入 {@code projector_dead_letter}（保留原始载荷与错误原因、告警计数），
     * 游标照常越过它继续处理后面的行——一条脏事件不再卡住所有租户的状态写回。
     * 事务模板在单元测试里可以缺席（直接同步执行），运行时由 Spring 注入。
     */
    public long writeBatch(List<EngineEvent> events) {
        long maxSeq = 0L;
        for (EngineEvent e : events) {
            try {
                runInNewTx(() -> {
                    project(e);
                    cursors.upsert(projectorKey, e.seq());
                });
            } catch (RuntimeException ex) {
                handleDeadLetter(e, ex);
            }
            maxSeq = Math.max(maxSeq, e.seq());
        }
        return maxSeq;
    }

    private void handleDeadLetter(EngineEvent event, RuntimeException error) {
        log.error("projector event isolated to dead letter: seq={} type={} execution={} error={}",
                event.seq(), event.eventType(), event.executionId(), error.toString());
        if (deadLetterCounter != null) {
            deadLetterCounter.increment();
        }
        if (deadLetters == null) {
            // 无死信依赖（旧单测/手工构造）：保持旧的失败即抛出语义
            throw error;
        }
        String payloadJson = writeJsonSafe(event.payload());
        String message = truncate(error.getClass().getSimpleName() + ": "
                + (error.getMessage() == null ? "" : error.getMessage()), 900);
        runInNewTx(() -> {
            deadLetters.upsert(event, payloadJson, message);
            cursors.upsert(projectorKey, event.seq());
        });
    }

    private String writeJsonSafe(Object value) {
        try {
            return json.writeValueAsString(value == null ? Map.of() : value);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private void runInNewTx(Runnable action) {
        if (txTemplate == null) {
            action.run();
            return;
        }
        txTemplate.executeWithoutResult(status -> action.run());
    }

    @SuppressWarnings("unchecked")
    private void project(EngineEvent e) {
        Map<String, Object> p = e.payload() == null ? Map.of() : e.payload();
        switch (e.eventType()) {
            case "ExecutionStarted" -> executions.markRunning(e.executionId(), "RUNNING");
            case "ExecutionCompleted" -> {
                executions.markTerminal(e.executionId(), "SUCCEEDED",
                        asInt(p.get("tokenUsed")), asInt(p.get("stepsUsed")), null);
                onTerminalSideEffects(e.executionId());
            }
            case "ExecutionFailed" -> {
                executions.markTerminal(e.executionId(), "FAILED",
                        asInt(p.get("tokenUsed")), asInt(p.get("stepsUsed")),
                        (String) p.get("errorCode"));
                onTerminalSideEffects(e.executionId());
            }
            case "ExecutionCancelled" -> {
                executions.markTerminal(e.executionId(), "CANCELLED", 0, 0, null);
                // 挂起中的执行被取消：待办立即失效，否则审批人还能点一个已死的执行
                onTerminalSideEffects(e.executionId());
            }
            case "ExecutionTimedOut" -> {
                executions.markTerminal(e.executionId(), "TIMED_OUT", 0, 0,
                        "EXEC-DEADLINE_EXCEEDED");
                onTerminalSideEffects(e.executionId());
            }
            case "NodeScheduled" -> upsertNode(e, "SCHEDULED", p, null, null, null);
            case "NodeStarted" -> upsertNode(e, "RUNNING", p, null, null, null);
            case "NodeCompleted" -> {
                upsertNode(e, "SUCCEEDED", p, (String) p.get("outputDigest"), null, null);
                // 成本中心：节点完成的 token 消耗累加到租户月度账本。
                // 事件 seq 唯一键保证多副本/重放时只累加一次；
                // Redis 租约 fail-open 时也不再重复计费。
                if (budgetSeen.claim(e.seq(), e.executionId()) == 1) {
                    accrueNode(e.executionId(), billableTokens(p));
                }
            }
            case "NodeFailed" -> upsertNode(e, "FAILED", p, null,
                    (String) p.get("errorCode"), (String) p.get("message"));
            case "NodeSkipped" -> upsertNode(e, "SKIPPED", p, null, null, null);
            case "NodeSuspended" -> upsertNode(e, "SUSPENDED", p, null, null, null);
            case "GateSuspended" -> {
                // 节点状态只认 NodeSuspended：GateSuspended 的 payload 是「业务载荷」
                // （审批人/提示词/超时），不带 attempt，据此 upsert 会写出一条
                // attempt=0 的幽灵行，把真正的那次尝试留在 RUNNING 上。
                suspendGate(e, p);
            }
            case "GateResolved" -> resolveGate(e, p);
            default -> {
                // Command* / CheckpointCreated / ExecutionCreated / NodeRetryScheduled：
                // 不进节点索引；重试以新 attempt 行呈现（唯一键含 attempt）
            }
        }
    }

    /**
     * 月度账本应累加的节点 token：引擎把 MCP sampling 的 token 计入
     * NodeCompleted.tokenUsed（并在顶层带 samplingTokenUsed）。sampling 部分已由
     * connector-service 的 {@code SamplingBudgetRecorder} 记入同一本账，这里必须扣除，
     * 否则同一笔 sampling 会被记两次；调用次数只有投影器在 NodeCompleted 上计 1，
     * sampling 不额外计次。缺失/非法（非数字、负数、NaN/Inf）按 0 处理，
     * 结果不小于 0（异常载荷不会导致负额度）。
     */
    static int billableTokens(Map<String, Object> payload) {
        int tokenUsed = Math.max(0, asInt(payload.get("tokenUsed")));
        int sampling = samplingTokensOf(payload.get("samplingTokenUsed"));
        return Math.max(0, tokenUsed - sampling);
    }

    private static int samplingTokensOf(Object raw) {
        if (!(raw instanceof Number number)) {
            return 0;
        }
        double value = number.doubleValue();
        if (Double.isNaN(value) || Double.isInfinite(value) || value <= 0) {
            return 0;
        }
        if (value >= Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        return (int) value;
    }

    private void accrueNode(String executionId, int tokens) {
        if (budgetService != null) {
            var brief = executions.findBrief(executionId);
            if (brief != null) {
                budgetService.accrue(brief.tenantId(), BudgetLedgerMapper.currentPeriod(), 1,
                        tokens);
                return;
            }
        }
        budgets.accrue(executionId, BudgetLedgerMapper.currentPeriod(), tokens,
                monthlyCallLimit, monthlyTokenLimit);
    }

    private void settleBudget(String executionId) {
        if (budgetService != null) {
            budgetService.settleExecution(executionId);
        }
    }

    /** GateSuspended → 执行置 SUSPENDED + 待办 + 通知（审批人快照冻结在此刻）。 */
    @SuppressWarnings("unchecked")
    private void suspendGate(EngineEvent e, Map<String, Object> p) {
        ensureGateSuspended(e.executionId(), e.nodeKey(), p);
    }

    /**
     * 挂起执行的幂等副作用：执行置 SUSPENDED + 创建审批待办（唯一键执行/节点）+ 给审批人发通知
     * （通知 id 由业务键派生）。
     *
     * <p>对账任务（{@link com.agentflow.workflow.execution.ExecutionReaper}）发现引擎已挂起但
     * 投影缺失时也调用这里，确保「只补状态、不建待办」的旧问题不再出现。
     */
    @Override
    @SuppressWarnings("unchecked")
    @Transactional
    public void ensureGateSuspended(String executionId, String nodeKey, Map<String, Object> p) {
        Map<String, Object> payload = p == null ? Map.of() : p;
        executions.markSuspended(executionId);
        var brief = executions.findBrief(executionId);
        if (brief == null) {
            log.warn("gate suspended for unknown execution {}; skip projection", executionId);
            return;
        }
        // 已有待办（例如投影重放或对账重试）：不重建，避免覆盖已冻结的审批人/提示词
        if (gateTasks.findOne(executionId, nodeKey) != null) {
            return;
        }
        Map<String, Object> rule = payload.get("approversRule") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.of();
        List<String> gateApprovers = approvers.resolve(brief.tenantId(), rule);
        String prompt = payload.get("prompt") == null ? "" : String.valueOf(payload.get("prompt"));
        gateTasks.insert(new GateTaskMapper.GateRow(
                0L, UUID.randomUUID().toString(), executionId, nodeKey,
                brief.tenantId(), brief.definitionId(), prompt,
                writeJson(gateApprovers), writeJson(rule), "PENDING", null, null, null,
                timestampOf(payload.get("timeoutAt")), (String) payload.get("defaultBranch"), null));

        Map<String, Object> notify = new LinkedHashMap<>();
        notify.put("executionId", executionId);
        notify.put("nodeKey", nodeKey);
        notify.put("prompt", prompt);
        notify.put("definitionId", brief.definitionId());
        String payloadJson = writeJson(notify);
        for (String userId : gateApprovers) {
            notifications.insert(new NotificationMapper.NotificationRow(
                    0L, notificationId(executionId, nodeKey, userId),
                    brief.tenantId(), userId, "GATE_PENDING", payloadJson, null, null));
        }
    }

    /**
     * 终态副作用（幂等）：撤回挂起中的审批待办 + 释放额度预占。
     * 投影器与对账任务共用同一入口，避免两条路径各写一套。
     */
    @Override
    @Transactional
    public void onTerminalSideEffects(String executionId) {
        gateTasks.cancelByExecution(executionId);
        settleBudget(executionId);
    }

    /** GateResolved → 待办收敛 + 执行回到 RUNNING（引擎会立刻续跑）。 */
    private void resolveGate(EngineEvent e, Map<String, Object> p) {
        String decision = String.valueOf(p.getOrDefault("decision", ""));
        String status = switch (decision) {
            case "APPROVED" -> "APPROVED";
            case "TIMEOUT" -> "TIMEOUT";
            default -> "REJECTED";
        };
        gateTasks.resolve(e.executionId(), e.nodeKey(), status, decision,
                (String) p.get("resolvedBy"), (String) p.get("comment"));
        executions.markResumed(e.executionId());
    }

    private void upsertNode(EngineEvent e, String status, Map<String, Object> payload,
                            String outputDigest, String errorCode, String errorMessage) {
        nodes.upsert(new NodeExecutionMapper.NodeRow(
                0L, UUID.randomUUID().toString(), e.executionId(),
                e.nodeKey(), e.aggregateVersion(), status,
                asIntOr(payload.get("attempt"), 0),
                (String) payload.get("inputDigest"), outputDigest,
                asInt(payload.get("tokenUsed")), (Integer) payload.get("latencyMs"),
                modelOf(payload),
                0, errorCode, errorMessage,
                "RUNNING".equals(status) ? new Timestamp(System.currentTimeMillis()) : null,
                terminal(status) ? new Timestamp(System.currentTimeMillis()) : null));
    }

    private static boolean terminal(String status) {
        return "SUCCEEDED".equals(status) || "FAILED".equals(status)
                || "SKIPPED".equals(status) || "CANCELLED".equals(status);
    }

    /**
     * 节点真正用的模型：LLM 节点把 provider 解析后的模型名放在 output 里
     * （占位名会被回落到服务端默认模型，所以要记回落后的那个）。
     *
     * <p>非 LLM 节点没有这个字段；输出超过 256KB 时 payload 只剩引用与摘要，
     * 同样取不到——这两种情况都返回 null，用量页归到「未标注」，不猜。
     */
    private static String modelOf(Map<String, Object> payload) {
        if (!(payload.get("output") instanceof Map<?, ?> output)) {
            return null;
        }
        Object model = output.get("model");
        if (!(model instanceof String name) || name.isBlank()) {
            return null;
        }
        return name.length() > 128 ? name.substring(0, 128) : name;
    }

    /** 通知 id 由业务键派生（确定性 UUID）：投影重放不会重复通知同一个人。 */
    private static String notificationId(String executionId, String nodeKey, String userId) {
        String key = "gate|" + executionId + "|" + nodeKey + "|" + userId;
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private String writeJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("cannot serialize gate payload", e);
        }
    }

    private static Timestamp timestampOf(Object iso) {
        if (!(iso instanceof String text) || text.isBlank()) {
            return null;
        }
        try {
            return Timestamp.from(OffsetDateTime.parse(text).toInstant());
        } catch (Exception e) {
            return null;
        }
    }

    private static int asInt(Object v) {
        return v instanceof Number n ? n.intValue() : 0;
    }

    private static int asIntOr(Object v, int fallback) {
        return v instanceof Number n ? n.intValue() : fallback;
    }
}
