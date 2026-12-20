package com.agentflow.workflow.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.agentflow.common.security.AccessTokenBlacklist;
import com.agentflow.common.security.JwtService;
import com.agentflow.workflow.tenant.TenantMapper;
import io.jsonwebtoken.Claims;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * logout 必须同时吊销两条独立账本：refresh Cookie 与 access token 的 jti。
 * 只清 Cookie 时，泄露的 access token 仍能在剩余 TTL（默认 15 分钟）内调用 API。
 */
class AuthControllerLogoutTest {

    private static final String SECRET = "logout-test-secret-0123456789abcdef0123";

    private final RefreshTokenService refreshTokens = mock(RefreshTokenService.class);
    private final AccessTokenBlacklist blacklist = mock(AccessTokenBlacklist.class);
    private final JwtService jwt = new JwtService(SECRET, 900_000);
    private final AuthController controller = new AuthController(
            mock(AuthService.class), refreshTokens, mock(UserMapper.class),
            mock(TenantMapper.class), jwt, blacklist, mock(RegistrationService.class),
            false, 14, false, true);

    @Test
    void logoutRevokesAccessJtiAndRefreshCookie() {
        String token = jwt.issue("user-1", List.of("USER"));
        var request = new MockHttpServletRequest("POST", "/api/v1/auth/logout");
        request.addHeader("Authorization", "Bearer " + token);
        request.setCookies(new Cookie(AuthController.REFRESH_COOKIE, "raw-refresh"));

        var response = controller.logout(request);

        assertThat(response.getStatusCode().value()).isEqualTo(204);
        ArgumentCaptor<Claims> claims = ArgumentCaptor.forClass(Claims.class);
        verify(blacklist).revoke(claims.capture());
        assertThat(claims.getValue().getId()).isEqualTo(jwt.verifyClaims(token).getId());
        verify(refreshTokens).revoke("raw-refresh");
    }

    @Test
    void logoutWithoutBearerStillRevokesRefreshCookie() {
        var request = new MockHttpServletRequest("POST", "/api/v1/auth/logout");
        request.setCookies(new Cookie(AuthController.REFRESH_COOKIE, "raw-refresh"));

        assertThat(controller.logout(request).getStatusCode().value()).isEqualTo(204);
        verify(blacklist, never()).revoke(any(Claims.class));
        verify(refreshTokens).revoke("raw-refresh");
    }

    @Test
    void invalidBearerDoesNotBreakLogoutIdempotence() {
        var request = new MockHttpServletRequest("POST", "/api/v1/auth/logout");
        request.addHeader("Authorization", "Bearer not-a-jwt");

        assertThat(controller.logout(request).getStatusCode().value()).isEqualTo(204);
        verify(blacklist, never()).revoke(any(Claims.class));
    }
}