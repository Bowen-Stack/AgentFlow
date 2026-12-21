package com.agentflow.workflow.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.workflow.audit.AuditMessage;
import com.agentflow.workflow.audit.AuditPublisher;
import com.agentflow.workflow.auth.InviteMapper.InviteRow;
import com.agentflow.workflow.tenant.TenantMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

class RegistrationServiceTest {

    private static final String INVITE = "AF-TEST-INVITE-CODE";
    private static final String INVITE_HASH = RefreshTokenService.sha256(INVITE);

    private final UserMapper users = mock(UserMapper.class);
    private final TenantMapper tenants = mock(TenantMapper.class);
    private final InviteMapper invites = mock(InviteMapper.class);
    private final AuthService auth = mock(AuthService.class);
    private final AuditPublisher audit = mock(AuditPublisher.class);
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
    private RegistrationService service;

    @BeforeEach
    void setUp() {
        service = new RegistrationService(users, tenants, invites, encoder, auth, audit, true);
    }

    private static InviteRow invite(int maxUses, int usedCount, boolean revoked,
                                    Instant expiresAt) {
        return new InviteRow("inv-1", INVITE_HASH, "AF-TEST-****-CODE", "space-a", "Space A",
                "EDITOR", maxUses, usedCount, Timestamp.from(expiresAt), "admin-1",
                "admin@example.com", "Admin", revoked, null,
                Timestamp.from(Instant.now().minusSeconds(60)));
    }

    private static InviteRow usableInvite() {
        return invite(2, 0, false, Instant.now().plusSeconds(3600));
    }

    @Test
    void validInviteCreatesUserConsumesSlotAddsMembershipAndAudits() {
        when(invites.findByHash(INVITE_HASH)).thenReturn(usableInvite());
        when(users.findByEmail("new@example.com")).thenReturn(null);
        when(invites.consume(INVITE_HASH)).thenReturn(1);

        var user = service.register(" New@Example.com ", "password1", " New User ", " AF-TEST-INVITE-CODE ",
                "10.0.0.7");

        assertThat(user.email()).isEqualTo("new@example.com");
        assertThat(user.displayName()).isEqualTo("New User");
        assertThat(user.platformRole()).isEqualTo("USER");
        assertThat(user.status()).isEqualTo("ACTIVE");
        assertThat(encoder.matches("password1", user.passwordHash())).isTrue();
        assertThat(user.passwordHash()).isNotEqualTo("password1");
        verify(auth).acquireRegistrationPermit("10.0.0.7");
        verify(invites).consume(INVITE_HASH);
        verify(users).insert(user);
        verify(tenants).insertMember("space-a", user.id(), "EDITOR");
        ArgumentCaptor<AuditMessage> msg = ArgumentCaptor.forClass(AuditMessage.class);
        verify(audit).publish(msg.capture());
        assertThat(msg.getValue().eventType()).isEqualTo("INVITE_CODE_REDEEMED");
        assertThat(msg.getValue().tenantId()).isEqualTo("space-a");
        assertThat(msg.getValue().actorId()).isEqualTo(user.id());
        assertThat(msg.getValue().payloadRedacted()).containsEntry("inviteId", "inv-1")
                .containsEntry("role", "EDITOR");
    }

    @Test
    void invalidExpiredRevokedAndExhaustedInvitesAreRejectedUniformly() {
        List<InviteRow> rejected = new ArrayList<>();
        rejected.add(invite(2, 0, false, Instant.now().minusSeconds(5)));
        rejected.add(invite(2, 0, true, Instant.now().plusSeconds(3600)));
        rejected.add(invite(1, 1, false, Instant.now().plusSeconds(3600)));

        assertRejectedWith(null);
        for (InviteRow row : rejected) {
            assertRejectedWith(row);
        }
        verify(invites, never()).consume(anyString());
        verify(users, never()).insert(any());
        verify(tenants, never()).insertMember(anyString(), anyString(), anyString());
        verify(audit, never()).publish(any());
    }

