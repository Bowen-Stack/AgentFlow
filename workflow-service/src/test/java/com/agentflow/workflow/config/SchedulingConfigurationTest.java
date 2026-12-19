package com.agentflow.workflow.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.agentflow.workflow.audit.AuditOutboxRelay;
import com.agentflow.workflow.projector.EventProjector;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** AF3-05：审计投递与事件投影必须跑在彼此独立的调度线程上。 */
class SchedulingConfigurationTest {

    @Test
    void blockingAuditTaskDoesNotStarveProjectorScheduler() throws Exception {
        SchedulingConfiguration config = new SchedulingConfiguration();
        ThreadPoolTaskScheduler audit = config.auditTaskScheduler(2);
        ThreadPoolTaskScheduler projector = config.projectorTaskScheduler(2);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            audit.execute(() -> {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();

            CountDownLatch projected = new CountDownLatch(1);
            projector.execute(projected::countDown);
            assertThat(projected.await(1, TimeUnit.SECONDS))
                    .as("投影调度器不能被阻塞的审计投递拖住").isTrue();
        } finally {
            release.countDown();
            audit.shutdown();
            projector.shutdown();
        }
    }

    @Test
    void scheduledTasksDeclareSeparateSchedulers() throws Exception {
        Scheduled relay = AuditOutboxRelay.class.getMethod("relay").getAnnotation(Scheduled.class);
        Scheduled poll = EventProjector.class.getMethod("poll").getAnnotation(Scheduled.class);
        assertNotNull(relay);
        assertNotNull(poll);
        assertThat(relay.scheduler()).isEqualTo("auditTaskScheduler");
        assertThat(poll.scheduler()).isEqualTo("projectorTaskScheduler");
        assertThat(relay.scheduler()).isNotEqualTo(poll.scheduler());
    }

    @Test
    void defaultSchedulerPoolIsConfigurableAndMultipleThreads() {
        SchedulingConfiguration config = new SchedulingConfiguration();
        ThreadPoolTaskScheduler scheduler = config.taskScheduler(8, "af-sched-");
        try {
            assertThat(scheduler.getScheduledThreadPoolExecutor().getCorePoolSize())
                    .isGreaterThanOrEqualTo(2);
        } finally {
            scheduler.shutdown();
        }
    }
}
