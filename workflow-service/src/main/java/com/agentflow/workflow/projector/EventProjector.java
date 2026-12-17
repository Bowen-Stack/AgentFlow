package com.agentflow.workflow.projector;

import com.agentflow.common.trace.TraceIdContext;
import com.agentflow.workflow.engine.EngineGatewayClient;
import com.agentflow.workflow.lease.LeaderLease;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 事件投影器：轮询引擎全局事件尾读接口，把事件流投影到 MySQL 执行索引表。
 * 游标存 projector_cursor，与投影写入同事务；崩溃后从游标续读，事件幂等重放。
 *
 * <p><b>选主</b>：budget_ledger.accrue 是 {@code calls_used = calls_used + 1} 的累加写入，
 * 若两个副本从同一游标读到同一批事件并各自投影，月度账本可能重复计费（下游
 * budget_ledger_seen 唯一键虽可兜底，但不该把正确性压在兜底上）。投影器因此使用
 * {@link LeaderLease}（MySQL leader_lease 行锁租约，见 DbLeaderLease）选主：每轮先续租/
 * 抢占，只有持有者才拉取并投影；租约 TTL 覆盖多轮轮询，持有者异常退出后 TTL 过期由
 * 其他副本接管。租约判断在数据库侧用数据库时钟完成，不依赖副本本地时钟。
 *
 * <p><b>空间范围</b>：默认 {@code agentflow.projector.space-id} 为空，投影器作为
 * 系统级组件读取全部事件（游标仍是单条全局 projector_cursor）。按 space 分片部署时，
 * 显式配置该值，引擎会把 {@code spaceId} 谓词下推到事件流 SQL，投影器只看到本分片事件。
 */
@Component
public class EventProjector {

    private static final Logger log = LoggerFactory.getLogger(EventProjector.class);
    private static final String LEASE_KEY = "af:projector:leader";
    /** 租约覆盖多轮轮询：本轮异常退出时下一轮仍有机会接管。 */
    private static final Duration LEASE_TTL = Duration.ofSeconds(60);

    private final EngineGatewayClient engine;
    private final ProjectorWriter writer;
    private final LeaderLease lease;
    private final int pageSize;
    /** 非空时把投影范围下推到指定 space；空（默认）为系统级全局投影。 */
    private final String spaceId;

    public EventProjector(EngineGatewayClient engine, ProjectorWriter writer,
                          LeaderLease lease,
                          @Value("${agentflow.engine.poll-interval-ms:500}") int pollIntervalMs,
                          @Value("${agentflow.projector.space-id:}") String spaceId) {
        this.engine = engine;
        this.writer = writer;
        this.lease = lease;
        this.pageSize = 500;
        this.spaceId = spaceId;
    }

    @Scheduled(fixedDelayString = "${agentflow.engine.poll-interval-ms:500}",
            initialDelay = 3000)
    public void poll() {
        // 定时任务没有入站请求，MDC 里没有 traceId：不主动建一个的话，本轮的
        // 日志是 `traceId=`（空），出站 traceparent 每次现生成一个新值，两边对不上，
        // 跨进程排查就断在这里。每轮一个 traceId，日志与出站共用同一个。
        String previous = MDC.get(TraceIdContext.MDC_KEY);
        String traceId = TraceIdContext.generate();
        MDC.put(TraceIdContext.MDC_KEY, traceId);
        try {
            pollOnce();
        } finally {
            if (previous == null) {
                MDC.remove(TraceIdContext.MDC_KEY);
            } else {
                MDC.put(TraceIdContext.MDC_KEY, previous);
            }
        }
    }

    private void pollOnce() {
        if (!lease.hold(LEASE_KEY, LEASE_TTL)) {
            log.debug("projector lease held by another replica; skip this round");
            return;
        }
        try {
            long cursor = writer.currentCursor();
            while (true) {
                EngineGatewayClient.EventsPage page;
                try {
                    page = engine.tailEvents(cursor, pageSize, spaceId);
                } catch (Exception e) {
                    log.debug("engine tail unavailable: {}", e.getMessage());
                    return; // 下一轮再试；游标不动
                }
                if (page == null || page.events() == null || page.events().isEmpty()) {
                    return;
                }
                long next = writer.writeBatch(page.events());
                if (next <= cursor) {
                    // 游标未前进（重复页/写入幂等命中）：立即退出，避免死循环空转
                    log.warn("projector cursor did not advance at seq={}, stop this round", cursor);
                    return;
                }
                log.info("projected events={} cursor={}->{}", page.events().size(), cursor, next);
                cursor = next;
                if (page.events().size() < pageSize) {
                    return;
                }
            }
        } catch (Exception e) {
            log.error("projector poll failed", e);
        }
    }
}
