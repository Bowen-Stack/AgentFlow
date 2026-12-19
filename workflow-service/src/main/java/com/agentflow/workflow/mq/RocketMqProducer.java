package com.agentflow.workflow.mq;

import java.util.Map;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.message.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 共享 MQ 生产者：一个实例发多个 topic（审计、裁决…）。
 *
 * <p>懒启动 + 失败自愈：broker 没起来不应该连带服务起不来。生产者创建后跨调用复用，
 * 发送失败<strong>不销毁</strong>生产者（销毁再重建会把一次 broker 抖动放大成每行一次建连，
 * 拖死投递循环）；同一次 send 内按退避重试有限次数，仍失败则如实上抛，由上层 outbox
 * 按下一条记录的 next_attempt_at 退避重投。
 */
@Component
public class RocketMqProducer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RocketMqProducer.class);

    @FunctionalInterface
    interface ProducerFactory {
        DefaultMQProducer create(String group);
    }

    private final String namesrv;
    private final String group;
    private final int sendTimeoutMs;
    private final int maxSendAttempts;
    private final long retryBackoffMs;
    private final long maxBackoffMs;
    private final ProducerFactory factory;
    private volatile DefaultMQProducer producer;

    @Autowired
    public RocketMqProducer(
            @Value("${agentflow.rocketmq.namesrv:127.0.0.1:9876}") String namesrv,
            @Value("${agentflow.rocketmq.producer-group:af-workflow-producer}") String group,
            @Value("${agentflow.rocketmq.send-timeout-ms:3000}") int sendTimeoutMs,
            @Value("${agentflow.rocketmq.max-send-attempts:2}") int maxSendAttempts,
            @Value("${agentflow.rocketmq.retry-backoff-ms:200}") long retryBackoffMs,
            @Value("${agentflow.rocketmq.max-backoff-ms:5000}") long maxBackoffMs) {
        this(namesrv, group, sendTimeoutMs, maxSendAttempts, retryBackoffMs, maxBackoffMs,
                DefaultMQProducer::new);
    }

    /** 兼容既有构造（非 Spring 调用方 / 单测）。 */
    public RocketMqProducer(String namesrv, String group) {
        this(namesrv, group, 3_000, 2, 200L, 5_000L, DefaultMQProducer::new);
    }

    RocketMqProducer(String namesrv, String group, int sendTimeoutMs, int maxSendAttempts,
                     long retryBackoffMs, long maxBackoffMs, ProducerFactory factory) {
        this.namesrv = namesrv;
        this.group = group;
        this.sendTimeoutMs = Math.max(100, sendTimeoutMs);
        this.maxSendAttempts = Math.max(1, maxSendAttempts);
        this.retryBackoffMs = Math.max(0L, retryBackoffMs);
        this.maxBackoffMs = Math.max(this.retryBackoffMs, maxBackoffMs);
        this.factory = factory;
    }

    public void send(String topic, String key, byte[] body,
                     Map<String, String> properties) throws Exception {
        Message message = new Message(topic, body);
        if (key != null) {
            message.setKeys(key);
        }
        if (properties != null) {
            properties.forEach((k, v) -> {
                if (v != null) {
                    message.putUserProperty(k, v);
                }
            });
        }
        Exception last = null;
        for (int attempt = 1; attempt <= maxSendAttempts; attempt++) {
            try {
                DefaultMQProducer current = ensureProducer();
                current.send(message);
                return;
            } catch (Exception e) {
                last = e;
                if (attempt < maxSendAttempts) {
                    sleepBackoff(attempt);
                }
            }
        }
        // 不 shutdown：保留已创建的生产者，下一次发送复用同一 TCP/路由缓存。
        log.warn("mq send failed after {} attempt(s) namesrv={} topic={}: {}",
                maxSendAttempts, namesrv, topic, last == null ? "unknown" : last.toString());
        throw last == null ? new IllegalStateException("mq send failed") : last;
    }

    private void sleepBackoff(int attempt) {
        long delay = Math.min(retryBackoffMs * (1L << Math.min(attempt - 1, 10)), maxBackoffMs);
        if (delay <= 0) {
            return;
        }
        try {
            Thread.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private DefaultMQProducer ensureProducer() throws Exception {
        DefaultMQProducer current = producer;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (producer == null) {
                DefaultMQProducer created = factory.create(group);
                created.setNamesrvAddr(namesrv);
                created.setSendMsgTimeout(sendTimeoutMs);
                created.start();
                producer = created;
                log.info("mq producer started namesrv={} group={}", namesrv, group);
            }
            return producer;
        }
    }

    private void shutdown() {
        synchronized (this) {
            if (producer != null) {
                try {
                    producer.shutdown();
                } catch (RuntimeException e) {
                    log.debug("mq producer shutdown failed: {}", e.toString());
                }
                producer = null;
            }
        }
    }

    @Override
    public void close() {
        shutdown();
    }
}
