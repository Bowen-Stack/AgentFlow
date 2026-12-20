package com.agentflow.connector.service;

import com.agentflow.connector.domain.ConnectorRepository;
import com.agentflow.connector.domain.ConnectorRepository.ConnectorRow;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * MCP（Model Context Protocol）连接器出网实现（从 ConnectorInvoker 拆出）。
 *
 * <p>职责边界：只负责 MCP 协议帧与传输——initialize / tools|resources|prompts 清单分页探测 /
 * JSON-RPC POST（JSON 或 SSE 响应）/ sampling 反向调用 / 会话过期重建；HTTP 连接器的
 * invoke 编排（缓存、锁、账本）仍归 {@link ConnectorInvoker}。失败映射与 invoke 同口径：
 * 沙箱/凭据/协议/超时/上游 → CONN-* 家族，并区分瞬时与永久错误。
 */
final class McpConnectorClient {

    private static final Logger log = LoggerFactory.getLogger(McpConnectorClient.class);

    private static final Set<String> MCP_METHODS =
            Set.of("tools/call", "resources/read", "prompts/get");

    private final ConnectorRepository repo;
    private final SandboxPolicy sandbox;
    private final BoundedBodyReader bodyReader;
    private final HttpClient http;
    private final ConnectorAuthApplier auth;
    /** sampling 反向调用复用外层 invoke（缓存/锁/沙箱/凭据/租户链校验全部同口径）。 */
    private final Function<ConnectorInvoker.InvokeCommand, ConnectorInvoker.InvokeResult>
            samplingInvoke;
    /** 成功结果写幂等缓存（mcpInvoke 里原本调 outer.safeSet）。 */
    private final BiConsumer<String, String> cacheWriter;
    /** sampling 反向调用模型的预算记账（AF3-23）；可空（单测）。 */
    private final SamplingUsageSink usageSink;

    McpConnectorClient(ConnectorRepository repo, SandboxPolicy sandbox,
                       BoundedBodyReader bodyReader, HttpClient http, ConnectorAuthApplier auth,
                       Function<ConnectorInvoker.InvokeCommand, ConnectorInvoker.InvokeResult>
                               samplingInvoke,
                       BiConsumer<String, String> cacheWriter, SamplingUsageSink usageSink) {
        this.repo = repo;
        this.sandbox = sandbox;
        this.bodyReader = bodyReader;
        this.http = http;
        this.auth = auth;
        this.samplingInvoke = samplingInvoke;
        this.cacheWriter = cacheWriter;
        this.usageSink = usageSink;
    }

    /** 一次 MCP 会话：sessionId 可为 null（无状态服务端），version 为协商后的协议版本。 */
    private record McpSession(String sessionId, String protocolVersion) {
    }

    private record McpHttpResponse(int status, String sessionId, JsonNode message) {
    }

