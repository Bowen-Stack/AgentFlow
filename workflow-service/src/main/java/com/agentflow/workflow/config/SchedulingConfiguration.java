package com.agentflow.workflow.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * 后台调度线程池：审计投递与事件投影各自独占调度器，互不抢占。
 *
 * <p>默认 {@code @EnableScheduling} 只创建一个线程；审计 relay 在 MQ 不可达时会同步等待
 * 连接/发送超时，单线程下投影器无法运行，执行状态写回延迟可达数十秒。这里显式拆分：
 * <ul>
 *   <li>{@code auditTaskScheduler}：审计 outbox relay / 水位报告 / 清理；</li>
 *   <li>{@code projectorTaskScheduler}：事件投影轮询；</li>
 *   <li>{@code taskScheduler}：其余定时任务（触发扫描、看护、评测等）的共享池。</li>
 * </ul>
 */
@Configuration
public class SchedulingConfiguration {

    @Bean(name = "taskScheduler")
    @Primary
    public ThreadPoolTaskScheduler taskScheduler(
            @Value("${spring.task.scheduling.pool.size:4}") int poolSize,
            @Value("${spring.task.scheduling.thread-name-prefix:af-sched-}") String prefix) {
        return createScheduler("af-" + prefix, poolSize);
    }

    @Bean(name = "auditTaskScheduler")
    public ThreadPoolTaskScheduler auditTaskScheduler(
            @Value("${agentflow.scheduling.audit-pool-size:2}") int poolSize) {
        return createScheduler("af-audit-sched-", poolSize);
    }

    @Bean(name = "projectorTaskScheduler")
    public ThreadPoolTaskScheduler projectorTaskScheduler(
            @Value("${agentflow.scheduling.projector-pool-size:2}") int poolSize) {
        return createScheduler("af-projector-sched-", poolSize);
    }

    private static ThreadPoolTaskScheduler createScheduler(String prefix, int poolSize) {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(Math.max(1, poolSize));
        scheduler.setThreadNamePrefix(prefix);
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(10);
        scheduler.initialize();
        return scheduler;
    }
}
