package com.agentflow.workflow.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.security.AccessTokenBlacklist;
import com.agentflow.common.security.JwtService;
import com.agentflow.workflow.tenant.TenantMapper;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** 登录页配置 / 邀请码注册 / bootstrap 不带口令的控制器契约。 */
class AuthControllerTest {

    private static final String SECRET = "auth-controller-test-0123456789abcdef0123";
    private final AuthService authService = mock(AuthService.class);
    private final RefreshTokenService refreshTokens = mock(RefreshTokenService.class);
    private final RegistrationService registration = mock(RegistrationService.class);
    private final UserMapper users = mock(UserMapper.class);
    private final TenantMapper tenants = mock(TenantMapper.class);
    private final JwtService jwt = new JwtService(SECRET, 900_000);
    private final AccessTokenBlacklist blacklist = mock(AccessTokenBlacklist.class);

    private AuthController controller(boolean inviteEnabled, boolean demoEnabled) {
        return new AuthController(authService, refreshTokens, users, tenants, jwt, blacklist,
                registration, false, 14, demoEnabled, inviteEnabled);
    }

    @Test
    void configExposesRegistrationSwitchWithoutAnyPassword() {
        var data = controller(true, false).config().data();
        assertThat(data.inviteRegistrationEnabled()).isTrue();
        assertThat(data.demoMode()).isFalse();

        var disabled = controller(false, false).config().data();
        assertThat(disabled.inviteRegistrationEnabled()).isFalse();
    }

    @Test
    void demoAccountSchemaNeverCarriesAPassword() {
        List<String> fields = Arrays.stream(AuthController.DemoAccount.class.getRecordComponents())
                .map(c -> c.getName()).toList();
        assertThat(fields).containsExactly("email", "label", "role");
        assertThat(fields).doesNotContain("password");
    }

    @Test
    void bootstrapInDemoModeReturnsAccountsWithoutPasswords() {
        var body = controller(true, true).bootstrap().data();
        assertThat(body.demoMode()).isTrue();
        assertThat(body.demoAccounts()).isNotEmpty();
        assertThat(body.demoAccounts()).allMatch(a -> a.email().contains("@"));
    }

    @Test
    void registerDelegatesToServiceAndEstablishesRefreshCookie() {
        var user = new UserMapper.UserRow("u-new", "new@example.com", "hash", "New", "USER",
                "ACTIVE", 0);
        when(registration.register("new@example.com", "password1", "New", "AF-INVITE",
                "10.0.0.9")).thenReturn(user);
        when(authService.issueFor(user))
                .thenReturn(new AuthService.LoginResult("u-new", "access-token", 900));
        when(refreshTokens.startFamily("u-new"))
                .thenReturn(new RefreshTokenService.IssuedToken("refresh-raw", "u-new"));
        var request = new MockHttpServletRequest("POST", "/api/v1/auth/register");
        request.setRemoteAddr("10.0.0.9");

        var response = controller(true, false).register(
                new AuthController.RegisterRequest("new@example.com", "password1", "New",
                        "AF-INVITE"), request);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getFirst("Set-Cookie")).contains("af_refresh=refresh-raw");
        assertThat(response.getBody().data().accessToken()).isEqualTo("access-token");
        verify(registration).register("new@example.com", "password1", "New", "AF-INVITE",
                "10.0.0.9");
    }

    @Test
    void registerPropagatesBusinessErrors() {
        when(registration.register(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new BusinessException(ErrorCode.USR_INVITE_001, "invalid"));
        var request = new MockHttpServletRequest("POST", "/api/v1/auth/register");
        assertThatThrownBy(() -> controller(true, false).register(
                new AuthController.RegisterRequest("a@b.c", "password1", "A", "bad"), request))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.USR_INVITE_001);
    }
}