    /**
     * MCP 工具调用：initialize → tools/call，operation 即 MCP 工具名，params 即 arguments。
     *
     * <p>与 HTTP 连接器共用同一套沙箱、凭据注入、callId 幂等缓存与响应上限；
     * 区别只在于出网帧是 JSON-RPC 而非裸 REST。会话过期（带 session 的请求收到 404）
     * 时重建一次会话再重发，对引擎透明；其余失败按 CONN-* 家族映射瞬时/永久。
     */
    ConnectorInvoker.InvokeResult invoke(ConnectorInvoker.InvokeCommand cmd,
                                         ConnectorRow connector, JsonNode config,
                                         long started, String cacheKey) {
        String method = cmd.mcpMethod() == null ? "tools/call" : cmd.mcpMethod();
        if (!MCP_METHODS.contains(method)) {
            return ConnectorInvoker.InvokeResult.failure("CONN-CONFIG-001", false,
                    ConnectorInvoker.elapsed(started));
        }
        long deadline = started + Duration.ofMillis(Math.max(cmd.timeoutMs(), 1_000)).toNanos();
        try {
            SandboxPolicy.ValidatedTarget target = mcpTarget(connector, config);
            JsonNode samplingCfg = config.path("sampling");
            String samplingConnector = samplingCfg.path("connectorId").asText("");
            boolean samplingEnabled = !samplingConnector.isBlank();
            int[] samplingCount = {0};
            long[] samplingTokens = {0, 0};
            AtomicReference<McpSession> sessionRef = new AtomicReference<>();
            McpProtocol.ServerRequestHandler handler = samplingHandler(
                    cmd, connector, config, target, samplingConnector, samplingEnabled,
                    samplingCfg, deadline, samplingCount, samplingTokens, sessionRef);
            sessionRef.set(mcpInitialize(connector, config, target, deadline, samplingEnabled));
            Map<String, Object> params = cmd.params() == null ? Map.of() : cmd.params();
            JsonNode callResult;
            try {
                callResult = mcpRequest(connector, config, target, sessionRef.get(),
                        mcpFrame(method, 2, cmd.operation(), params), 2, deadline, handler);
            } catch (McpProtocol.McpException e) {
                if (e.status != 404 || sessionRef.get().sessionId() == null) {
                    throw e;
                }
                sessionRef.set(mcpInitialize(connector, config, target, deadline, samplingEnabled));
                callResult = mcpRequest(connector, config, target, sessionRef.get(),
                        mcpFrame(method, 3, cmd.operation(), params), 3, deadline, handler);
            }
            Map<String, Object> data = switch (method) {
                case "resources/read" -> McpProtocol.readData(callResult);
                case "prompts/get" -> McpProtocol.promptData(callResult);
                default -> McpProtocol.callData(callResult);
            };
            if (samplingCount[0] > 0) {
                data.put("sampling", Map.of("requests", samplingCount[0],
                        "promptTokens", samplingTokens[0], "completionTokens", samplingTokens[1]));
            }
            if ("tools/call".equals(method) && callResult.path("isError").asBoolean(false)) {
                // 工具级失败是确定性结果：不缓存、不重试，但保留 content 供下游判读
                return new ConnectorInvoker.InvokeResult(false, data, "CONN-TOOL-001", false,
                        ConnectorInvoker.elapsed(started), 200);
            }
            cacheWriter.accept(cacheKey, ConnectorInvoker.JSON.writeValueAsString(data));
            return new ConnectorInvoker.InvokeResult(true, data, null, false,
                    ConnectorInvoker.elapsed(started), 200);
        } catch (SandboxPolicy.Violation e) {
            log.warn("sandbox rejected mcp connector {}: {}", cmd.connectorId(), e.getMessage());
            return ConnectorInvoker.InvokeResult.failure("CONN-SANDBOX-001", false,
                    ConnectorInvoker.elapsed(started));
        } catch (ConnectorInvoker.CredentialException e) {
            return ConnectorInvoker.InvokeResult.failure(e.code, false,
                    ConnectorInvoker.elapsed(started));
        } catch (McpProtocol.McpException e) {
            return ConnectorInvoker.InvokeResult.failure(e.code, e.transientError,
                    ConnectorInvoker.elapsed(started));
        } catch (HttpTimeoutException e) {
            return ConnectorInvoker.InvokeResult.failure("CONN-TIMEOUT", true,
                    ConnectorInvoker.elapsed(started));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ConnectorInvoker.InvokeResult.failure("CONN-TIMEOUT", true,
                    ConnectorInvoker.elapsed(started));
        } catch (Exception e) {
            log.warn("mcp connector {} invoke failed: {}", cmd.connectorId(), e.toString());
            return ConnectorInvoker.InvokeResult.failure("CONN-UPSTREAM-001", true,
                    ConnectorInvoker.elapsed(started));
        }
    }

    /**
     * 探测 MCP 服务端的工具清单，供前端建连接时挑选工具名（operation）。
     * 与 {@link ConnectorInvoker#probeModels} 同口径：交互式操作不走 callId 缓存，分页与条数都有上限。
     */
    ConnectorInvoker.McpToolsResult probeTools(ConnectorRow connector, int timeoutMs) {
        return mcpProbe(connector, timeoutMs, deadline -> {
            McpSession session = mcpProbeSession(connector, deadline);
            return new ConnectorInvoker.McpToolsResult(true, List.copyOf(mcpList(connector, session,
                    deadline, McpProtocol::toolsList, McpProtocol::toolItems, "tools")), null);
        }, ConnectorInvoker.McpToolsResult::failure);
    }

