package com.agentflow.workflow.auth;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.workflow.audit.AuditMessage;
import com.agentflow.workflow.audit.AuditPublisher;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 用户数据导出与账号注销。
 *
 * <p>注销规则：
 * <ul>
 *   <li>平台唯一管理员不能注销（否则平台无人可管理）；</li>
 *   <li>用户在某个空间是 OWNER/ADMIN 且该空间没有其他 OWNER/ADMIN 时拒绝注销并说明空间；</li>
 *   <li>否则把用户创建的资源（工作流/版本/触发器/知识库/评测/连接器/邀请码等）转移给
 *       同空间的其他 OWNER/ADMIN，移除成员关系，吊销全部刷新令牌并软删除账号；</li>
 *   <li>执行记录、审计记录等历史事实保留原 triggered_by/actor_id 作为审计线索。</li>
 * </ul>
 */
@Service
public class AccountService {

    /** 带 tenant_id + created_by 的资源表（注销时按空间转移归属）。 */
    private static final List<String> OWNED_TABLES = List.of(
            "workflow_definition", "workflow_trigger", "eval_dataset", "eval_run",
            "ab_experiment", "knowledge_base", "knowledge_document", "invite_code",
            "tool_connector");

    private final JdbcTemplate jdbc;
    private final RefreshTokenService refreshTokens;
    private final AuditPublisher audit;

    public AccountService(JdbcTemplate jdbc, RefreshTokenService refreshTokens,
                          AuditPublisher audit) {
        this.jdbc = jdbc;
        this.refreshTokens = refreshTokens;
        this.audit = audit;
    }

