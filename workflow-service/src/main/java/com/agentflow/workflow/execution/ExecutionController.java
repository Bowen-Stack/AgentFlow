package com.agentflow.workflow.execution;

import com.agentflow.workflow.engine.EngineGatewayClient;
import com.agentflow.common.api.ApiResponse;
import com.agentflow.common.api.PageResult;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.tenant.TenantContext;
import com.agentflow.common.trace.TraceIdContext;
import com.agentflow.workflow.sse.SseHub;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.core.task.TaskExecutor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 执行触发/查询/取消/SSE。触发入口在 /workflows/{id}/executions（契约）。 */
@RestController
public class ExecutionController {

    private final ExecutionService service;
    private final WorkflowExecutionMapper executions;
    private final NodeExecutionMapper nodes;
    private final EngineGatewayClient engine;
    private final SseHub sseHub;
    private final TaskExecutor sseTaskExecutor;
    private final String langfuseBaseUrl;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public ExecutionController(ExecutionService service, WorkflowExecutionMapper executions,
                               NodeExecutionMapper nodes, EngineGatewayClient engine,
                               SseHub sseHub, @Qualifier("sseTaskExecutor") TaskExecutor sseTaskExecutor,
                               @Value("${agentflow.observability.langfuse-base-url:}") String langfuseBaseUrl) {
        this.service = service;
        this.executions = executions;
        this.nodes = nodes;
        this.engine = engine;
        this.sseHub = sseHub;
        this.sseTaskExecutor = sseTaskExecutor;
        this.langfuseBaseUrl = langfuseBaseUrl;
    }

    /** @Schema 让 springdoc 的运行时 spec 带出 required，前端生成类型才有约束力。 */
    public record TriggerRequest(
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String versionId,
            @NotBlank @Size(min = 8, max = 128)
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String idempotencyKey,
            Map<String, Object> variables,
            ExecutionService.PolicyRequest policy) {
    }

    public record TriggerData(
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String executionId,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String status,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean idempotentReplay,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String eventsUrl,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String streamUrl) {
    }

    @PostMapping("/api/v1/workflows/{id}/executions")
    public ApiResponse<TriggerData> trigger(@PathVariable String id,
                                            @Validated @RequestBody TriggerRequest body) {
        var result = service.trigger(TenantContext.require(), id, body.versionId(),
                body.idempotencyKey(), body.variables(), body.policy(),
                TraceIdContext.currentOrCreate());
        String base = "/api/v1/executions/" + result.executionId();
        return ApiResponse.ok(new TriggerData(result.executionId(), result.status(),
                result.idempotentReplay(), base + "/events", base + "/events/stream"));
    }

    /** 试跑请求：dsl 为空时用已保存的草稿；variables 是这次要喂给 start 的入参。 */
    public record PreviewRequest(Map<String, Object> dsl, Map<String, Object> variables) {
    }

    /**
     * 试跑到某个节点：上游会真实执行（模型真的被调用），目标节点的输出直接回传。
     *
     * <p>路径挂在 workflows 下而不是 executions 下：试跑不产生执行记录，语义上是草稿的调试动作。
     * 但它用的是执行侧的服务与账本，所以处理入口放在执行控制器里，避免工作流包反向依赖执行包。
     */
    @PostMapping("/api/v1/workflows/{id}/nodes/{key}/preview")
    public ApiResponse<Map<String, Object>> previewNode(@PathVariable String id,
                                                        @PathVariable String key,
                                                        @RequestBody(required = false)
                                                        PreviewRequest body) {
        PreviewRequest request = body == null ? new PreviewRequest(null, null) : body;
        return ApiResponse.ok(service.preview(TenantContext.require(), id, key,
                request.dsl(), request.variables()));
    }

    @GetMapping("/api/v1/executions/{id}")
    public ApiResponse<Map<String, Object>> detail(@PathVariable String id) {
        var tenant = TenantContext.require();
        var exec = executions.findByIdAndTenant(id, tenant.tenantId());
        if (exec == null) {
            throw new BusinessException(ErrorCode.WF_NOT_FOUND_001, "resource not found");
        }
        Map<String, Object> body = new HashMap<>();
        body.put("execution", exec);
        body.put("nodes", nodes.listByExecution(id));
        body.put("result", finalResult(id, exec.status()));
        // 运行时配置下发：前端据此把 traceId 渲染成外链；未配置时响应与之前完全一致
        if (!langfuseBaseUrl.isBlank()) {
            body.put("langfuseBaseUrl", langfuseBaseUrl);
        }
        return ApiResponse.ok(body);
    }

