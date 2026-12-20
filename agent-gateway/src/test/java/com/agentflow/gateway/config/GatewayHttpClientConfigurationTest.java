package com.agentflow.gateway.config;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.net.URI;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpResponse;

/**
 * 回归护栏：SSE 上游响应关闭时必须直接关流（取消 exchange），不能走
 * JdkClientHttpResponse.close() 的排空逻辑，否则下游已断开也会卡在无限流上。
 */
class GatewayHttpClientConfigurationTest {

    private static final class TrackingInputStream extends ByteArrayInputStream {
        private boolean closed;

        TrackingInputStream(byte[] buf) {
            super(buf);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    @Test
    void closeClosesBodyDirectlyWithoutDrainingOrClosingResponseWrapper() throws Exception {
        TrackingInputStream body = new TrackingInputStream(":ka\n\n".getBytes());
        ClientHttpRequest delegateRequest = mock(ClientHttpRequest.class);
        ClientHttpResponse delegateResponse = mock(ClientHttpResponse.class);
        when(delegateResponse.getStatusCode()).thenReturn(HttpStatus.OK);
        when(delegateResponse.getBody()).thenReturn(body);
        when(delegateRequest.execute()).thenReturn(delegateResponse);
        ClientHttpRequestFactory delegateFactory = mock(ClientHttpRequestFactory.class);
        when(delegateFactory.createRequest(URI.create("http://upstream/sse"), HttpMethod.GET))
                .thenReturn(delegateRequest);

        var factory = new GatewayHttpClientConfiguration.AbortOnCloseClientHttpRequestFactory(
                delegateFactory);
        ClientHttpRequest request = factory.createRequest(
                URI.create("http://upstream/sse"), HttpMethod.GET);
        ClientHttpResponse response = request.execute();

        assertSame(body, response.getBody());
        assertSame(HttpStatus.OK, response.getStatusCode());

        response.close();

        assertTrue(body.closed, "上游响应体必须被直接关闭以取消长连接");
        verify(delegateResponse, never()).close();
    }
}