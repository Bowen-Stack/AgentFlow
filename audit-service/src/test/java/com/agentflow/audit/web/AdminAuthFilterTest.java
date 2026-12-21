package com.agentflow.audit.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.agentflow.audit.repo.AccountStateMapper;
import com.agentflow.common.security.JwtService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class AdminAuthFilterTest {

    private final JwtService jwt = new JwtService("audit-test-secret-0123456789abcdef", 900_000);
    private final AccountStateMapper accountStates = mock(AccountStateMapper.class);
    private final AdminAuthFilter filter = new AdminAuthFilter(jwt, accountStates);

    @Test
    void nonAdminIs403() throws Exception {
        String token = jwt.issue("user-1", List.of("USER"));
        when(accountStates.find("user-1"))
                .thenReturn(new AccountStateMapper.AuthState("ACTIVE", 0));
        var request = new MockHttpServletRequest("GET", "/api/v1/admin/audit");
        request.addHeader("Authorization", "Bearer " + token);
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response,
                (req, res) -> ((MockHttpServletResponse) res).setStatus(200));
        assertEquals(403, response.getStatus());
    }

    @Test
    void adminPasses() throws Exception {
        String token = jwt.issue("admin-1", List.of("USER", "ADMIN"));
        when(accountStates.find("admin-1"))
                .thenReturn(new AccountStateMapper.AuthState("ACTIVE", 0));
        var request = new MockHttpServletRequest("GET", "/api/v1/admin/audit");
        request.addHeader("Authorization", "Bearer " + token);
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response,
                (req, res) -> ((MockHttpServletResponse) res).setStatus(200));
        assertEquals(200, response.getStatus());
    }

    @Test
    void staleEpochIs401() throws Exception {
        // 账号被注销/封禁（token_epoch 自增）后旧令牌立即 401
        String token = jwt.issue("user-1", List.of("USER"), 0);
        when(accountStates.find("user-1"))
                .thenReturn(new AccountStateMapper.AuthState("ACTIVE", 1));
        var request = new MockHttpServletRequest("GET", "/api/v1/admin/audit");
        request.addHeader("Authorization", "Bearer " + token);
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response,
                (req, res) -> ((MockHttpServletResponse) res).setStatus(200));
        assertEquals(401, response.getStatus());
    }

    @Test
    void noTokenIs401() throws Exception {
        var request = new MockHttpServletRequest("GET", "/api/v1/admin/audit");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response,
                (req, res) -> ((MockHttpServletResponse) res).setStatus(200));
        assertEquals(401, response.getStatus());
        assertTrue(response.getContentAsString().contains("AGT-AUTH-001"));
    }
}
