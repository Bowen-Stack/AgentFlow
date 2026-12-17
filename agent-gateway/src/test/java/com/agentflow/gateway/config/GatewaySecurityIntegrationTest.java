package com.agentflow.gateway.config;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.agentflow.common.security.AuthenticatedUser;
import com.agentflow.common.security.JwtService;
import com.agentflow.gateway.security.CurrentUserAttributeFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 边缘安全链集成测试：用最小应用上下文加载真实 Spring Security 配置，
 * 验证公开路径、Bearer 认证、ADMIN 角色与错误体契约。
 */
@SpringBootTest(
        classes = GatewaySecurityIntegrationTest.SecurityTestApplication.class,
        properties = {
                "agentflow.jwt.secret=gateway-test-secret-0123456789abcdef",
                "agentflow.internal-token=internal-tok"
        })
@AutoConfigureMockMvc
class GatewaySecurityIntegrationTest {

    private static final String SECRET = "gateway-test-secret-0123456789abcdef";

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import({GatewaySecurityConfiguration.class, TestController.class})
    static class SecurityTestApplication {
    }

    @RestController
    static class TestController {

        @GetMapping("/api/v1/test/ping")
        String ping(HttpServletRequest request) {
            AuthenticatedUser user = (AuthenticatedUser) request
                    .getAttribute(CurrentUserAttributeFilter.ATTR_USER);
            return user == null ? "anonymous" : user.userId();
        }

        @GetMapping("/api/v1/admin/test/ping")
        String adminPing() {
            return "admin-ok";
        }

        @PostMapping("/internal/test/echo")
        String internalEcho() {
            return "internal-ok";
        }
    }

    @Autowired
    private MockMvc mockMvc;

    private final JwtService jwt = new JwtService(SECRET, 900_000);

    @Test
    void missingBearerIs401WithAgtAuthCode() throws Exception {
        mockMvc.perform(get("/api/v1/test/ping"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AGT-AUTH-001"));
    }

    @Test
    void invalidTokenIs401WithUserTokenCode() throws Exception {
        mockMvc.perform(get("/api/v1/test/ping").header("Authorization", "Bearer not-a-jwt"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("USR-TOKEN-001"));
    }

    @Test
    void tokenSignedWithAnotherSecretIsRejected() throws Exception {
        String forged = new JwtService("another-secret-that-is-long-enough-012345", 900_000)
                .issue("user-1", List.of("USER"));
        mockMvc.perform(get("/api/v1/test/ping").header("Authorization", "Bearer " + forged))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("USR-TOKEN-001"));
    }

    @Test
    void validTokenPassesAndExposesAuthenticatedUserAttribute() throws Exception {
        String token = jwt.issue("user-1", List.of("USER"));
        mockMvc.perform(get("/api/v1/test/ping").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(content().string("user-1"));
    }

    @Test
    void adminPathRequiresAdminRole() throws Exception {
        String userToken = jwt.issue("user-1", List.of("USER"));
        mockMvc.perform(get("/api/v1/admin/test/ping")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("WF-FORBIDDEN-001"));

        String adminToken = jwt.issue("admin-1", List.of("ADMIN", "USER"));
        mockMvc.perform(get("/api/v1/admin/test/ping")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(content().string("admin-ok"));
    }

    @Test
    void expiredTokenIsRejected() throws Exception {
        JwtService expiredIssuer = new JwtService(SECRET, -1_000);
        String expired = expiredIssuer.issue("user-1", List.of("USER"));
        mockMvc.perform(get("/api/v1/test/ping").header("Authorization", "Bearer " + expired))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("USR-TOKEN-001"));
    }

    @Test
    void nonApiPathIsNotBlocked() throws Exception {
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isNotFound());
    }

    @Test
    void internalPostWithoutCsrfTokenIsAccepted() throws Exception {
        mockMvc.perform(post("/internal/test/echo"))
                .andExpect(status().isOk())
                .andExpect(content().string("internal-ok"));
    }
}
