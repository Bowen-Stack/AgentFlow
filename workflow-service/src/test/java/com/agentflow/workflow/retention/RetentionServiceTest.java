package com.agentflow.workflow.retention;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/** 保留期任务按天归档/清理，审计默认不清理。 */
class RetentionServiceTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);

    @Test
    void disabledRetentionDoesNothingInRunOnce() {
        RetentionService retention = new RetentionService(jdbc, false, 90, 0, 90, 90, 500);
        Map<String, Object> report = retention.runOnce();
        assertEquals(false, report.get("enabled"));
        assertEquals(0, report.get("executionsArchived"));
        retention.scheduled(); // enabled=false 直接返回
    }

    @Test
    void archiveAndPurgeCountsAreReported() {
        when(jdbc.update(contains("INSERT IGNORE INTO node_execution_archive"), any(Object[].class)))
                .thenReturn(3, 0);
        when(jdbc.update(contains("INSERT IGNORE INTO workflow_execution_archive"), any(Object[].class)))
                .thenReturn(2, 0);
        when(jdbc.update(contains("DELETE FROM node_execution WHERE id IN"), any(Object[].class))).thenReturn(3);
        when(jdbc.update(contains("DELETE FROM workflow_execution WHERE id IN"), any(Object[].class)))
                .thenReturn(2);
        RetentionService retention = new RetentionService(jdbc, true, 90, 0, 90, 90, 10);

        Map<String, Object> report = retention.runOnce();

        assertEquals(3, report.get("nodesArchived"));
        assertEquals(2, report.get("executionsArchived"));
        assertEquals(3, report.get("nodesDeleted"));
        assertEquals(2, report.get("executionsDeleted"));
        assertEquals(0, report.get("auditDeleted"));
        assertEquals(0, report.get("archiveNodesDeleted"));
        assertEquals(0, report.get("archiveExecutionsDeleted"));
    }

    @Test
    void onlineDeleteJoinsArchiveWithOnlineTableSoBatchesAdvance() {
        when(jdbc.update(contains("INSERT IGNORE INTO node_execution_archive"), any(Object[].class))).thenReturn(0);
        when(jdbc.update(contains("INSERT IGNORE INTO workflow_execution_archive"), any(Object[].class))).thenReturn(0);
        when(jdbc.update(contains("DELETE FROM node_execution WHERE id IN"), any(Object[].class))).thenReturn(0);
        when(jdbc.update(contains("DELETE FROM workflow_execution WHERE id IN"), any(Object[].class))).thenReturn(0);
        when(jdbc.update(contains("DELETE FROM node_execution_archive WHERE archived_at <"), any(Object[].class))).thenReturn(0);
        when(jdbc.update(contains("DELETE FROM workflow_execution_archive WHERE archived_at <"), any(Object[].class))).thenReturn(0);
        RetentionService retention = new RetentionService(jdbc, true, 90, 0, 90, 90, 180, 10);
        retention.runOnce();
        org.mockito.Mockito.verify(jdbc).update(contains("a JOIN node_execution o ON o.id = a.id"), org.mockito.ArgumentMatchers.<Object[]>any());
        org.mockito.Mockito.verify(jdbc).update(contains("a JOIN workflow_execution o ON o.id = a.id"), org.mockito.ArgumentMatchers.<Object[]>any());
    }

    @Test
    void auditPurgeBlockedByAppendOnlyTriggerIsSwallowed() {
        when(jdbc.update(contains("INSERT IGNORE INTO node_execution_archive"), any(Object[].class)))
                .thenReturn(0);
        when(jdbc.update(contains("INSERT IGNORE INTO workflow_execution_archive"), any(Object[].class)))
                .thenReturn(0);
        when(jdbc.update(contains("DELETE FROM node_execution WHERE id IN"), any(Object[].class))).thenReturn(0);
        when(jdbc.update(contains("DELETE FROM workflow_execution WHERE id IN"), any(Object[].class)))
                .thenReturn(0);
        when(jdbc.update(contains("DELETE FROM audit_event"), any(Object[].class)))
                .thenThrow(new RuntimeException("AUD-APPENDONLY-001"));
        RetentionService retention = new RetentionService(jdbc, true, 0, 30, 90, 90, 10);

        Map<String, Object> report = retention.runOnce();

        assertEquals(0, report.get("auditDeleted"));
        assertTrue((Boolean) report.get("eventsHandledByEngine"));
    }
}