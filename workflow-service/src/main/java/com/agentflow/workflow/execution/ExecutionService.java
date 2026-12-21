package com.agentflow.workflow.execution;

import com.agentflow.workflow.engine.EngineGatewayClient;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.pii.PiiMasker;
import com.agentflow.common.tenant.TenantContext.TenantInfo;
import com.agentflow.workflow.audit.AuditMessage;
import com.agentflow.workflow.audit.AuditPublisher;
import com.agentflow.workflow.workflow.WorkflowDefinitionMapper;
import com.agentflow.workflow.workflow.WorkflowVersionMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** 执行触发：RBAC + 幂等键 + 政策钳制 + PII 第一层脱敏 + 引擎派发。 */
@Service
public class ExecutionService {

    private static final Logger log = LoggerFactory.getLogger(ExecutionService.class);

    private final WorkflowExecutionMapper executions;
    private final WorkflowDefinitionMapper definitions;
    private final WorkflowVersionMapper versions;
    private final EngineGatewayClient engine;
    private final AuditPublisher audit;
    private final CanaryService canary;
    private final UsageService usage;
    private final BudgetLedgerMapper budgets;
    private final ExecutionSlotClaimer slotClaimer;
    private final PreviewRateLimiter previewRateLimiter;
    private final BudgetService budgetService;
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final int defaultTokenBudget;
    private final int defaultMaxSteps;
    private final int defaultDeadlineMs;
    private final List<String> authorizedConnectors;
    /** 试跑允许的最长等待：上游可能是两三次真实模型调用，给足但不无限等。 */
    private static final int PREVIEW_TIMEOUT_MS = 120_000;

    /** 兼容既有单测/手工构造：试跑限流退化为进程内默认窗口（20 次/分钟）。 */
    public ExecutionService(
            WorkflowExecutionMapper executions, WorkflowDefinitionMapper definitions,
            WorkflowVersionMapper versions, EngineGatewayClient engine, AuditPublisher audit,
            CanaryService canary, UsageService usage, BudgetLedgerMapper budgets,
            ExecutionSlotClaimer slotClaimer,
            @Value("${agentflow.tenant.default-token-budget}") int defaultTokenBudget,
            @Value("${agentflow.tenant.default-max-steps}") int defaultMaxSteps,
            @Value("${agentflow.tenant.default-deadline-ms}") int defaultDeadlineMs,
            @Value("${agentflow.engine.authorized-connectors}") String authorizedConnectors) {
        this(executions, definitions, versions, engine, audit, canary, usage, budgets,
                slotClaimer, defaultTokenBudget, defaultMaxSteps, defaultDeadlineMs,
                authorizedConnectors, new PreviewRateLimiter(20), null);
    }

    public ExecutionService(
            WorkflowExecutionMapper executions, WorkflowDefinitionMapper definitions,
            WorkflowVersionMapper versions, EngineGatewayClient engine, AuditPublisher audit,
            CanaryService canary, UsageService usage, BudgetLedgerMapper budgets,
            ExecutionSlotClaimer slotClaimer,
            @Value("${agentflow.tenant.default-token-budget}") int defaultTokenBudget,
            @Value("${agentflow.tenant.default-max-steps}") int defaultMaxSteps,
            @Value("${agentflow.tenant.default-deadline-ms}") int defaultDeadlineMs,
            @Value("${agentflow.engine.authorized-connectors}") String authorizedConnectors,
            PreviewRateLimiter previewRateLimiter) {
        this(executions, definitions, versions, engine, audit, canary, usage, budgets,
                slotClaimer, defaultTokenBudget, defaultMaxSteps, defaultDeadlineMs,
                authorizedConnectors, previewRateLimiter, null);
    }

