package com.agentflow.common.trace;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

/** traceId 解析与传播：W3C traceparent 优先、非法值不得被当成 trace。 */
class TraceIdContextTest {

    private static final String TRACE = "0123456789abcdef0123456789abcdef";

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void traceparentWinsOverXTraceId() {
        String traceparent = "00-" + TRACE + "-0102030405060708-01";
        assertThat(TraceIdContext.resolve(traceparent, "f".repeat(32))).isEqualTo(TRACE);
    }

    @Test
    void invalidTraceparentFallsBackToXTraceId() {
        assertThat(TraceIdContext.resolve("00-short-01", "a".repeat(32))).isEqualTo("a".repeat(32));
        // 全零 trace-id 是明确的非法值，不能当作「无父上下文」以外的东西使用
        assertThat(TraceIdContext.resolve("00-" + "0".repeat(32) + "-" + "1".repeat(16) + "-01", null))
                .matches("[0-9a-f]{32}")
                .isNotEqualTo("0".repeat(32));
    }

    @Test
    void generatesTraceWhenHeadersAreMissingOrMalformed() {
        String generated = TraceIdContext.resolve(null, "not-a-trace");
        assertThat(generated).matches("[0-9a-f]{32}");
        assertThat(generated).isNotEqualTo("0".repeat(32));
    }

    @Test
    void newTraceparentCarriesSameTraceIdWithFreshSpanId() {
        String first = TraceIdContext.newTraceparent(TRACE);
        String second = TraceIdContext.newTraceparent(TRACE);
        assertThat(first).matches("00-" + TRACE + "-[0-9a-f]{16}-01");
        assertThat(second).matches("00-" + TRACE + "-[0-9a-f]{16}-01");
        // 同一 trace、不同 span：出站跳之间不能复用 spanId，否则无法区分调用
        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void currentOrCreatePrefersMdcValue() {
        MDC.put(TraceIdContext.MDC_KEY, TRACE);
        assertThat(TraceIdContext.currentOrCreate()).isEqualTo(TRACE);
        MDC.clear();
        assertThat(TraceIdContext.currentOrCreate()).matches("[0-9a-f]{32}");
    }
}
