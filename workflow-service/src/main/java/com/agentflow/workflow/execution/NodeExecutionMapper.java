package com.agentflow.workflow.execution;

import java.sql.Timestamp;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface NodeExecutionMapper {

    /** 投影器 upsert：唯一键 (execution_id, node_key, attempt)。 */
    @Insert("INSERT INTO node_execution"
            + " (id, execution_id, node_key, display_order, status, attempt, input_digest,"
            + " output_digest, token_used, latency_ms, model, retry_count, error_code,"
            + " error_message, started_at, finished_at)"
            + " VALUES (#{id}, #{executionId}, #{nodeKey}, #{displayOrder}, #{status},"
            + " #{attempt}, #{inputDigest}, #{outputDigest}, #{tokenUsed}, #{latencyMs},"
            + " #{model}, #{retryCount}, #{errorCode}, #{errorMessage}, #{startedAt},"
            + " #{finishedAt})"
            + " ON DUPLICATE KEY UPDATE"
            // AF3-24 单调性保护：节点进入终态（SUCCEEDED/FAILED/SKIPPED/CANCELLED）后，
            // 乱序或重放的 SCHEDULED/RUNNING/SUSPENDED 事件不得把它覆盖回运行中。
            // finished_at 必须在 status 赋值之前求值（MySQL 按赋值顺序生效），否则会读到新状态。
            + " finished_at = IF(status IN ('SUCCEEDED','FAILED','SKIPPED','CANCELLED'),"
            + " finished_at, IFNULL(VALUES(finished_at), finished_at)),"
            + " error_code = IF(status IN ('SUCCEEDED','FAILED','SKIPPED','CANCELLED'),"
            + " error_code, IFNULL(VALUES(error_code), error_code)),"
            + " error_message = IF(status IN ('SUCCEEDED','FAILED','SKIPPED','CANCELLED'),"
            + " error_message, IFNULL(VALUES(error_message), error_message)),"
            + " output_digest = IF(status IN ('SUCCEEDED','FAILED','SKIPPED','CANCELLED'),"
            + " output_digest, IFNULL(VALUES(output_digest), output_digest)),"
            + " status = IF(status IN ('SUCCEEDED','FAILED','SKIPPED','CANCELLED'),"
            + " status, VALUES(status)),"
            + " input_digest = IFNULL(VALUES(input_digest), input_digest),"
            + " token_used = VALUES(token_used),"
            + " latency_ms = IFNULL(VALUES(latency_ms), latency_ms),"
            + " model = IFNULL(VALUES(model), model),"
            + " retry_count = VALUES(retry_count),"
            + " started_at = IFNULL(VALUES(started_at), started_at)")
    int upsert(NodeRow row);

    @Select("SELECT seq, id, execution_id AS executionId, node_key AS nodeKey,"
            + " display_order AS displayOrder, status, attempt, input_digest AS inputDigest,"
            + " output_digest AS outputDigest, token_used AS tokenUsed,"
            + " latency_ms AS latencyMs, model, retry_count AS retryCount,"
            + " error_code AS errorCode,"
            + " error_message AS errorMessage,"
            + " started_at AS startedAt, finished_at AS finishedAt"
            + " FROM node_execution WHERE execution_id = #{executionId}"
            + " ORDER BY display_order, attempt")
    List<NodeRow> listByExecution(@Param("executionId") String executionId);

    /** 按模型分解（执行侧）：模型记在节点上，租户与时间在所属执行上。 */
    @Select("SELECT COALESCE(n.model,'') AS model, COUNT(*) AS cnt,"
            + " COALESCE(SUM(n.token_used),0) AS tokens"
            + " FROM node_execution n JOIN workflow_execution e ON e.id = n.execution_id"
            + " WHERE e.tenant_id = #{tenantId} AND e.created_at >= #{from}"
            + " GROUP BY COALESCE(n.model,'')")
    List<ModelUsageRow> usageByModel(@Param("tenantId") String tenantId,
                                     @Param("from") String from);

    /**
     * 平台级按模型分解（跨租户）：管理端要回答「最贵的模型被几个租户在用」，
     * 不是「某个租户用了多少」——后者租户自己能看。
     */
    @Select("SELECT COALESCE(n.model,'') AS model, COUNT(*) AS cnt,"
            + " COALESCE(SUM(n.token_used),0) AS tokens,"
            + " COUNT(DISTINCT e.tenant_id) AS tenants"
            + " FROM node_execution n JOIN workflow_execution e ON e.id = n.execution_id"
            + " WHERE e.created_at >= #{from} GROUP BY COALESCE(n.model,'')")
    List<PlatformModelRow> usageByModelAll(@Param("from") String from);

    /**
     * 「租户 × 模型」二维：交叉表的执行侧原料。
     *
     * <p>不在 SQL 里做透视：模型列是动态的，SQL 拼列名等于把展示层的形状写进查询；
     * 而且试跑在另一张表，本来就要在服务层合并。这里只给最细的事实。
     */
    @Select("SELECT e.tenant_id AS tenantId, COALESCE(n.model,'') AS model,"
            + " COUNT(*) AS cnt, COALESCE(SUM(n.token_used),0) AS tokens"
            + " FROM node_execution n JOIN workflow_execution e ON e.id = n.execution_id"
            + " WHERE e.created_at >= #{from}"
            + " GROUP BY e.tenant_id, COALESCE(n.model,'')")
    List<TenantModelRow> usageByTenantModel(@Param("from") String from);

    record ModelUsageRow(String model, long cnt, long tokens) {
    }

    record PlatformModelRow(String model, long cnt, long tokens, long tenants) {
    }

    record TenantModelRow(String tenantId, String model, long cnt, long tokens) {
    }

    record NodeRow(long seq, String id, String executionId, String nodeKey, int displayOrder,
                   String status, int attempt, String inputDigest, String outputDigest,
                   int tokenUsed, Integer latencyMs, String model, int retryCount,
                   String errorCode, String errorMessage, Timestamp startedAt,
                   Timestamp finishedAt) {
    }
}
