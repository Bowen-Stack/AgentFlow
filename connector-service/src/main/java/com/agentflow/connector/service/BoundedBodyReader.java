package com.agentflow.connector.service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 出网响应体的有界读取：超过上限立即放弃，并给整段读取设总时长上限。
 *
 * <p>两条约束都不能省：一次性的 {@code BodyHandlers.ofString} 会在判断大小之前先把
 * 上游内容全吃进内存；仅靠 {@code HttpRequest.timeout} 又只约束到响应头，逐字节滴流
 * 上游仍能把连接拖住（slow-loris）。故所有出网响应统一经本类读取。
 *
 * <p>阻塞读跑在专用有界线程池上，绝不占 ForkJoin commonPool：滴流上游能把读取
 * 线程挂满整个 budget，若与 parallel stream / CompletableFuture 默认池共用，
 * 会饿死进程内所有无关的并行计算。池满时立即拒绝（fail-fast 报错给调用方），
 * 而不是无界排队把延迟转嫁给后续请求。
 */
public final class BoundedBodyReader {

    private static final int CHUNK_BYTES = 8 * 1024;
    private static final long MIN_BUDGET_MS = 1_000L;
    private static final int DEFAULT_MAX_READERS = 32;

    /** 测试与未注入场景共用的兜底池：与 Spring Bean 同一构造口径，daemon 线程不拖住 JVM。 */
    private static final BoundedBodyReader SHARED =
            new BoundedBodyReader(newBoundedExecutor(DEFAULT_MAX_READERS));

    private final Executor executor;

    public BoundedBodyReader(Executor executor) {
        this.executor = executor;
    }

    /** 未注入时的共享读取器（单测 / 旧构造器兜底），不再是 commonPool。 */
    public static BoundedBodyReader shared() {
        return SHARED;
    }

    /**
     * 专用有界池：0 核心 + 上限 N + SynchronousQueue——空闲即回收，满载即拒绝。
     * 读取是纯阻塞 IO，线程数就是并发读取上限，不需要队列缓冲（排队只会放大延迟）。
     */
    public static ExecutorService newBoundedExecutor(int maxReaders) {
        AtomicInteger seq = new AtomicInteger();
        return new ThreadPoolExecutor(
                0, maxReaders, 60L, TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                r -> {
                    Thread t = new Thread(r, "upstream-body-read-" + seq.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    /** 兼容旧静态调用口径：走共享专用池。 */
    static byte[] read(InputStream in, int maxBytes, Duration budget) throws IOException {
        return SHARED.readBody(in, maxBytes, budget);
    }

    /**
     * 读取至多 {@code maxBytes} 字节。
     *
     * @param in 上游响应流，由调用方负责关闭
     * @param maxBytes 允许的最大字节数
     * @param budget 整段读取的时间上限，小于 1s 时按 1s 计
     * @return 响应体；超出 {@code maxBytes} 时返回 {@code null}
     * @throws HttpTimeoutException 读取时间超出 {@code budget}
     * @throws IOException 上游连接异常，或并发读取已满被立即拒绝
     */
    public byte[] readBody(InputStream in, int maxBytes, Duration budget) throws IOException {
        CompletableFuture<byte[]> reading;
        try {
            reading = CompletableFuture.supplyAsync(() -> {
                try {
                    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                    byte[] chunk = new byte[CHUNK_BYTES];
                    int read;
                    while ((read = in.read(chunk)) != -1) {
                        if (buffer.size() + read > maxBytes) {
                            return null;
                        }
                        buffer.write(chunk, 0, read);
                    }
                    return buffer.toByteArray();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }, executor);
        } catch (RejectedExecutionException e) {
            // 池满 = 并发滴流读取已达上限；立即报错让调用方按上游失败处理，
            // 不排队等待（无界队列会把 slow-loris 的伤害转嫁给所有后续请求）。
            closeQuietly(in);
            throw new IOException("too many concurrent upstream body reads", e);
        }
        try {
            return reading.get(Math.max(budget.toMillis(), MIN_BUDGET_MS), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            reading.cancel(true);
            closeQuietly(in);
            throw new HttpTimeoutException("upstream body read timed out");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof UncheckedIOException io) {
                throw io.getCause();
            }
            throw new IllegalStateException("upstream body read failed", e.getCause());
        } catch (InterruptedException e) {
            reading.cancel(true);
            Thread.currentThread().interrupt();
            throw new HttpTimeoutException("interrupted while reading upstream body");
        }
    }

    private static void closeQuietly(InputStream in) {
        try {
            in.close();
        } catch (IOException ignored) {
            // 关闭失败不影响超时判定
        }
    }
}