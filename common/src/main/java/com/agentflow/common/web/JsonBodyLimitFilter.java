package com.agentflow.common.web;

import com.agentflow.common.error.ErrorCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * JSON 请求体大小上限（AF3-53 / AF3-60）。
 *
 * <p>Spring Boot 的 multipart 上限只约束文件上传；普通 {@code application/json} 请求体
 * 原先没有上限，一个超大 JSON 就能占满堆/连接线程。这里在进入控制器前按字节读取并计数：
 * 超过配置上限（默认 1 MiB，{@code agentflow.http.max-json-body-bytes}）立即返回
 * 413 {@code COM-PAYLOAD-001}（统一 ProblemDetail），合法请求用缓存字节重新包装后交给下游。
 *
 * <p>只拦截 JSON 类型（{@code application/json}、{@code *+json}）：multipart 文件上传由
 * servlet 容器/业务上限单独约束，不在这里读入内存。
 */
public class JsonBodyLimitFilter extends OncePerRequestFilter {

    private final int maxBytes;

    public JsonBodyLimitFilter(int maxBytes) {
        this.maxBytes = Math.max(1, maxBytes);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String contentType = request.getContentType();
        if (!isJson(contentType)) {
            chain.doFilter(request, response);
            return;
        }
        long declared = request.getContentLengthLong();
        if (declared > maxBytes) {
            reject(response);
            return;
        }
        byte[] body;
        try {
            body = request.getInputStream().readNBytes(maxBytes + 1);
        } catch (IOException e) {
            chain.doFilter(request, response);
            return;
        }
        if (body.length > maxBytes) {
            reject(response);
            return;
        }
        chain.doFilter(new CachedBodyRequest(request, body), response);
    }

    private static boolean isJson(String contentType) {
        if (contentType == null) {
            return false;
        }
        String lower = contentType.toLowerCase(java.util.Locale.ROOT);
        int semicolon = lower.indexOf(';');
        String mime = (semicolon >= 0 ? lower.substring(0, semicolon) : lower).trim();
        return "application/json".equals(mime) || mime.endsWith("+json");
    }

    private static void reject(HttpServletResponse response) throws IOException {
        FilterExceptionWriter.write(response, ErrorCode.COM_PAYLOAD_001,
                "request body exceeds the configured size limit");
    }

    private static final class CachedBodyRequest extends HttpServletRequestWrapper {
        private final byte[] body;

        private CachedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream input = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public int read() {
                    return input.read();
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    return input.read(b, off, len);
                }

                @Override
                public boolean isFinished() {
                    return input.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener readListener) {
                    // 同步读，无需异步监听
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            String encoding = getCharacterEncoding();
            Charset charset = encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
            return new BufferedReader(new InputStreamReader(getInputStream(), charset));
        }
    }
}