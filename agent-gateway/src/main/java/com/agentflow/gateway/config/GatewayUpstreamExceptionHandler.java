package com.agentflow.gateway.config;

import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.error.ProblemDetailFactory;
import java.io.UncheckedIOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

/**
 * 网关路由到下游服务失败时的统一错误（AF3-31）。
 *
 * <p>下游不可达/超时由 Spring Cloud Gateway MVC 抛出 {@link RestClientException} /
 * {@link ResourceAccessException} / {@link UncheckedIOException}，旧实现落到通用 500
 * 且错误体与其他接口不一致。这里统一映射为 502 ProblemDetail {@code AGT-UPSTREAM-001}
 * （执行引擎/下游服务暂不可用），前端与调用方可按统一错误码识别与重试。
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class GatewayUpstreamExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GatewayUpstreamExceptionHandler.class);

    @ExceptionHandler({RestClientException.class, ResourceAccessException.class,
            UncheckedIOException.class, java.io.IOException.class})
    public ResponseEntity<ProblemDetail> upstream(Exception ex) {
        log.warn("gateway upstream call failed: {}", ex.getClass().getSimpleName() + ": "
                + ex.getMessage());
        ProblemDetail pd = ProblemDetailFactory.create(ErrorCode.AGT_UPSTREAM_001,
                "downstream service unavailable");
        return ResponseEntity.status(ErrorCode.AGT_UPSTREAM_001.status()).body(pd);
    }
}