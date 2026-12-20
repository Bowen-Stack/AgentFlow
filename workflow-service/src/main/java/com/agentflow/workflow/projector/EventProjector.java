package com.agentflow.workflow.projector;

import com.agentflow.common.trace.TraceIdContext;
import com.agentflow.workflow.engine.EngineGatewayClient;
import com.agentflow.workflow.lease.LeaderLease;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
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
    /** 单轮最多读取的页数：事件积压时给调度线程一个确定的上界，下一轮继续追。 */
    private final int maxBatchesPerPoll;
    /** 单轮最长耗时（毫秒）：与页数上限共同防止投影独占调度线程。 */
    private final long maxPollDurationMs;
    /** 非空时把投影范围下推到指定 space；空（默认）为系统级全局投影。 */
    private final String spaceId;
    /** 投影可观测性：事件积压延迟（秒）与是否疑似仍有积压（整页命中）。 */
    private final AtomicLong lagSeconds = new AtomicLong(0);
    private final AtomicLong backlogSuspected = new AtomicLong(0);
    private final AtomicLong lastSuccessEpochSeconds = new AtomicLong(0);
    private final Counter projectedEvents;
    private final Counter pollErrors;
    private final Counter leaderSkips;

    @Autowired
    public EventProjector(EngineGatewayClient engine, ProjectorWriter writer,
                          LeaderLease lease,
                          @Value("${agentflow.engine.poll-interval-ms:500}") int pollIntervalMs,
                          @Value("${agentflow.projector.space-id:}") String spaceId,
                          MeterRegistry meters,
                          @Value("${agentflow.engine.projector-max-batches:10}")
                          int maxBatchesPerPoll,
                          @Value("${agentflow.engine.projector-max-duration-ms:5000}")
                          long maxPollDurationMs) {
        this.engine = engine;
        this.writer = writer;
        this.lease = lease;
        this.pageSize = 500;
        this.maxBatchesPerPoll = Math.max(1, maxBatchesPerPoll);
        this.maxPollDurationMs = Math.max(1L, maxPollDurationMs);
        this.spaceId = spaceId;
        String tag = spaceId == null || spaceId.isBlank() ? "global" : spaceId;
        this.projectedEvents = Counter.builder("af_projector_projected_events_total")
                .tag("space", tag).register(meters);
        this.pollErrors = Counter.builder("af_projector_poll_errors_total")
                .tag("space", tag).register(meters);
        this.leaderSkips = Counter.builder("af_projector_leader_skips_total")
                .tag("space", tag).register(meters);
        Gauge.builder("af_projector_lag_seconds", lagSeconds, AtomicLong::get)
                .description("Age of the latest event processed by the projector")
                .tag("space", tag).register(meters);
        Gauge.builder("af_projector_backlog_suspected", backlogSuspected, AtomicLong::get)
                .description("1 when the last poll read a full page (more events likely pending)")
                .tag("space", tag).register(meters);
        Gauge.builder("af_projector_last_success_timestamp_seconds",
                        lastSuccessEpochSeconds, AtomicLong::get)
                .description("Epoch seconds of the last successful projector poll")
                .tag("space", tag).register(meters);
    }

    /** 兼容既有单测：无外部注册表时使用进程私有 SimpleMeterRegistry。 */
    EventProjector(EngineGatewayClient engine, ProjectorWriter writer, LeaderLease lease,
                   int pollIntervalMs, String spaceId) {
        this(engine, writer, lease, pollIntervalMs, spaceId, new SimpleMeterRegistry());
    }

    /** 测试构造：默认单轮上限。 */
    EventProjector(EngineGatewayClient engine, ProjectorWriter writer, LeaderLease lease,
                   int pollIntervalMs, String spaceId, MeterRegistry meters) {
        this(engine, writer, lease, pollIntervalMs, spaceId, meters, 10, 5_000);
    }

    @Scheduled(scheduler = "projectorTaskScheduler",
            fixedDelayString = "${agentflow.engine.poll-interval-ms:500}",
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
            leaderSkips.increment();
            log.debug("projector lease held by another replica; skip this round");
            return;
        }
        try {
            long cursor = writer.currentCursor();
            long startedNanos = System.nanoTime();
            int batches = 0;
            while (true) {
                if (batches >= maxBatchesPerPoll
                        || (batches > 0 && elapsedMs(startedNanos) >= maxPollDurationMs)) {
                    backlogSuspected.set(1);
                    log.debug("projector poll cap reached: batches={} elapsedMs={}",
                            batches, elapsedMs(startedNanos));
                    return;
                }
                EngineGatewayClient.EventsPage page;
                try {
                    page = engine.tailEvents(cursor, pageSize, spaceId);
                } catch (Exception e) {
                    pollErrors.increment();
                    log.debug("engine tail unavailable: {}", e.getMessage());
                    return; // 下一轮再试；游标不动
                }
                if (page == null || page.events() == null || page.events().isEmpty()) {
                    // 追平：积压延迟归零，不存在“疑似有更多积压”
                    lagSeconds.set(0);
                    backlogSuspected.set(0);
                    lastSuccessEpochSeconds.set(Instant.now().getEpochSecond());
                    return;
                }
                // 租约续期 + 代次校验：每批写入前重新确认自己仍持有租约。
                // 长轮询跨过 TTL 或另一副本接管后，本副本立即停手，不再写游标/状态。
                if (batches > 0 && !lease.hold(LEASE_KEY, LEASE_TTL)) {
                    leaderSkips.increment();
                    log.info("projector lease lost before batch {}; stop this round", batches);
                    return;
                }
                long next = writer.writeBatch(page.events());
                batches++;
                if (next <= cursor) {
                    // 游标未前进（重复页/写入幂等命中）：立即退出，避免死循环空转
                    log.warn("projector cursor did not advance at seq={}, stop this round", cursor);
                    return;
                }
                projectedEvents.increment(page.events().size());
                backlogSuspected.set(page.events().size() >= pageSize ? 1 : 0);
                updateLag(page.events());
                lastSuccessEpochSeconds.set(Instant.now().getEpochSecond());
                log.info("projected events={} cursor={}->{}", page.events().size(), cursor, next);
                cursor = next;
                if (page.events().size() < pageSize) {
                    return;
                }
            }
        } catch (Exception e) {
            pollErrors.increment();
            log.error("projector poll failed", e);
        }
    }

    private static long elapsedMs(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000L;
    }

    /** 最新已处理事件的时间与当前时间的差（秒）；解析失败时保持上一次值。 */
    private void updateLag(java.util.List<EngineGatewayClient.EngineEvent> events) {
        String createdAt = events.get(events.size() - 1).createdAt();
        if (createdAt == null || createdAt.isBlank()) {
            return;
        }
        try {
            long age = Duration.between(OffsetDateTime.parse(createdAt).toInstant(), Instant.now())
                    .toSeconds();
            lagSeconds.set(Math.max(0, age));
        } catch (RuntimeException ignored) {
            // 时间格式异常不阻断投影；下一次成功轮询会刷新该指标
        }
    }
}
