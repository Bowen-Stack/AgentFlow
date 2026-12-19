package com.agentflow.workflow.auth;

import java.sql.Timestamp;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 邀请码存取。库中只存 SHA-256 摘要，明文只在生成响应中出现一次。 */
@Mapper
public interface InviteMapper {

    @Insert("INSERT INTO invite_code (id, code_hash, code_mask, tenant_id, role, max_uses,"
            + " used_count, expires_at, created_by, revoked)"
            + " VALUES (#{id}, #{codeHash}, #{codeMask}, #{tenantId}, #{role}, #{maxUses},"
            + " #{usedCount}, #{expiresAt}, #{createdBy}, 0)")
    int insert(InviteRow row);

    @Select("SELECT i.id, i.code_hash AS codeHash, i.code_mask AS codeMask,"
            + " i.tenant_id AS tenantId, t.name AS spaceName, i.role, i.max_uses AS maxUses,"
            + " i.used_count AS usedCount, i.expires_at AS expiresAt, i.created_by AS createdBy,"
            + " u.email AS creatorEmail, u.display_name AS creatorName, i.revoked,"
            + " i.revoked_at AS revokedAt, i.created_at AS createdAt FROM invite_code i"
            + " JOIN tenant t ON t.id = i.tenant_id LEFT JOIN app_user u ON u.id = i.created_by"
            + " WHERE i.code_hash = #{codeHash}")
    InviteRow findByHash(@Param("codeHash") String codeHash);

    @Select("SELECT i.id, i.code_hash AS codeHash, i.code_mask AS codeMask,"
            + " i.tenant_id AS tenantId, t.name AS spaceName, i.role, i.max_uses AS maxUses,"
            + " i.used_count AS usedCount, i.expires_at AS expiresAt, i.created_by AS createdBy,"
            + " u.email AS creatorEmail, u.display_name AS creatorName, i.revoked,"
            + " i.revoked_at AS revokedAt, i.created_at AS createdAt FROM invite_code i"
            + " JOIN tenant t ON t.id = i.tenant_id LEFT JOIN app_user u ON u.id = i.created_by"
            + " WHERE i.id = #{id}")
    InviteRow findById(@Param("id") String id);

    @Select("<script>"
            + "SELECT i.id, i.code_hash AS codeHash, i.code_mask AS codeMask,"
            + " i.tenant_id AS tenantId, t.name AS spaceName, i.role, i.max_uses AS maxUses,"
            + " i.used_count AS usedCount, i.expires_at AS expiresAt, i.created_by AS createdBy,"
            + " u.email AS creatorEmail, u.display_name AS creatorName, i.revoked,"
            + " i.revoked_at AS revokedAt, i.created_at AS createdAt FROM invite_code i"
            + " JOIN tenant t ON t.id = i.tenant_id LEFT JOIN app_user u ON u.id = i.created_by"
            + "<where><if test='tenantId != null'> i.tenant_id = #{tenantId}</if></where>"
            + " ORDER BY i.created_at DESC, i.id DESC"
            + "</script>")
    List<InviteRow> list(@Param("tenantId") String tenantId);

    /**
     * 原子消耗一个名额：过期、吊销、用完都会让条件更新返回 0；
     * 并发抢最后一个名额时最多一个 UPDATE 命中。
     */
    @Update("UPDATE invite_code SET used_count = used_count + 1"
            + " WHERE code_hash = #{codeHash} AND revoked = 0 AND used_count < max_uses"
            + " AND expires_at > NOW(3)")
    int consume(@Param("codeHash") String codeHash);

    @Update("UPDATE invite_code SET revoked = 1, revoked_at = NOW(3)"
            + " WHERE id = #{id} AND revoked = 0")
    int revoke(@Param("id") String id);

    record InviteRow(String id, String codeHash, String codeMask, String tenantId,
                     String spaceName, String role, int maxUses, int usedCount,
                     Timestamp expiresAt, String createdBy, String creatorEmail,
                     String creatorName, boolean revoked, Timestamp revokedAt,
                     Timestamp createdAt) {
    }
}