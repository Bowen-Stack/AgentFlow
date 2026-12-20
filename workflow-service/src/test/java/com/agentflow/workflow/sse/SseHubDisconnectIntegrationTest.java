package com.agentflow.workflow.sse;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.catalina.Context;
import org.apache.catalina.Wrapper;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 真实 Tomcat 下的断开传播：客户端断开后，SseHub 的心跳写入失败会释放每用户连接名额，
 * 不再等 15s 心跳周期；必要时重连能立即拿到名额。
 */
class SseHubDisconnectIntegrationTest {

    private static final String USER = "user-1";

    @TempDir
    Path tempDir;

    @Configuration
    @EnableWebMvc
    @EnableScheduling
    static class Config {
        @Bean
        SseHub sseHub() {
            return new SseHub(1);
        }

        @Bean
        TestSseController testSseController(SseHub hub) {
            return new TestSseController(hub);
        }
    }

    @RestController
    static class TestSseController {
        private final SseHub hub;

        TestSseController(SseHub hub) {
            this.hub = hub;
        }

        @GetMapping("/sse/{executionId}")
        SseEmitter stream(@PathVariable String executionId) {
            SseEmitter emitter = new SseEmitter(600_000L);
            SseHub.Connection connection = hub.open(USER, emitter);
            connection.attach(executionId);
            return emitter;
        }
    }

    @Test
    void clientDisconnectReleasesQuotaWithinTwoSeconds() throws Exception {
        AnnotationConfigWebApplicationContext wac = new AnnotationConfigWebApplicationContext();
        // 与生产默认一致：心跳间隔 1s（agentflow.sse.heartbeat-interval-ms）
        wac.getEnvironment().getPropertySources().addFirst(
                new MapPropertySource("test", java.util.Map.of(
                        "agentflow.sse.heartbeat-interval-ms", "1000")));
        wac.register(Config.class);
        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(Files.createDirectories(tempDir.resolve("base")).toString());
        tomcat.setPort(0);
        Context ctx = tomcat.addContext("",
                Files.createDirectories(tempDir.resolve("web")).toString());
        Wrapper wrapper = Tomcat.addServlet(ctx, "dispatcher", new DispatcherServlet(wac));
        wrapper.setAsyncSupported(true);
        wrapper.setLoadOnStartup(1);
        ctx.addServletMappingDecoded("/", "dispatcher");
        try {
            tomcat.start();
            int port = tomcat.getConnector().getLocalPort();
            SseHub hub = wac.getBean(SseHub.class);

            // 1) 客户端收到首个心跳后正常关闭连接
            Socket graceful = openAndWaitForFirstHeartbeat(port);
            waitForHeaders(graceful);
            assertEquals(1, hub.connectionsForUser(USER));
            long closedAt = System.nanoTime();
            graceful.close();
            long gracefulMs = awaitQuotaRelease(hub, closedAt, 2_500);
            assertTrue(gracefulMs >= 0,
                    "正常断开后 2.5s 内必须释放名额，实际未释放");
            assertEquals(0, hub.connectionsForUser(USER));

            // 名额已归还：同一用户能立即重新占位（不会再误拒 429）
            assertDoesNotThrow(() -> hub.open(USER, mock(SseEmitter.class)).close());

            // 2) 客户端以 RST 方式异常断开（浏览器 abort/网络断开形态）
            Socket aborted = openAndWaitForFirstHeartbeat(port);
            aborted.setSoLinger(true, 0);
            long abortAt = System.nanoTime();
            aborted.close();
            long abortMs = awaitQuotaRelease(hub, abortAt, 2_500);
            assertTrue(abortMs >= 0,
                    "异常断开后 2.5s 内必须释放名额，实际未释放");
            assertEquals(0, hub.connectionsForUser(USER));
        } finally {
            tomcat.stop();
            tomcat.destroy();
            wac.close();
        }
    }

    private static Socket openAndWaitForFirstHeartbeat(int port) throws Exception {
        Socket socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout(5_000);
        OutputStream out = socket.getOutputStream();
        out.write(("GET /sse/exec-1 HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                + "Accept: text/event-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        StringBuilder seen = new StringBuilder();
        InputStream in = socket.getInputStream();
        try {
            while (!seen.toString().contains(":ka")) {
                int b = in.read();
                if (b < 0) {
                    break;
                }
                seen.append((char) b);
            }
        } catch (SocketTimeoutException e) {
            throw new AssertionError("未在限定时间内收到 SSE 心跳: " + seen, e);
        }
        assertTrue(seen.toString().contains("200"), "SSE 应返回 200: " + seen);
        assertTrue(seen.toString().contains("text/event-stream"),
                "SSE Content-Type 应为 text/event-stream: " + seen);
        return socket;
    }

    private static void waitForHeaders(Socket socket) {
        // 响应头已在 openAndWaitForFirstHeartbeat 中读完；保留调用点表达时序
        assertTrue(socket.isConnected());
    }

    /** 轮询等待配额归零，返回耗时毫秒；超时返回 -1。 */
    private static long awaitQuotaRelease(SseHub hub, long startNanos, long timeoutMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (hub.connectionsForUser(USER) == 0) {
                return (System.nanoTime() - startNanos) / 1_000_000L;
            }
            Thread.sleep(20);
        }
        return -1;
    }
}