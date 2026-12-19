package com.agentflow.workflow.trigger;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import org.apache.ibatis.annotations.Select;
import org.junit.jupiter.api.Test;

/** AF3-20：调度扫描必须排除已删除工作流名下的触发器。 */
class WorkflowTriggerMapperSqlTest {

    @Test
    void enabledSchedulesJoinNonDeletedWorkflow() throws Exception {
        Method method = WorkflowTriggerMapper.class.getMethod("listEnabledSchedules");
        Select select = method.getAnnotation(Select.class);
        assertThat(select).isNotNull();
        String sql = String.join(" ", select.value()).replaceAll("\\s+", " ");
        assertThat(sql).contains("JOIN workflow_definition")
                .contains("d.deleted_at IS NULL")
                .contains("t.trigger_type = 'SCHEDULE' AND t.enabled = 1");
    }
}
