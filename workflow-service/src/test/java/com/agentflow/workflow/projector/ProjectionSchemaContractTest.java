package com.agentflow.workflow.projector;

import static org.assertj.core.api.Assertions.assertThat;

import com.agentflow.workflow.execution.BudgetLedgerSeenMapper;
import com.agentflow.workflow.execution.NodeExecutionMapper;
import com.agentflow.workflow.execution.ProjectorCursorMapper;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.ibatis.annotations.Insert;
import org.junit.jupiter.api.Test;

/**
 * 投影幂等的 schema 契约：PG 事件流重放时，MySQL 侧必须靠下面的约束与语句做到「不重复计费」。
 *
 * <p>这些性质一旦被改掉（删唯一键、把 INSERT IGNORE 改成 INSERT、去掉 ON DUPLICATE KEY），
 * 编译与其余单测都不会报错，只会在崩溃恢复后表现为「一次执行扣两次额度」。
 * 本测试同时锁定迁移文件与 Mapper 注解两侧，缺任何一侧都不成立。
 */
class ProjectionSchemaContractTest {

    private static String migration(String name) throws Exception {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (Path candidate = dir; candidate != null; candidate = candidate.getParent()) {
            Path file = candidate.resolve("db/mysql/migration/" + name);
            if (Files.isRegularFile(file)) {
                return Files.readString(file);
            }
        }
        throw new AssertionError("cannot locate db/mysql/migration/" + name + " from " + dir);
    }

    private static String sql(Class<?> mapper, String method, Class<?>... params) throws Exception {
        Method target = mapper.getMethod(method, params);
        Insert insert = target.getAnnotation(Insert.class);
        assertThat(insert).as(method + " must stay a @Insert").isNotNull();
        return String.join(" ", insert.value()).replaceAll("\\s+", " ");
    }

    @Test
    void budgetLedgerClaimIsInsertIgnoreKeyedByEventSeq() throws Exception {
        String sql = sql(BudgetLedgerSeenMapper.class, "claim", long.class, String.class);
        assertThat(sql).startsWith("INSERT IGNORE INTO budget_ledger_seen");
        assertThat(sql).contains("event_seq");
        // 表侧的唯一键是 INSERT IGNORE 真正生效的前提
        assertThat(migration("V021__budget_ledger_idem.sql"))
                .contains("CREATE TABLE IF NOT EXISTS budget_ledger_seen")
                .contains("PRIMARY KEY (event_seq)");
    }

    @Test
    void nodeProjectionUpsertsOnTheUniqueKey() throws Exception {
        String sql = sql(NodeExecutionMapper.class, "upsert",
                Class.forName("com.agentflow.workflow.execution.NodeExecutionMapper$NodeRow"));
        assertThat(sql).contains("INSERT INTO node_execution").contains("ON DUPLICATE KEY UPDATE");
        assertThat(migration("V003__execution.sql"))
                .contains("UNIQUE KEY uq_ne_exec_node_attempt (execution_id, node_key, attempt)");
    }

    @Test
    void executionProjectionKeepsIdempotencyAndSingleCursor() throws Exception {
        assertThat(migration("V003__execution.sql"))
                .contains("UNIQUE KEY uq_we_tenant_idem (tenant_id, idempotency_key)");
        assertThat(migration("V004__governance.sql"))
                .contains("CREATE TABLE projector_cursor")
                .contains("PRIMARY KEY (projector)");
    }

    @Test
    void projectorCursorIsKeyedByProjectorName() throws Exception {
        // 游标推进与投影写入同事务：游标必须按 projector 名唯一，否则两个分片互相覆盖；
        // GREATEST 保证游标永不回退（回退会把已投影事件重新投影一遍，触发重复计费）。
        String sql = sql(ProjectorCursorMapper.class, "upsert", String.class, long.class);
        assertThat(sql).contains("projector_cursor").contains("last_seq")
                .contains("GREATEST(last_seq, VALUES(last_seq))");
        assertThat(migration("V004__governance.sql")).contains("PRIMARY KEY (projector)");
    }
}
