package com.agentflow.gateway.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;

/** AF-15：监控指标端点默认只对内网或平台 ADMIN 开放。 */
class MetricsAccessFilterTest {

    private static final String CIDRS =
            "127.0.0.1/32,::1/128,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16";

    @Test
    void privateNetworkAddressIsAllowed() throws Exception {
        var filter = new MetricsAccessFilter(false, CIDRS, "", mock(JwtDecoder.class));
        var request = new MockHttpServletRequest("GET", "/actuator/prometheus");
        request.setRemoteAddr("10.1.2.3");
        var response = new MockHttpServletResponse();
        int[] calls = {0};
        FilterChain chain = (req, res) -> calls[0]++;

        filter.doFilter(request, response, chain);

        assertEquals(1, calls[0]);
    }

    @Test
    void publicAddressWithoutTokenIsRejectedWith401() throws Exception {
        var filter = new MetricsAccessFilter(false, CIDRS, "", mock(JwtDecoder.class));
        var request = new MockHttpServletRequest("GET", "/actuator/prometheus");
        request.setRemoteAddr("203.0.113.9");
        var response = new MockHttpServletResponse();
        int[] calls = {0};
        FilterChain chain = (req, res) -> calls[0]++;

        filter.doFilter(request, response, chain);

        assertEquals(0, calls[0]);
        assertEquals(401, response.getStatus());
        assertTrue(response.getContentAsString().contains("AGT-AUTH-001"));
    }

    @Test
    void publicAddressWithAdminTokenIsAllowed() throws Exception {
        JwtDecoder decoder = mock(JwtDecoder.class);
        Jwt admin = Jwt.withTokenValue("t").header("alg", "HS256").subject("u-admin")
                .claim("roles", java.util.List.of("USER", "ADMIN")).build();
        when(decoder.decode(anyString())).thenReturn(admin);
        var filter = new MetricsAccessFilter(false, CIDRS, "", decoder);
        var request = new MockHttpServletRequest("GET", "/actuator/prometheus");
        request.setRemoteAddr("203.0.113.9");
        request.addHeader("Authorization", "Bearer token");
        var response = new MockHttpServletResponse();
        int[] calls = {0};
        FilterChain chain = (req, res) -> calls[0]++;

        filter.doFilter(request, response, chain);

        assertEquals(1, calls[0]);
    }

    @Test
    void publicAddressWithNonAdminTokenIsForbidden() throws Exception {
        JwtDecoder decoder = mock(JwtDecoder.class);
        Jwt user = Jwt.withTokenValue("t").header("alg", "HS256").subject("u-1")
                .claim("roles", java.util.List.of("USER")).build();
        when(decoder.decode(anyString())).thenReturn(user);
        var filter = new MetricsAccessFilter(false, CIDRS, "", decoder);
        var request = new MockHttpServletRequest("GET", "/actuator/prometheus");
        request.setRemoteAddr("203.0.113.9");
        request.addHeader("Authorization", "Bearer token");
        var response = new MockHttpServletResponse();
        int[] calls = {0};
        FilterChain chain = (req, res) -> calls[0]++;

        filter.doFilter(request, response, chain);

        assertEquals(0, calls[0]);
        assertEquals(403, response.getStatus());
    }

    @Test
    void exposePublicAllowsAnyAddress() throws Exception {
        var filter = new MetricsAccessFilter(true, CIDRS, "", mock(JwtDecoder.class));
        var request = new MockHttpServletRequest("GET", "/actuator/prometheus");
        request.setRemoteAddr("203.0.113.9");
        var response = new MockHttpServletResponse();
        int[] calls = {0};
        FilterChain chain = (req, res) -> calls[0]++;

        filter.doFilter(request, response, chain);

        assertEquals(1, calls[0]);
    }
}