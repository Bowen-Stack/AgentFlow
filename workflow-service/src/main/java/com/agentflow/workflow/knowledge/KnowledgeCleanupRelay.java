package com.agentflow.workflow.knowledge;

import com.agentflow.workflow.engine.EngineGatewayClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 知识库向量清理 outbox relay（AF3-16）。
 *
 * <p>删除文档/知识库时在同一事务里写一条 outbox；本任务按退避调用引擎清理接口
 * （POST /engine/internal/knowledge/vectors/delete），失败重试直到成功或达到上限（默认 10 次，
 * 之后状态置 FAILED 可在管理端手动重试）。清理接口是幂等的：重复投递不会误删其它数据。
 */
@Component
public class KnowledgeCleanupRelay {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeCleanupRelay.class);

    private final KnowledgeCleanupMapper outbox;
    private final EngineGatewayClient engine;
    private final int batchSize;
    private final int maxAttempts;

    public KnowledgeCleanupRelay(
            KnowledgeCleanupMapper outbox, EngineGatewayClient engine,
            @Value("${agentflow.knowledge.cleanup-batch:20}") int batchSize,
            @Value("${agentflow.knowledge.cleanup-max-attempts:10}") int maxAttempts) {
        this.outbox = outbox;
        this.engine = engine;
        this.batchSize = Math.max(1, batchSize);
        this.maxAttempts = Math.max(1, maxAttempts);
    }

    @Scheduled(fixedDelayString = "${agentflow.knowledge.cleanup-interval-ms:5000}",
            initialDelayString = "${agentflow.knowledge.cleanup-initial-delay-ms:8000}")
    public void relay() {
        int sent = 0;
        int failed = 0;
        try {
            for (var row : outbox.findDue(batchSize)) {
                try {
                    engine.deleteKnowledgeVectors(row.tenantId(), row.kbId(), row.documentId());
                    outbox.markDone(row.id());
                    sent++;
                } catch (Exception e) {
                    int attempts = row.attempts() + 1;
                    int delay = Math.min(300, 5 * (1 << Math.min(attempts, 6)));
                    outbox.markRetry(row.id(), maxAttempts, delay, truncate(e.toString()));
                    failed++;
                    log.warn("knowledge cleanup failed id={} kb={} doc={} attempt={}: {}",
                            row.id(), row.kbId(), row.documentId(), attempts, e.toString());
                }
            }
        } catch (RuntimeException e) {
            log.warn("knowledge cleanup relay scan failed: {}", e.toString());
        }
        if (sent > 0 || failed > 0) {
            log.debug("knowledge cleanup relay sent={} failed={}", sent, failed);
        }
    }

    private static String truncate(String value) {
        return value.length() <= 500 ? value : value.substring(0, 500);
    }
}