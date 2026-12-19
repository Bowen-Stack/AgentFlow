package com.agentflow.workflow.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import org.apache.ibatis.annotations.Update;
import org.junit.jupiter.api.Test;

/** 草稿保存 SQL 契约：If-Match 期望值必须落到 UPDATE 的 WHERE 条件里。 */
class WorkflowDefinitionMapperSqlTest {

    private static String saveDraftSql() throws Exception {
        Method target = WorkflowDefinitionMapper.class.getMethod("updateDraft",
                String.class, String.class, String.class, String.class, String.class);
        Update update = target.getAnnotation(Update.class);
        assertThat(update).isNotNull();
        return String.join(" ", update.value()).replaceAll("\\s+", " ");
    }

    @Test
    void conditionalUpdateGuardsOnDraftChecksumOnlyWhenExpectedProvided() throws Exception {
        String sql = saveDraftSql();
        assertThat(sql).contains("<if test='expectedChecksum != null'>");
        assertThat(sql).contains("AND draft_checksum = #{expectedChecksum}");
        assertThat(sql).contains("WHERE id = #{id} AND tenant_id = #{tenantId}");
        assertThat(sql).contains("deleted_at IS NULL");
    }
}
