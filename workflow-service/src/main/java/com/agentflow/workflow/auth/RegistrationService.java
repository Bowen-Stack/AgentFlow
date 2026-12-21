package com.agentflow.workflow.auth;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.error.FieldViolation;
import com.agentflow.workflow.audit.AuditMessage;
import com.agentflow.workflow.audit.AuditPublisher;
import com.agentflow.workflow.auth.InviteMapper.InviteRow;
import com.agentflow.workflow.tenant.TenantMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 邀请码注册：校验邀请码 → 原子消耗名额 → 创建用户 → 加入目标空间并授予指定角色。
 *
 * <p>整个流程在同一个事务里：任一步失败（并发抢占最后一个名额、邮箱唯一键冲突等）
 * 都会回滚消耗的名额。邀请码无效/过期/吊销/用完统一返回同一错误码与文案，
 * 不向匿名调用方区分具体原因；邮箱已存在也返回不含账号存在性的通用注册失败。
 */
@Service
public class RegistrationService {

    private static final int MIN_PASSWORD_LENGTH = 8;
    private static final int BCRYPT_MAX_BYTES = 72;
    private static final String REGISTRATION_FAILED = "registration could not be completed";
    private static final String INVITE_INVALID = "invite code is invalid or expired";

    private final UserMapper users;
    private final TenantMapper tenants;
    private final InviteMapper invites;
    private final BCryptPasswordEncoder encoder;
    private final AuthService auth;
    private final AuditPublisher audit;
    private final boolean enabled;

    public RegistrationService(UserMapper users, TenantMapper tenants, InviteMapper invites,
                               BCryptPasswordEncoder encoder, AuthService auth,
                               AuditPublisher audit,
                               @Value("${agentflow.auth.invite-registration-enabled:true}")
                               boolean enabled) {
        this.users = users;
        this.tenants = tenants;
        this.invites = invites;
        this.encoder = encoder;
        this.auth = auth;
        this.audit = audit;
        this.enabled = enabled;
    }

    @Transactional
    public UserMapper.UserRow register(String email, String password, String displayName,
                                       String inviteCode, String remoteKey) {
        if (!enabled) {
            throw new BusinessException(ErrorCode.USR_REGISTER_002,
                    "invite registration is disabled");
        }
        auth.acquireRegistrationPermit(remoteKey);
        validatePassword(password);
        String normalizedEmail = normalizeEmail(email);
        String normalizedName = displayName == null ? "" : displayName.trim();
        if (normalizedName.isEmpty()) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001, "displayName is required",
                    List.of(new FieldViolation("displayName", "displayName is required")));
        }
        String rawCode = inviteCode == null ? "" : inviteCode.trim();
        String codeHash = RefreshTokenService.sha256(rawCode);
        InviteRow invite = invites.findByHash(codeHash);
        Instant now = Instant.now();
        if (invite == null || !InviteService.usable(invite, now)) {
            throw new BusinessException(ErrorCode.USR_INVITE_001, INVITE_INVALID);
        }
        if (users.findByEmail(normalizedEmail) != null) {
            throw new BusinessException(ErrorCode.USR_REGISTER_001, REGISTRATION_FAILED);
        }
        if (invites.consume(codeHash) != 1) {
            throw new BusinessException(ErrorCode.USR_INVITE_001, INVITE_INVALID);
        }
        String userId = UUID.randomUUID().toString();
        var user = new UserMapper.UserRow(userId, normalizedEmail, encoder.encode(password),
                normalizedName, "USER", "ACTIVE", 0);
        try {
            users.insert(user);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.USR_REGISTER_001, REGISTRATION_FAILED);
        }
        tenants.insertMember(invite.tenantId(), userId, invite.role());
        audit.publish(AuditMessage.of(invite.tenantId(), null, userId,
                "INVITE_CODE_REDEEMED", Map.of("inviteId", invite.id(), "userId", userId,
                        "role", invite.role())));
        return user;
    }

    static void validatePassword(String password) {
        boolean weak = password == null
                || password.length() < MIN_PASSWORD_LENGTH
                || password.getBytes(StandardCharsets.UTF_8).length > BCRYPT_MAX_BYTES
                || password.chars().noneMatch(Character::isLetter)
                || password.chars().noneMatch(Character::isDigit);
        if (weak) {
            throw new BusinessException(ErrorCode.COM_VALIDATION_001,
                    "password must be 8-72 characters and contain letters and digits",
                    List.of(new FieldViolation("password",
                            "password must be 8-72 characters and contain letters and digits")));
        }
    }

    static String normalizeEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }
}