    private void assertRejectedWith(InviteRow row) {
        org.mockito.Mockito.reset(invites, users, tenants, audit);
        when(invites.findByHash(INVITE_HASH)).thenReturn(row);
        assertThatThrownBy(() -> service.register("new@example.com", "password1", "New", INVITE,
                "10.0.0.7"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.USR_INVITE_001);
    }

    @Test
    void losingRaceForLastSlotIsRejectedAsInvalidInvite() {
        when(invites.findByHash(INVITE_HASH))
                .thenReturn(invite(1, 0, false, Instant.now().plusSeconds(3600)));
        when(users.findByEmail("new@example.com")).thenReturn(null);
        when(invites.consume(INVITE_HASH)).thenReturn(0);

        assertThatThrownBy(() -> service.register("new@example.com", "password1", "New", INVITE,
                "10.0.0.7"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.USR_INVITE_001);
        verify(users, never()).insert(any());
        verify(tenants, never()).insertMember(anyString(), anyString(), anyString());
    }

    @Test
    void duplicateEmailFailsGenericallyWithoutRevealingAccountExistence() {
        when(invites.findByHash(INVITE_HASH)).thenReturn(usableInvite());
        when(users.findByEmail("existing@example.com")).thenReturn(
                new UserMapper.UserRow("u-old", "existing@example.com", "hash", "Old", "USER",
                        "ACTIVE", 0));

        BusinessException error = org.junit.jupiter.api.Assertions.assertThrows(
                BusinessException.class, () -> service.register("existing@example.com",
                        "password1", "Someone", INVITE, "10.0.0.7"));

        assertThat(error.errorCode()).isEqualTo(ErrorCode.USR_REGISTER_001);
        assertThat(error.getMessage()).doesNotContainIgnoringCase("exist")
                .doesNotContain("existing@example.com");
        verify(invites, never()).consume(anyString());
        verify(users, never()).insert(any());
    }

    @Test
    void concurrentDuplicateEmailInsertRaceIsAlsoGeneric() {
        when(invites.findByHash(INVITE_HASH)).thenReturn(usableInvite());
        when(users.findByEmail("new@example.com")).thenReturn(null);
        when(invites.consume(INVITE_HASH)).thenReturn(1);
        when(users.insert(any())).thenThrow(new DuplicateKeyException("uq_user_email"));

        assertThatThrownBy(() -> service.register("new@example.com", "password1", "New", INVITE,
                "10.0.0.7"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.USR_REGISTER_001);
        verify(tenants, never()).insertMember(anyString(), anyString(), anyString());
        verify(audit, never()).publish(any());
    }

    @Test
    void weakPasswordsFollowPasswordPolicy() {
        for (String weak : List.of("short1", "allletters", "12345678",
                "a1".repeat(40))) {
            assertThatThrownBy(() -> RegistrationService.validatePassword(weak))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).errorCode())
                    .isEqualTo(ErrorCode.COM_VALIDATION_001);
        }
        RegistrationService.validatePassword("password1");
        verify(invites, never()).findByHash(anyString());
    }

    @Test
    void disabledRegistrationRejectsBeforeConsumingRateLimitOrInvite() {
        var disabled = new RegistrationService(users, tenants, invites, encoder, auth, audit,
                false);
        assertThatThrownBy(() -> disabled.register("new@example.com", "password1", "New",
                INVITE, "10.0.0.7"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.USR_REGISTER_002);
        verify(auth, never()).acquireRegistrationPermit(anyString());
        verify(invites, never()).findByHash(anyString());
    }

    @Test
    void rateLimitRejectionStopsRegistrationBeforeInviteLookup() {
        org.mockito.Mockito.doThrow(new BusinessException(ErrorCode.USR_RATE_LIMIT_001,
                        "too many attempts"))
                .when(auth).acquireRegistrationPermit("10.0.0.7");

        assertThatThrownBy(() -> service.register("new@example.com", "password1", "New",
                INVITE, "10.0.0.7"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.USR_RATE_LIMIT_001);
        verify(invites, never()).findByHash(anyString());
    }

    @Test
    void onlyOneOfTwoConcurrentRegistrationsGetsTheLastSlot() throws Exception {
        when(invites.findByHash(anyString()))
                .thenReturn(invite(1, 0, false, Instant.now().plusSeconds(3600)));
        AtomicInteger remaining = new AtomicInteger(1);
        when(invites.consume(anyString()))
                .thenAnswer(inv -> remaining.compareAndSet(1, 0) ? 1 : 0);
        when(users.findByEmail(anyString())).thenReturn(null);
        when(users.insert(any())).thenReturn(1);
        when(tenants.insertMember(anyString(), anyString(), anyString())).thenReturn(1);

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Future<ErrorCode>> futures = new ArrayList<>();
        try {
            for (String email : List.of("a@example.com", "b@example.com")) {
                futures.add(pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    try {
                        service.register(email, "password1", "User", INVITE, "10.0.0.7");
                        return null;
                    } catch (BusinessException e) {
                        return e.errorCode();
                    }
                }));
            }
            start.countDown();
            List<ErrorCode> outcomes = new ArrayList<>();
            for (Future<ErrorCode> future : futures) {
                outcomes.add(future.get(10, TimeUnit.SECONDS));
            }
            long succeeded = outcomes.stream().filter(java.util.Objects::isNull).count();
            List<ErrorCode> rejected = outcomes.stream()
                    .filter(java.util.Objects::nonNull).toList();
            assertThat(succeeded).isEqualTo(1);
            assertThat(rejected).containsExactly(ErrorCode.USR_INVITE_001);
        } finally {
            pool.shutdownNow();
        }
        verify(users, times(1)).insert(any());
        verify(tenants, times(1)).insertMember(anyString(), anyString(), anyString());
        verify(audit, times(1)).publish(any());
    }
}