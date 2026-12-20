package com.agentflow.workflow.workflow;

/**
 * 删除工作流时需要清理的关联缓存端口。
 *
 * <p>放在 workflow 包、由 execution 包的 {@code CanaryService} 实现，避免
 * workflow → execution 的反向依赖成环（ArchUnit noPackageCycles）。
 */
public interface WorkflowCacheInvalidator {

    /** 清理该工作流的灰度路由配置缓存。 */
    void clear(String definitionId);
}
