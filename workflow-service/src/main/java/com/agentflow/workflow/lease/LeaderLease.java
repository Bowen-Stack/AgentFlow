package com.agentflow.workflow.lease;

import java.time.Duration;

/** 多副本「同一时刻只由一个副本执行后台轮询」的选主租约。 */
public interface LeaderLease {

    /**
     * 获取或续租。持有者是自己时延长过期时间；过期或无人持有时抢占。
     *
     * @return true 表示调用方当前持有租约，可以执行本轮工作
     */
    boolean hold(String key, Duration ttl);

    /** 主动释放（进程正常下线时调用；异常退出依赖 TTL 自然过期）。 */
    default void release(String key) {
    }
}
