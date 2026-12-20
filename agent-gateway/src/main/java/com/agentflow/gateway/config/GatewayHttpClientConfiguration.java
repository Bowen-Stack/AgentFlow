package com.agentflow.gateway.config;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.util.Map;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.ClientHttpRequestFactorySettings;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpResponse;

/**
 * 网关代理出站 HTTP 客户端配置。
 *
 * <p>Spring 的 {@code JdkClientHttpResponse.close()} 在关闭前会先把响应体排空
 * （{@code StreamUtils.drain}），以便复用上游连接。对普通 JSON 响应没问题；但 SSE
 * （{@code text/event-stream}）是无限流：浏览器断开后，网关靠写响应失败感知到下游已走，
 * 随后的 {@code try (ClientHttpResponse)} 却卡在排空上游心跳上，既不会关闭上游连接，
 * workflow-service 的 {@code SseEmitter} 也收不到断开信号，连接名额只能等它自己的心跳
 * 写失败才释放（实测 15–55s）。这里在关闭时直接关闭响应体，让 JDK HttpClient 取消该次
 * exchange，立即关闭到上游的连接；已经读到 EOF 的普通响应行为不变。
 */
@Configuration(proxyBeanMethods = false)
public class GatewayHttpClientConfiguration {

    @Bean
    ClientHttpRequestFactory gatewayClientHttpRequestFactory(
            ClientHttpRequestFactoryBuilder<?> builder, ClientHttpRequestFactorySettings settings) {
        return new AbortOnCloseClientHttpRequestFactory(builder.build(settings));
    }

    /** 包装底层工厂：正常读取不变，close 时直接关流而不排空响应体。 */
    static final class AbortOnCloseClientHttpRequestFactory implements ClientHttpRequestFactory {

        private final ClientHttpRequestFactory delegate;

        AbortOnCloseClientHttpRequestFactory(ClientHttpRequestFactory delegate) {
            this.delegate = delegate;
        }

        @Override
        public ClientHttpRequest createRequest(URI uri, HttpMethod httpMethod) throws IOException {
            return new AbortOnCloseRequest(delegate.createRequest(uri, httpMethod));
        }
    }

    private static final class AbortOnCloseRequest implements ClientHttpRequest {

        private final ClientHttpRequest delegate;

        AbortOnCloseRequest(ClientHttpRequest delegate) {
            this.delegate = delegate;
        }

        @Override
        public ClientHttpResponse execute() throws IOException {
            ClientHttpResponse response = delegate.execute();
            InputStream responseBody = response.getBody();
            return new AbortOnCloseResponse(response,
                    responseBody != null ? responseBody : InputStream.nullInputStream());
        }

        @Override
        public HttpMethod getMethod() {
            return delegate.getMethod();
        }

        @Override
        public URI getURI() {
            return delegate.getURI();
        }

        @Override
        public Map<String, Object> getAttributes() {
            return delegate.getAttributes();
        }

        @Override
        public HttpHeaders getHeaders() {
            return delegate.getHeaders();
        }

        @Override
        public OutputStream getBody() throws IOException {
            return delegate.getBody();
        }
    }

    private static final class AbortOnCloseResponse implements ClientHttpResponse {

        private final ClientHttpResponse delegate;
        private final InputStream body;

        AbortOnCloseResponse(ClientHttpResponse delegate, InputStream body) {
            this.delegate = delegate;
            this.body = body;
        }

        @Override
        public HttpStatusCode getStatusCode() throws IOException {
            return delegate.getStatusCode();
        }

        @Override
        public String getStatusText() throws IOException {
            return delegate.getStatusText();
        }

        @Override
        public HttpHeaders getHeaders() {
            return delegate.getHeaders();
        }

        @Override
        public InputStream getBody() {
            return body;
        }

        @Override
        public void close() {
            // 不调用 delegate.close()：它会 drain 尚未结束的 SSE 流，阻塞断开传播。
            try {
                body.close();
            } catch (IOException ignored) {
                // 关闭失败无法进一步处理；连接会由 GC/客户端回收
            }
        }
    }
}