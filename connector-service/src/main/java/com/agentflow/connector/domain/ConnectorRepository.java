package com.agentflow.connector.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/** tool_connector / tool_credential 读写（JdbcTemplate；表结构见 V005）。 */
@Repository
public class ConnectorRepository {

    private static final RowMapper<ConnectorRow> CONNECTOR = ConnectorRepository::mapConnector;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Logger log = LoggerFactory.getLogger(ConnectorRepository.class);

    private final JdbcTemplate jdbc;

    public ConnectorRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record ConnectorRow(String id, String tenantId, String name, String type,
                               String authType, JsonNode config, boolean enabled,
                               String createdBy) {
    }

    public record CredentialRow(String connectorId, String tenantId, byte[] secret,
                                byte[] oauthToken, String keyId, Timestamp expiresAt,
                                String scope) {
    }

    /**
     * 外部副作用幂等记录。状态机：
     * IN_PROGRESS → COMPLETED(resultJson) / UNKNOWN(errorCode)。
     * idempotencyKey 即引擎下发的稳定 callId（operationId#fingerprint），DB 唯一约束兜底去重。
     */
    public record SideEffectRow(String idempotencyKey, String tenantId, String connectorId,
                                String operation, String status, String resultJson,
                                String errorCode) {
    }

    private static final RowMapper<SideEffectRow> SIDE_EFFECT = (rs, i) -> new SideEffectRow(
            rs.getString("idempotency_key"), rs.getString("tenant_id"),
            rs.getString("connector_id"), rs.getString("operation"),
            rs.getString("status"), rs.getString("result_json"), rs.getString("error_code"));

    /** 按稳定键读取幂等记录；无记录返回 Optional.empty()。 */
    public Optional<SideEffectRow> findSideEffect(String idempotencyKey) {
        return jdbc.query("SELECT * FROM connector_side_effect WHERE idempotency_key = ?",
                SIDE_EFFECT, idempotencyKey).stream().findFirst();
    }

    /**
     * 原子占位：同键只插一条，返回 true 表示当前调用拿到执行权。
     * 利用主键唯一约束；并发第二次插入被忽略（返回 0 行），调用方据此转查回结果。
     */
    /**
     * 占位并写入在途租约：默认 120 秒到期。进程崩溃后租约到期，下一次调用
     * 或定时回收会把残留的 IN_PROGRESS 原子转为 UNKNOWN，不再永久拒绝同一 callId。
     */
    public boolean claimSideEffect(String key, String tenantId, String connectorId,
                                   String operation) {
        int n = jdbc.update("INSERT IGNORE INTO connector_side_effect "
                        + "(idempotency_key, tenant_id, connector_id, operation, status,"
                        + " lease_expires_at) "
                        + "VALUES (?,?,?,?,'IN_PROGRESS', DATE_ADD(NOW(3), INTERVAL 120 SECOND))",
                key, tenantId, connectorId, operation);
        return n == 1;
    }

    /** 标记在途记录续租（长调用期间由调用方按心跳调用；失败不影响主流程）。 */
    public int renewSideEffectLease(String key, int seconds) {
        return jdbc.update("UPDATE connector_side_effect"
                        + " SET lease_expires_at = DATE_ADD(NOW(3), INTERVAL ? SECOND)"
                        + " WHERE idempotency_key = ? AND status = 'IN_PROGRESS'",
                seconds, key);
    }

    /**
     * 原子回收单条已过租约的 IN_PROGRESS：置 UNKNOWN 并写原因。
     * 返回 1 表示本次调用完成了回收（此前是超时在途，结果未知）。
     */
    public int expireStaleInProgress(String key) {
        return jdbc.update("UPDATE connector_side_effect SET status = 'UNKNOWN',"
                        + " error_code = 'CONN-LEASE-EXPIRED', lease_expires_at = NULL"
                        + " WHERE idempotency_key = ? AND status = 'IN_PROGRESS'"
                        + " AND (lease_expires_at IS NULL OR lease_expires_at < NOW(3))",
                key);
    }

    /**
     * 按幂等能力重放 UNKNOWN 记录——原子地把 UNKNOWN 抢回 IN_PROGRESS 并续租。
     * 返回 1 表示本次调用拿到执行权；0 表示记录不再是 UNKNOWN（被并发重放或已补全）。
     */
    public int reclaimUnknownSideEffect(String key, int seconds) {
        return jdbc.update("UPDATE connector_side_effect SET status = 'IN_PROGRESS',"
                        + " error_code = NULL,"
                        + " lease_expires_at = DATE_ADD(NOW(3), INTERVAL ? SECOND)"
                        + " WHERE idempotency_key = ? AND status = 'UNKNOWN'",
                seconds, key);
    }

