package com.agentflow.workflow.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.agentflow.common.security.AccessTokenBlacklist;
import com.agentflow.common.security.JwtService;
import com.agentflow.workflow.auth.UserMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** workflow 侧 JWT 过滤器：验签之外必须接入 jti 吊销账本（与网关 Nimbus 路径同口径）。 */
class JwtAuthFilterTest {

    private static final String SECRET = "jwt-filter-test-secret-0123456789abcdef";

    private final JwtService jwt = new JwtService(SECRET, 900_000);
    private final AccessTokenBlacklist blacklist = mock(AccessTokenBlacklist.class);
    private final UserMapper users = mock(UserMapper.class);
    private final JwtAuthFilter filter = new JwtAuthFilter(jwt, blacklist, users);

    @org.junit.jupiter.api.BeforeEach
    void activeAccount() {
        when(users.findAuthState("user-1"))
                .thenReturn(new UserMapper.AuthState("ACTIVE", 0));
    }

    private MockHttpServletResponse run(String bearer) throws Exception {
        var request = new MockHttpServletRequest("GET", "/api/v1/workflows");
        if (bearer != null) {
            request.addHeader("Authorization", "Bearer " + bearer);
        }
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> {
            ((MockHttpServletResponse) res).setStatus(200);
            // 链内断言：合法 token 必须注入用户属性
            assertThat(req.getAttribute(JwtAuthFilter.ATTR_USER_ID)).isEqualTo("user-1");
        });
        return response;
    }

    @Test
    void validTokenPassesAndInjectsUser() throws Exception {
        String token = jwt.issue("user-1", List.of("USER"));
        when(blacklist.isRevoked(jwt.verifyClaims(token).getId())).thenReturn(false);
        assertThat(run(token).getStatus()).isEqualTo(200);
    }

    @Test
    void revokedTokenIsRejectedEvenWithValidSignature() throws Exception {
        String token = jwt.issue("user-1", List.of("USER"));
        when(blacklist.isRevoked(jwt.verifyClaims(token).getId())).thenReturn(true);
        var response = run(token);
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("USR-TOKEN-001");
        assertThat(response.getContentAsString()).contains("token revoked");
    }

    @Test
    void tokenWithStaleEpochIsRejectedAfterLogoutOrBan() throws Exception {
        String token = jwt.issue("user-1", List.of("USER"), 0);
        when(blacklist.isRevoked(jwt.verifyClaims(token).getId())).thenReturn(false);
        when(users.findAuthState("user-1"))
                .thenReturn(new UserMapper.AuthState("ACTIVE", 1));
        var response = run(token);
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("USR-TOKEN-001");
    }

    @Test
    void disabledAccountIsRejectedEvenWithFreshEpoch() throws Exception {
        String token = jwt.issue("user-1", List.of("USER"), 2);
        when(blacklist.isRevoked(jwt.verifyClaims(token).getId())).thenReturn(false);
        when(users.findAuthState("user-1"))
                .thenReturn(new UserMapper.AuthState("DISABLED", 2));
        assertThat(run(token).getStatus()).isEqualTo(401);
    }

    @Test
    void missingBearerIsUnauthorized() throws Exception {
        var response = run(null);
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("AGT-AUTH-001");
    }
}