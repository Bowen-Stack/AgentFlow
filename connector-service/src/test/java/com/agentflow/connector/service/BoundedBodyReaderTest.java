package com.agentflow.connector.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** 出网响应体读取：正常、边界、超限、超时、上游异常。 */
class BoundedBodyReaderTest {

    private static final Duration BUDGET = Duration.ofSeconds(2);

    @Test
    void returnsWholeBodyWhenWithinLimit() throws Exception {
        byte[] payload = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);

        byte[] body = BoundedBodyReader.read(new ByteArrayInputStream(payload), 1024, BUDGET);

        assertThat(body).isEqualTo(payload);
    }

    @Test
    void acceptsBodyExactlyAtLimit() throws Exception {
        byte[] payload = new byte[16];

        byte[] body = BoundedBodyReader.read(new ByteArrayInputStream(payload), payload.length, BUDGET);

        assertThat(body).hasSize(16);
    }

    @Test
    void abandonsBodyOneByteOverLimit() throws Exception {
        byte[] payload = new byte[17];

        byte[] body = BoundedBodyReader.read(new ByteArrayInputStream(payload), 16, BUDGET);

        assertThat(body).isNull();
    }

    @Test
    void abandonsBodyStreamedInManyChunks() throws Exception {
        byte[] payload = new byte[40 * 1024];

        byte[] body = BoundedBodyReader.read(new ByteArrayInputStream(payload), 8 * 1024, BUDGET);

        assertThat(body).isNull();
    }

    @Test
    void timesOutOnDripFeedAndClosesStream() {
        DripStream stream = new DripStream();

        assertThatThrownBy(() -> BoundedBodyReader.read(stream, 1024 * 1024, Duration.ofMillis(200)))
                .isInstanceOf(HttpTimeoutException.class);

        assertThat(stream.isClosed()).isTrue();
    }

    @Test
    void propagatesUpstreamFailure() {
        InputStream failing = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("upstream reset");
            }
        };

        assertThatThrownBy(() -> BoundedBodyReader.read(failing, 1024, BUDGET))
                .isInstanceOf(IOException.class)
                .hasMessage("upstream reset");
    }

    @Test
    void readsRunOnDedicatedNamedPoolNotCommonPool() throws Exception {
        var threadName = new java.util.concurrent.atomic.AtomicReference<String>();
        InputStream recording = new ByteArrayInputStream(new byte[8]) {
            @Override
            public int read(byte[] b, int off, int len) {
                threadName.set(Thread.currentThread().getName());
                return super.read(b, off, len);
            }
        };

        BoundedBodyReader.read(recording, 1024, BUDGET);

        // commonPool 线程名以 ForkJoinPool 开头；专用池必须可辨识，便于线程dump定位。
        assertThat(threadName.get()).startsWith("upstream-body-read-");
    }

    @Test
    void saturatedPoolRejectsImmediatelyInsteadOfQueueing() throws Exception {
        var pool = (java.util.concurrent.ThreadPoolExecutor) BoundedBodyReader.newBoundedExecutor(1);
        var reader = new BoundedBodyReader(pool);
        DripStream busy = new DripStream();
        Thread holder = new Thread(() -> {
            try {
                reader.readBody(busy, 1024 * 1024, Duration.ofSeconds(10));
            } catch (IOException ignored) {
                // 占用线程直到流被关闭
            }
        });
        holder.start();
        try {
            // 等唯一的读取线程真正被占用（滴流每字节 50ms，2s 内必然就位）
            long deadline = System.currentTimeMillis() + 2_000;
            while (pool.getActiveCount() == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            assertThat(pool.getActiveCount()).isEqualTo(1);

            assertThatThrownBy(() ->
                    reader.readBody(new ByteArrayInputStream(new byte[1]), 16, BUDGET))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("too many concurrent upstream body reads");
        } finally {
            busy.close();
            holder.join(3_000);
            pool.shutdownNow();
        }
    }

    /** 每次只吐一个字节的慢速上游，用来触发总时长上限。 */
    private static final class DripStream extends InputStream {

        private volatile boolean closed;

        @Override
        public int read() throws IOException {
            if (closed) {
                throw new IOException("stream closed");
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", e);
            }
            return 'x';
        }

        @Override
        public void close() {
            closed = true;
        }

        boolean isClosed() {
            return closed;
        }
    }
}