    /** 定时任务批量回收超时在途，返回回收条数。 */
    public int expireStaleInProgressBatch(int limit) {
        return jdbc.update("UPDATE connector_side_effect SET status = 'UNKNOWN',"
                + " error_code = 'CONN-LEASE-EXPIRED', lease_expires_at = NULL"
                + " WHERE status = 'IN_PROGRESS'"
                + " AND (lease_expires_at IS NULL OR lease_expires_at < NOW(3))"
                + " ORDER BY updated_at LIMIT ?", Math.max(1, limit));
    }

    /** 管理端查询外部调用记录。 */
    public List<SideEffectView> listSideEffects(String tenantId, String status, int limit) {
        StringBuilder sql = new StringBuilder("SELECT idempotency_key, tenant_id, connector_id,"
                + " operation, status, error_code, created_at, updated_at, lease_expires_at"
                + " FROM connector_side_effect WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (tenantId != null && !tenantId.isBlank()) {
            sql.append(" AND tenant_id = ?");
            args.add(tenantId);
        }
        if (status != null && !status.isBlank()) {
            sql.append(" AND status = ?");
            args.add(status.toUpperCase());
        }
        sql.append(" ORDER BY updated_at DESC LIMIT ?");
        args.add(Math.max(1, Math.min(limit, 500)));
        return jdbc.query(sql.toString(), (rs, i) -> new SideEffectView(
                rs.getString("idempotency_key"), rs.getString("tenant_id"),
                rs.getString("connector_id"), rs.getString("operation"),
                rs.getString("status"), rs.getString("error_code"),
                rs.getTimestamp("created_at"), rs.getTimestamp("updated_at"),
                rs.getTimestamp("lease_expires_at")), args.toArray());
    }

    /** 管理员把在途/未知记录标为 UNKNOWN（结果未知，禁止自动重放）。 */
    public int markSideEffectUnknownByAdmin(String key) {
        return jdbc.update("UPDATE connector_side_effect SET status = 'UNKNOWN',"
                + " error_code = 'ADMIN_MARKED_UNKNOWN', lease_expires_at = NULL"
                + " WHERE idempotency_key = ? AND status <> 'COMPLETED'", key);
    }

    /** 管理员删除记录以允许重新调用（副作用可能重复执行，需人工确认）。 */
    public int deleteSideEffect(String key) {
        return jdbc.update("DELETE FROM connector_side_effect WHERE idempotency_key = ?", key);
    }

    /** 调用成功：落结果并置 COMPLETED。resultJson 为裁剪后的响应体 JSON。 */
    public void completeSideEffect(String key, String resultJson) {
        jdbc.update("UPDATE connector_side_effect SET status = 'COMPLETED', "
                        + "result_json = ?, error_code = NULL, lease_expires_at = NULL"
                        + " WHERE idempotency_key = ?",
                resultJson, key);
    }

    /** 瞬时失败 / 结果未知：置 UNKNOWN，禁止盲目重放（能力判定在引擎侧）。 */
    public void markSideEffectUnknown(String key, String errorCode) {
        jdbc.update("UPDATE connector_side_effect SET status = 'UNKNOWN', error_code = ?,"
                        + " lease_expires_at = NULL "
                        + "WHERE idempotency_key = ? AND status = 'IN_PROGRESS'",
                errorCode, key);
    }

    public record SideEffectView(String idempotencyKey, String tenantId, String connectorId,
                                 String operation, String status, String errorCode,
                                 Timestamp createdAt, Timestamp updatedAt,
                                 Timestamp leaseExpiresAt) {
    }

    private static ConnectorRow mapConnector(ResultSet rs, int rowNum) throws SQLException {
        JsonNode config;
        try {
            String raw = rs.getString("config_json");
            config = raw == null ? MAPPER.createObjectNode() : MAPPER.readTree(raw);
        } catch (Exception e) {
            // 脏 config_json 静默变空配置会把排查方向引向"没配"，至少留一条告警。
            // 仍返回空对象以免一条脏数据让整个列表接口 500。
            // 绝不把原文打进日志：config_json 含 headers / auth.headerName，可能携带
            // 静态 API key / token。只留 id + 异常类型 + 长度供排查。
            String raw = rs.getString("config_json");
            log.warn("invalid config_json for connector {}; treating as empty (type={}, len={})",
                    rs.getString("id"), e.getClass().getSimpleName(),
                    raw == null ? 0 : raw.length());
            config = MAPPER.createObjectNode();
        }
        return new ConnectorRow(rs.getString("id"), rs.getString("tenant_id"),
                rs.getString("name"), rs.getString("type"), rs.getString("auth_type"),
                config, rs.getBoolean("enabled"), rs.getString("created_by"));
    }