    @Autowired
    public ExecutionService(
            WorkflowExecutionMapper executions, WorkflowDefinitionMapper definitions,
            WorkflowVersionMapper versions, EngineGatewayClient engine, AuditPublisher audit,
            CanaryService canary, UsageService usage, BudgetLedgerMapper budgets,
            ExecutionSlotClaimer slotClaimer,
            @Value("${agentflow.tenant.default-token-budget}") int defaultTokenBudget,
            @Value("${agentflow.tenant.default-max-steps}") int defaultMaxSteps,
            @Value("${agentflow.tenant.default-deadline-ms}") int defaultDeadlineMs,
            @Value("${agentflow.engine.authorized-connectors}") String authorizedConnectors,
            PreviewRateLimiter previewRateLimiter, BudgetService budgetService) {
        this.executions = executions;
        this.definitions = definitions;
        this.versions = versions;
        this.engine = engine;
        this.audit = audit;
        this.canary = canary;
        this.usage = usage;
        this.budgets = budgets;
        this.slotClaimer = slotClaimer;
        this.defaultTokenBudget = defaultTokenBudget;
        this.defaultMaxSteps = defaultMaxSteps;
        this.defaultDeadlineMs = defaultDeadlineMs;
        this.authorizedConnectors = java.util.Arrays.stream(authorizedConnectors.split(","))
                .map(String::trim).filter(v -> !v.isEmpty()).toList();
        this.previewRateLimiter = previewRateLimiter == null
                ? new PreviewRateLimiter(20) : previewRateLimiter;
        this.budgetService = budgetService;
    }

    public record PolicyRequest(Integer tokenBudget, Integer maxSteps, Integer deadlineMs) {
    }

    public record TriggerResult(String executionId, String status, boolean idempotentReplay) {
    }

    /**
     * 这个工作流正在占用引擎的执行数（{@code PENDING} / {@code RUNNING}）。
     *
     * <p>调度器用它判断补跑还能不能继续；把「什么算占用」收在这里一份，
     * 免得触发侧与派发侧各写一套状态集合。
     */
    public int activeCount(String definitionId) {
        return executions.countActive(definitionId);
    }

    public TriggerResult trigger(TenantInfo tenant, String definitionId, String versionId,
                                 String idempotencyKey, Map<String, Object> variables,
                                 PolicyRequest policy, String traceId) {
        if (!tenant.atLeast("EDITOR")) {
            audit.publish(AuditMessage.of(tenant.tenantId(), null, tenant.userId(),
                    "WF_FORBIDDEN_ATTEMPT", Map.of("action", "EXECUTE",
                            "definitionId", definitionId)));
            throw new BusinessException(ErrorCode.WF_FORBIDDEN_001, "insufficient role");
        }
        return dispatch(tenant.tenantId(), tenant.userId(), definitionId, versionId,
                idempotencyKey, variables, policy, traceId);
    }

    /**
     * 外部入口（webhook / 定时）的执行触发：没有登录用户，凭据由调用方（触发器）校验。
     *
     * <p>仍然走同一套派发逻辑：幂等键、版本解析、政策钳制、PII 脱敏、审计一个不少，
     * 区别只是不再做租户角色判断——触发器的权限在创建时已经由 EDITOR 确认过。
     */
    public TriggerResult triggerFromExternal(String tenantId, String actorId, String definitionId,
                                             String versionId, String idempotencyKey,
                                             Map<String, Object> variables, String traceId) {
        return dispatch(tenantId, actorId, definitionId, versionId, idempotencyKey,
                variables, null, traceId);
    }

