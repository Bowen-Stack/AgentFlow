package com.agentflow.gateway.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class EngineInternalTokenFilterTest {

    private final EngineInternalTokenFilter filter = new EngineInternalTokenFilter("internal-tok");

    @Test
    void engineRouteRequiresInternalTokenAndHidesItself() throws Exception {
        var request = new MockHttpServletRequest("GET", "/engine/internal/events");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> ((MockHttpServletResponse) res).setStatus(200));
        assertEquals(404, response.getStatus());
        assertTrue(response.getContentAsString().contains("WF-NOT_FOUND-001"));
    }

    @Test
    void engineRouteOutsideAllowlistIsRejectedEvenWithTheCorrectToken() throws Exception {
        for (String path : java.util.List.of(
                "/engine/internal/metrics", "/engine/internal/health/ready",
                "/engine/internal/mq/status")) {
            var request = new MockHttpServletRequest("GET", path);
            request.addHeader("X-Internal-Token", "internal-tok");
            var response = new MockHttpServletResponse();
            filter.doFilter(request, response,
                    (req, res) -> ((MockHttpServletResponse) res).setStatus(200));
            assertEquals(404, response.getStatus(), path + " must not be proxied to the engine");
        }
    }

    @Test
    void allowlistedEngineRouteNeedsTheInternalTokenAndPassesWithIt() throws Exception {
        var request = new MockHttpServletRequest("GET", "/engine/internal/events");
        request.addHeader("X-Internal-Token", "wrong-token");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> ((MockHttpServletResponse) res).setStatus(200));
        assertEquals(404, response.getStatus());

        var ok = new MockHttpServletRequest("GET", "/engine/internal/events");
        ok.addHeader("X-Internal-Token", "internal-tok");
        var okResp = new MockHttpServletResponse();
        AtomicBoolean proceeded = new AtomicBoolean(false);
        filter.doFilter(ok, okResp, (req, res) -> {
            proceeded.set(true);
            ((MockHttpServletResponse) res).setStatus(200);
        });
        assertEquals(200, okResp.getStatus());
        assertTrue(proceeded.get());
    }

    @Test
    void optionsPreflightIsNotBlockedByInternalTokenCheck() throws Exception {
        var request = new MockHttpServletRequest("OPTIONS", "/engine/internal/events");
        var response = new MockHttpServletResponse();
        AtomicBoolean proceeded = new AtomicBoolean(false);
        filter.doFilter(request, response, (req, res) -> proceeded.set(true));
        assertTrue(proceeded.get());
    }
}
