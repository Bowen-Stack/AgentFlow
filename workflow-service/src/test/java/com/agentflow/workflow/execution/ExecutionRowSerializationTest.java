package com.agentflow.workflow.execution;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/** 请求摘要只用于幂等冲突判定，不暴露到执行查询接口。 */
class ExecutionRowSerializationTest {

    @Test
    void requestDigestIsNotSerializedInApiResponses() throws Exception {
        var row = new WorkflowExecutionMapper.ExecutionRow(1L, "exec-1", "def-1", "ver-1",
                "tenant-a", "user-1", "RUNNING", "idem-1", "t", null, null, null, 0, 0,
                null, null, null, null, "a".repeat(64));
        String json = new ObjectMapper().writeValueAsString(row);
        assertFalse(json.contains("requestDigest"), json);
        assertTrue(json.contains("idempotencyKey"));
    }
}
