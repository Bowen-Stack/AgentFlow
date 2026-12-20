package com.agentflow.connector.service;

import com.agentflow.common.cache.RedisCircuitGuard;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.tenant.TenantContext.TenantInfo;
import com.agentflow.common.tenant.TenantHierarchyResolver;
import com.agentflow.connector.crypto.CredentialCipher;
import com.agentflow.connector.domain.ConnectorRepository;
import com.agentflow.connector.domain.ConnectorRepository.ConnectorRow;
import com.agentflow.connector.dto.ConnectorDtos.ConnectorView;
import com.agentflow.connector.dto.ConnectorDtos.CreateRequest;
import com.agentflow.connector.dto.ConnectorDtos.IdSummary;
import com.agentflow.connector.dto.ConnectorDtos.UpdateRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * 连接器生命周期：CRUD（按租户树可见）+ 凭据托管 + OAuth2 code flow。
 *
 * <p>权限：列表对租户成员可见（含祖先租户共享的连接器）；写操作（增删改/授权）
 * 仅连接器所属租户的 ADMIN+，且跨租户一律 404。
 */
@Service
public class ConnectorService {

    private static final Logger log = LoggerFactory.getLogger(ConnectorService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 请求头/配置里只要名称命中这些词，就按可能含密钥处理（匹配大小写不敏感）。 */
    private static final Pattern SENSITIVE_KEY_PATTERN = Pattern.compile(
            "(?i).*(authorization|cookie|token|key|secret|password|credential|signature|auth|session).*");
    private static final Duration OAUTH_STATE_TTL = Duration.ofMinutes(10);
    private static final Duration TOKEN_TIMEOUT = Duration.ofSeconds(10);
    /** 模型清单探测是交互操作，用户就在页面上等，超时要短于一次执行。 */
    private static final int PROBE_TIMEOUT_MS = 15_000;
    /**
     * 连接器类型。LLM 表示「模型接入」：baseUrl 指向 OpenAI 兼容端点，凭据是 API Key，
     * operations 声明 chat（POST /chat/completions）与 models（GET /models）。
     * MCP 表示远端 MCP 服务（Streamable HTTP 单端点）：operation 即工具名，
     * 不需要 operations 路径表。三者共用同一套加密、归属与沙箱策略。
     */
    private static final java.util.Set<String> TYPES = java.util.Set.of("HTTP", "LLM", "MCP");
    /** token 响应只有几十字节，上限设小一些；解析前先兜住异常上游。 */
    private static final int MAX_TOKEN_RESPONSE_BYTES = 64 * 1024;
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();

    private final ConnectorRepository repo;
    private final CredentialCipher cipher;
    private final TenantHierarchyResolver resolver;
    private final SandboxPolicy sandbox;
    private final ConnectorAudit audit;
    private final ConnectorInvoker invoker;
    private final StringRedisTemplate redis;
    private final BoundedBodyReader bodyReader;

    public ConnectorService(ConnectorRepository repo, CredentialCipher cipher,
                            com.agentflow.connector.tenant.JdbcTenantTreePort treePort,
                            SandboxPolicy sandbox, ConnectorAudit audit,
                            ConnectorInvoker invoker, StringRedisTemplate redis) {
        this(repo, cipher, treePort, sandbox, audit, invoker, redis, BoundedBodyReader.shared());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ConnectorService(ConnectorRepository repo, CredentialCipher cipher,
                            com.agentflow.connector.tenant.JdbcTenantTreePort treePort,
                            SandboxPolicy sandbox, ConnectorAudit audit,
                            ConnectorInvoker invoker, StringRedisTemplate redis,
                            BoundedBodyReader bodyReader) {
        this.repo = repo;
        this.cipher = cipher;
        this.resolver = new TenantHierarchyResolver(treePort);
        this.sandbox = sandbox;
        this.audit = audit;
        this.invoker = invoker;
        this.redis = redis;
        this.bodyReader = bodyReader;
    }

    public List<ConnectorView> list(TenantInfo tenant) {
        List<String> chain = chainOf(tenant.tenantId());
        List<ConnectorRow> rows = repo.listByTenants(chain);
        // AF3-47：凭据存在性一次批量查询，避免列表页按行 N+1 查 tool_credential
        Set<String> withCredential = repo.connectorIdsWithCredential(
                rows.stream().map(ConnectorRow::id).toList());
        if (withCredential == null) {
            withCredential = Set.of();
        }
        List<ConnectorView> views = new ArrayList<>();
        for (ConnectorRow row : rows) {
            boolean inherited = !row.tenantId().equals(tenant.tenantId());
            views.add(view(row, inherited, withCredential.contains(row.id())));
        }
        return views;
    }

    public ConnectorView create(TenantInfo tenant, CreateRequest req, String traceId) {
        requireAdmin(tenant);
        String name = requireText(req.name(), "name");
        String type = requireType(req.type());
        String authType = req.authType() == null ? "NONE" : req.authType().toUpperCase();
        validateAuthType(authType);
        Map<String, Object> config = req.config() == null ? Map.of() : req.config();
        validateSandboxConfig(config);
        if ("MCP".equals(type)) {
            validateSampling(tenant.tenantId(), null, config);
        }
        if (repo.findByTenantAndName(tenant.tenantId(), name).isPresent()) {
            throw new BusinessException(ErrorCode.COM_CONFLICT_001, "connector name exists");
        }
        String id = UUID.randomUUID().toString();
        warnSensitiveHeaders(id, config);
        repo.insert(id, tenant.tenantId(), name, type, authType, writeJson(config),
                tenant.userId());
        audit.record(tenant, traceId, "CONN_CREATED",
                Map.of("connectorId", id, "name", name, "authType", authType));
        return view(repo.findById(id).orElseThrow(), false, false);
    }

    public ConnectorView update(TenantInfo tenant, String id, UpdateRequest req, String traceId) {
        ConnectorRow row = requireOwned(tenant, id);
        requireAdmin(tenant);
        String name = req.name() == null ? row.name() : requireText(req.name(), "name");
        String authType = req.authType() == null ? row.authType() : req.authType().toUpperCase();
        validateAuthType(authType);
        @SuppressWarnings("unchecked")
        Map<String, Object> existing = JSON.convertValue(row.config(), Map.class);
        Map<String, Object> config = req.config() == null
                ? existing : preserveHiddenConfig(existing, req.config());
        validateSandboxConfig(config);
        if ("MCP".equals(row.type())) {
            validateSampling(tenant.tenantId(), id, config);
        }
        warnSensitiveHeaders(id, config);
        // 未传 enabled 时保持原值：不能用「没传 = true」把已停用的连接器偷偷启用。
        boolean enabled = req.enabled() != null ? req.enabled() : row.enabled();
        repo.updateConfig(id, tenant.tenantId(), name, authType, writeJson(config), enabled);
        audit.record(tenant, traceId, "CONN_UPDATED",
                Map.of("connectorId", id, "enabled", enabled));
        return view(repo.findById(id).orElseThrow(), false,
                repo.findCredential(id).isPresent());
    }

    public void delete(TenantInfo tenant, String id, String traceId) {
        requireOwned(tenant, id);
        requireAdmin(tenant);
        repo.softDelete(id, tenant.tenantId());
        repo.deleteCredential(id, tenant.tenantId());
        audit.record(tenant, traceId, "CONN_DELETED", Map.of("connectorId", id));
    }

    /**
     * 保存密文。API_KEY/BASIC 存调用凭据；OAUTH2 存的是 client_secret，
     * access_token 只能由授权码流程写入（见 {@link #oauthCallback}）。
     */
    public void authorize(TenantInfo tenant, String id, String secret, String traceId) {
        ConnectorRow row = requireOwned(tenant, id);
        requireAdmin(tenant);
        String plaintext = requireText(secret, "secret");
        byte[] sealed = cipher.seal(plaintext.getBytes(StandardCharsets.UTF_8),
                CredentialCipher.aad(row.id(), row.tenantId()));
        repo.upsertCredential(UUID.randomUUID().toString(), row.id(), row.tenantId(), sealed,
                null, cipher.keyId(), null, null);
        audit.record(tenant, traceId, "CONN_AUTHORIZED",
                Map.of("connectorId", id, "authType", row.authType()));
    }

    /** 生成 OAuth2 授权地址；state 带 HMAC 防伪与 10 分钟时效。 */
    public Map<String, String> oauthAuthorizeUrl(TenantInfo tenant, String id) {
        // 授权会写入凭据，属写操作：与 authorize()/callback 统一为 owner 租户 ADMIN，
        // 否则子租户可对祖先共享连接器发起授权并覆盖其 OAuth 凭据（跨租户写越权）。
        ConnectorRow row = requireOwned(tenant, id);
        requireAdmin(tenant);
        if (!"OAUTH2".equals(row.authType())) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001, "connector is not OAUTH2");
        }
        JsonNode oauth = row.config().path("oauth");
        String authorizationUrl = oauth.path("authorizationUrl").asText("");
        String clientId = oauth.path("clientId").asText("");
        if (authorizationUrl.isBlank() || clientId.isBlank()) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001,
                    "oauth.authorizationUrl/clientId required");
        }
        // 与 tokenUrl 同样过出网沙箱：禁止 javascript:/非白名单域名/私网地址，防开放重定向与钓鱼。
        List<String> authHosts = stringList(oauth.path("allowedHosts").isMissingNode()
                ? row.config().path("allowedHosts") : oauth.path("allowedHosts"));
        sandbox.validate(authorizationUrl, authHosts);
        String state = issueState(row.id(), tenant.tenantId(), tenant.userId());
        String url = authorizationUrl + (authorizationUrl.contains("?") ? "&" : "?")
                + "response_type=code"
                + "&client_id=" + enc(clientId)
                + "&redirect_uri=" + enc(oauth.path("redirectUri").asText(""))
                + "&scope=" + enc(oauth.path("scope").asText(""))
                + "&state=" + enc(state);
        return Map.of("url", url, "state", state);
    }

    /** 回调：校验 state → 换 token → 加密存储。 */
    public void oauthCallback(TenantInfo tenant, String id, String code, String state,
                              String traceId) {
        // 回调写 access_token 到 row.tenantId()（连接器 owner），必须由 owner 租户 ADMIN 触发；
        // 原先的 requireVisible 允许子租户用自身 state 覆写祖先连接器的凭据。
        ConnectorRow row = requireOwned(tenant, id);
        requireAdmin(tenant);
        verifyState(state, row.id(), tenant.tenantId(), tenant.userId());
        JsonNode oauth = row.config().path("oauth");
        String tokenUrl = oauth.path("tokenUrl").asText("");
        if (tokenUrl.isBlank()) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001, "oauth.tokenUrl required");
        }
        List<String> hosts = stringList(oauth.path("allowedHosts").isMissingNode()
                ? row.config().path("allowedHosts") : oauth.path("allowedHosts"));
        URI uri = sandbox.validate(tokenUrl, hosts);
        var cred = repo.findCredential(row.id())
                .orElseThrow(() -> new BusinessException(ErrorCode.COM_VALIDATION_001,
                        "oauth client secret not configured"));
        String clientSecret = new String(cipher.open(cred.secret(),
                CredentialCipher.aad(row.id(), row.tenantId()),
                cred.keyId() == null ? cipher.keyId() : cred.keyId()), StandardCharsets.UTF_8);
        String form = "grant_type=authorization_code"
                + "&code=" + enc(code)
                + "&client_id=" + enc(oauth.path("clientId").asText(""))
                + "&client_secret=" + enc(clientSecret)
                + "&redirect_uri=" + enc(oauth.path("redirectUri").asText(""));
        try {
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .timeout(TOKEN_TIMEOUT)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form))
                    .build();
            HttpResponse<InputStream> response = HTTP.send(request,
                    HttpResponse.BodyHandlers.ofInputStream());
            byte[] payload;
            try (InputStream stream = response.body()) {
                payload = bodyReader.readBody(stream, MAX_TOKEN_RESPONSE_BYTES, TOKEN_TIMEOUT);
            }
            if (payload == null) {
                throw new BusinessException(ErrorCode.AGT_UPSTREAM_001,
                        "oauth token endpoint response exceeds limit");
            }
            if (response.statusCode() >= 400) {
                throw new BusinessException(ErrorCode.AGT_UPSTREAM_001,
                        "oauth token endpoint returned " + response.statusCode());
            }
            JsonNode token = JSON.readTree(payload);
            String accessToken = token.path("access_token").asText("");
            if (accessToken.isBlank()) {
                throw new BusinessException(ErrorCode.AGT_UPSTREAM_001,
                        "oauth token endpoint returned no access_token");
            }
            long expiresIn = token.path("expires_in").asLong(0);
            Map<String, Object> stored = new LinkedHashMap<>();
            stored.put("accessToken", accessToken);
            stored.put("tokenType", token.path("token_type").asText("Bearer"));
            stored.put("scope", token.path("scope").asText(""));
            String refreshToken = token.path("refresh_token").asText("");
            if (!refreshToken.isBlank()) {
                stored.put("refreshToken", refreshToken);
            }
            stored.put("expiresAt", expiresIn > 0
                    ? System.currentTimeMillis() / 1000 + expiresIn : 0);
            byte[] sealed = cipher.seal(writeJson(stored).getBytes(StandardCharsets.UTF_8),
                    CredentialCipher.aad(row.id(), row.tenantId()));
            repo.upsertCredential(UUID.randomUUID().toString(), row.id(), row.tenantId(),
                    repo.findCredential(row.id()).map(c -> c.secret()).orElse(null), sealed,
                    cipher.keyId(), expiresIn > 0
                            ? new Timestamp(System.currentTimeMillis() + expiresIn * 1000) : null,
                    stored.get("scope").toString());
            audit.record(tenant, traceId, "CONN_OAUTH_GRANTED",
                    Map.of("connectorId", id, "expiresIn", expiresIn));
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.AGT_UPSTREAM_001,
                    "oauth token exchange failed");
        }
    }

    /** 内部：模块间查询某空间可见（已启用）的连接器。返回 DTO，避免 domain record 泄漏到 web 层。 */
    public List<IdSummary> visibleEnabled(String spaceId) {
        return repo.listByTenants(chainOf(spaceId)).stream()
                .filter(ConnectorRow::enabled)
                .map(row -> new IdSummary(row.id(), row.name(), row.tenantId()))
                .toList();
    }

    /**
     * 探测该模型连接指向的端点支持哪些模型，用于建连接时挑选，避免让用户凭空猜模型名。
     *
     * <p>只要可见即可探测（继承来的连接也能验一次能不能用），但只有 LLM 类型可探测：
     * 普通工具连接器的 {@code /models} 没有统一语义。
     */
    public ConnectorInvoker.ProbeResult probeModels(TenantInfo tenant, String id) {
        requireEditor(tenant);
        ConnectorRow row = requireVisible(tenant, id);
        if (!"LLM".equals(row.type())) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001,
                    "only llm connectors expose a model list");
        }
        return invoker.probeModels(row, PROBE_TIMEOUT_MS);
    }

    /**
     * 探测该 MCP 连接暴露的工具清单，用于建连接时挑选工具名（tool 节点的 operation）。
     * 与 probeModels 同口径：可见即可探测，但只有 MCP 类型有统一语义。
     */
    public ConnectorInvoker.McpToolsResult probeMcpTools(TenantInfo tenant, String id) {
        requireEditor(tenant);
        ConnectorRow row = requireVisible(tenant, id);
        if (!"MCP".equals(row.type())) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001,
                    "only mcp connectors expose a tool list");
        }
        return invoker.probeMcpTools(row, PROBE_TIMEOUT_MS);
    }

    /** 探测该 MCP 连接暴露的资源清单（mcp 节点 capability=resource 的 uri 来源）。 */
    public ConnectorInvoker.McpResourcesResult probeMcpResources(TenantInfo tenant, String id) {
        ConnectorRow row = requireMcp(tenant, id);
        return invoker.probeMcpResources(row, PROBE_TIMEOUT_MS);
    }

    /** 探测该 MCP 连接暴露的提示清单（mcp 节点 capability=prompt 的 promptName 来源）。 */
    public ConnectorInvoker.McpPromptsResult probeMcpPrompts(TenantInfo tenant, String id) {
        ConnectorRow row = requireMcp(tenant, id);
        return invoker.probeMcpPrompts(row, PROBE_TIMEOUT_MS);
    }

    private ConnectorRow requireMcp(TenantInfo tenant, String id) {
        requireEditor(tenant);
        ConnectorRow row = requireVisible(tenant, id);
        if (!"MCP".equals(row.type())) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001,
                    "only mcp connectors expose a tool list");
        }
        return row;
    }

    public List<String> chainOf(String spaceId) {
        return resolver.chainOf(spaceId).stream().map(n -> n.id()).toList();
    }

    private ConnectorRow requireVisible(TenantInfo tenant, String id) {
        ConnectorRow row = repo.findById(id)
                .orElseThrow(() -> notFound());
        if (!chainOf(tenant.tenantId()).contains(row.tenantId())) {
            throw notFound();
        }
        return row;
    }

    private ConnectorRow requireOwned(TenantInfo tenant, String id) {
        ConnectorRow row = requireVisible(tenant, id);
        if (!row.tenantId().equals(tenant.tenantId())) {
            throw notFound(); // 祖先共享的连接器只读，不暴露可写性
        }
        return row;
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.WF_NOT_FOUND_001, "resource not found");
    }

    private static void requireAdmin(TenantInfo tenant) {
        if (!tenant.atLeast("ADMIN")) {
            throw new BusinessException(ErrorCode.WF_FORBIDDEN_001, "admin required");
        }
    }

    private static void requireEditor(TenantInfo tenant) {
        if (!tenant.atLeast("EDITOR")) {
            throw new BusinessException(ErrorCode.WF_FORBIDDEN_001, "insufficient role");
        }
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001, field + " required");
        }
        return value.trim();
    }

    private static void validateAuthType(String authType) {
        if (!List.of("NONE", "API_KEY", "BASIC", "OAUTH2").contains(authType)) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001, "unsupported authType");
        }
    }

    /** 类型收敛：空值按 HTTP（历史行为），未知类型拒绝，避免存进一个没人认识的值。 */
    private static String requireType(String raw) {
        String type = raw == null || raw.isBlank()
                ? "HTTP" : raw.trim().toUpperCase(java.util.Locale.ROOT);
        if (!TYPES.contains(type)) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001, "unsupported connector type");
        }
        return type;
    }

    /**
     * sampling 必须指向同租户链内启用的 LLM 连接器：防 MCP→MCP 递归、防跨租户借密钥。
     * 上限越界直接拒绝（而非静默钳制），让配置错误在创建时暴露。
     */
    private void validateSampling(String tenantId, String selfId, Map<String, Object> config) {
        Object raw = config.get("sampling");
        if (raw == null) {
            return;
        }
        if (!(raw instanceof Map<?, ?> sampling)) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001, "sampling must be an object");
        }
        Object cid = sampling.get("connectorId");
        if (!(cid instanceof String targetId) || targetId.isBlank()) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001,
                    "sampling.connectorId required");
        }
        if (targetId.equals(selfId)) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001,
                    "sampling cannot reference itself");
        }
        ConnectorRow target = repo.findById(targetId)
                .orElseThrow(() -> new BusinessException(ErrorCode.COM_VALIDATION_001,
                        "sampling connector not found"));
        if (!"LLM".equals(target.type()) || !target.enabled()) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001,
                    "sampling connector must be an enabled LLM connector");
        }
        if (!chainOf(tenantId).contains(target.tenantId())) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001,
                    "sampling connector not visible");
        }
        requireRange(sampling.get("maxTokens"), 1, 4096, "sampling.maxTokens");
        requireRange(sampling.get("maxRequests"), 1, 8, "sampling.maxRequests");
    }

    private static void requireRange(Object value, int min, int max, String field) {
        if (value == null) {
            return;
        }
        if (!(value instanceof Number number)
                || number.intValue() < min || number.intValue() > max) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001,
                    field + " must be within " + min + ".." + max);
        }
    }

    /** 沙箱配置前置校验：宁可创建时失败，也不要运行时才发现出不去网。 */
    private static void validateSandboxConfig(Map<String, Object> config) {
        Object baseUrl = config.get("baseUrl");
        if (!(baseUrl instanceof String s) || s.isBlank()) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001, "config.baseUrl required");
        }
        List<String> hosts = stringList(JSON.valueToTree(config.get("allowedHosts")));
        if (hosts.isEmpty()) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001,
                    "config.allowedHosts required");
        }
    }

    private ConnectorView view(ConnectorRow row, boolean inherited, boolean hasCredential) {
        @SuppressWarnings("unchecked")
        Map<String, Object> config = JSON.convertValue(row.config(), Map.class);
        return new ConnectorView(row.id(), row.tenantId(), row.name(), row.type(),
                row.authType(), redactConfig(config), row.enabled(), hasCredential, inherited);
    }

    /**
     * 对外视图剥离可能含密钥的字段：敏感请求头整条移除，认证配置（auth/oauth 等）不返回。
     * 对租户内所有角色（含管理员）一致；原始 config 不变，{@link ConnectorInvoker} 仍使用完整值。
     */
    static Map<String, Object> redactConfig(Map<String, Object> config) {
        Map<String, Object> safe = new LinkedHashMap<>();
        if (config == null) {
            return safe;
        }
        for (Map.Entry<String, Object> entry : config.entrySet()) {
            String key = entry.getKey();
            if ("headers".equalsIgnoreCase(key)) {
                Map<String, Object> filtered = new LinkedHashMap<>();
                if (entry.getValue() instanceof Map<?, ?> headers) {
                    for (Map.Entry<?, ?> header : headers.entrySet()) {
                        String name = String.valueOf(header.getKey());
                        if (!isSensitiveKey(name)) {
                            filtered.put(name, header.getValue());
                        }
                    }
                }
                if (!filtered.isEmpty()) {
                    safe.put(key, filtered);
                }
                continue;
            }
            if (isSensitiveKey(key)) {
                continue;
            }
            safe.put(key, entry.getValue());
        }
        return safe;
    }

    /**
     * 更新时前端拿不到被脱敏的 headers/auth，回传的 config 里自然也没有这些键。
     *
     * <p>合并规则：
     * <ul>
     * <li>{@code headers}：按键合并——请求里出现的键以请求为准（值为 {@code null}
     * 或空白字符串表示显式删除该请求头）；请求里没有出现、但库里存在的<b>敏感</b>
     * 请求头自动保留；非敏感请求头以请求为准（请求未给出即删除）。请求完全省略
     * {@code headers} 时沿用库内整张表（向后兼容旧行为）。</li>
     * <li>顶层认证相关字段（{@code auth}/{@code oauth}/名称命中敏感词的字段）：
     * 请求未给出时沿用库内值；请求给出 {@code null} 或空白字符串表示显式删除；
     * 给出其他值则以请求为准。</li>
     * </ul>
     */
    private static Map<String, Object> preserveHiddenConfig(Map<String, Object> existing,
                                                            Map<String, Object> incoming) {
        Map<String, Object> merged = new LinkedHashMap<>(incoming == null ? Map.of() : incoming);
        if (existing == null) {
            return merged;
        }
        // 1) 顶层认证相关字段：缺省保留，null/空白字符串表示显式删除
        for (Map.Entry<String, Object> entry : existing.entrySet()) {
            String key = entry.getKey();
            if ("headers".equalsIgnoreCase(key) || !isSensitiveKey(key)) {
                continue;
            }
            if (!merged.containsKey(key)) {
                merged.put(key, entry.getValue());
            } else if (isDeletionMarker(merged.get(key))) {
                merged.remove(key);
            }
        }
        for (String key : new java.util.ArrayList<>(merged.keySet())) {
            if (!"headers".equalsIgnoreCase(key) && isSensitiveKey(key)
                    && isDeletionMarker(merged.get(key))) {
                merged.remove(key);
            }
        }

        // 2) headers 按键合并
        String existingHeadersKey = null;
        for (String key : existing.keySet()) {
            if ("headers".equalsIgnoreCase(key)) {
                existingHeadersKey = key;
                break;
            }
        }
        if (existingHeadersKey == null) {
            return merged;
        }
        String incomingHeadersKey = null;
        for (String key : merged.keySet()) {
            if ("headers".equalsIgnoreCase(key)) {
                incomingHeadersKey = key;
                break;
            }
        }
        Object existingRaw = existing.get(existingHeadersKey);
        if (incomingHeadersKey == null) {
            // 请求完全省略 headers：沿用库内整张表（含非敏感头），与历史一致
            merged.put(existingHeadersKey, existingRaw);
            return merged;
        }
        Object incomingRaw = merged.get(incomingHeadersKey);
        if (isDeletionMarker(incomingRaw)) {
            // headers: null / "" 表示清空全部请求头
            merged.remove(incomingHeadersKey);
            return merged;
        }
        if (!(incomingRaw instanceof Map<?, ?> incomingHeaders)) {
            return merged; // 非 Map 值保持原样，交给后续校验/调用方
        }
        Set<String> requestNames = new LinkedHashSet<>();
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : incomingHeaders.entrySet()) {
            String name = String.valueOf(entry.getKey());
            requestNames.add(name.toLowerCase(java.util.Locale.ROOT));
            if (isDeletionMarker(entry.getValue())) {
                // 显式删除标记：不写入，也阻止库内同名敏感头被保留
                continue;
            }
            out.put(name, entry.getValue());
        }
        if (existingRaw instanceof Map<?, ?> existingHeaders) {
            for (Map.Entry<?, ?> entry : existingHeaders.entrySet()) {
                String name = String.valueOf(entry.getKey());
                if (isSensitiveKey(name)
                        && !requestNames.contains(name.toLowerCase(java.util.Locale.ROOT))) {
                    out.put(name, entry.getValue());
                }
            }
        }
        merged.remove(incomingHeadersKey);
        merged.put(incomingHeadersKey, out);
        return merged;
    }

    /** 更新接口的显式删除标记：JSON null 或空白字符串。 */
    private static boolean isDeletionMarker(Object value) {
        return value == null || (value instanceof String text && text.isBlank());
    }

    private static void warnSensitiveHeaders(String connectorId, Map<String, Object> config) {
        if (config == null || !(config.get("headers") instanceof Map<?, ?> headers)) {
            return;
        }
        Set<String> sensitive = new LinkedHashSet<>();
        for (Object rawName : headers.keySet()) {
            String name = String.valueOf(rawName);
            if (isSensitiveKey(name)) {
                sensitive.add(name);
            }
        }
        if (!sensitive.isEmpty()) {
            // 只记录名称、绝不输出值：配置里可能是管理员直接填写的长期密钥。
            log.warn("connector {} config contains sensitive header(s) {}, values omitted",
                    connectorId, sensitive);
        }
    }

    private static boolean isSensitiveKey(String key) {
        return key != null && SENSITIVE_KEY_PATTERN.matcher(key).matches();
    }

    /**
     * 签发 OAuth state：签名串携带 connector|tenant|userId|expires|nonce，
     * 并在 Redis 登记 nonce（SETNX + TTL）。nonce 绑定发起用户，回调时原子消费，
     * 做到一次性 + 防重放 + 防跨用户冒用。
     */
    private String issueState(String connectorId, String tenantId, String userId) {
        String nonce = UUID.randomUUID().toString();
        long expires = System.currentTimeMillis() / 1000 + OAUTH_STATE_TTL.toSeconds();
        String payload = connectorId + "|" + tenantId + "|" + userId + "|" + expires + "|" + nonce;
        byte[] signature = cipher.sign(payload.getBytes(StandardCharsets.UTF_8));
        byte[] trimmed = java.util.Arrays.copyOf(signature, 16);
        String state = base64(payload.getBytes(StandardCharsets.UTF_8)) + "." + base64(trimmed);
        // SETNX EX 600：nonce 只能登记一次；TTL 与 state 有效期一致，失败不影响签发（签名串本身仍带 nonce）
        if (!RedisCircuitGuard.allow(redis)) {
            org.slf4j.LoggerFactory.getLogger(ConnectorService.class)
                    .warn("oauth state nonce circuit open; callbacks will fail closed");
            return state;
        }
        try {
            redis.opsForValue().setIfAbsent(oauthStateKey(nonce), userId, OAUTH_STATE_TTL);
            RedisCircuitGuard.success(redis);
        } catch (RuntimeException ex) {
            RedisCircuitGuard.failure(redis);
            // Redis 不可用时 verifyState 会 fail-closed 拒绝，不会放行不安全请求
            org.slf4j.LoggerFactory.getLogger(ConnectorService.class)
                    .warn("oauth state nonce store unavailable at issue", ex);
        }
        return state;
    }

    private void verifyState(String state, String connectorId, String tenantId, String currentUserId) {
        try {
            String[] parts = state.split("\\.");
            if (parts.length != 2) {
                throw new BusinessException(ErrorCode.COM_VALIDATION_001, "invalid oauth state");
            }
            String payload = new String(Base64.getUrlDecoder().decode(parts[0]),
                    StandardCharsets.UTF_8);
            byte[] signature = Base64.getUrlDecoder().decode(parts[1]);
            byte[] expected = java.util.Arrays.copyOf(
                    cipher.sign(payload.getBytes(StandardCharsets.UTF_8)), 16);
            if (!java.security.MessageDigest.isEqual(expected, signature)) {
                throw new BusinessException(ErrorCode.COM_VALIDATION_001, "invalid oauth state");
            }
            String[] fields = payload.split("\\|");
            if (fields.length != 5 || !fields[0].equals(connectorId) || !fields[1].equals(tenantId)
                    || !fields[2].equals(currentUserId)) {
                throw new BusinessException(ErrorCode.COM_VALIDATION_001, "oauth state mismatch");
            }
            if (Long.parseLong(fields[3]) < System.currentTimeMillis() / 1000) {
                throw new BusinessException(ErrorCode.COM_VALIDATION_001, "oauth state expired");
            }
            // 原子消费：GETDEL 保证同一 state 只能用一次；重放时返回 null
            if (!RedisCircuitGuard.allow(redis)) {
                throw new BusinessException(ErrorCode.WF_STATE_001,
                        "oauth state store unavailable; retry later");
            }
            String owner;
            try {
                owner = redis.opsForValue().getAndDelete(oauthStateKey(fields[4]));
                RedisCircuitGuard.success(redis);
            } catch (RuntimeException ex) {
                RedisCircuitGuard.failure(redis);
                throw new BusinessException(ErrorCode.WF_STATE_001,
                        "oauth state store unavailable; retry later");
            }
            if (owner == null || !owner.equals(currentUserId)) {
                throw new BusinessException(ErrorCode.COM_VALIDATION_001, "oauth state replayed or unknown");
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001, "invalid oauth state");
        }
    }

    private static String oauthStateKey(String nonce) {
        return "oauth:state:" + nonce;
    }

    /** 签名截断为 16 字节后随 state 传输，校验时以完整签名截断比较。 */
    private static String base64(byte[] raw) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    private static String enc(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    private static String writeJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001, "invalid config json");
        }
    }

    private static List<String> stringList(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(n -> out.add(n.asText()));
        }
        return out;
    }
}