    /** 导出当前用户自己的数据（JSON 结构）；只返回属于该用户或其创建的资源。 */
    public Map<String, Object> export(String userId) {
        var user = jdbc.queryForList("SELECT id, email, display_name AS displayName,"
                + " platform_role AS platformRole, status, created_at AS createdAt"
                + " FROM app_user WHERE id = ? AND deleted_at IS NULL", userId);
        if (user.isEmpty()) {
            throw new BusinessException(ErrorCode.USR_TOKEN_001, "account unavailable");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("exportedAt", Instant.now().toString());
        out.put("account", user.get(0));
        out.put("memberships", jdbc.queryForList(
                "SELECT m.tenant_id AS tenantId, t.name AS tenantName, t.type AS tenantType,"
                        + " m.role, m.created_at AS createdAt FROM tenant_member m"
                        + " JOIN tenant t ON t.id = m.tenant_id WHERE m.user_id = ?"
                        + " ORDER BY m.created_at", userId));
        out.put("workflows", jdbc.queryForList(
                "SELECT id, tenant_id AS tenantId, name, description, status,"
                        + " current_version_id AS currentVersionId, draft_dsl AS draftDsl,"
                        + " created_at AS createdAt, updated_at AS updatedAt"
                        + " FROM workflow_definition WHERE created_by = ? ORDER BY created_at",
                userId));
        out.put("workflowVersions", jdbc.queryForList(
                "SELECT v.id, v.definition_id AS definitionId, v.version_no AS versionNo,"
                        + " v.dsl_json AS dslJson, v.dsl_checksum AS checksum, v.created_at AS createdAt"
                        + " FROM workflow_version v JOIN workflow_definition d"
                        + " ON d.id = v.definition_id WHERE v.created_by = ?"
                        + " ORDER BY v.created_at", userId));
        out.put("executions", jdbc.queryForList(
                "SELECT id, definition_id AS definitionId, version_id AS versionId,"
                        + " tenant_id AS tenantId, status, idempotency_key AS idempotencyKey,"
                        + " trace_id AS traceId, token_budget AS tokenBudget,"
                        + " max_steps AS maxSteps, token_used AS tokenUsed,"
                        + " steps_used AS stepsUsed, error_code AS errorCode,"
                        + " started_at AS startedAt, finished_at AS finishedAt,"
                        + " created_at AS createdAt FROM workflow_execution"
                        + " WHERE triggered_by = ? ORDER BY created_at DESC LIMIT 10000", userId));
        out.put("triggers", jdbc.queryForList(
                "SELECT id, definition_id AS definitionId, tenant_id AS tenantId,"
                        + " trigger_type AS triggerType, cron_expr AS cron, timezone, enabled,"
                        + " require_signature AS requireSignature, misfire_policy AS misfirePolicy,"
                        + " variables_json AS variables, created_at AS createdAt"
                        + " FROM workflow_trigger WHERE created_by = ? ORDER BY created_at",
                userId));
        out.put("knowledgeBases", jdbc.queryForList(
                "SELECT id, tenant_id AS tenantId, name, description,"
                        + " created_at AS createdAt, deleted_at AS deletedAt"
                        + " FROM knowledge_base WHERE created_by = ? ORDER BY created_at",
                userId));
        out.put("knowledgeDocuments", jdbc.queryForList(
                "SELECT id, tenant_id AS tenantId, kb_id AS kbId, title, source,"
                        + " char_count AS charCount, chunk_count AS chunkCount,"
                        + " created_at AS createdAt, deleted_at AS deletedAt"
                        + " FROM knowledge_document WHERE created_by = ? ORDER BY created_at",
                userId));
        out.put("evalDatasets", jdbc.queryForList(
                "SELECT id, tenant_id AS tenantId, name, description,"
                        + " created_at AS createdAt, deleted_at AS deletedAt"
                        + " FROM eval_dataset WHERE created_by = ? ORDER BY created_at", userId));
        out.put("evalRuns", jdbc.queryForList(
                "SELECT id, dataset_id AS datasetId, tenant_id AS tenantId, status, total,"
                        + " passed, failed, created_at AS createdAt, finished_at AS finishedAt"
                        + " FROM eval_run WHERE created_by = ? ORDER BY created_at", userId));
        out.put("previewUsage", jdbc.queryForList(
                "SELECT id, tenant_id AS tenantId, definition_id AS definitionId,"
                        + " node_key AS nodeKey, status, model, node_count AS nodeCount,"
                        + " token_used AS tokenUsed, created_at AS createdAt"
                        + " FROM preview_usage WHERE actor_id = ?"
                        + " ORDER BY created_at DESC LIMIT 5000", userId));
        out.put("auditEvents", jdbc.queryForList(
                "SELECT id, tenant_id AS tenantId, trace_id AS traceId,"
                        + " execution_id AS executionId, event_type AS eventType,"
                        + " created_at AS createdAt, occurred_at AS occurredAt"
                        + " FROM audit_event WHERE actor_id = ?"
                        + " ORDER BY seq DESC LIMIT 5000", userId));
        return out;
    }

    /**
     * 注销账号：校验唯一管理员约束 → 把资源转移给同空间的其他管理员 → 吊销令牌并软删除。
     *
     * @return {deleted:true, transferred:{tenantId:targetUserId...}, resourcesTransferred:n}
     */
    @Transactional
    public Map<String, Object> delete(String userId) {
        var users = jdbc.queryForList("SELECT id, email, platform_role AS platformRole"
                + " FROM app_user WHERE id = ? AND deleted_at IS NULL", userId);
        if (users.isEmpty()) {
            throw new BusinessException(ErrorCode.USR_TOKEN_001, "account unavailable");
        }
        String platformRole = String.valueOf(users.get(0).get("platformRole"));

        if ("ADMIN".equals(platformRole)) {
            Integer admins = jdbc.queryForObject("SELECT COUNT(*) FROM app_user"
                    + " WHERE platform_role = 'ADMIN' AND deleted_at IS NULL"
                    + " AND status = 'ACTIVE' AND id <> ?", Integer.class, userId);
            if (admins == null || admins == 0) {
                throw new BusinessException(ErrorCode.COM_CONFLICT_001,
                        "cannot delete the only platform administrator; promote another admin first");
            }
        }

        // 用户直接成员关系（空间或组织）
        List<Map<String, Object>> memberships = jdbc.queryForList(
                "SELECT m.tenant_id AS tenantId, m.role, t.name AS tenantName"
                        + " FROM tenant_member m JOIN tenant t ON t.id = m.tenant_id"
                        + " WHERE m.user_id = ? AND t.deleted_at IS NULL", userId);
        Map<String, String> directRole = new LinkedHashMap<>();
        Map<String, String> tenantName = new LinkedHashMap<>();
        for (var m : memberships) {
            String tenantId = String.valueOf(m.get("tenantId"));
            directRole.put(tenantId, String.valueOf(m.get("role")));
            tenantName.put(tenantId, String.valueOf(m.get("tenantName")));
        }

        // 用户创建的资源所在租户（可能不是其成员，例如平台管理员创建的）
        Map<String, Integer> ownedCounts = new LinkedHashMap<>();
        for (String table : OWNED_TABLES) {
            for (var row : jdbc.queryForList("SELECT tenant_id AS tenantId, COUNT(*) AS cnt"
                    + " FROM " + table + " WHERE created_by = ? GROUP BY tenant_id", userId)) {
                String tenantId = String.valueOf(row.get("tenantId"));
                int cnt = ((Number) row.get("cnt")).intValue();
                ownedCounts.merge(tenantId, cnt, Integer::sum);
            }
        }
        var versionCounts = jdbc.queryForList("SELECT d.tenant_id AS tenantId, COUNT(*) AS cnt"
                + " FROM workflow_version v JOIN workflow_definition d ON d.id = v.definition_id"
                + " WHERE v.created_by = ? GROUP BY d.tenant_id", userId);
        for (var row : versionCounts) {
            String tenantId = String.valueOf(row.get("tenantId"));
            ownedCounts.merge(tenantId, ((Number) row.get("cnt")).intValue(), Integer::sum);
        }

        java.util.Set<String> tenants = new java.util.LinkedHashSet<>();
        tenants.addAll(directRole.keySet());
        tenants.addAll(ownedCounts.keySet());

        Map<String, String> targetByTenant = new LinkedHashMap<>();
        for (String tenantId : tenants) {
            String role = directRole.get(tenantId);
            int owned = ownedCounts.getOrDefault(tenantId, 0);
            // 资源接收人优先 OWNER 再按创建时间，避免普通 ADMIN 抢在 OWNER
            // 之前接收原属主资源（旧实现 ORDER BY created_at 不区分角色）。
            List<String> otherAdmins = jdbc.queryForList(
                    "SELECT user_id FROM tenant_member WHERE tenant_id = ? AND user_id <> ?"
                            + " AND role IN ('OWNER','ADMIN')"
                            + " ORDER BY (role = 'OWNER') DESC, created_at",
                    String.class, tenantId, userId);
            if (otherAdmins.isEmpty()) {
                boolean isAdmin = "OWNER".equals(role) || "ADMIN".equals(role);
                if (isAdmin) {
                    throw new BusinessException(ErrorCode.COM_CONFLICT_001,
                            "cannot delete account: you are the only administrator of space '"
                                    + tenantName.getOrDefault(tenantId, tenantId)
                                    + "'; transfer ownership or add another admin first");
                }
                if (owned > 0) {
                    throw new BusinessException(ErrorCode.COM_CONFLICT_001,
                            "cannot delete account: you own " + owned + " resource(s) in space '"
                                    + tenantName.getOrDefault(tenantId, tenantId)
                                    + "' which has no other administrator to receive them");
                }
                continue;
            }
            targetByTenant.put(tenantId, otherAdmins.get(0));
        }

        // 未使用的邀请码随账号失效，避免离职账号留下的入口继续可用（在转移之前按原 created_by 吊销）
        jdbc.update("UPDATE invite_code SET revoked = 1, revoked_at = NOW(3)"
                + " WHERE created_by = ? AND revoked = 0", userId);

        int transferred = 0;
        for (Map.Entry<String, String> entry : targetByTenant.entrySet()) {
            String tenantId = entry.getKey();
            String target = entry.getValue();
            // 版本没有 tenant_id：先按定义的租户转移，再转移定义本身
            jdbc.update("UPDATE workflow_version v JOIN workflow_definition d"
                            + " ON d.id = v.definition_id SET v.created_by = ?"
                            + " WHERE v.created_by = ? AND d.tenant_id = ?",
                    target, userId, tenantId);
            for (String table : OWNED_TABLES) {
                transferred += jdbc.update("UPDATE " + table + " SET created_by = ?"
                        + " WHERE created_by = ? AND tenant_id = ?", target, userId, tenantId);
            }
        }

        // 成员关系、刷新令牌与账号本身
        jdbc.update("DELETE FROM tenant_member WHERE user_id = ?", userId);
        refreshTokens.revokeAllForUser(userId);
        // 同时自增 token_epoch，其他终端已签发的 access token 下一次请求即 401
        jdbc.update("UPDATE app_user SET status = 'DISABLED', deleted_at = NOW(3),"
                + " token_epoch = token_epoch + 1 WHERE id = ? AND deleted_at IS NULL", userId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deleted", true);
        result.put("transferredTo", targetByTenant);
        result.put("resourcesTransferred", transferred);
        String auditTenant = targetByTenant.keySet().stream().findFirst()
                .orElse(directRole.keySet().stream().findFirst().orElse(userId));
        audit.publish(AuditMessage.of(auditTenant, null, userId, "ACCOUNT_DELETED",
                Map.of("userId", userId, "resourcesTransferred", transferred,
                        "spacesTransferred", targetByTenant.size())));
        return result;
    }
}