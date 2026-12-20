package com.agentflow.workflow.execution;

import java.util.Map;

/**
 * 执行状态投影的幂等副作用端口（AF3-25）。
 *
 * <p>放在 execution 包由 {@code ProjectorWriter}（projector 包）实现，让看护任务
 * （ExecutionReaper）复用投影器的「创建审批待办 + 撤回待办 + 结算额度」逻辑，
 * 同时避免 execution → projector 的包依赖成环（ArchUnit noPackageCycles）。
 */
public interface ProjectionSideEffects {

    /** 挂起状态幂等副作用：执行置 SUSPENDED + 建审批待办 + 通知审批人。 */
    void ensureGateSuspended(String executionId, String nodeKey, Map<String, Object> payload);

    /** 终态幂等副作用：撤回挂起中的审批待办 + 释放额度预占。 */
    void onTerminalSideEffects(String executionId);
}
