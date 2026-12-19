package com.agentflow.workflow.mq;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.message.Message;
import org.junit.jupiter.api.Test;

/** AF3-05：生产者失败后复用并退避重试，不在投递循环里反复重建。 */
class RocketMqProducerTest {

    @Test
    void retriesWithBackoffOnSameProducerAndSucceeds() throws Exception {
        DefaultMQProducer producer = mock(DefaultMQProducer.class);
        AtomicInteger creations = new AtomicInteger();
        doThrow(new RuntimeException("transient"))
                .doReturn(null)
                .when(producer).send(any(Message.class));
        RocketMqProducer mq = new RocketMqProducer("127.0.0.1:9876", "g", 1000, 2, 1L, 10L,
                group -> {
                    creations.incrementAndGet();
                    return producer;
                });

        mq.send("t", "k", "body".getBytes(), Map.of());

        verify(producer, times(2)).send(any(Message.class));
        verify(producer, never()).shutdown();
        org.junit.jupiter.api.Assertions.assertEquals(1, creations.get());
    }

    @Test
    void failedSendKeepsProducerForNextCallInsteadOfRebuilding() throws Exception {
        DefaultMQProducer producer = mock(DefaultMQProducer.class);
        AtomicInteger creations = new AtomicInteger();
        doThrow(new RuntimeException("broker down"))
                .when(producer).send(any(Message.class));
        RocketMqProducer mq = new RocketMqProducer("127.0.0.1:9876", "g", 1000, 1, 1L, 10L,
                group -> {
                    creations.incrementAndGet();
                    return producer;
                });

        assertThrows(RuntimeException.class,
                () -> mq.send("t", "k1", "body".getBytes(), null));
        when(producer.send(any(Message.class))).thenReturn(null);
        mq.send("t", "k2", "body".getBytes(), null);

        verify(producer, never()).shutdown();
        verify(producer, times(2)).send(any(Message.class));
        org.junit.jupiter.api.Assertions.assertEquals(1, creations.get());
    }
}