    /** 资源清单探测：与工具清单同口径（分页/条数/截断），只回定位与展示字段。 */
    ConnectorInvoker.McpResourcesResult probeResources(ConnectorRow connector, int timeoutMs) {
        return mcpProbe(connector, timeoutMs, deadline -> {
            McpSession session = mcpProbeSession(connector, deadline);
            return new ConnectorInvoker.McpResourcesResult(true, List.copyOf(mcpList(connector,
                    session, deadline, McpProtocol::resourcesList, McpProtocol::resourceItems,
                    "resources")), null);
        }, ConnectorInvoker.McpResourcesResult::failure);
    }

    /** 提示清单探测：arguments 只搬 name/description/required 摘要。 */
    ConnectorInvoker.McpPromptsResult probePrompts(ConnectorRow connector, int timeoutMs) {
        return mcpProbe(connector, timeoutMs, deadline -> {
            McpSession session = mcpProbeSession(connector, deadline);
            return new ConnectorInvoker.McpPromptsResult(true, List.copyOf(mcpList(connector,
                    session, deadline, McpProtocol::promptsList, McpProtocol::promptItems,
                    "prompts")), null);
        }, ConnectorInvoker.McpPromptsResult::failure);
    }

    private McpSession mcpProbeSession(ConnectorRow connector, long deadline)
            throws IOException, InterruptedException {
        SandboxPolicy.ValidatedTarget target = mcpTarget(connector, connector.config());
        return mcpInitialize(connector, connector.config(), target, deadline, false);
    }

