package com.agentflow.workflow.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.workflow.audit.AuditPublisher;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/** AF3-38：数据导出与账号注销（唯一管理员拒绝、资源转移）。 */
class AccountServiceTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final RefreshTokenService refreshTokens = mock(RefreshTokenService.class);
    private final AuditPublisher audit = mock(AuditPublisher.class);
    private AccountService service;

    @BeforeEach
    void setUp() {
        service = new AccountService(jdbc, refreshTokens, audit);
    }

    @Test
    void exportReturnsUserOwnedDataSections() {
        when(jdbc.queryForList(contains("FROM app_user"), eq("u-1"))).thenReturn(
                List.of(Map.of("id", "u-1", "email", "u1@example.com")));

        Map<String, Object> out = service.export("u-1");

        assertTrue(out.containsKey("account"));
        assertTrue(out.containsKey("workflows"));
        assertTrue(out.containsKey("executions"));
        assertTrue(out.containsKey("triggers"));
        assertTrue(out.containsKey("memberships"));
        assertTrue(out.containsKey("exportedAt"));
    }

    @Test
    void exportRejectsUnknownUser() {
        when(jdbc.queryForList(contains("FROM app_user"), eq("ghost"))).thenReturn(List.of());

        var error = assertThrows(BusinessException.class, () -> service.export("ghost"));
        assertEquals(ErrorCode.USR_TOKEN_001, error.errorCode());
    }

    @SuppressWarnings("unchecked")
    private void stubUser(String userId, String platformRole, String tenantRole,
                          String tenantName, List<String> otherAdmins) {
        when(jdbc.queryForList(contains("FROM app_user"), eq(userId))).thenReturn(
                List.of(Map.of("id", userId, "email", "u@example.com",
                        "platformRole", platformRole)));
        if ("ADMIN".equals(platformRole)) {
            when(jdbc.queryForObject(contains("platform_role = 'ADMIN'"), eq(Integer.class),
                    eq(userId))).thenReturn(1);
        }
        when(jdbc.queryForList(contains("FROM tenant_member m JOIN tenant t"), eq(userId)))
                .thenReturn(List.of(Map.of("tenantId", "space-1", "role", tenantRole,
                        "tenantName", tenantName)));
        when(jdbc.queryForList(contains("FROM workflow_definition WHERE created_by"),
                eq(userId))).thenReturn(List.of(Map.of("tenantId", "space-1", "cnt", 1L)));
        when(jdbc.queryForList(contains("FROM workflow_version v JOIN"), eq(userId)))
                .thenReturn(List.of());
        when(jdbc.queryForList(contains("SELECT user_id FROM tenant_member"), eq(String.class),
                eq("space-1"), eq(userId))).thenReturn(otherAdmins);
    }

    @Test
    void soleAdministratorIsRejectedWithClearReason() {
        stubUser("u-owner", "USER", "OWNER", "核心空间", List.of());

        var error = assertThrows(BusinessException.class, () -> service.delete("u-owner"));

        assertEquals(ErrorCode.COM_CONFLICT_001, error.errorCode());
        assertTrue(error.getMessage().contains("核心空间"));
        verify(jdbc, never()).update(contains("SET deleted_at"));
    }

    @Test
    void solePlatformAdministratorIsRejected() {
        when(jdbc.queryForList(contains("FROM app_user"), eq("u-admin"))).thenReturn(
                List.of(Map.of("id", "u-admin", "email", "a@example.com",
                        "platformRole", "ADMIN")));
        when(jdbc.queryForObject(contains("platform_role = 'ADMIN'"), eq(Integer.class),
                eq("u-admin"))).thenReturn(0);

        var error = assertThrows(BusinessException.class, () -> service.delete("u-admin"));

        assertEquals(ErrorCode.COM_CONFLICT_001, error.errorCode());
        assertTrue(error.getMessage().contains("only platform administrator"));
    }

    @Test
    void resourcesAreTransferredToAnotherAdminAndTokensRevoked() {
        stubUser("u-admin", "USER", "ADMIN", "研发空间", List.of("u-other-admin"));
        when(jdbc.update(contains("SET created_by = ?"), any(), any(), any())).thenReturn(1);
        when(jdbc.update(contains("UPDATE app_user SET status = 'DISABLED'"), eq("u-admin")))
                .thenReturn(1);

        Map<String, Object> result = service.delete("u-admin");

        assertEquals(true, result.get("deleted"));
        Map<String, String> transferred = (Map<String, String>) result.get("transferredTo");
        assertEquals("u-other-admin", transferred.get("space-1"));
        assertTrue(((Number) result.get("resourcesTransferred")).intValue() >= 1);
        verify(jdbc).update(contains("UPDATE workflow_definition SET created_by = ?"),
                eq("u-other-admin"), eq("u-admin"), eq("space-1"));
        verify(jdbc).update(eq("DELETE FROM tenant_member WHERE user_id = ?"), eq("u-admin"));
        verify(refreshTokens).revokeAllForUser("u-admin");
        verify(jdbc).update(contains("UPDATE app_user SET status = 'DISABLED'"), eq("u-admin"));
        verify(audit).publish(any());
    }
}