    private TriggerResult dispatch(String tenantId, String userId, String definitionId,
                                   String versionId, String idempotencyKey,
                                   Map<String, Object> variables, PolicyRequest policy,
                                   String traceId) {
        validatePolicy(policy);
        var def = definitions.findByIdAndTenant(definitionId, tenantId);
        if (def == null) {
            throw new BusinessException(ErrorCode.WF_NOT_FOUND_001, "resource not found");
        }
        String requestDigest = requestDigest(versionId, variables, policy);
        var replayed = executions.findByIdempotency(tenantId, definitionId, idempotencyKey);
        if (replayed != null) {
            if (ExecutionSlotClaimer.digestConflict(replayed, requestDigest)) {
                throw idempotencyConflict(tenantId, userId, definitionId, replayed.id());
            }
            return new TriggerResult(replayed.id(), replayed.status(), true);
        }
        // 并发上限（0 = 不限）的「门口快速失败」：先在锁外挡一道，省掉版本解析/政策钳制
        // 等无用功，也不要先插一行再失败——那会留下一条假的 PENDING。
        // 这不是最终的并发安全保证：count 与 insert 之间的窗口由下面 slotClaimer 的
        // 事务内原子判定关闭。幂等回放放前面：已跑过的执行不算「新占一个坑」。
        if (def.maxConcurrent() > 0 && executions.countActive(def.id()) >= def.maxConcurrent()) {
            audit.publish(AuditMessage.of(tenantId, null, userId,
                    "EXECUTION_REJECTED", Map.of("definitionId", definitionId,
                            "reason", "CONCURRENCY_LIMIT",
                            "maxConcurrent", def.maxConcurrent())));
            throw new BusinessException(ErrorCode.WF_CONCURRENCY_001,
                    "workflow already has " + def.maxConcurrent() + " running executions");
        }
        // 月度额度不再在这里做「先读后写」检查：真正的原子预占在 slotClaimer 的短事务里
        // 与执行行创建一起完成（额度不足抛出 WF-BUDGET-001，事务回滚）。
        // 灰度分流：未显式指定版本时，按 canary 配置路由到新旧版本；审计留痕。
        String effectiveVersionId = versionId;
        if (versionId == null) {
            CanaryService.Decision decision = canary.route(definitionId, def.currentVersionId());
            if (decision != null) {
                effectiveVersionId = decision.versionId();
                audit.publish(AuditMessage.of(tenantId, null, userId,
                        "WF_CANARY_ROUTED", Map.of("definitionId", definitionId,
                                "versionId", decision.versionId(),
                                "canary", decision.canary(), "percent", decision.percent())));
            }
        }
        var version = resolveVersion(def, effectiveVersionId);

        // 政策钳制：任何字段超租户上限即下调并审计
        int tokenBudget = clamp(policy != null ? policy.tokenBudget() : null, defaultTokenBudget);
        int maxSteps = clamp(policy != null ? policy.maxSteps() : null, defaultMaxSteps);
        int deadlineMs = clamp(policy != null ? policy.deadlineMs() : null, defaultDeadlineMs);
        boolean clamped = (policy != null)
                && ((policy.tokenBudget() != null && policy.tokenBudget() > tokenBudget)
                || (policy.maxSteps() != null && policy.maxSteps() > maxSteps)
                || (policy.deadlineMs() != null && policy.deadlineMs() > deadlineMs));
        if (clamped) {
            audit.publish(AuditMessage.of(tenantId, null, userId,
                    "WF_POLICY_CLAMPED", Map.of("definitionId", definitionId,
                            "requested", policy.toString(),
                            "effective", "tokenBudget=" + tokenBudget + ",maxSteps=" + maxSteps
                                    + ",deadlineMs=" + deadlineMs)));
        }

        // PII 第一层脱敏（pii-v2）：递归处理变量中的字符串
        var masked = maskVariables(variables == null ? Map.of() : variables);
        Map<String, Object> maskedVars = masked.values();
        if (!masked.categories().isEmpty()) {
            audit.publish(AuditMessage.of(tenantId, null, userId,
                    "PII_MASKED", Map.of("definitionId", definitionId,
                            "categories", masked.categories(), "version", PiiMasker.VERSION)));
        }

        String executionId = UUID.randomUUID().toString();
        var row = new WorkflowExecutionMapper.ExecutionRow(
                0L, executionId, definitionId, version.id(), tenantId,
                userId, "PENDING", idempotencyKey, traceId,
                tokenBudget, maxSteps,
                new Timestamp(System.currentTimeMillis() + deadlineMs),
                0, 0, null, null, null, null, requestDigest);
        // 并发上限的权威判定 + 落行：短事务内锁定义行 → 重查幂等 →
        // count → insert 原子完成，关闭上面门口检查与 insert 之间的 check-then-act 窗口。
        final ExecutionSlotClaimer.ClaimResult claim;
        try {
            claim = slotClaimer.claim(row, def.maxConcurrent());
        } catch (BusinessException e) {
            if (e.errorCode() == ErrorCode.WF_BUDGET_001) {
                audit.publish(AuditMessage.of(tenantId, null, userId, "EXECUTION_REJECTED",
                        Map.of("definitionId", definitionId,
                                "reason", "BUDGET_EXCEEDED",
                                "period", BudgetLedgerMapper.currentPeriod())));
            }
            throw e;
        }
        if (claim.outcome() == ExecutionSlotClaimer.Outcome.REPLAY) {
            var existing = claim.row();
            return new TriggerResult(existing.id(), existing.status(), true);
        }
        if (claim.outcome() == ExecutionSlotClaimer.Outcome.CONFLICT) {
            throw idempotencyConflict(tenantId, userId, definitionId, null);
        }
        if (claim.outcome() == ExecutionSlotClaimer.Outcome.LIMIT_REACHED) {
            // 门口检查放行、但等锁期间被别的派发占满：与门口拒绝同口径留痕。
            audit.publish(AuditMessage.of(tenantId, null, userId,
                    "EXECUTION_REJECTED", Map.of("definitionId", definitionId,
                            "reason", "CONCURRENCY_LIMIT",
                            "maxConcurrent", def.maxConcurrent())));
            throw new BusinessException(ErrorCode.WF_CONCURRENCY_001,
                    "workflow already has " + def.maxConcurrent() + " running executions");
        }

        // 预占时按月度剩余额度钳制过的 token 预算才是本次执行真正可用的上限
        int effectiveTokenBudget = claim.effectiveTokenBudget() != null
                ? claim.effectiveTokenBudget() : tokenBudget;
        if (effectiveTokenBudget < tokenBudget) {
            audit.publish(AuditMessage.of(tenantId, executionId, userId,
                    "WF_POLICY_CLAMPED", Map.of("definitionId", definitionId,
                            "reason", "MONTHLY_TOKEN_BUDGET_REMAINING",
                            "requested", "tokenBudget=" + tokenBudget,
                            "effective", "tokenBudget=" + effectiveTokenBudget)));
        }

        Map<String, Object> engineRequest = new LinkedHashMap<>();
        engineRequest.put("executionId", executionId);
        engineRequest.put("definitionId", definitionId);
        engineRequest.put("versionId", version.id());
        engineRequest.put("tenantId", tenantId);
        engineRequest.put("spaceId", tenantId);
        engineRequest.put("triggeredBy", userId);
        engineRequest.put("idempotencyKey", idempotencyKey);
        engineRequest.put("versionSnapshot", readJson(version.dslJson()));
        engineRequest.put("authorizedConnectorIds", authorizedFor(tenantId));
        engineRequest.put("initialVariables", maskedVars);
        engineRequest.put("policy", Map.of("tokenBudget", effectiveTokenBudget,
                "maxSteps", maxSteps, "deadlineMs", deadlineMs));
        engineRequest.put("traceId", traceId);
        Map<String, Object> dispatch;
        try {
            dispatch = engine.submitExecution(engineRequest);
        } catch (BusinessException e) {
            if (ErrorCode.AGT_UPSTREAM_002 == e.errorCode()) {
                // 读超时——引擎可能已写入 ExecutionCreated 并正在执行。
                // 标记 DISPATCH_UNKNOWN 而非 FAILED，由对账任务查询引擎真实状态后决定终态。
                markFailedDispatch(executionId, "DISPATCH_UNKNOWN",
                        ErrorCode.AGT_UPSTREAM_002.code());
                audit.publish(AuditMessage.of(tenantId, executionId, userId,
                        "DISPATCH_UNKNOWN", Map.of("definitionId", definitionId,
                                "reason", "read timeout, engine may have received")));
            } else {
                markFailedDispatch(executionId, "FAILED", ErrorCode.AGT_UPSTREAM_001.code());
                settleBudget(executionId);
            }
            throw e;
        }
        // 引擎「接受但未派发」（租约被占 / 关停中，或旧版引擎的 202+RUNNING）
        // 会带 note。此时引擎侧根本没有这条执行，绝不能记 EXECUTION_TRIGGERED /
        // 留下一条永远等不到事件的 PENDING —— 明确收口成 DISPATCH_REJECTED。
        Object note = dispatch == null ? null : dispatch.get("note");
        if (note instanceof String text && !text.isBlank()) {
            markFailedDispatch(executionId, "FAILED", ErrorCode.AGT_UPSTREAM_001.code());
            settleBudget(executionId);
            audit.publish(AuditMessage.of(tenantId, executionId, userId,
                    "DISPATCH_REJECTED", Map.of("definitionId", definitionId, "note", text)));
            throw new BusinessException(ErrorCode.AGT_UPSTREAM_001,
                    "engine did not dispatch: " + text);
        }
        audit.publish(AuditMessage.of(tenantId, executionId, userId,
                "EXECUTION_TRIGGERED", Map.of("definitionId", definitionId,
                        "versionId", version.id(), "clamped", clamped)));
        return new TriggerResult(executionId, "PENDING", false);
    }

