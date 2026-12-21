package com.agentflow.workflow.workflow;

import java.sql.Timestamp;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface WorkflowDefinitionMapper {

    @Insert("INSERT INTO workflow_definition"
            + " (id, tenant_id, name, description, status, draft_dsl, created_by)"
            + " VALUES (#{id}, #{tenantId}, #{name}, #{description}, 'DRAFT', #{draftDsl},"
            + " #{createdBy})")
    int insert(DefinitionRow row);

    @Select("SELECT seq, id, tenant_id AS tenantId, name, description, status,"
            + " current_version_id AS currentVersionId, max_concurrent AS maxConcurrent,"
            + " draft_dsl AS draftDsl,"
            + " draft_checksum AS draftChecksum, created_by AS createdBy,"
            + " created_at AS createdAt, updated_at AS updatedAt"
            + " FROM workflow_definition"
            + " WHERE id = #{id} AND tenant_id = #{tenantId} AND deleted_at IS NULL")
    DefinitionRow findByIdAndTenant(@Param("id") String id, @Param("tenantId") String tenantId);

    /**
     * 并发派发的串行化点：锁住定义行，使同一工作流的并发派发排队。
     *
     * <p>必须在事务内调用（由 {@code ExecutionSlotClaimer} 的 {@code @Transactional} 保证），
     * 后到者在行锁上等待，拿到锁时前一事务已提交，随后的 count + insert 才是原子的。
     */
    @Select("SELECT id FROM workflow_definition WHERE id = #{id} FOR UPDATE")
    String lockForUpdate(@Param("id") String id);

    // 列表不查 draft_dsl / draft_checksum 大字段——draft_dsl 是完整工作流
    // DSL（JSON，可达数十 KB），列表每页都拉全量 DSL 会把读放大拖慢（实测 20 并发
    // p50 1.40s）。列表只返回元数据；详情接口 findByIdAndTenant 才取 DSL。
    @Select("<script>"
            + "SELECT seq, id, tenant_id AS tenantId, name, description, status,"
            + " current_version_id AS currentVersionId, max_concurrent AS maxConcurrent,"
            + " created_by AS createdBy,"
            + " created_at AS createdAt, updated_at AS updatedAt"
            + " FROM workflow_definition"
            + " WHERE tenant_id = #{tenantId} AND deleted_at IS NULL AND seq &gt; #{afterSeq}"
            + "<if test='status != null'> AND status = #{status}</if>"
            + "<if test='keyword != null'> AND (name LIKE CONCAT('%', #{keyword}, '%')"
            + " OR description LIKE CONCAT('%', #{keyword}, '%'))</if>"
            + " ORDER BY seq LIMIT #{limit}"
            + "</script>")
    List<DefinitionRow> listByTenant(@Param("tenantId") String tenantId,
                                     @Param("status") String status,
                                     @Param("keyword") String keyword,
                                     @Param("afterSeq") long afterSeq,
                                     @Param("limit") int limit);

    @Update("UPDATE workflow_definition SET name = #{name}, description = #{description}"
            + " WHERE id = #{id} AND tenant_id = #{tenantId} AND deleted_at IS NULL")
    int updateMeta(@Param("id") String id, @Param("tenantId") String tenantId,
                   @Param("name") String name, @Param("description") String description);

    @Update("UPDATE workflow_definition SET status = #{status}"
            + " WHERE id = #{id} AND tenant_id = #{tenantId} AND deleted_at IS NULL")
    int updateStatus(@Param("id") String id, @Param("tenantId") String tenantId,
                     @Param("status") String status);

    /** 并发上限：0 = 不限。改它只影响「下一个执行能不能进来」，不动已在跑的。 */
    @Update("UPDATE workflow_definition SET max_concurrent = #{maxConcurrent}"
            + " WHERE id = #{id} AND tenant_id = #{tenantId} AND deleted_at IS NULL")
    int updateMaxConcurrent(@Param("id") String id, @Param("tenantId") String tenantId,
                            @Param("maxConcurrent") int maxConcurrent);

    @Update("UPDATE workflow_definition SET deleted_at = NOW(3)"
            + " WHERE id = #{id} AND tenant_id = #{tenantId} AND deleted_at IS NULL")
    int softDelete(@Param("id") String id, @Param("tenantId") String tenantId);

    /**
     * 删除工作流时同步停用其外部触发器。
     * 放在本 mapper 而非注入 trigger 包的 mapper，避免 workflow ↔ trigger 包依赖成环；
     * 调用方与 softDelete 处于同一事务。
     */
    @Update("UPDATE workflow_trigger SET enabled = 0"
            + " WHERE definition_id = #{definitionId} AND tenant_id = #{tenantId}")
    int disableTriggers(@Param("definitionId") String definitionId,
                        @Param("tenantId") String tenantId);

    /**
     * 保存草稿。{@code expectedChecksum} 非空时在 UPDATE 语句里带上乐观并发条件：
     * 只有当前 draft_checksum 与期望值一致才更新，返回 0 行即冲突。
     */
    @Update("<script>"
            + "UPDATE workflow_definition"
            + " SET draft_dsl = #{draftDsl}, draft_checksum = #{checksum},"
            + " draft_updated_at = NOW(3)"
            + " WHERE id = #{id} AND tenant_id = #{tenantId} AND deleted_at IS NULL"
            + "<if test='expectedChecksum != null'>"
            + " AND draft_checksum = #{expectedChecksum}"
            + "</if>"
            + "</script>")
    int updateDraft(@Param("id") String id, @Param("tenantId") String tenantId,
                    @Param("draftDsl") String draftDsl, @Param("checksum") String checksum,
                    @Param("expectedChecksum") String expectedChecksum);

    @Update("UPDATE workflow_definition SET current_version_id = #{versionId},"
            + " status = 'PUBLISHED'"
            + " WHERE id = #{id} AND tenant_id = #{tenantId} AND deleted_at IS NULL")
    int updateCurrentVersion(@Param("id") String id, @Param("tenantId") String tenantId,
                             @Param("versionId") String versionId);

    record DefinitionRow(long seq, String id, String tenantId, String name, String description,
                         String status, String currentVersionId, int maxConcurrent,
                         String draftDsl, String draftChecksum, String createdBy,
                         Timestamp createdAt, Timestamp updatedAt) {
    }
}