    /**
     * 终态执行的最终产出（end 节点 resultMapping 的结果）。
     *
     * <p>结果只存在事件流里，投影表没有这一列；引擎不可达时返回 null 而不是让整个详情接口失败——
     * 详情页的主体（状态、节点树）不该被附加信息拖垮。
     */
    private Object finalResult(String executionId, String status) {
        if (!Set.of("SUCCEEDED", "FAILED", "CANCELLED", "TIMED_OUT").contains(status)) {
            return null;
        }
        try {
            return engine.executionState(executionId).get("result");
        } catch (RuntimeException e) {
            return null;
        }
    }

    @GetMapping("/api/v1/executions")
    public ApiResponse<PageResult<WorkflowExecutionMapper.ExecutionRow>> list(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String definitionId,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int limit) {
        var tenant = TenantContext.require();
        int pageSize = Math.min(Math.max(limit, 1), 100);
        var rows = executions.listByTenant(tenant.tenantId(), status, definitionId,
                PageResult.decode(cursor), pageSize + 1);
        boolean hasMore = rows.size() > pageSize;
        var items = hasMore ? rows.subList(0, pageSize) : rows;
        Long lastSeq = items.isEmpty() ? null : items.get(items.size() - 1).seq();
        return ApiResponse.ok(PageResult.of(items, lastSeq, hasMore));
    }

    @GetMapping("/api/v1/executions/{id}/events")
    public ApiResponse<EngineGatewayClient.EventsPage> events(
            @PathVariable String id,
            @RequestParam(defaultValue = "0") long afterSeq,
            @RequestParam(defaultValue = "500") int limit) {
        requireOwned(id);
        return ApiResponse.ok(engine.executionEvents(id, afterSeq, limit));
    }

    @GetMapping("/api/v1/executions/{id}/nodes/{key}/io")
    public ApiResponse<Map<String, Object>> nodeIo(@PathVariable String id,
                                                   @PathVariable String key) {
        requireOwned(id);
        return ApiResponse.ok(engine.nodeIo(id, key));
    }

    @PostMapping("/api/v1/executions/{id}/cancel")
    public ApiResponse<Map<String, Object>> cancel(@PathVariable String id) {
        var tenant = TenantContext.require();
        if (!tenant.atLeast("EDITOR")) {
            throw new BusinessException(ErrorCode.WF_FORBIDDEN_001, "insufficient role");
        }
        requireOwned(id);
        return ApiResponse.ok(engine.cancelExecution(id));
    }

    /**
     * SSE：先发 afterSeq 之后的存量事件（循环追平，直到空页/不满页），再挂到实时频道。
     *
     * <p>AF-13：每用户连接数有上限（{@link SseHub#open}，超限 429）；补发不再只取 500 条，
     * 长执行断线重连后按游标一页页追到尾巴才收实时事件，不会丢中间段。
     */
    @GetMapping("/api/v1/executions/{id}/events/stream")
    public SseEmitter stream(@PathVariable String id,
                             @RequestParam(defaultValue = "0") long afterSeq) {
        var tenant = TenantContext.require();
        requireOwned(id);
        SseEmitter emitter = new SseEmitter(10 * 60 * 1000L);
        // 先在请求线程占配额：超限直接 429，不提交后台任务
        SseHub.Connection connection = sseHub.open(tenant.userId(), emitter);
        try {
            sseTaskExecutor.execute(() -> {
                try {
                    long cursor = afterSeq;
                    while (true) {
                        var page = engine.executionEvents(id, cursor, 500);
                        if (page == null || page.events() == null || page.events().isEmpty()) {
                            break;
                        }
                        for (var e : page.events()) {
                            emitter.send(SseEmitter.event()
                                    .id(String.valueOf(e.seq()))
                                    .name("engine-event")
                                    .data(objectMapper.writeValueAsString(e)));
                            cursor = Math.max(cursor, e.seq());
                        }
                        if (page.events().size() < 500) {
                            break;
                        }
                    }
                    connection.attach(id);
                } catch (Exception e) {
                    connection.close();
                    emitter.completeWithError(e);
                }
            });
        } catch (RuntimeException e) {
            // 线程池有界队列满等提交失败：释放名额并把异常交给统一异常处理
            connection.close();
            throw e;
        }
        return emitter;
    }

    private void requireOwned(String executionId) {
        var tenant = TenantContext.require();
        if (executions.findByIdAndTenant(executionId, tenant.tenantId()) == null) {
            throw new BusinessException(ErrorCode.WF_NOT_FOUND_001, "resource not found");
        }
    }
}