    /** 执行策略参数必须是正数：负数曾被 clamp 静默改成 1，用户以为生效了实际被改掉。 */
    private static void validatePolicy(PolicyRequest policy) {
        if (policy == null) {
            return;
        }
        if ((policy.tokenBudget() != null && policy.tokenBudget() <= 0)
                || (policy.maxSteps() != null && policy.maxSteps() <= 0)
                || (policy.deadlineMs() != null && policy.deadlineMs() <= 0)) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001,
                    "policy.tokenBudget, policy.maxSteps and policy.deadlineMs must be positive");
        }
    }

    private void settleBudget(String executionId) {
        if (budgetService == null) {
            return;
        }
        try {
            budgetService.settleExecution(executionId);
        } catch (Exception e) {
            log.warn("budget reservation settlement failed for {}: {}", executionId, e.toString());
        }
    }

    private void settlePreview(String reservationId) {
        if (budgetService == null || reservationId == null) {
            return;
        }
        try {
            budgetService.settle(reservationId);
        } catch (Exception e) {
            log.warn("preview budget reservation settlement failed for {}: {}",
                    reservationId, e.toString());
        }
    }

    /** 月度额度检查：兼容旧单测/手工构造；Spring 装配下由 BudgetService 原子预占。 */
    private void enforceMonthlyBudget(String tenantId, String userId, String definitionId,
                                      String action) {
        String period = BudgetLedgerMapper.currentPeriod();
        var ledger = budgets.find(tenantId, period).orElse(null);
        if (ledger != null
                && ((ledger.limitCalls() > 0 && ledger.callsUsed() >= ledger.limitCalls())
                || (ledger.limitTokens() > 0 && ledger.tokensUsed() >= ledger.limitTokens()))) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("definitionId", definitionId);
            payload.put("reason", "BUDGET_EXCEEDED");
            if (action != null) {
                payload.put("action", action);
            }
            payload.put("period", period);
            payload.put("callsUsed", ledger.callsUsed());
            payload.put("limitCalls", ledger.limitCalls());
            audit.publish(AuditMessage.of(tenantId, null, userId, "EXECUTION_REJECTED",
                    payload));
            throw new BusinessException(ErrorCode.WF_BUDGET_001, "monthly budget exhausted");
        }
    }

    /**
     * 派发失败收口：SQL 带状态条件（只改 PENDING / DISPATCH_UNKNOWN），并检查影响行数。
     * 0 行说明执行已被引擎推进或投影到终态，不能把它覆盖成失败。
     */
    private void markFailedDispatch(String executionId, String status, String errorCode) {
        int updated = executions.markFailedDispatch(executionId, status, errorCode);
        if (updated == 0) {
            log.warn("dispatch failure not applied; execution {} already advanced (status={})",
                    executionId, status);
        }
    }

    /** 同幂等键携带了不同参数：409，明确区分于正常的幂等回放。 */
    private BusinessException idempotencyConflict(String tenantId, String userId,
                                                  String definitionId, String existingId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("definitionId", definitionId);
        payload.put("reason", "IDEMPOTENCY_CONFLICT");
        if (existingId != null) {
            payload.put("existingExecutionId", existingId);
        }
        audit.publish(AuditMessage.of(tenantId, existingId, userId,
                "EXECUTION_REJECTED", payload));
        return new BusinessException(ErrorCode.WF_IDEMPOTENCY_CONFLICT_001,
                "idempotency key already used with different request parameters");
    }

    /**
     * 请求参数摘要：versionId + 变量的规范 JSON（键按字典序）的 SHA-256。
     * 只存摘要不存原文，既能识别同键不同参，也不把入参再复制一份。
     */
    static String requestDigest(String versionId, Map<String, Object> variables,
                                PolicyRequest policy) {
        Map<String, Object> canonical = new TreeMap<>();
        canonical.put("versionId", versionId == null ? "" : versionId);
        canonical.put("variables", canonicalize(variables == null ? Map.of() : variables));
        if (policy != null) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("tokenBudget", policy.tokenBudget());
            p.put("maxSteps", policy.maxSteps());
            p.put("deadlineMs", policy.deadlineMs());
            canonical.put("policy", p);
        }
        try {
            String json = OBJECT_MAPPER.writeValueAsString(canonical);
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(json.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            throw new IllegalStateException("cannot digest request parameters", e);
        }
    }

    private static Object canonicalize(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                sorted.put(String.valueOf(entry.getKey()), canonicalize(entry.getValue()));
            }
            return sorted;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(canonicalize(item));
            }
            return out;
        }
        return value;
    }

    /**
     * 单节点试跑：把画布当前草稿 + 目标节点交给引擎，由引擎裁出上游真实跑一遍。
     *
     * <p>不落执行记录、不产生版本：试跑是调试动作，不该污染执行列表，也不该被当成
     * 一次正式运行去审计成 EXECUTION_TRIGGERED。真实模型产生的 token 仍由引擎预算
     * 与事件流记录，审计单列 NODE_PREVIEWED。
     */
    public Map<String, Object> preview(TenantInfo tenant, String definitionId, String nodeKey,
                                       Map<String, Object> dsl, Map<String, Object> variables) {
        if (!tenant.atLeast("EDITOR")) {
            audit.publish(AuditMessage.of(tenant.tenantId(), null, tenant.userId(),
                    "WF_FORBIDDEN_ATTEMPT", Map.of("action", "PREVIEW",
                            "definitionId", definitionId)));
            throw new BusinessException(ErrorCode.WF_FORBIDDEN_001, "insufficient role");
        }
        var def = definitions.findByIdAndTenant(definitionId, tenant.tenantId());
        if (def == null) {
            throw new BusinessException(ErrorCode.WF_NOT_FOUND_001, "resource not found");
        }
        // 试跑同样会消耗真实模型额度：与正式执行走同一套原子预占，再叠加按用户的频率限制。
        String previewReservationId = null;
        int previewTokenBudget = defaultTokenBudget;
        if (budgetService != null) {
            String reservationId = UUID.randomUUID().toString();
            try {
                var previewReservation = budgetService.reservePreview(tenant.tenantId(),
                        reservationId, BudgetLedgerMapper.currentPeriod(), defaultTokenBudget);
                previewReservationId = "preview:" + reservationId;
                previewTokenBudget = (int) Math.min(Integer.MAX_VALUE, previewReservation.tokens());
            } catch (BusinessException e) {
                if (e.errorCode() == ErrorCode.WF_BUDGET_001) {
                    audit.publish(AuditMessage.of(tenant.tenantId(), null, tenant.userId(),
                            "EXECUTION_REJECTED", Map.of("definitionId", definitionId,
                                    "reason", "BUDGET_EXCEEDED", "action", "PREVIEW",
                                    "period", BudgetLedgerMapper.currentPeriod())));
                }
                throw e;
            }
        } else {
            enforceMonthlyBudget(tenant.tenantId(), tenant.userId(), definitionId, "PREVIEW");
        }
        previewRateLimiter.check(tenant.tenantId(), tenant.userId());
        Map<String, Object> snapshot = dsl;
        if (snapshot == null && def.draftDsl() != null) {
            snapshot = readJson(def.draftDsl());
        }
        if (snapshot == null && def.currentVersionId() != null) {
            var version = versions.findById(def.currentVersionId());
            if (version != null) {
                snapshot = readJson(version.dslJson());
            }
        }
        if (snapshot == null) {
            throw new BusinessException(ErrorCode.WF_STATE_001, "no draft to preview");
        }

        var masked = maskVariables(variables == null ? Map.of() : variables);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("dsl", snapshot);
        request.put("nodeKey", nodeKey);
        request.put("variables", masked.values());
        request.put("tenantId", tenant.tenantId());
        request.put("spaceId", tenant.tenantId());
        request.put("requestedBy", tenant.userId());
        request.put("authorizedConnectorIds", authorizedFor(tenant.tenantId()));
        request.put("tokenBudget", previewTokenBudget);
        request.put("timeoutMs", PREVIEW_TIMEOUT_MS);

        Map<String, Object> result;
        try {
            result = engine.previewNode(request);
        } catch (RuntimeException e) {
            settlePreview(previewReservationId);
            throw e;
        }
        audit.publish(AuditMessage.of(tenant.tenantId(), null, tenant.userId(),
                "NODE_PREVIEWED", Map.of("definitionId", definitionId, "nodeKey", nodeKey,
                        "status", String.valueOf(result.getOrDefault("status", "")),
                        "tokenUsed", result.getOrDefault("totalTokens", 0))));
        recordPreviewUsage(tenant, definitionId, nodeKey, snapshot, result);
        settlePreview(previewReservationId);
        return result;
    }

    /**
     * 试跑的消耗进账：明细落 preview_usage，token 与节点数累加进 budget_ledger。
     *
     * <p>记账失败不改变试跑结果（用户要的是节点输出），但会留下一条 warn——账不能悄悄丢。
     */
    private void recordPreviewUsage(TenantInfo tenant, String definitionId, String nodeKey,
                                    Map<String, Object> dsl, Map<String, Object> result) {
        try {
            usage.recordPreview(tenant.tenantId(), new UsageService.PreviewRecord(
                    definitionId, nodeKey, tenant.userId(),
                    String.valueOf(result.getOrDefault("status", "UNKNOWN")),
                    modelOf(dsl, nodeKey),
                    traceSize(result.get("trace")),
                    previewBillableTokens(result),
                    result.get("latencyMs") instanceof Number n ? n.intValue() : null));
        } catch (Exception e) {
            log.warn("preview usage not recorded for {}:{}: {}", definitionId, nodeKey, e.toString());
        }
    }

    /**
     * 试跑应计入月度账本的 token：引擎预览的 totalTokens 可能包含 MCP sampling 的 token，
     * 而 sampling 已由 connector-service 的 SamplingBudgetRecorder 记入同一本账，必须扣除。
     * 优先用响应顶层的 samplingTokenUsed（如引擎提供），否则读取本次预览执行的事件流，
     * 累加 NodeCompleted.samplingTokenUsed；读取失败时按 0 处理（不让试跑因记账附加查询失败）。
     */
    private int previewBillableTokens(Map<String, Object> result) {
        int total = Math.max(0, asInt(result.get("totalTokens")));
        int sampling = nonNegativeSamplingTokens(result.get("samplingTokenUsed"));
        if (sampling == 0) {
            sampling = sumPreviewSamplingTokens(result.get("executionId"));
        }
        return Math.max(0, total - sampling);
    }

    private int sumPreviewSamplingTokens(Object executionId) {
        if (!(executionId instanceof String id) || id.isBlank()) {
            return 0;
        }
        int sum = 0;
        try {
            long cursor = 0L;
            for (int pageNo = 0; pageNo < 20; pageNo++) {
                var page = engine.executionEvents(id, cursor, 500);
                if (page == null || page.events() == null || page.events().isEmpty()) {
                    break;
                }
                long next = cursor;
                for (var event : page.events()) {
                    next = Math.max(next, event.seq());
                    if ("NodeCompleted".equals(event.eventType()) && event.payload() != null) {
                        sum = (int) Math.min(Integer.MAX_VALUE,
                                (long) sum + nonNegativeSamplingTokens(
                                        event.payload().get("samplingTokenUsed")));
                    }
                }
                if (next <= cursor || page.events().size() < 500) {
                    break;
                }
                cursor = next;
            }
        } catch (RuntimeException e) {
            log.debug("preview sampling usage lookup failed for {}: {}", executionId, e.toString());
            return 0;
        }
        return sum;
    }

    private static int nonNegativeSamplingTokens(Object raw) {
        if (!(raw instanceof Number number)) {
            return 0;
        }
        double value = number.doubleValue();
        if (Double.isNaN(value) || Double.isInfinite(value) || value <= 0) {
            return 0;
        }
        return value >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) value;
    }

    /** 目标节点的模型名：试跑账单要能回答「这次调试花在哪个模型上」。 */
    static String modelOf(Map<String, Object> dsl, String nodeKey) {
        if (dsl == null || !(dsl.get("nodes") instanceof List<?> nodes)) {
            return null;
        }
        for (Object item : nodes) {
            if (!(item instanceof Map<?, ?> node) || !nodeKey.equals(node.get("key"))) {
                continue;
            }
            if (node.get("config") instanceof Map<?, ?> config
                    && config.get("model") instanceof String model && !model.isBlank()) {
                return model;
            }
        }
        return null;
    }

    private static int traceSize(Object trace) {
        return trace instanceof List<?> list ? list.size() : 0;
    }

    private static int asInt(Object value) {
        return value instanceof Number n ? n.intValue() : 0;
    }

    /** 授权清单：后台配置 + 该空间可见的真实连接器（含祖先租户共享）。 */
    private List<String> authorizedFor(String tenantId) {
        List<String> authorized = new ArrayList<>(authorizedConnectors);
        List<String> discovered = engine.connectorIds(tenantId);
        if (discovered != null) {
            for (String id : discovered) {
                if (!authorized.contains(id)) {
                    authorized.add(id);
                }
            }
        }
        return authorized;
    }

    private WorkflowVersionMapper.VersionRow resolveVersion(
            WorkflowDefinitionMapper.DefinitionRow def, String versionId) {
        if (versionId != null) {
            var v = versions.findById(versionId);
            if (v == null || !v.definitionId().equals(def.id())) {
                throw new BusinessException(ErrorCode.WF_NOT_FOUND_001, "resource not found");
            }
            return v;
        }
        if (def.currentVersionId() == null) {
            throw new BusinessException(ErrorCode.WF_STATE_001, "no published version");
        }
        return versions.findById(def.currentVersionId());
    }

    private static int clamp(Integer requested, int limit) {
        if (requested == null) {
            return limit;
        }
        // 0/负数已在 validatePolicy 拒绝（400 COM-VALIDATION-001）；超出上限仍按上限裁剪并审计
        return Math.min(requested, limit);
    }

    private record MaskedVariables(Map<String, Object> values, List<String> categories) {
    }

    private MaskedVariables maskVariables(Map<String, Object> variables) {
        var categories = new TreeSet<String>();
        Map<String, Object> masked = walk(variables, categories);
        return new MaskedVariables(masked, List.copyOf(categories));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> walk(Map<String, Object> map, java.util.Set<String> categories) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (var e : map.entrySet()) {
            out.put(e.getKey(), walkValue(e.getValue(), categories));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private Object walkValue(Object value, java.util.Set<String> categories) {
        if (value instanceof String s) {
            var r = PiiMasker.mask(s);
            categories.addAll(r.categories());
            return r.masked();
        }
        if (value instanceof Map<?, ?> m) {
            return walk((Map<String, Object>) m, categories);
        }
        if (value instanceof List<?> list) {
            var out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(walkValue(item, categories));
            }
            return out;
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readJson(String json) {
        try {
            return objectMapper.readValue(json, Map.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
