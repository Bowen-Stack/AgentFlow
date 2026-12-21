package com.agentflow.connector.service;

import com.agentflow.common.tenant.TenantHierarchyResolver;
import com.agentflow.common.tenant.TenantTreePort;
import com.agentflow.common.trace.TraceIdContext;
import com.agentflow.connector.crypto.CredentialCipher;
import com.agentflow.connector.domain.ConnectorRepository;
import com.agentflow.connector.domain.ConnectorRepository.ConnectorRow;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * 连接器调用：解析配置 → 解密凭据 → 沙箱校验 → 出网 → 响应裁剪。
 *
 * <p>凭据只在本进程内存中以明文存在，注入 header 后即丢弃；日志与返回体都不含凭据。
 * {@code callId} 作为幂等键写 Redis（24h），崩溃重发同一 callId 返回首次结果。
 *
 * <p>本类只保留 <b>invoke 编排</b>（缓存/锁 → DB 幂等账本 → 出网 → 账本落终态）与 HTTP 连接器路径、
 * 公共记录类型；以下职责已拆为同包协作类（行为与拆分前逐行等价）：
 * <ul>
 *   <li>{@link McpConnectorClient}：MCP 协议帧与传输（initialize/tools|resources|prompts 探测/sampling）</li>
 *   <li>{@link ConnectorAuthApplier}：NONE/API Key/BASIC/OAUTH2 凭据注入与刷新</li>
 *   <li>{@link RedisCallCache}：callId 缓存与 in-flight 执行锁续约</li>
 *   <li>{@link ModelCatalogParser}：{@code /models} 白名单字段解析</li>
 * </ul>
 */
@Service
public class ConnectorInvoker {

