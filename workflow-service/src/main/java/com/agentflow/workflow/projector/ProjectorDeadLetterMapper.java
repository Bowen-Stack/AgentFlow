package com.agentflow.workflow.projector;

import com.agentflow.workflow.engine.EngineGatewayClient.EngineEvent;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

/** 投影死信（V030）：单条事件投影失败时保留原始事件与原因，游标继续前进。 */
@Mapper
public interface ProjectorDeadLetterMapper {

    @Insert("INSERT INTO projector_dead_letter (event_seq, execution_id, event_type, node_key,"
            + " payload_json, error_message, attempts, last_failed_at)"
            + " VALUES (#{seq}, #{executionId}, #{eventType}, #{nodeKey}, #{payloadJson},"
            + " #{error}, 1, NOW(3))"
            + " ON DUPLICATE KEY UPDATE attempts = attempts + 1,"
            + " error_message = VALUES(error_message), last_failed_at = NOW(3)")
    int upsert(EngineEvent event, String payloadJson, String error);
}