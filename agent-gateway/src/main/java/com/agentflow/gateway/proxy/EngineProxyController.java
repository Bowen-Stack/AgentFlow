package com.agentflow.gateway.proxy;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Locale;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * engine/** 手工反向代理（HTTP/1.1）。
 * 原因：gateway-mvc 的 JDK HttpClient 默认 HTTP/2 并对上游发起 h2c 升级，
 * 而引擎（uvicorn）只说 HTTP/1.1 → 400。引擎路由全部是短 JSON 请求，手工代理可控。
 *
 * <p> 信任边界：客户端提供的内部令牌 / 用户凭据一律**剥离**，改由服务端注入
 * 引擎专用凭据 {@code agentflow.engine.internal-token}。即便调用方持有控制面共享令牌，
 * 也无法拿它直连引擎；配合 {@link EnginePathPolicy} 的路径白名单，可达面收敛到
 * 控制面实际用到的最小集合。
 */
@RestController
public class EngineProxyController {

    private static final Set<String> HOP_HEADERS = Set.of(
            "host", "connection", "content-length", "transfer-encoding", "upgrade",
            "keep-alive", "proxy-authenticate", "proxy-authorization", "te", "trailer");

    /** 客户端身份/内部凭据：绝不向引擎透传，防止凭据外泄与「带令牌直达引擎」。 */
    private static final Set<String> STRIPPED_CLIENT_HEADERS = Set.of(
            "x-internal-token", "authorization", "cookie", "x-api-key", "proxy-authorization");

    /** 试跑最长 120s（AF-09）：给上游节点真实执行留足余量，单独用一个长超时客户端。 */
    private static final String PREVIEW_PATH = "/internal/nodes/preview";
    private static final String SUBMIT_PATH = "/internal/executions";

    private final RestClient http;
    private final RestClient previewHttp;
    private final String engineToken;
    private final EngineCircuitBreaker circuitBreaker;

    @Autowired
    public EngineProxyController(
            @Value("${agentflow.engine.base-url:http://127.0.0.1:8000}") String engineBase,
            @Value("${agentflow.engine.internal-token}") String engineToken,
            @Value("${agentflow.engine.circuit-breaker.failure-threshold:5}") int failureThreshold,
            @Value("${agentflow.engine.circuit-breaker.cooldown-ms:30000}") long cooldownMs,
            @Value("${agentflow.engine.proxy.read-timeout-ms:5000}") int readTimeoutMs,
            @Value("${agentflow.engine.proxy.preview-read-timeout-ms:130000}") int previewReadTimeoutMs) {
        // 普通代理调用（事件尾读、取消、状态查询等）应快速失败（AF3-31）：短读超时 + 熔断，
        // 依赖不可用时不再挂 30 秒。试跑节点有独立的 120s 执行时限，单独走长超时客户端（AF-09）。
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2_000);
        factory.setReadTimeout(Math.max(1_000, readTimeoutMs));
        this.http = RestClient.builder().baseUrl(engineBase).requestFactory(factory).build();
        SimpleClientHttpRequestFactory previewFactory = new SimpleClientHttpRequestFactory();
        previewFactory.setConnectTimeout(2_000);
        previewFactory.setReadTimeout(Math.max(1_000, previewReadTimeoutMs));
        this.previewHttp = RestClient.builder().baseUrl(engineBase)
                .requestFactory(previewFactory).build();
        this.engineToken = engineToken;
        this.circuitBreaker = new EngineCircuitBreaker(failureThreshold, cooldownMs);
    }

    /** 兼容旧单测/手工构造：默认 5s 普通读超时、130s 试跑读超时。 */
    public EngineProxyController(String engineBase, String engineToken,
                                 int failureThreshold, long cooldownMs) {
        this(engineBase, engineToken, failureThreshold, cooldownMs, 5_000, 130_000);
    }

    /**
     * 组装出站头：先过滤 hop-by-hop 与客户端凭据，再由服务端注入引擎专用令牌。
     * 抽成静态方法便于契约测试直接断言「客户端令牌确实被剥掉、只留一个注入值」。
     */
    static HttpHeaders buildOutboundHeaders(HttpServletRequest request, String engineToken) {
        HttpHeaders out = new HttpHeaders();
        request.getHeaderNames().asIterator().forEachRemaining(name -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (!HOP_HEADERS.contains(lower) && !STRIPPED_CLIENT_HEADERS.contains(lower)) {
                out.set(name, request.getHeader(name));
            }
        });
        out.set("X-Internal-Token", engineToken);
        return out;
    }

    @RequestMapping("/engine/**")
    public ResponseEntity<byte[]> proxy(HttpServletRequest request,
                                        @RequestBody(required = false) byte[] body)
            throws IOException {
        if (!circuitBreaker.allowRequest()) {
            // 熔断打开：快速失败不再打上游，等冷却窗口结束后由 HALF_OPEN 探测放行
            throw new BusinessException(ErrorCode.AGT_UPSTREAM_001, "engine circuit open");
        }
        String path = request.getRequestURI().substring("/engine".length());
        String query = request.getQueryString();
        String uri = path + (query != null ? "?" + query : "");

        HttpHeaders outbound = buildOutboundHeaders(request, engineToken);
        RestClient client = PREVIEW_PATH.equals(path) ? previewHttp : http;
        var spec = client.method(HttpMethod.valueOf(request.getMethod())).uri(uri)
                .headers(out -> out.putAll(outbound));
        if (body != null && body.length > 0) {
            spec.body(body);
        }
        boolean submit = SUBMIT_PATH.equals(path) && "POST".equalsIgnoreCase(request.getMethod());
        try {
            ResponseEntity<byte[]> resp = spec.exchange((req, res) -> ResponseEntity
                    .status(res.getStatusCode())
                    .headers(res.getHeaders())
                    .body(res.bodyTo(byte[].class)));
            // 5xx 视为上游故障：触发熔断并统一映射为服务不可用（不透传各服务五花八门的 5xx 体）
            if (resp.getStatusCode().is5xxServerError()) {
                circuitBreaker.onFailure();
                throw new BusinessException(ErrorCode.AGT_UPSTREAM_001,
                        "engine service unavailable (upstream "
                                + resp.getStatusCode().value() + ")");
            }
            // 4xx 是客户端错误，透传给调用方且不触发熔断
            circuitBreaker.onSuccess();
            return resp;
        } catch (BusinessException e) {
            throw e;
        } catch (RestClientException e) {
            // 连接失败/超时（Spring 包装为 RestClientException）
            circuitBreaker.onFailure();
            if (submit && isReadTimeout(e)) {
                // 派发读超时：引擎可能已经收到并开始执行，必须保持 DISPATCH_UNKNOWN 语义
                throw new BusinessException(ErrorCode.AGT_UPSTREAM_002,
                        "engine dispatch unknown: read timeout, engine may have received");
            }
            throw new BusinessException(ErrorCode.AGT_UPSTREAM_001,
                    "engine service unavailable: " + e.getClass().getSimpleName());
        }
    }

    static boolean isReadTimeout(Throwable error) {
        Throwable cause = error;
        while (cause != null) {
            if (cause instanceof java.net.SocketTimeoutException) {
                // 连接阶段超时（"Connect timed out"）请求尚未发出，引擎不可能收到，
                // 应返回统一的 502 服务不可用而不是「派发结果未知」。
                String message = cause.getMessage();
                if (message != null && message.toLowerCase(Locale.ROOT).contains("connect")) {
                    return false;
                }
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }
}