    private static final Logger log = LoggerFactory.getLogger(ConnectorInvoker.class);
    static final ObjectMapper JSON = new ObjectMapper();
    static final int MAX_RESPONSE_BYTES = 256 * 1024;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);

    private final ConnectorRepository repo;
    private final SandboxPolicy sandbox;
    private final TenantHierarchyResolver resolver;
    /** DB 持久化幂等账本。Redis 只做加速；本账本才是最终去重闸门。 */
    private final SideEffectLedger ledger;
    /** 出网响应体读取器：专用有界池，避免阻塞读饿死 commonPool。 */
    private final BoundedBodyReader bodyReader;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER) // 重定向可绕过白名单，一律不跟
            .build();
    private final ConnectorAuthApplier auth;
    private final McpConnectorClient mcp;
    private final RedisCallCache cache;
    private final SamplingUsageSink samplingUsage;

    /** 测试用：不注入账本时退化为空实现，保持既有单测行为不变。 */
    public ConnectorInvoker(ConnectorRepository repo, CredentialCipher cipher,
                            StringRedisTemplate redis, SandboxPolicy sandbox,
                            TenantTreePort treePort) {
        this(repo, cipher, redis, sandbox, treePort, new NoOpSideEffectLedger());
    }

    /** 兼容旧装配：未注入读取器时用共享专用池（仍不是 commonPool）。 */
    public ConnectorInvoker(ConnectorRepository repo, CredentialCipher cipher,
                            StringRedisTemplate redis, SandboxPolicy sandbox,
                            TenantTreePort treePort, SideEffectLedger ledger) {
        this(repo, cipher, redis, sandbox, treePort, ledger, BoundedBodyReader.shared());
    }

    public ConnectorInvoker(ConnectorRepository repo, CredentialCipher cipher,
                            StringRedisTemplate redis, SandboxPolicy sandbox,
                            TenantTreePort treePort, SideEffectLedger ledger,
                            BoundedBodyReader bodyReader) {
        this(repo, cipher, redis, sandbox, treePort, ledger, bodyReader, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ConnectorInvoker(ConnectorRepository repo, CredentialCipher cipher,
                            StringRedisTemplate redis, SandboxPolicy sandbox,
                            TenantTreePort treePort, SideEffectLedger ledger,
                            BoundedBodyReader bodyReader, SamplingUsageSink samplingUsage) {
        this.repo = repo;
        this.sandbox = sandbox;
        this.resolver = new TenantHierarchyResolver(treePort);
        this.ledger = ledger == null ? new NoOpSideEffectLedger() : ledger;
        this.bodyReader = bodyReader;
        this.samplingUsage = samplingUsage;
        this.auth = new ConnectorAuthApplier(repo, cipher, sandbox, http, bodyReader);
        this.cache = new RedisCallCache(redis);
        this.mcp = new McpConnectorClient(repo, sandbox, bodyReader, http, auth, this::invoke,
                cache::safeSet, samplingUsage);
    }

    public record InvokeCommand(String tenantId, String connectorId, String callId,
                                String operation, Map<String, Object> params, int timeoutMs,
                                String traceId, String mcpMethod, String capability) {
        /** 非 MCP 调用与既有测试沿用 7 参形态；mcpMethod 缺省 null 即 tools/call。 */
        public InvokeCommand(String tenantId, String connectorId, String callId,
                             String operation, Map<String, Object> params, int timeoutMs,
                             String traceId) {
            this(tenantId, connectorId, callId, operation, params, timeoutMs, traceId, null, null);
        }

        /** 兼容携带 mcpMethod、未声明幂等能力的调用。 */
        public InvokeCommand(String tenantId, String connectorId, String callId,
                             String operation, Map<String, Object> params, int timeoutMs,
                             String traceId, String mcpMethod) {
            this(tenantId, connectorId, callId, operation, params, timeoutMs, traceId,
                    mcpMethod, null);
        }
    }

    public record InvokeResult(boolean ok, Map<String, Object> data, String errorCode,
                               boolean transientError, long latencyMs, int statusCode) {
        static InvokeResult failure(String code, boolean transientError, long latencyMs) {
            return new InvokeResult(false, null, code, transientError, latencyMs, 0);
        }
    }

    /**
     * 探测回来的单个模型：只透传能做能力标注的字段。
     *
     * <p>字段名在网关之间并不统一（`context_length` / `context_window` / `max_model_len`…），
     * 这里按已知别名取第一个有值的；取不到就是 null，界面据此退回按模型名推断。
     *
     * <p>刻意不在这里判「是不是推理型」：标签规则在引擎（Python）与前端（TS）各有一份，
     * 再抄一份到 Java 只会让三个地方慢慢长歪。本层只做搬运——上游给什么字段就转什么字段，
     * 一个字节的启发式都不加。
     */
    public record ModelItem(String id, Integer contextWindow, Integer maxOutputTokens,
                            List<String> inputModalities, List<String> supportedParameters,
                            boolean reasoningEffort) {
    }

    /** 模型清单探测结果。只回模型 id 与能力字段，不回上游响应体（可能含账号信息）。 */
    public record ProbeResult(boolean ok, List<String> models, List<ModelItem> items,
                              String errorCode) {
        static ProbeResult failure(String code) {
            return new ProbeResult(false, List.of(), List.of(), code);
        }
    }

    /** MCP 工具清单探测结果。只回 name/description/inputSchema，端点与密钥不出本进程。 */
    public record McpToolsResult(boolean ok, List<McpProtocol.ToolItem> tools, String errorCode) {
        static McpToolsResult failure(String code) {
            return new McpToolsResult(false, List.of(), code);
        }
    }

    /** MCP 资源清单探测结果。只回定位与展示字段，内容本体走 resources/read。 */
    public record McpResourcesResult(boolean ok, List<McpProtocol.ResourceItem> resources,
                                     String errorCode) {
        static McpResourcesResult failure(String code) {
            return new McpResourcesResult(false, List.of(), code);
        }
    }

    /** MCP 提示清单探测结果。只回 name/description/arguments 摘要。 */
    public record McpPromptsResult(boolean ok, List<McpProtocol.PromptItem> prompts,
                                   String errorCode) {
        static McpPromptsResult failure(String code) {
            return new McpPromptsResult(false, List.of(), code);
        }
    }

    /**
     * 读取某个连接所指向端点的 {@code /models} 清单，供前端在建连接时挑选模型。
     *
     * <p>不走 {@link #invoke}：那条路带按 callId 的幂等缓存与并发锁，探测是交互式操作，
     * 每次都是新 callId，写缓存只会留下无人读取的键。这里复用同一套 URI 构建、白名单
     * 校验与凭据注入，保证与真实调用完全一致的出网口径。
     */
    public ProbeResult probeModels(ConnectorRow connector, int timeoutMs) {
        JsonNode config = connector.config();
        try {
            // operations.models 未声明时 buildUri 回落到 /models，与 chat 的路径解析规则一致
            InvokeCommand cmd = new InvokeCommand(connector.tenantId(), connector.id(),
                    UUID.randomUUID().toString(), "models", Map.of(), timeoutMs, "");
            SandboxPolicy.ValidatedTarget target = buildUri(connector, config, cmd);
            sandbox.assertNoRebinding(target.uri().getHost(), target.resolved());
            HttpRequest.Builder builder = HttpRequest.newBuilder(target.uri())
                    .timeout(Duration.ofMillis(Math.max(timeoutMs, 1_000)))
                    .header("Accept", "application/json")
                    .method("GET", HttpRequest.BodyPublishers.noBody());
            applyTrace(builder, null);
            auth.apply(builder, connector, config, connector.tenantId());

            HttpResponse<InputStream> response = http.send(builder.build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream stream = response.body()) {
                if (response.statusCode() >= 300 && response.statusCode() < 400) {
                    return ProbeResult.failure("CONN-REDIRECT-001");
                }
                if (response.statusCode() >= 400) {
                    return ProbeResult.failure(response.statusCode() >= 500
                            || response.statusCode() == 429 ? "CONN-HTTP-5XX" : "CONN-HTTP-4XX");
                }
                byte[] body = bodyReader.readBody(stream, MAX_RESPONSE_BYTES,
                        Duration.ofMillis(Math.max(timeoutMs, 1_000)));
                if (body == null) {
                    return ProbeResult.failure("CONN-RESPONSE-TOO_LARGE");
                }
                Map<String, Object> parsed = parseBody(body);
                if (!(parsed.get("data") instanceof List<?>)) {
                    // 端点不像 OpenAI 兼容服务，或 /models 被网关改写；给出可区分的错误码
                    return ProbeResult.failure("CONN-RESPONSE-001");
                }
                List<ModelItem> items = ModelCatalogParser.modelItems(parsed);
                return new ProbeResult(true, items.stream().map(ModelItem::id).toList(), items,
                        null);
            }
        } catch (SandboxPolicy.Violation e) {
            log.warn("sandbox rejected model probe for {}: {}", connector.id(), e.getMessage());
            return ProbeResult.failure("CONN-SANDBOX-001");
        } catch (CredentialException e) {
            return ProbeResult.failure(e.code);
        } catch (HttpTimeoutException e) {
            return ProbeResult.failure("CONN-TIMEOUT");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ProbeResult.failure("CONN-TIMEOUT");
        } catch (Exception e) {
            log.warn("model probe for {} failed: {}", connector.id(), e.toString());
            return ProbeResult.failure("CONN-UPSTREAM-001");
        }
    }

    /**
     * 探测 MCP 服务端的工具清单，供前端建连接时挑选工具名（operation）。
     * 与 {@link #probeModels} 同口径：交互式操作不走 callId 缓存，分页与条数都有上限。
     */
    public McpToolsResult probeMcpTools(ConnectorRow connector, int timeoutMs) {
        return mcp.probeTools(connector, timeoutMs);
    }

    /** 资源清单探测：与工具清单同口径（分页/条数/截断），只回定位与展示字段。 */
    public McpResourcesResult probeMcpResources(ConnectorRow connector, int timeoutMs) {
        return mcp.probeResources(connector, timeoutMs);
    }

    /** 提示清单探测：arguments 只搬 name/description/required 摘要。 */
    public McpPromptsResult probeMcpPrompts(ConnectorRow connector, int timeoutMs) {
        return mcp.probePrompts(connector, timeoutMs);
    }

    /** 兼容既有调用方/单测的静态入口：解析逻辑在 {@link ModelCatalogParser}。 */
    static List<ModelItem> modelItems(Map<String, Object> body) {
        return ModelCatalogParser.modelItems(body);
    }

    /** 兼容既有调用方/单测的静态入口：取值逻辑在 {@link ConnectorAuthApplier}。 */
    static String authValue(JsonNode config, String secret) {
        return ConnectorAuthApplier.authValue(config, secret);
    }

    public InvokeResult invoke(InvokeCommand cmd) {
        long started = System.nanoTime();
        String cacheKey = "af:conncall:" + cmd.callId();
        String cached = cache.safeGet(cacheKey);
        if (cached != null) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> data = JSON.readValue(cached, Map.class);
                data.put("_replayed", true);
                return new InvokeResult(true, data, null, false, 0, 200);
            } catch (Exception e) {
                log.warn("ignoring malformed connector cache for {}", cmd.callId());
            }
        }

        // 原子占位：同一 callId 只有一个执行者出网，消除 get→set 之间的 TOCTOU。
        // 抢不到锁说明并发调用正在进行，返回瞬时错误让上游退避重试（届时走缓存重放）。
        String lockToken = UUID.randomUUID().toString();
        if (!cache.acquireLock(cacheKey, lockToken)) {
            String raced = cache.safeGet(cacheKey);
            if (raced != null) {
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> data = JSON.readValue(raced, Map.class);
                    data.put("_replayed", true);
                    return new InvokeResult(true, data, null, false, 0, 200);
                } catch (Exception ignored) {
                    // 落到下面的 in-flight 返回
                }
            }
            return InvokeResult.failure("CONN-INFLIGHT", true, elapsed(started));
        }
        try {
            // 启动锁续约 watchdog，防止长调用（最大 600s）期间 30s TTL 到期
            ScheduledFuture<?> renewTask = cache.scheduleRenewal(cacheKey, lockToken);
            try {
                // Redis 缓存未命中时，DB 持久化账本是最终去重闸门。
                // 稳定 callId = operationId#fingerprint（引擎下发），跨崩溃恢复 attempt 不变。
                // 把工具声明的幂等能力传给账本——UNKNOWN 记录的「能否安全重放」
                // 由能力决定（KEY_BASED/IDEMPOTENT 可用稳定键重放；NONE/QUERYABLE 转人工）。
                SideEffectLedger.LedgerResult decision = ledger.acquire(
                        cmd.callId(), cmd.tenantId(), cmd.connectorId(), cmd.operation(),
                        cmd.capability());
                switch (decision.decision()) {
                    case REUSE_RESULT -> {
                        Map<String, Object> data = decision.result();
                        if (data != null) {
                            data.put("_replayed", true);
                            return new InvokeResult(true, data, null, false, 0, 200);
                        }
                        return InvokeResult.failure("CONN-SIDE-EFFECT-UNKNOWN", false,
                                elapsed(started));
                    }
                    case IN_FLIGHT -> {
                        return InvokeResult.failure("CONN-INFLIGHT", true, elapsed(started));
                    }
                    case UNKNOWN_NEEDS_RECONCILIATION -> {
                        // 结果未知且无法自动对账：诚实保留「未知」，禁止盲目重放（永久错误）。
                        return InvokeResult.failure("CONN-SIDE-EFFECT-UNKNOWN", false,
                                elapsed(started));
                    }
                    case PROCEED -> {
                        // 拿到执行权，继续出网
                    }
                }
                InvokeResult result = doInvoke(cmd, started, cacheKey);
                // 账本落终态：成功→COMPLETED（缓存结果供重放复用）；
                // 瞬时失败→UNKNOWN（禁止下游盲目重放）。永久失败不占位未知，保持可重试语义。
                if (result.ok() && result.data() != null) {
                    ledger.complete(cmd.callId(), safeWriteJson(result.data()));
                } else if (result.transientError()) {
                    ledger.markUnknown(cmd.callId(), result.errorCode());
                }
                return result;
            } finally {
                renewTask.cancel(false);
                cache.releaseLock(cacheKey, lockToken);
            }
        } finally {
            // 外层 finally 已不需要 releaseLock——内层 finally 已处理
        }
    }

    /** 序列化账本结果失败不影响出网本身；失败时落 null，恢复侧按「结果未知」保守处理。 */
    private static String safeWriteJson(Map<String, Object> data) {
        try {
            return JSON.writeValueAsString(data);
        } catch (Exception e) {
            log.warn("failed to serialize side-effect result for ledger: {}", e.toString());
            return null;
        }
    }

    private InvokeResult doInvoke(InvokeCommand cmd, long started, String cacheKey) {
        Optional<ConnectorRow> found = repo.findById(cmd.connectorId());
        if (found.isEmpty()) {
            return InvokeResult.failure("CONN-NOT_FOUND-001", false, elapsed(started));
        }
        ConnectorRow connector = found.get();
        // 纵深防御：即便调用方绕过 controller 直接构造 InvokeCommand，
        // 也不能凭裸 id 调用不属于自己可见租户链的连接器。沿用与 visibleEnabled
        // 相同的 chainOf（含祖先共享），因此子租户调用祖先连接器仍合法。
        if (!resolver.chainOf(cmd.tenantId()).stream()
                .anyMatch(n -> n.id().equals(connector.tenantId()))) {
            return InvokeResult.failure("CONN-NOT_FOUND-001", false, elapsed(started));
        }
        if (!connector.enabled()) {
            return InvokeResult.failure("CONN-DISABLED-001", false, elapsed(started));
        }

        JsonNode config = connector.config();
        if ("MCP".equals(connector.type())) {
            return mcp.invoke(cmd, connector, config, started, cacheKey);
        }
        try {
            SandboxPolicy.ValidatedTarget target = buildUri(connector, config, cmd);
            URI uri = target.uri();
            // 连接前复核 DNS：若解析漂移或被改指内网则拒绝，缩小 rebinding 的 TOCTOU 窗口
            sandbox.assertNoRebinding(uri.getHost(), target.resolved());
            HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofMillis(Math.max(cmd.timeoutMs(), 1_000)));
            Map<String, Object> params = cmd.params() == null ? Map.of() : cmd.params();
            String method = methodOf(config, cmd.operation());
            if (!"GET".equals(method) && !"DELETE".equals(method)) {
                builder.header("Content-Type", "application/json");
                builder.method(method, HttpRequest.BodyPublishers.ofString(
                        JSON.writeValueAsString(params), StandardCharsets.UTF_8));
            } else {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            }
            applyTrace(builder, cmd.traceId());
            auth.apply(builder, connector, config, cmd.tenantId());
            config.path("headers").properties().forEach(e ->
                    builder.header(e.getKey(), e.getValue().asText()));

            // 流式读取而非一次性 ByteArray：上游返回 GB 级内容时不能先读进内存再判断
            HttpResponse<InputStream> response = http.send(builder.build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            long latency = elapsed(started);
            try (InputStream stream = response.body()) {
                if (response.statusCode() >= 300 && response.statusCode() < 400) {
                    // 不跟随重定向：3xx 一律判失败，避免白名单被 302 绕过
                    return InvokeResult.failure("CONN-REDIRECT-001", false, latency);
                }
                if (response.statusCode() >= 400) {
                    boolean transientError = response.statusCode() >= 500
                            || response.statusCode() == 429;
                    return InvokeResult.failure(
                            transientError ? "CONN-HTTP-5XX" : "CONN-HTTP-4XX",
                            transientError, latency);
                }
                byte[] body = bodyReader.readBody(stream, MAX_RESPONSE_BYTES,
                        Duration.ofMillis(Math.max(cmd.timeoutMs(), 1_000)));
                if (body == null) {
                    return InvokeResult.failure("CONN-RESPONSE-TOO_LARGE", false, latency);
                }
                Map<String, Object> data = parseBody(body);
                cache.safeSet(cacheKey, JSON.writeValueAsString(data));
                return new InvokeResult(true, data, null, false, latency, response.statusCode());
            }
        } catch (SandboxPolicy.Violation e) {
            log.warn("sandbox rejected connector {}: {}", cmd.connectorId(), e.getMessage());
            return InvokeResult.failure("CONN-SANDBOX-001", false, elapsed(started));
        } catch (CredentialException e) {
            return InvokeResult.failure(e.code, false, elapsed(started));
        } catch (HttpTimeoutException e) {
            return InvokeResult.failure("CONN-TIMEOUT", true, elapsed(started));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return InvokeResult.failure("CONN-TIMEOUT", true, elapsed(started));
        } catch (Exception e) {
            log.warn("connector {} invoke failed: {}", cmd.connectorId(), e.toString());
            return InvokeResult.failure("CONN-UPSTREAM-001", true, elapsed(started));
        }
    }

    /** 凭据缺失/过期/密钥版本不匹配：永久错误，重试无益。 */
    static final class CredentialException extends RuntimeException {
        final String code;

        CredentialException(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    private SandboxPolicy.ValidatedTarget buildUri(ConnectorRow connector, JsonNode config,
                                                   InvokeCommand cmd) {
        String baseUrl = config.path("baseUrl").asText("");
        if (baseUrl.isBlank()) {
            throw new CredentialException("CONN-CONFIG-001", "baseUrl missing");
        }
        List<String> hosts = JSON.convertValue(config.path("allowedHosts"),
                JSON.getTypeFactory().constructCollectionType(List.class, String.class));
        JsonNode operation = config.path("operations").path(cmd.operation());
        String path = operation.path("path").asText("/" + cmd.operation());
        path = fillPathParams(path, cmd.params() == null ? Map.of() : cmd.params());
        String url = baseUrl.replaceAll("/+$", "") + (path.startsWith("/") ? path : "/" + path);
        if ("GET".equals(methodOf(config, cmd.operation()))
                && cmd.params() != null && !cmd.params().isEmpty()) {
            url += (url.contains("?") ? "&" : "?") + query(cmd.params());
        }
        return sandbox.validateWithDns(url, hosts);
    }

    /**
     * 出站请求带上 W3C traceparent/X-Trace-Id：外部工具与模型的失败才能在同一 trace 里
     * 定位到具体一跳。traceId 为空（探活等无请求上下文场景）时沿用当前 MDC 或新建。
     */
    static void applyTrace(HttpRequest.Builder builder, String traceId) {
        String raw = traceId == null || traceId.isBlank()
                ? TraceIdContext.currentOrCreate()
                : traceId;
        if (!raw.isBlank()) {
            builder.header(TraceIdContext.HEADER_X_TRACE_ID, raw);
        }
        // W3C traceparent 的 trace-id 必须是 32 位小写 hex：非法值原样发出去会被
        // 下游按「无父上下文」丢弃并另起 trace，比不发更糟（看起来透传了其实断链）。
        String hex = isHexTraceId(raw) ? raw
                : isHexTraceId(TraceIdContext.currentOrCreate())
                        ? TraceIdContext.currentOrCreate()
                        : TraceIdContext.generate();
        builder.header(TraceIdContext.HEADER_TRACEPARENT, TraceIdContext.newTraceparent(hex));
    }

    private static boolean isHexTraceId(String value) {
        return value != null && value.length() == 32
                && value.chars().allMatch(c -> (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'));
    }

    private static String methodOf(JsonNode config, String operation) {
        String method = config.path("operations").path(operation).path("method").asText("POST");
        return method.toUpperCase(Locale.ROOT);
    }

    private static String fillPathParams(String path, Map<String, Object> params) {
        String result = path;
        for (Map.Entry<String, Object> e : params.entrySet()) {
            String token = "{" + e.getKey() + "}";
            if (result.contains(token)) {
                result = result.replace(token,
                        URLEncoder.encode(String.valueOf(e.getValue()), StandardCharsets.UTF_8));
            }
        }
        return result;
    }

    private static String query(Map<String, Object> params) {
        StringJoiner joiner = new StringJoiner("&");
        params.forEach((k, v) -> joiner.add(URLEncoder.encode(k, StandardCharsets.UTF_8) + "="
                + URLEncoder.encode(String.valueOf(v), StandardCharsets.UTF_8)));
        return joiner.toString();
    }

    private static Map<String, Object> parseBody(byte[] body) {
        if (body.length == 0) {
            return Map.of();
        }
        try {
            JsonNode node = JSON.readTree(body);
            if (node.isObject()) {
                @SuppressWarnings("unchecked")
                Map<String, Object> map = JSON.convertValue(node, Map.class);
                return map;
            }
            Map<String, Object> wrapper = new LinkedHashMap<>();
            wrapper.put("value", JSON.convertValue(node, Object.class));
            return wrapper;
        } catch (Exception e) {
            Map<String, Object> wrapper = new LinkedHashMap<>();
            String text = new String(body, StandardCharsets.UTF_8);
            wrapper.put("raw", text.length() > 4096 ? text.substring(0, 4096) : text);
            return wrapper;
        }
    }

    static long elapsed(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000;
    }
}
