package com.agentflow.workflow.knowledge;

import java.sql.Timestamp;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 知识库向量清理 outbox（V034，AF3-16）：删除时写一条，relay 调引擎清理并失败重试。 */
@Mapper
public interface KnowledgeCleanupMapper {

    @Insert("INSERT INTO knowledge_cleanup_outbox (id, tenant_id, kb_id, document_id, reason)"
            + " VALUES (#{id}, #{tenantId}, #{kbId}, #{documentId}, #{reason})")
    int insert(@Param("id") String id, @Param("tenantId") String tenantId,
               @Param("kbId") String kbId, @Param("documentId") String documentId,
               @Param("reason") String reason);

    @Select("SELECT id, tenant_id AS tenantId, kb_id AS kbId, document_id AS documentId,"
            + " reason, status, attempts, next_attempt_at AS nextAttemptAt,"
            + " last_error AS lastError, created_at AS createdAt"
            + " FROM knowledge_cleanup_outbox"
            + " WHERE status = 'PENDING' AND next_attempt_at <= NOW(3)"
            + " ORDER BY next_attempt_at LIMIT #{limit}")
    List<CleanupRow> findDue(@Param("limit") int limit);

    @Select("<script>SELECT id, tenant_id AS tenantId, kb_id AS kbId,"
            + " document_id AS documentId, reason, status, attempts,"
            + " next_attempt_at AS nextAttemptAt, last_error AS lastError,"
            + " created_at AS createdAt FROM knowledge_cleanup_outbox"
            + "<where><if test='tenantId != null'> tenant_id = #{tenantId}</if>"
            + "<if test='status != null'> AND status = #{status}</if></where>"
            + " ORDER BY created_at DESC LIMIT #{limit}</script>")
    List<CleanupRow> list(@Param("tenantId") String tenantId, @Param("status") String status,
                          @Param("limit") int limit);

    @Update("UPDATE knowledge_cleanup_outbox SET status = 'DONE', attempts = attempts + 1,"
            + " last_error = NULL WHERE id = #{id}")
    int markDone(@Param("id") String id);

    @Update("UPDATE knowledge_cleanup_outbox SET attempts = attempts + 1,"
            + " status = IF(attempts + 1 >= #{maxAttempts}, 'FAILED', 'PENDING'),"
            + " next_attempt_at = DATE_ADD(NOW(3), INTERVAL #{delaySeconds} SECOND),"
            + " last_error = #{error} WHERE id = #{id}")
    int markRetry(@Param("id") String id, @Param("maxAttempts") int maxAttempts,
                  @Param("delaySeconds") int delaySeconds, @Param("error") String error);

    @Update("UPDATE knowledge_cleanup_outbox SET status = 'PENDING', attempts = 0,"
            + " next_attempt_at = NOW(3), last_error = NULL"
            + " WHERE id = #{id} AND status = 'FAILED'")
    int retry(@Param("id") String id);

    record CleanupRow(String id, String tenantId, String kbId, String documentId, String reason,
                      String status, int attempts, Timestamp nextAttemptAt, String lastError,
                      Timestamp createdAt) {
    }
}