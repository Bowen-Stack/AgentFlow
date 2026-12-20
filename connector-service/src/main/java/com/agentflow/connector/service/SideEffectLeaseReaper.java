package com.agentflow.connector.service;

import com.agentflow.connector.domain.ConnectorRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 外部调用在途租约回收（AF3-19）。
 *
 * <p>每 30 秒把 {@code connector_side_effect} 中租约已过期的 IN_PROGRESS 记录原子置为
 * UNKNOWN（结果未知，禁止自动重放），避免进程崩溃后同一 callId 永久被拒。
 */
@Component
public class SideEffectLeaseReaper {

    private static final Logger log = LoggerFactory.getLogger(SideEffectLeaseReaper.class);

    private final ConnectorRepository repo;
    private final int batch;

    public SideEffectLeaseReaper(ConnectorRepository repo,
                                 @Value("${agentflow.connector.side-effect-reap-batch:100}")
                                 int batch) {
        this.repo = repo;
        this.batch = Math.max(1, batch);
    }

    @Scheduled(fixedDelayString = "${agentflow.connector.side-effect-reap-interval-ms:30000}",
            initialDelayString = "${agentflow.connector.side-effect-reap-initial-delay-ms:10000}")
    public void reap() {
        try {
            int expired = repo.expireStaleInProgressBatch(batch);
            if (expired > 0) {
                log.warn("expired {} in-flight connector side-effect lease(s) -> UNKNOWN", expired);
            }
        } catch (RuntimeException e) {
            log.warn("side-effect lease reap failed: {}", e.toString());
        }
    }
}