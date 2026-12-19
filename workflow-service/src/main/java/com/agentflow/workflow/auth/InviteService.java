package com.agentflow.workflow.auth;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.tenant.TenantHierarchyResolver;
import com.agentflow.workflow.audit.AuditMessage;
import com.agentflow.workflow.audit.AuditPublisher;
import com.agentflow.workflow.auth.InviteMapper.InviteRow;
import com.agentflow.workflow.tenant.MybatisTenantTreePort;
import com.agentflow.workflow.tenant.TenantMapper;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 邀请码管理：平台管理员或目标空间管理员（含继承 / 平台兜底）生成、列出与吊销邀请码。
 *
 * <p>明文邀请码只在生成响应里返回一次，库中仅存 SHA-256 摘要；列表用生成时算好的
 * {@code code_mask} 打码展示，绝不回传明文或摘要。
 */
@Service
public class InviteService {

    static final int MAX_USES_LIMIT = 1000;
    static final int MAX_EXPIRES_DAYS = 365;
    private static final Set<String> ROLES = Set.of("OWNER", "ADMIN", "EDITOR", "VIEWER");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final InviteMapper invites;
    private final TenantMapper tenants;
    private final TenantHierarchyResolver resolver;
    private final AuditPublisher audit;

    public InviteService(InviteMapper invites, TenantMapper tenants,
                         MybatisTenantTreePort tenantPort, AuditPublisher audit) {
        this.invites = invites;
        this.tenants = tenants;
        this.resolver = new TenantHierarchyResolver(tenantPort);
        this.audit = audit;
    }

    public record InviteCreateResult(String id, String code, String codeMask, String spaceId,
                               String role, int maxUses, String expiresAt, String createdAt) {
    }

    public record InviteView(String id, String codeMask, String spaceId, String spaceName,
                             String role, int maxUses, int usedCount, String expiresAt,
                             String createdBy, String creatorEmail, String creatorName,
                             boolean revoked, String revokedAt, String createdAt,
                             String status) {
    }

    @Transactional
    public InviteCreateResult create(String actorId, String spaceId, String role,
                               int maxUses, int expiresInDays) {
        var resolved = requireManager(actorId, spaceId);
        String normalizedRole = role == null ? "" : role.trim().toUpperCase(Locale.ROOT);
        if (!ROLES.contains(normalizedRole)) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001,
                    "role must be OWNER, ADMIN, EDITOR or VIEWER");
        }
        if ("OWNER".equals(normalizedRole)
                && !"PLATFORM".equals(resolved.source().name())
                && !"OWNER".equals(resolved.role())) {
            throw new BusinessException(ErrorCode.WF_FORBIDDEN_001,
                    "only a platform admin or space owner can grant OWNER");
        }
        if (maxUses < 1 || maxUses > MAX_USES_LIMIT) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001,
                    "maxUses must be between 1 and " + MAX_USES_LIMIT);
        }
        if (expiresInDays < 1 || expiresInDays > MAX_EXPIRES_DAYS) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001,
                    "expiresInDays must be between 1 and " + MAX_EXPIRES_DAYS);
        }
        Instant now = Instant.now();
        Timestamp createdAt = Timestamp.from(now);
        Timestamp expiresAt = Timestamp.from(now.plus(expiresInDays, ChronoUnit.DAYS));
        String id = UUID.randomUUID().toString();
        String rawCode = generateCode();
        String codeHash = RefreshTokenService.sha256(rawCode);
        String codeMask = maskCode(rawCode);
        invites.insert(new InviteRow(id, codeHash, codeMask, spaceId, null, normalizedRole,
                maxUses, 0, expiresAt, actorId, null, null, false, null, createdAt));
        audit.publish(AuditMessage.of(spaceId, null, actorId, "INVITE_CODE_CREATED",
                Map.of("inviteId", id, "role", normalizedRole, "maxUses", maxUses,
                        "expiresAt", expiresAt.toInstant().toString())));
        return new InviteCreateResult(id, rawCode, codeMask, spaceId, normalizedRole, maxUses,
                expiresAt.toInstant().toString(), createdAt.toInstant().toString());
    }

    public List<InviteView> list(String actorId, String spaceId) {
        Instant now = Instant.now();
        if (spaceId == null || spaceId.isBlank()) {
            if (!"ADMIN".equals(tenants.findPlatformRole(actorId))) {
                throw new BusinessException(ErrorCode.WF_FORBIDDEN_001,
                        "platform admin or space admin required");
            }
            return invites.list(null).stream().map(row -> toView(row, now)).toList();
        }
        requireManager(actorId, spaceId);
        return invites.list(spaceId).stream().map(row -> toView(row, now)).toList();
    }

    @Transactional
    public InviteView revoke(String actorId, String inviteId) {
        InviteRow row = invites.findById(inviteId);
        if (row == null) {
            throw new BusinessException(ErrorCode.WF_NOT_FOUND_001, "invite not found");
        }
        requireManager(actorId, row.tenantId());
        if (!row.revoked()) {
            int changed = invites.revoke(inviteId);
            if (changed == 1) {
                audit.publish(AuditMessage.of(row.tenantId(), null, actorId,
                        "INVITE_CODE_REVOKED", Map.of("inviteId", inviteId)));
            }
            row = invites.findById(inviteId);
        }
        return toView(row, Instant.now());
    }

    private TenantHierarchyResolver.Resolved requireManager(String actorId, String spaceId) {
        if (spaceId == null || spaceId.isBlank()) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001, "spaceId is required");
        }
        var node = tenants.findNode(spaceId);
        if (node == null) {
            throw new BusinessException(ErrorCode.WF_NOT_FOUND_001, "space not found");
        }
        if (!"SPACE".equals(node.type())) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001,
                    "invite target must be a space");
        }
        var resolved = resolver.resolve(spaceId, actorId);
        if (resolved.isEmpty() || !resolved.get().atLeast("ADMIN")) {
            throw new BusinessException(ErrorCode.WF_FORBIDDEN_001,
                    "platform admin or space admin required");
        }
        return resolved.get();
    }

    private InviteView toView(InviteRow row, Instant now) {
        return new InviteView(row.id(), row.codeMask(), row.tenantId(), row.spaceName(),
                row.role(), row.maxUses(), row.usedCount(), iso(row.expiresAt()),
                row.createdBy(), row.creatorEmail(), row.creatorName(), row.revoked(),
                iso(row.revokedAt()), iso(row.createdAt()), status(row, now));
    }

    static String status(InviteRow row, Instant now) {
        if (row.revoked()) {
            return "REVOKED";
        }
        if (row.expiresAt() != null && !row.expiresAt().toInstant().isAfter(now)) {
            return "EXPIRED";
        }
        if (row.usedCount() >= row.maxUses()) {
            return "EXHAUSTED";
        }
        return "ACTIVE";
    }

    static boolean usable(InviteRow row, Instant now) {
        return "ACTIVE".equals(status(row, now));
    }

    private static String generateCode() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return "AF-" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String maskCode(String rawCode) {
        if (rawCode.length() <= 12) {
            return "AF-****";
        }
        return rawCode.substring(0, 6) + "-****-" + rawCode.substring(rawCode.length() - 4);
    }

    private static String iso(Timestamp value) {
        return value == null ? null : value.toInstant().toString();
    }
}