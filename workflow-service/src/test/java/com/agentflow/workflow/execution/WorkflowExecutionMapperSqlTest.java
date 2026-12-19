package com.agentflow.workflow.execution;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.junit.jupiter.api.Test;

/**
 * 执行状态机里 {@code DISPATCH_UNKNOWN} 的 SQL 契约。
 *
 * <p>这个状态只在「派发读超时、引擎可能已收到」时出现。它既不是终态，也不能永远挂着：
 * 看护必须能扫到它，引擎说已开始时能推进，引擎说不认识时能收口。任何一条 SQL 的状态
 * 守卫漏掉它，都会表现为「执行永远停在 DISPATCH_UNKNOWN」——编译和普通投影测试都发现不了。
 */
class WorkflowExecutionMapperSqlTest {

    private static String sql(Class<? extends java.lang.annotation.Annotation> annotation,
                              Class<?> mapper, String method, Class<?>... params) throws Exception {
        Method target = mapper.getMethod(method, params);
        if (annotation == Update.class) {
            Update found = target.getAnnotation(Update.class);
            assertThat(found).as(method + " must stay an @Update").isNotNull();
            return String.join(" ", found.value()).replaceAll("\\s+", " ");
        }
        if (annotation == Insert.class) {
            Insert found = target.getAnnotation(Insert.class);
            assertThat(found).as(method + " must stay an @Insert").isNotNull();
            return String.join(" ", found.value()).replaceAll("\\s+", " ");
        }
        Select found = target.getAnnotation(Select.class);
        assertThat(found).as(method + " must stay a @Select").isNotNull();
        return String.join(" ", found.value()).replaceAll("\\s+", " ");
    }

    @Test
    void staleQueryIncludesDispatchUnknown() throws Exception {
        String sql = sql(Select.class, WorkflowExecutionMapper.class, "findStale",
                java.sql.Timestamp.class, java.sql.Timestamp.class, int.class);
        assertThat(sql).contains("status IN ('PENDING', 'RUNNING', 'DISPATCH_UNKNOWN')");
        assertThat(sql).contains("status IN ('PENDING', 'DISPATCH_UNKNOWN')");
    }

    @Test
    void activeCountIncludesDispatchUnknown() throws Exception {
        String sql = sql(Select.class, WorkflowExecutionMapper.class, "countActive",
                String.class);
        assertThat(sql).contains("'PENDING','RUNNING','DISPATCH_UNKNOWN'");
    }

    @Test
    void projectionCanPromoteDispatchUnknown() throws Exception {
        String running = sql(Update.class, WorkflowExecutionMapper.class, "markRunning",
                String.class, String.class);
        assertThat(running).contains("status IN ('PENDING','DISPATCH_UNKNOWN')");

        String suspended = sql(Update.class, WorkflowExecutionMapper.class, "markSuspended",
                String.class);
        assertThat(suspended).contains("status IN ('RUNNING','DISPATCH_UNKNOWN')");
    }

    @Test
    void dispatchFailureOnlyUpdatesPendingOrUnknownRows() throws Exception {
        String sql = sql(Update.class, WorkflowExecutionMapper.class, "markFailedDispatch",
                String.class, String.class, String.class);
        assertThat(sql).contains("status IN ('PENDING','DISPATCH_UNKNOWN')");
    }

    @Test
    void idempotencyLookupIsScopedByWorkflowAndStoresDigest() throws Exception {
        String lookup = sql(Select.class, WorkflowExecutionMapper.class,
                "findByIdempotency", String.class, String.class, String.class);
        assertThat(lookup).contains("definition_id = #{definitionId}");
        assertThat(lookup).contains("request_digest AS requestDigest");

        String insert = sql(Insert.class,
                WorkflowExecutionMapper.class, "insert",
                WorkflowExecutionMapper.ExecutionRow.class);
        assertThat(insert).contains("request_digest").contains("#{requestDigest}");
    }

    @Test
    void executionRowSelectColumnOrderMatchesRecordFields() throws Exception {
        String findOne = sql(Select.class, WorkflowExecutionMapper.class, "findByIdAndTenant",
                String.class, String.class);
        String findIdem = sql(Select.class, WorkflowExecutionMapper.class, "findByIdempotency",
                String.class, String.class, String.class);
        String list = sql(Select.class, WorkflowExecutionMapper.class, "listByTenant",
                String.class, String.class, String.class, long.class, int.class);
        String stale = sql(Select.class, WorkflowExecutionMapper.class, "findStale",
                java.sql.Timestamp.class, java.sql.Timestamp.class, int.class);
        for (String q : new String[] {findOne, findIdem, list, stale}) {
            assertThat(q.indexOf("trace_id AS traceId"))
                    .isPositive()
                    .isLessThan(q.indexOf("token_budget AS tokenBudget"));
            assertThat(q.indexOf("created_at AS createdAt"))
                    .isPositive()
                    .isLessThan(q.indexOf("request_digest AS requestDigest"));
        }
    }

    @Test
    void migrationRepartitionsIdempotencyIndexAndAddsDigest() throws Exception {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        Path migration = null;
        for (Path candidate = dir; candidate != null; candidate = candidate.getParent()) {
            Path file = candidate.resolve(
                    "db/mysql/migration/V027__execution_idempotency_scope.sql");
            if (Files.isRegularFile(file)) {
                migration = file;
                break;
            }
        }
        assertThat(migration).as("V027 migration must exist").isNotNull();
        String text = Files.readString(migration);
        assertThat(text).contains("request_digest")
                .contains("DROP INDEX uq_we_tenant_idem")
                .contains("uq_we_tenant_def_idem (tenant_id, definition_id, idempotency_key)");
    }

    @Test
    void migrationExtendsStatusEnumWithoutEditingHistory() throws Exception {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        Path migration = null;
        for (Path candidate = dir; candidate != null; candidate = candidate.getParent()) {
            Path file = candidate.resolve(
                    "db/mysql/migration/V024__execution_dispatch_unknown.sql");
            if (Files.isRegularFile(file)) {
                migration = file;
                break;
            }
        }
        assertThat(migration).as("V024 migration must exist").isNotNull();
        assertThat(Files.readString(migration))
                .contains("MODIFY status ENUM(")
                .contains("'DISPATCH_UNKNOWN'")
                .contains("NOT NULL DEFAULT 'PENDING'");
    }
}
