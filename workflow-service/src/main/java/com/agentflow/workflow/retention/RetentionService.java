package com.agentflow.workflow.retention;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 数据保留期与归档清理（AF3-38）。
 *
 * <p>执行索引（workflow_execution）与节点索引（node_execution）超过保留期后，先把终态
 * 执行与节点写入归档表（*_archive，字段完整保留），再从在线表删除；默认保留 90 天，
 * 配置 0 表示不清理。审计记录默认永久保留（audit-days=0，只提供配置；开启还需要 DBA
 * 先移除 append-only 触发器并授予 DELETE，否则这里只会告警不会成功删除，保持保守）。
 *
 * <p>引擎侧事件（PG execution_event）与节点 I/O 由 engine-api 持有：本服务暴露
 * {@code event-days} / {@code node-io-days} 配置并记录在报告中，清理逻辑需引擎侧实现
 * （引擎已有 V005 event_archive）；本服务不会跨库删除。
 */
@Service
public class RetentionService {

    private static final Logger log = LoggerFactory.getLogger(RetentionService.class);
    private static final String TERMINAL =
            "('SUCCEEDED','FAILED','CANCELLED','TIMED_OUT')";

    private final JdbcTemplate jdbc;
    private final boolean enabled;
    private final int executionDays;
    private final int auditDays;
    private final int eventDays;
    private final int nodeIoDays;
    private final int batchSize;
    private volatile boolean auditCleanupWarned;

    public RetentionService(
            JdbcTemplate jdbc,
            @Value("${agentflow.retention.enabled:true}") boolean enabled,
            @Value("${agentflow.retention.execution-days:90}") int executionDays,
            @Value("${agentflow.retention.audit-days:0}") int auditDays,
            @Value("${agentflow.retention.event-days:90}") int eventDays,
            @Value("${agentflow.retention.node-io-days:90}") int nodeIoDays,
            @Value("${agentflow.retention.batch-size:500}") int batchSize) {
        this.jdbc = jdbc;
        this.enabled = enabled;
        this.executionDays = Math.max(0, executionDays);
        this.auditDays = Math.max(0, auditDays);
        this.eventDays = Math.max(0, eventDays);
        this.nodeIoDays = Math.max(0, nodeIoDays);
        this.batchSize = Math.max(10, batchSize);
    }

    @Scheduled(cron = "${agentflow.retention.cron:0 15 3 * * *}")
    public void scheduled() {
        if (!enabled) {
            return;
        }
        try {
            Map<String, Object> report = runOnce();
            log.info("retention sweep finished: {}", report);
        } catch (RuntimeException e) {
            log.warn("retention sweep failed: {}", e.toString());
        }
    }

    /** 执行一轮归档/清理，返回各步骤计数（也供管理端手动触发）。 */
    public Map<String, Object> runOnce() {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("enabled", enabled);
        report.put("executionDays", executionDays);
        report.put("auditDays", auditDays);
        report.put("eventDays", eventDays);
        report.put("nodeIoDays", nodeIoDays);
        report.put("eventsHandledByEngine", true);
        if (executionDays > 0) {
            Timestamp cutoff = Timestamp.from(Instant.now().minus(executionDays, ChronoUnit.DAYS));
            report.put("nodesArchived", archiveNodes(cutoff));
            report.put("executionsArchived", archiveExecutions(cutoff));
            report.put("nodesDeleted", deleteArchivedNodes());
            report.put("executionsDeleted", deleteArchivedExecutions());
        } else {
            report.put("nodesArchived", 0);
            report.put("executionsArchived", 0);
            report.put("nodesDeleted", 0);
            report.put("executionsDeleted", 0);
        }
        report.put("auditDeleted", auditDays > 0 ? purgeAudit(auditDays) : 0);
        return report;
    }