    /** 三类清单共用的翻页骨架：5 页 / 200 条上限，cursor 空即止。 */
    private <T> List<T> mcpList(ConnectorRow connector, McpSession session, long deadline,
                                BiFunction<Integer, String, String> frame,
                                Function<JsonNode, List<T>> parser, String field)
            throws IOException, InterruptedException {
        SandboxPolicy.ValidatedTarget target = mcpTarget(connector, connector.config());
        List<T> items = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < McpProtocol.MAX_LIST_PAGES; page++) {
            JsonNode result = mcpRequest(connector, connector.config(), target, session,
                    frame.apply(10 + page, cursor), 10 + page, deadline, null);
            items.addAll(parser.apply(result.path(field)));
            cursor = result.path("nextCursor").asText("");
            if (cursor.isBlank() || items.size() >= McpProtocol.MAX_TOOLS) {
                break;
            }
        }
        return items.size() > McpProtocol.MAX_TOOLS
                ? items.subList(0, McpProtocol.MAX_TOOLS) : items;
    }

    @FunctionalInterface
    private interface ProbeAction<R> {
        R run(long deadline) throws Exception;
    }

    /** 三类探测共用的失败映射：沙箱/凭据/协议/超时/上游，与 invoke 同口径。 */
    private <R> R mcpProbe(ConnectorRow connector, int timeoutMs, ProbeAction<R> action,
                           Function<String, R> failure) {
        long deadline = System.nanoTime() + Duration.ofMillis(Math.max(timeoutMs, 1_000)).toNanos();
        try {
            return action.run(deadline);
        } catch (SandboxPolicy.Violation e) {
            log.warn("sandbox rejected mcp probe for {}: {}", connector.id(), e.getMessage());
            return failure.apply("CONN-SANDBOX-001");
        } catch (ConnectorInvoker.CredentialException e) {
            return failure.apply(e.code);
        } catch (McpProtocol.McpException e) {
            return failure.apply(e.code);
        } catch (HttpTimeoutException e) {
            return failure.apply("CONN-TIMEOUT");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return failure.apply("CONN-TIMEOUT");
        } catch (Exception e) {
            log.warn("mcp probe for {} failed: {}", connector.id(), e.toString());
            return failure.apply("CONN-UPSTREAM-001");
        }
    }

    /** 按 mcpMethod 选帧；resources/prompts 的定位参数缺失视为配置错误（永久）。 */
    @SuppressWarnings("unchecked")
    private static String mcpFrame(String method, int id, String operation,
                                   Map<String, Object> params) {
        return switch (method) {
            case "resources/read" -> McpProtocol.resourcesRead(id, stringParam(params, "uri"));
            case "prompts/get" -> McpProtocol.promptsGet(id, stringParam(params, "name"),
                    params.get("arguments") instanceof Map
                            ? (Map<String, Object>) params.get("arguments") : Map.of());
            default -> McpProtocol.toolsCall(id, operation, params);
        };
    }

    private static String stringParam(Map<String, Object> params, String key) {
        Object value = params.get(key);
        if (!(value instanceof String text) || text.isBlank()) {
            throw new McpProtocol.McpException("CONN-CONFIG-001", false);
        }
        return text;
    }

    /**
     * sampling 反向调用：服务端在 tools/call 的 SSE 流里发 sampling/createMessage，
     * 这里同步借租户自己的 LLM 连接器回答，再续读原响应。
     *
     * <p>硬上限：每调用请求数（默认 4、上限 8）、max_tokens（默认 1024、上限 4096）、
     * 共享 deadline。未配置/超帽/目标非 LLM 一律回 -32601 让服务端降级。
     * 嵌套调用复用 {@link ConnectorInvoker#invoke}：缓存、NX 锁、沙箱、凭据、租户链校验全部同口径；
     * 子 callId 与父不同，不会自锁。成本不进引擎预算账本，靠上限兜底并回传计量元数据。
     */
    private McpProtocol.ServerRequestHandler samplingHandler(
            ConnectorInvoker.InvokeCommand cmd, ConnectorRow connector, JsonNode config,
            SandboxPolicy.ValidatedTarget target, String samplingConnector, boolean samplingEnabled,
            JsonNode samplingCfg, long deadline, int[] samplingCount, long[] samplingTokens,
            AtomicReference<McpSession> sessionRef) {
        int maxRequests = Math.max(1, Math.min(samplingCfg.path("maxRequests").asInt(4), 8));
        int maxTokensCap = Math.max(1, Math.min(samplingCfg.path("maxTokens").asInt(1024), 4096));
        return request -> {
            int rid = request.path("id").asInt();
            McpSession session = sessionRef.get();
            String sid = session == null ? null : session.sessionId();
            String ver = session == null ? null : session.protocolVersion();
            if (!"sampling/createMessage".equals(request.path("method").asText())
                    || !samplingEnabled || samplingCount[0] >= maxRequests) {
                mcpPost(connector, config, target,
                        McpProtocol.errorResponse(rid, -32601, "sampling not available"),
                        sid, ver, 0, deadline, null);
                return;
            }
            ConnectorRow llm = repo.findById(samplingConnector).orElse(null);
            if (llm == null || !"LLM".equals(llm.type()) || !llm.enabled()) {
                mcpPost(connector, config, target,
                        McpProtocol.errorResponse(rid, -32601, "sampling connector unavailable"),
                        sid, ver, 0, deadline, null);
                return;
            }
            samplingCount[0]++;
            JsonNode params = request.path("params");
            List<Map<String, Object>> messages = new ArrayList<>();
            String system = params.path("systemPrompt").asText("");
            if (!system.isBlank()) {
                messages.add(Map.of("role", "system", "content", system));
            }
            for (JsonNode message : params.path("messages")) {
                String text = samplingText(message.path("content"));
                if (!text.isEmpty()) {
                    messages.add(Map.of("role", message.path("role").asText("user"),
                            "content", text));
                }
            }
            int maxTokens = Math.min(params.path("maxTokens").asInt(1024), maxTokensCap);
            Map<String, Object> payload = new LinkedHashMap<>();
            String model = llm.config().path("defaultModel").asText("");
            if (!model.isBlank()) {
                payload.put("model", model);
            }
            payload.put("messages", messages);
            payload.put("max_tokens", maxTokens);
            payload.put("stream", false);
            if (params.has("temperature")) {
                payload.put("temperature", params.path("temperature").asDouble());
            }
            long remaining = Math.max(1, (deadline - System.nanoTime()) / 1_000_000);
            ConnectorInvoker.InvokeResult sampled = samplingInvoke.apply(
                    new ConnectorInvoker.InvokeCommand(connector.tenantId(),
                            samplingConnector, cmd.callId() + ":samp:" + samplingCount[0], "chat",
                            payload, (int) remaining, cmd.traceId()));
            if (!sampled.ok() || sampled.data() == null) {
                mcpPost(connector, config, target,
                        McpProtocol.errorResponse(rid, -32603,
                                sampled.errorCode() == null ? "sampling failed" : sampled.errorCode()),
                        sid, ver, 0, deadline, null);
                return;
            }
            JsonNode upstream = ConnectorInvoker.JSON.valueToTree(sampled.data());
            long promptTokens = upstream.path("usage").path("prompt_tokens").asLong(0);
            long completionTokens = upstream.path("usage").path("completion_tokens").asLong(0);
            samplingTokens[0] += promptTokens;
            samplingTokens[1] += completionTokens;
            // AF3-23：反向调用模型也是真实费用，token 计入调用方租户（及祖先）的月度预算账本；
            // 调用次数仍由节点完成时统一计 1，这里不额外计次
            if (usageSink != null) {
                long total = promptTokens + completionTokens;
                usageSink.record(cmd.tenantId(), 1,
                        (int) Math.min(Integer.MAX_VALUE, Math.max(0, total)));
            }
            JsonNode content = upstream.path("choices").path(0).path("message").path("content");
            String text = content.isTextual() ? content.asText() : McpProtocol.joinText(content);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("role", "assistant");
            result.put("content", Map.of("type", "text", "text", text));
            result.put("model", upstream.path("model").asText(model));
            result.put("stopReason", "endTurn");
            Map<String, Object> reply = new LinkedHashMap<>();
            reply.put("jsonrpc", "2.0");
            reply.put("id", rid);
            reply.put("result", result);
            mcpPost(connector, config, target,
                    ConnectorInvoker.JSON.writeValueAsString(reply), sid, ver, 0, deadline, null);
        };
    }

    /** sampling 消息内容：text part 直取，resource part 内联文本；image/audio 跳过（text-only）。 */
    private static String samplingText(JsonNode content) {
        StringBuilder text = new StringBuilder();
        Iterable<JsonNode> parts = content.isArray() ? content : List.of(content);
        for (JsonNode part : parts) {
            String type = part.path("type").asText("");
            String value = "text".equals(type) ? part.path("text").asText("")
                    : "resource".equals(type) ? part.path("resource").path("text").asText("") : "";
            if (value.isEmpty()) {
                continue;
            }
            if (text.length() > 0) {
                text.append('\n');
            }
            text.append(value);
        }
        return text.toString();
    }

    /** MCP 单端点：baseUrl 即 JSON-RPC 端点，不做 operations 路径拼接。 */
    private SandboxPolicy.ValidatedTarget mcpTarget(ConnectorRow connector, JsonNode config) {
        String baseUrl = config.path("baseUrl").asText("");
        if (baseUrl.isBlank()) {
            throw new ConnectorInvoker.CredentialException("CONN-CONFIG-001", "baseUrl missing");
        }
        List<String> hosts = ConnectorInvoker.JSON.convertValue(config.path("allowedHosts"),
                ConnectorInvoker.JSON.getTypeFactory().constructCollectionType(List.class,
                        String.class));
        SandboxPolicy.ValidatedTarget target =
                sandbox.validateWithDns(baseUrl.replaceAll("/+$", ""), hosts);
        sandbox.assertNoRebinding(target.uri().getHost(), target.resolved());
        return target;
    }

    private McpSession mcpInitialize(ConnectorRow connector, JsonNode config,
                                     SandboxPolicy.ValidatedTarget target, long deadline,
                                     boolean sampling)
            throws IOException, InterruptedException {
        McpHttpResponse response = mcpPost(connector, config, target,
                McpProtocol.initialize(1, sampling), null, null, 1, deadline, null);
        JsonNode result = McpProtocol.result(response.message(), 1);
        String version = McpProtocol.negotiatedVersion(result);
        String sessionId = response.sessionId();
        mcpPost(connector, config, target, McpProtocol.initialized(), sessionId, version, 0,
                deadline, null);
        return new McpSession(sessionId, version);
    }

    private JsonNode mcpRequest(ConnectorRow connector, JsonNode config,
                                SandboxPolicy.ValidatedTarget target, McpSession session,
                                String body, int id, long deadline,
                                McpProtocol.ServerRequestHandler handler)
            throws IOException, InterruptedException {
        McpHttpResponse response = mcpPost(connector, config, target, body,
                session.sessionId(), session.protocolVersion(), id, deadline, handler);
        return McpProtocol.result(response.message(), id);
    }

    /**
     * 一次 JSON-RPC POST。响应可能是 JSON 或 SSE；202/204 无体（通知）；
     * 3xx 不跟随；404 携带状态码抛出供会话过期判定。整段请求受 deadline 约束，
     * 多次往返共享同一预算，不会把引擎侧 timeoutMs+5s 的客户端超时撑破。
     */
    private McpHttpResponse mcpPost(ConnectorRow connector, JsonNode config,
                                    SandboxPolicy.ValidatedTarget target, String body,
                                    String sessionId, String protocolVersion, int id, long deadline,
                                    McpProtocol.ServerRequestHandler handler)
            throws IOException, InterruptedException {
        // 未配置 sampling 时收到反向请求：回 -32601 让服务端降级，而不是挂住流
        McpProtocol.ServerRequestHandler effective = handler != null ? handler : request ->
                mcpPost(connector, config, target,
                        McpProtocol.errorResponse(request.path("id").asInt(), -32601,
                                "method not supported"),
                        sessionId, protocolVersion, 0, deadline, null);
        long remainingMs = Math.max(1, (deadline - System.nanoTime()) / 1_000_000);
        HttpRequest.Builder builder = HttpRequest.newBuilder(target.uri())
                .timeout(Duration.ofMillis(remainingMs))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        ConnectorInvoker.applyTrace(builder, null);
        if (sessionId != null) {
            builder.header("Mcp-Session-Id", sessionId);
        }
        if (protocolVersion != null) {
            builder.header("MCP-Protocol-Version", protocolVersion);
        }
        auth.apply(builder, connector, config, connector.tenantId());
        config.path("headers").properties().forEach(e ->
                builder.header(e.getKey(), e.getValue().asText()));

        HttpResponse<InputStream> response = http.send(builder.build(),
                HttpResponse.BodyHandlers.ofInputStream());
        String newSession = response.headers().firstValue("Mcp-Session-Id").orElse(sessionId);
        try (InputStream stream = response.body()) {
            int status = response.statusCode();
            if (status >= 300 && status < 400) {
                throw new McpProtocol.McpException("CONN-REDIRECT-001", false, status);
            }
            if (status == 202 || status == 204) {
                return new McpHttpResponse(status, newSession, null);
            }
            if (status >= 400) {
                boolean transientError = status >= 500 || status == 429;
                throw new McpProtocol.McpException(
                        transientError ? "CONN-HTTP-5XX" : "CONN-HTTP-4XX", transientError, status);
            }
            String contentType = response.headers().firstValue("Content-Type").orElse("");
            JsonNode message = null;
            if (contentType.startsWith("text/event-stream")) {
                if (id > 0) {
                    message = McpProtocol.sseResponse(stream, id,
                            ConnectorInvoker.MAX_RESPONSE_BYTES,
                            Duration.ofMillis(remainingMs), effective);
                }
            } else {
                byte[] bytes = bodyReader.readBody(stream, ConnectorInvoker.MAX_RESPONSE_BYTES,
                        Duration.ofMillis(remainingMs));
                if (bytes == null) {
                    throw new McpProtocol.McpException("CONN-RESPONSE-TOO_LARGE", false);
                }
                if (bytes.length > 0) {
                    message = McpProtocol.parse(bytes);
                }
            }
            return new McpHttpResponse(status, newSession, message);
        }
    }
}
