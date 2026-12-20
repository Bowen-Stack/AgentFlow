package com.agentflow.workflow.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.web.client.RestClient;

/** EngineGatewayClient 必须把 spaceId 下推到 /internal/events 的查询串。 */
class EngineGatewayClientTest {


    @Test
    void connectTimeoutIsNotClassifiedAsReadTimeout() {
        var connect = new org.springframework.web.client.ResourceAccessException(
                "connect", new java.net.SocketTimeoutException("Connect timed out"));
        var read = new org.springframework.web.client.ResourceAccessException(
                "read", new java.net.SocketTimeoutException("Read timed out"));
        assertFalse(EngineGatewayClient.isReadTimeout(connect));
        assertTrue(EngineGatewayClient.isReadTimeout(read));
    }

    @Test
    void eventsUriTemplatePushesSpaceIdOnlyWhenPresent() {
        assertEquals("/events?after_seq={a}&limit={l}&spaceId={s}",
                EngineGatewayClient.eventsUri("space-a"));
        assertEquals("/events?after_seq={a}&limit={l}",
                EngineGatewayClient.eventsUri(null));
        assertEquals("/events?after_seq={a}&limit={l}",
                EngineGatewayClient.eventsUri(" "));
    }

    @Test
    void tailEventsSendsSpaceIdOnTheWireAndOmitsItForGlobalProjector() throws Exception {
        AtomicReference<String> captured = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/engine/internal/events", exchange -> {
            captured.set(exchange.getRequestURI().toString());
            byte[] body = "{\"events\":[],\"lastSeq\":0}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            EngineGatewayClient client =
                    new EngineGatewayClient(base, "tok", RestClient.builder());

            EngineGatewayClient.EventsPage scoped = client.tailEvents(0, 10, "space-a");
            assertEquals(0L, scoped.lastSeq());
            assertTrue(captured.get().contains("after_seq=0"));
            assertTrue(captured.get().contains("limit=10"));
            assertTrue(captured.get().contains("spaceId=space-a"));

            client.tailEvents(0, 10, null);
            assertFalse(captured.get().contains("spaceId"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void deleteKnowledgeVectorsPostsContractPathAndBody() throws Exception {
        AtomicReference<String> methodPath = new AtomicReference<>();
        AtomicReference<String> token = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/engine/internal/knowledge/vectors/delete", exchange -> {
            methodPath.set(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            token.set(exchange.getRequestHeaders().getFirst("X-Internal-Token"));
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = "{\"deleted\":2}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (var out = exchange.getResponseBody()) {
                out.write(resp);
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            EngineGatewayClient client =
                    new EngineGatewayClient(base, "tok", RestClient.builder());

            Map<String, Object> result = client.deleteKnowledgeVectors("tenant-1", "kb-1", null);

            assertEquals(2, result.get("deleted"));
            assertEquals("POST /engine/internal/knowledge/vectors/delete", methodPath.get());
            assertEquals("tok", token.get());
            assertTrue(body.get().contains("\"tenantId\":\"tenant-1\""));
            assertTrue(body.get().contains("\"knowledgeBaseId\":\"kb-1\""));
            assertFalse(body.get().contains("documentId"), "整库删除时省略 documentId");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void outboundCarriesTheCurrentTraceIdInBothHeaders() throws Exception {
        // 投影器靠这两个头把本轮的 traceId 送到引擎；只要漏一个，另一侧就变成新 trace。
        var seenTrace = new AtomicReference<String>();
        var seenParent = new AtomicReference<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/engine/internal/events", exchange -> {
            seenTrace.set(exchange.getRequestHeaders().getFirst("X-Trace-Id"));
            seenParent.set(exchange.getRequestHeaders().getFirst("traceparent"));
            byte[] body = "{\"events\":[],\"lastSeq\":0}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        String traceId = "c".repeat(32);
        MDC.put(com.agentflow.common.trace.TraceIdContext.MDC_KEY, traceId);
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            EngineGatewayClient client =
                    new EngineGatewayClient(base, "tok", RestClient.builder());
            client.tailEvents(0, 10, null);

            assertEquals(traceId, seenTrace.get(), "X-Trace-Id 必须就是当前上下文的 traceId");
            assertTrue(seenParent.get().startsWith("00-" + traceId + "-"),
                    "traceparent 必须复用同一个 trace-id，实际：" + seenParent.get());
            assertTrue(seenParent.get().matches("00-[0-9a-f]{32}-[0-9a-f]{16}-01"),
                    "必须是 W3C 合法格式，否则下游按无父上下文另起 trace：" + seenParent.get());
        } finally {
            MDC.remove(com.agentflow.common.trace.TraceIdContext.MDC_KEY);
            server.stop(0);
        }
    }
}
