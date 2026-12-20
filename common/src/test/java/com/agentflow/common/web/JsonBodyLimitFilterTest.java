package com.agentflow.common.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.servlet.FilterChain;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** AF3-60：JSON 请求体大小上限，超限返回 413 COM-PAYLOAD-001。 */
class JsonBodyLimitFilterTest {

    @Test
    void oversizedJsonBodyIsRejectedWith413() throws Exception {
        JsonBodyLimitFilter filter = new JsonBodyLimitFilter(16);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/workflows");
        request.setContentType("application/json");
        request.setContent("{\"a\":\"012345678901234567890\"}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        int[] calls = {0};
        FilterChain chain = (req, res) -> calls[0]++;

        filter.doFilter(request, response, chain);

        assertEquals(0, calls[0]);
        assertEquals(413, response.getStatus());
        assertTrue(response.getContentAsString().contains("COM-PAYLOAD-001"));
    }

    @Test
    void jsonBodyWithinLimitPassesThroughWithReadableBody() throws Exception {
        JsonBodyLimitFilter filter = new JsonBodyLimitFilter(128);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/workflows");
        request.setContentType("application/json; charset=UTF-8");
        request.setContent("{\"a\":1}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        String[] read = {null};
        FilterChain chain = (req, res) -> read[0] = new String(
                req.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        filter.doFilter(request, response, chain);

        assertEquals("{\"a\":1}", read[0]);
    }

    @Test
    void multipartUploadIsNotConsumedByJsonFilter() throws Exception {
        JsonBodyLimitFilter filter = new JsonBodyLimitFilter(4);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/upload");
        request.setContentType("multipart/form-data; boundary=x");
        request.setContent("much longer than four bytes".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        int[] calls = {0};
        FilterChain chain = (req, res) -> calls[0]++;

        filter.doFilter(request, response, chain);

        assertEquals(1, calls[0]);
    }
}