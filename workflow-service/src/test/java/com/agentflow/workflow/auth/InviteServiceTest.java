package com.agentflow.workflow.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.workflow.audit.AuditMessage;
import com.agentflow.workflow.audit.AuditPublisher;
import com.agentflow.workflow.auth.InviteMapper.InviteRow;
import com.agentflow.workflow.tenant.MybatisTenantTreePort;
import com.agentflow.workflow.tenant.TenantMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class InviteServiceTest {

    private final InviteMapper invites = mock(InviteMapper.class);
    private final TenantMapper tenants = mock(TenantMapper.class);
    private final AuditPublisher audit = mock(AuditPublisher.class);
    private InviteService service;

    @BeforeEach
    void setUp() {
        service = new InviteService(invites, tenants, new MybatisTenantTreePort(tenants), audit);
    }

    private void space(String id, String type) {
        when(tenants.findNode(id)).thenReturn(new TenantMapper.TenantNodeRow(id, null, type));
    }

    private void member(String spaceId, String userId, String role) {
        when(tenants.findMemberRole(spaceId, userId)).thenReturn(role);
    }

    private static InviteRow row(String id, String tenantId, String role, int maxUses,
                                 int usedCount, boolean revoked, Instant expiresAt) {
        Timestamp created = Timestamp.from(Instant.now().minusSeconds(60));
        Timestamp exp = Timestamp.from(expiresAt);
        Timestamp revokedAt = revoked ? Timestamp.from(Instant.now()) : null;
        return new InviteRow(id, "a".repeat(64), "AF-ABC1-****-WXYZ", tenantId, "Space A",
                role, maxUses, usedCount, exp, "creator-1", "admin@example.com", "Admin",
                revoked, revokedAt, created);
    }

    @Test
    void spaceAdminGeneratesInviteAndAuditRecordsOnlyMetadata() {
        space("s1", "SPACE");
        member("s1", "actor-1", "ADMIN");
        when(invites.insert(any())).thenReturn(1);

        var result = service.create("actor-1", "s1", "editor", 5, 7);

        assertThat(result.code()).startsWith("AF-");
        assertThat(result.code()).hasSizeGreaterThan(20);
        assertThat(result.codeMask()).contains("****");
        assertThat(result.codeMask()).doesNotContain(result.code());
        assertThat(result.role()).isEqualTo("EDITOR");
        assertThat(result.maxUses()).isEqualTo(5);
        assertThat(Instant.parse(result.expiresAt())).isAfter(Instant.now());

        ArgumentCaptor<InviteRow> row = ArgumentCaptor.forClass(InviteRow.class);
        verify(invites).insert(row.capture());
        assertThat(row.getValue().codeHash()).isEqualTo(RefreshTokenService.sha256(result.code()));
        assertThat(row.getValue().codeHash()).doesNotContain(result.code());
        assertThat(row.getValue().codeMask()).isEqualTo(result.codeMask());
        assertThat(row.getValue().tenantId()).isEqualTo("s1");
        assertThat(row.getValue().role()).isEqualTo("EDITOR");
        assertThat(row.getValue().createdBy()).isEqualTo("actor-1");
        assertThat(row.getValue().maxUses()).isEqualTo(5);
        assertThat(row.getValue().usedCount()).isZero();

        ArgumentCaptor<AuditMessage> auditMsg = ArgumentCaptor.forClass(AuditMessage.class);
        verify(audit).publish(auditMsg.capture());
        assertThat(auditMsg.getValue().eventType()).isEqualTo("INVITE_CODE_CREATED");
        assertThat(auditMsg.getValue().tenantId()).isEqualTo("s1");
        assertThat(auditMsg.getValue().actorId()).isEqualTo("actor-1");
        assertThat(auditMsg.getValue().payloadRedacted()).doesNotContainValue(result.code());
        assertThat(auditMsg.getValue().payloadRedacted()).containsEntry("inviteId", result.id());
    }

    @Test
    void viewerOrNonMemberCannotGenerateInvite() {
        space("s1", "SPACE");
        member("s1", "viewer", "VIEWER");
        assertThatThrownBy(() -> service.create("viewer", "s1", "EDITOR", 1, 7))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.WF_FORBIDDEN_001);

        assertThatThrownBy(() -> service.create("stranger", "s1", "EDITOR", 1, 7))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.WF_FORBIDDEN_001);
        verify(invites, never()).insert(any());
    }

    @Test
    void spaceAdminCannotGrantOwnerButPlatformAdminCan() {
        space("s1", "SPACE");
        member("s1", "space-admin", "ADMIN");
        assertThatThrownBy(() -> service.create("space-admin", "s1", "OWNER", 1, 7))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.WF_FORBIDDEN_001);

        member("s1", "owner-1", "OWNER");
        when(invites.insert(any())).thenReturn(1);
        assertThat(service.create("owner-1", "s1", "OWNER", 1, 7).role()).isEqualTo("OWNER");

        when(tenants.findPlatformRole("platform")).thenReturn("ADMIN");
        assertThat(service.create("platform", "s1", "OWNER", 1, 7).role()).isEqualTo("OWNER");
    }

    @Test
    void validatesTargetSpaceRoleAndLimits() {
        space("team", "TEAM");
        member("team", "actor", "ADMIN");
        assertThatThrownBy(() -> service.create("actor", "team", "EDITOR", 1, 7))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.COM_VALIDATION_001);

        space("s1", "SPACE");
        member("s1", "actor", "ADMIN");
        assertThatThrownBy(() -> service.create("actor", "s1", "SUPERUSER", 1, 7))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.COM_VALIDATION_001);
        assertThatThrownBy(() -> service.create("actor", "s1", "EDITOR", 0, 7))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.COM_VALIDATION_001);
        assertThatThrownBy(() -> service.create("actor", "s1", "EDITOR", 1001, 7))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.COM_VALIDATION_001);
        assertThatThrownBy(() -> service.create("actor", "s1", "EDITOR", 1, 0))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.COM_VALIDATION_001);
        assertThatThrownBy(() -> service.create("actor", "s1", "EDITOR", 1, 366))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.COM_VALIDATION_001);
        assertThatThrownBy(() -> service.create("actor", "missing", "EDITOR", 1, 7))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.WF_NOT_FOUND_001);
        verify(invites, never()).insert(any());
    }

    @Test
    void listMasksCodesAndComputesStatus() {
        space("s1", "SPACE");
        member("s1", "actor", "ADMIN");
        Instant now = Instant.now();
        when(invites.list("s1")).thenReturn(List.of(
                row("i1", "s1", "EDITOR", 2, 0, false, now.plusSeconds(3600)),
                row("i2", "s1", "VIEWER", 2, 0, false, now.minusSeconds(60)),
                row("i3", "s1", "EDITOR", 1, 1, false, now.plusSeconds(3600)),
                row("i4", "s1", "ADMIN", 5, 0, true, now.plusSeconds(3600))));

        var views = service.list("actor", "s1");

        assertThat(views).extracting(InviteService.InviteView::status)
                .containsExactly("ACTIVE", "EXPIRED", "EXHAUSTED", "REVOKED");
        assertThat(views).allMatch(v -> v.codeMask().contains("****"));
        assertThat(views.get(0).createdBy()).isEqualTo("creator-1");
        assertThat(views.get(0).creatorEmail()).isEqualTo("admin@example.com");
        assertThat(views.get(0).spaceName()).isEqualTo("Space A");
    }

    @Test
    void listWithoutSpaceRequiresPlatformAdmin() {
        when(tenants.findPlatformRole("platform")).thenReturn("ADMIN");
        when(invites.list(null)).thenReturn(List.of());
        assertThat(service.list("platform", null)).isEmpty();
        assertThatThrownBy(() -> service.list("someone", null))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.WF_FORBIDDEN_001);
    }

    @Test
    void revokeWritesAuditOnceAndReturnsRevokedView() {
        space("s1", "SPACE");
        member("s1", "actor", "ADMIN");
        Instant now = Instant.now();
        InviteRow active = row("i1", "s1", "EDITOR", 2, 0, false, now.plusSeconds(3600));
        InviteRow revoked = row("i1", "s1", "EDITOR", 2, 0, true, now.plusSeconds(3600));
        when(invites.findById("i1")).thenReturn(active, revoked);
        when(invites.revoke("i1")).thenReturn(1);

        var view = service.revoke("actor", "i1");

        assertThat(view.revoked()).isTrue();
        assertThat(view.status()).isEqualTo("REVOKED");
        ArgumentCaptor<AuditMessage> msg = ArgumentCaptor.forClass(AuditMessage.class);
        verify(audit).publish(msg.capture());
        assertThat(msg.getValue().eventType()).isEqualTo("INVITE_CODE_REVOKED");
        assertThat(msg.getValue().payloadRedacted()).containsEntry("inviteId", "i1");
    }

    @Test
    void revokeRequiresManagerAndIsIdempotent() {
        space("s1", "SPACE");
        member("s1", "viewer", "VIEWER");
        Instant now = Instant.now();
        when(invites.findById("i1"))
                .thenReturn(row("i1", "s1", "EDITOR", 2, 0, false, now.plusSeconds(3600)));
        assertThatThrownBy(() -> service.revoke("viewer", "i1"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.WF_FORBIDDEN_001);
        verify(invites, never()).revoke(anyString());

        member("s1", "actor", "ADMIN");
        when(invites.findById("i2"))
                .thenReturn(row("i2", "s1", "EDITOR", 2, 0, true, now.plusSeconds(3600)));
        assertThat(service.revoke("actor", "i2").status()).isEqualTo("REVOKED");
        verify(invites, never()).revoke("i2");
        verify(audit, never()).publish(any());

        assertThatThrownBy(() -> service.revoke("actor", "missing"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.WF_NOT_FOUND_001);
    }

    @Test
    void maskCodeNeverRevealsTheWholeSecret() {
        String masked = InviteService.maskCode("AF-ABCDEFGHIJKLMNOPQRSTUVWXYZ123456");
        assertThat(masked).startsWith("AF-ABC").endsWith("3456").contains("****");
        assertThat(masked).doesNotContain("ABCDEFGHIJKLMNOPQRSTUVWXYZ");
    }
}