    public List<ConnectorRow> listByTenants(Collection<String> tenantIds) {
        if (tenantIds.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(",", tenantIds.stream().map(t -> "?").toList());
        return jdbc.query("SELECT * FROM tool_connector WHERE deleted_at IS NULL"
                        + " AND tenant_id IN (" + placeholders + ") ORDER BY created_at",
                CONNECTOR, tenantIds.toArray());
    }

    public Optional<ConnectorRow> findById(String id) {
        return jdbc.query("SELECT * FROM tool_connector WHERE id = ? AND deleted_at IS NULL",
                CONNECTOR, id).stream().findFirst();
    }

    public Optional<ConnectorRow> findByTenantAndName(String tenantId, String name) {
        return jdbc.query("SELECT * FROM tool_connector WHERE tenant_id = ? AND name = ?"
                        + " AND deleted_at IS NULL", CONNECTOR, tenantId, name)
                .stream().findFirst();
    }

    public void insert(String id, String tenantId, String name, String type, String authType,
                       String configJson, String createdBy) {
        jdbc.update("INSERT INTO tool_connector (id, tenant_id, name, type, auth_type,"
                        + " config_json, enabled, created_by) VALUES (?,?,?,?,?,?,1,?)",
                id, tenantId, name, type, authType, configJson, createdBy);
    }

    public int updateConfig(String id, String tenantId, String name, String authType,
                            String configJson, boolean enabled) {
        return jdbc.update("UPDATE tool_connector SET name = ?, auth_type = ?,"
                        + " config_json = ?, enabled = ? WHERE id = ? AND tenant_id = ?"
                        + " AND deleted_at IS NULL",
                name, authType, configJson, enabled, id, tenantId);
    }

    public int softDelete(String id, String tenantId) {
        return jdbc.update("UPDATE tool_connector SET deleted_at = NOW(3)"
                + " WHERE id = ? AND tenant_id = ? AND deleted_at IS NULL", id, tenantId);
    }

    /** 删除连接器的同时物理清除其托管凭据（ / 删除资源清理关联数据）。 */
    public int deleteCredential(String connectorId, String tenantId) {
        return jdbc.update("DELETE FROM tool_credential WHERE connector_id = ? AND tenant_id = ?",
                connectorId, tenantId);
    }

    public void upsertCredential(String id, String connectorId, String tenantId, byte[] secret,
                                 byte[] oauthToken, String keyId, Timestamp expiresAt,
                                 String scope) {
        // 单条 UPSERT 替代 SELECT-then-INSERT：并发 authorize + OAuth callback 不再
        // 双双通过存在性检查后撞唯一键 uq_tcr_conn(connector_id) 抛 500。
        jdbc.update("INSERT INTO tool_credential (id, connector_id, tenant_id,"
                        + " encrypted_secret, oauth_token_enc, key_id, expires_at, scope)"
                        + " VALUES (?,?,?,?,?,?,?,?)"
                        + " ON DUPLICATE KEY UPDATE encrypted_secret = VALUES(encrypted_secret),"
                        + " oauth_token_enc = VALUES(oauth_token_enc), key_id = VALUES(key_id),"
                        + " expires_at = VALUES(expires_at), scope = VALUES(scope),"
                        + " updated_at = NOW(3)",
                id, connectorId, tenantId, secret, oauthToken, keyId, expiresAt, scope);
    }

    /** 批量查询哪些连接器已配置凭据：列表页不再逐行查 tool_credential。 */
    public java.util.Set<String> connectorIdsWithCredential(Collection<String> connectorIds) {
        if (connectorIds == null || connectorIds.isEmpty()) {
            return java.util.Set.of();
        }
        String placeholders = String.join(",",
                connectorIds.stream().map(id -> "?").toList());
        return new java.util.HashSet<>(jdbc.queryForList(
                "SELECT connector_id FROM tool_credential WHERE connector_id IN ("
                        + placeholders + ")", String.class, connectorIds.toArray()));
    }

    public Optional<CredentialRow> findCredential(String connectorId) {
        return jdbc.query("SELECT * FROM tool_credential WHERE connector_id = ?",
                (rs, i) -> new CredentialRow(rs.getString("connector_id"),
                        rs.getString("tenant_id"), rs.getBytes("encrypted_secret"),
                        rs.getBytes("oauth_token_enc"), rs.getString("key_id"),
                        rs.getTimestamp("expires_at"), rs.getString("scope")),
                connectorId).stream().findFirst();
    }

    public List<String> listTenantIds() {
        return new ArrayList<>(jdbc.queryForList(
                "SELECT id FROM tenant WHERE deleted_at IS NULL", String.class));
    }

}