    private int archiveNodes(Timestamp cutoff) {
        int total = 0;
        for (int round = 0; round < 200; round++) {
            int n = jdbc.update("INSERT IGNORE INTO node_execution_archive"
                    + " (seq, id, execution_id, node_key, display_order, status, attempt,"
                    + " input_digest, output_digest, token_used, latency_ms, model,"
                    + " retry_count, error_code, error_message, started_at, finished_at,"
                    + " created_at)"
                    + " SELECT n.seq, n.id, n.execution_id, n.node_key, n.display_order,"
                    + " n.status, n.attempt, n.input_digest, n.output_digest, n.token_used,"
                    + " n.latency_ms, n.model, n.retry_count, n.error_code, n.error_message,"
                    + " n.started_at, n.finished_at, n.created_at"
                    + " FROM node_execution n JOIN workflow_execution e ON e.id = n.execution_id"
                    + " WHERE e.status IN " + TERMINAL + " AND e.created_at < ?"
                    + " AND NOT EXISTS (SELECT 1 FROM node_execution_archive a WHERE a.id = n.id)"
                    + " ORDER BY n.seq LIMIT ?", cutoff, batchSize);
            total += n;
            if (n < batchSize) {
                break;
            }
        }
        return total;
    }

    private int archiveExecutions(Timestamp cutoff) {
        int total = 0;
        for (int round = 0; round < 200; round++) {
            int n = jdbc.update("INSERT IGNORE INTO workflow_execution_archive"
                    + " (seq, id, definition_id, version_id, tenant_id, triggered_by, status,"
                    + " idempotency_key, trace_id, token_budget, max_steps, deadline_at,"
                    + " token_used, steps_used, error_code, started_at, finished_at,"
                    + " created_at, request_digest)"
                    + " SELECT e.seq, e.id, e.definition_id, e.version_id, e.tenant_id,"
                    + " e.triggered_by, e.status, e.idempotency_key, e.trace_id, e.token_budget,"
                    + " e.max_steps, e.deadline_at, e.token_used, e.steps_used, e.error_code,"
                    + " e.started_at, e.finished_at, e.created_at, e.request_digest"
                    + " FROM workflow_execution e"
                    + " WHERE e.status IN " + TERMINAL + " AND e.created_at < ?"
                    + " AND NOT EXISTS (SELECT 1 FROM workflow_execution_archive a"
                    + " WHERE a.id = e.id)"
                    + " ORDER BY e.seq LIMIT ?", cutoff, batchSize);
            total += n;
            if (n < batchSize) {
                break;
            }
        }
        return total;
    }

    private int deleteArchivedNodes() {
        int removed = 0;
        for (int round = 0; round < 200; round++) {
            // MySQL 不支持 LIMIT 出现在 IN 子查询里：再包一层派生表限定批次
            int n = jdbc.update("DELETE FROM node_execution WHERE id IN"
                    + " (SELECT id FROM (SELECT id FROM node_execution_archive LIMIT ?)"
                    + " AS doomed)", batchSize);
            removed += n;
            if (n < batchSize) {
                break;
            }
        }
        return removed;
    }

    private int deleteArchivedExecutions() {
        int removed = 0;
        for (int round = 0; round < 200; round++) {
            int n = jdbc.update("DELETE FROM workflow_execution WHERE id IN"
                    + " (SELECT id FROM (SELECT id FROM workflow_execution_archive LIMIT ?)"
                    + " AS doomed)", batchSize);
            removed += n;
            if (n < batchSize) {
                break;
            }
        }
        return removed;
    }

    /**
     * 审计保留期（默认 0 = 不清理）。开启需要先由 DBA 移除 trg_ae_no_delete 触发器并授予
     * DELETE 权限；否则审计的 append-only 设计会拒绝删除，这里只记录一次告警，不会破坏审计。
     */
    private int purgeAudit(int days) {
        Timestamp cutoff = Timestamp.from(Instant.now().minus(days, ChronoUnit.DAYS));
        try {
            int removed = 0;
            for (int round = 0; round < 200; round++) {
                int n = jdbc.update("DELETE FROM audit_event WHERE occurred_at IS NOT NULL"
                        + " AND occurred_at < ? ORDER BY occurred_at LIMIT ?", cutoff, batchSize);
                removed += n;
                if (n < batchSize) {
                    break;
                }
            }
            return removed;
        } catch (RuntimeException e) {
            if (!auditCleanupWarned) {
                auditCleanupWarned = true;
                log.warn("audit retention purge blocked (append-only trigger/grant); "
                        + "run DBA steps described in docs/03-operations/retention.md: {}",
                        e.toString());
            }
            return 0;
        }
    }
}