package com.agentflow.gateway.proxy;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agentflow.gateway.config.GatewayHttpClientConfiguration;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisReactiveAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;

/**
 * 网关 SSE 代理的断开传播：下游客户端断开后，网关要尽快取消上游订阅（关闭上游连接），
 * 这样 workflow-service 的 SseHub 才能在下一个心跳周期内感知并释放连接名额。
 */
class SseProxyDisconnectIntegrationTest {

    @SpringBootConfiguration
    @Import(GatewayHttpClientConfiguration.class)
    @EnableAutoConfiguration(exclude = {
            SecurityAutoConfiguration.class,
            org.springframework.boot.actuate.autoconfigure.security.servlet
                    .ManagementWebSecurityAutoConfiguration.class,
            RedisAutoConfiguration.class,
            RedisRepositoriesAutoConfiguration.class,
            RedisReactiveAutoConfiguration.class})
    static class TestApp {
    }

    @Test
    void downstreamDisconnectCancelsUpstreamSseStreamPromptly() throws Exception {
        AtomicLong upstreamClosedAt = new AtomicLong();
        ServerSocket upstream = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread server = new Thread(() -> serveSseUpstream(upstream, upstreamClosedAt),
                "sse-upstream-stub");
        server.setDaemon(true);
        server.start();

        try (upstream;
             ConfigurableApplicationContext ctx = new SpringApplicationBuilder(TestApp.class)
                     .web(WebApplicationType.SERVLET)
                     .run("--spring.profiles.active=test",
                             "--server.port=0",
                             "--server.shutdown=immediate",
                             "--spring.lifecycle.timeout-per-shutdown-phase=2s",
                             "--spring.cloud.gateway.server.webmvc.routes[0].id=sse-test",
                             "--spring.cloud.gateway.server.webmvc.routes[0].uri=http://127.0.0.1:"
                                     + upstream.getLocalPort(),
                             "--spring.cloud.gateway.server.webmvc.routes[0].predicates[0]"
                                     + "=Path=/sse-test")) {
            int gatewayPort = ((WebServerApplicationContext) ctx).getWebServer().getPort();
            Socket client = connectAndReadFirstEvents(gatewayPort);
            long closedAt = System.nanoTime();
            // 模拟浏览器 abort / 网络断开（RST）
            client.setSoLinger(true, 0);
            client.close();

            long deadline = closedAt + 2_500_000_000L;
            while (upstreamClosedAt.get() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            long closed = upstreamClosedAt.get();
            assertTrue(closed != 0, "下游断开后网关必须及时关闭上游 SSE 连接");
            long elapsedMs = (closed - closedAt) / 1_000_000L;
            assertTrue(elapsedMs <= 2_500,
                    "上游连接应在 2.5s 内关闭（含 1s 心跳周期），实际 " + elapsedMs + "ms");
        }
    }

    private static Socket connectAndReadFirstEvents(int port) throws IOException {
        Socket client = new Socket("127.0.0.1", port);
        client.setSoTimeout(5_000);
        OutputStream out = client.getOutputStream();
        out.write(("GET /sse-test HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                + "Accept: text/event-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        InputStream in = client.getInputStream();
        StringBuilder seen = new StringBuilder();
        while (!seen.toString().contains(":ka")) {
            int b = in.read();
            if (b < 0) {
                break;
            }
            seen.append((char) b);
        }
        assertTrue(seen.toString().startsWith("HTTP/1.1 200"),
                "网关应返回 200: " + seen);
        assertTrue(seen.toString().contains("text/event-stream"),
                "网关应透传 SSE Content-Type: " + seen);
        return client;
    }

    /** 极简上游：写 SSE 头与 :hello，之后每秒一条 :ka 心跳，并监听上游连接何时被关闭。 */
    private static void serveSseUpstream(ServerSocket upstream, AtomicLong upstreamClosedAt) {
        try (Socket socket = upstream.accept()) {
            InputStream in = socket.getInputStream();
            StringBuilder request = new StringBuilder();
            while (!request.toString().endsWith("\r\n\r\n")) {
                int b = in.read();
                if (b < 0) {
                    return;
                }
                request.append((char) b);
            }
            Thread reader = new Thread(() -> {
                try {
                    while (in.read() >= 0) {
                        // 客户端/网关在连接存活期间不发送请求体，阻塞读用于等待 EOF
                    }
                } catch (IOException ignored) {
                    // 连接被重置 / 关闭
                }
                upstreamClosedAt.set(System.nanoTime());
            }, "sse-upstream-eof");
            reader.setDaemon(true);
            reader.start();

            OutputStream out = socket.getOutputStream();
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n"
                    + "Transfer-Encoding: chunked\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            writeChunk(out, ":hello\n\n");
            for (int i = 0; i < 10 && upstreamClosedAt.get() == 0; i++) {
                Thread.sleep(1_000);
                writeChunk(out, ":ka\n\n");
            }
        } catch (Exception ignored) {
            // 测试收尾关闭 ServerSocket / 连接时的预期异常
        }
    }

    private static void writeChunk(OutputStream out, String data) throws IOException {
        byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
        out.write((Integer.toHexString(bytes.length) + "\r\n")
                .getBytes(StandardCharsets.UTF_8));
        out.write(bytes);
        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}