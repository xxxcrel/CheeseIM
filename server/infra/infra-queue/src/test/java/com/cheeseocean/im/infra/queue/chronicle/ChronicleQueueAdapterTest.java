package com.cheeseocean.im.infra.queue.chronicle;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.protocol.QueueMessageMapper;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.Subscription;
import com.cheeseocean.im.infra.queue.config.QueueProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptAppender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @author xxxcrel
 */
class ChronicleQueueAdapterTest {

    @Test
    void shouldDeliverJsonPayloadToSubscriber(@TempDir Path tempDir) throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        ChronicleQueueAdapter adapter = new ChronicleQueueAdapter(objectMapper, queueProperties(tempDir));
        List<String> received = new CopyOnWriteArrayList<>();

        Subscription sub = adapter.subscribe("ingress", "g1", 1, DemoPayload.class, payload -> received.add(payload.value()));
        try {
            adapter.send("ingress", "key1", objectMapper.writeValueAsBytes(new DemoPayload("ok")));
            awaitAtMost(Duration.ofSeconds(3), () -> assertThat(received).containsExactly("ok"));
        } finally {
            sub.unsubscribe();
        }
    }

    @Test
    void shouldReuseAppenderWithinSameThreadAndTopic(@TempDir Path tempDir) throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        CountingChronicleQueueAdapter adapter = new CountingChronicleQueueAdapter(objectMapper, queueProperties(tempDir));

        adapter.send("ingress", "key1", objectMapper.writeValueAsBytes(new DemoPayload("one")));
        adapter.send("ingress", "key2", objectMapper.writeValueAsBytes(new DemoPayload("two")));

        assertThat(adapter.createAppenderCalls()).isEqualTo(1);
    }

    @Test
    void shouldDeliverProtoMessagePayloadToSubscriber(@TempDir Path tempDir) throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        ChronicleQueueAdapter adapter = new ChronicleQueueAdapter(objectMapper, queueProperties(tempDir));
        List<Message> received = new CopyOnWriteArrayList<>();

        Subscription sub = adapter.subscribe("ingress", "g1", 1, Message.class, received::add);
        try {
            Message message = new Message();
            message.setClientMsgId("client-1");
            message.setSenderId("u100");
            message.setReceiverId("u200");
            message.setContent("hello".getBytes());
            message.setGatewayRecvAtMs(123456789L);
            adapter.send("ingress", "key1", QueueMessageMapper.toProto(message).toByteArray());

            awaitAtMost(Duration.ofSeconds(3), () -> {
                assertThat(received).hasSize(1);
                assertThat(received.get(0).getSenderId()).isEqualTo("u100");
                assertThat(received.get(0).getGatewayRecvAtMs()).isEqualTo(123456789L);
            });
        } finally {
            sub.unsubscribe();
        }
    }

    @Test
    void handlerFailureShouldRetryThenMoveMessageToDltWithoutStoppingSubscription(@TempDir Path tempDir)
            throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        QueueProperties props = queueProperties(tempDir);
        props.getConsumer().setRetryIntervalMillis(20);
        ChronicleQueueAdapter adapter = new ChronicleQueueAdapter(objectMapper, props);
        AtomicInteger attempts = new AtomicInteger();
        List<DemoPayload> deadLetters = new CopyOnWriteArrayList<>();
        Subscription dltSub = adapter.subscribe("ingress.DLT", "dlt-audit", 1, DemoPayload.class, deadLetters::add);
        Subscription sub = adapter.subscribe("ingress", "failing-consumer", 1, DemoPayload.class, payload -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("poison");
        });

        try {
            adapter.send("ingress", "key1", objectMapper.writeValueAsBytes(new DemoPayload("poison")));

            awaitAtMost(Duration.ofSeconds(3), () -> {
                assertThat(attempts.get()).isEqualTo(3);
                assertThat(deadLetters).containsExactly(new DemoPayload("poison"));
            });
        } finally {
            sub.unsubscribe();
            dltSub.unsubscribe();
        }
    }

    @Test
    void shouldPreservePerKeyOrderAcrossShardedPartitionsWithConcurrentBatchConsumers(@TempDir Path tempDir)
            throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        QueueProperties props = queueProperties(tempDir);
        props.getChronicle().setPartitions(8);
        ChronicleQueueAdapter adapter = new ChronicleQueueAdapter(objectMapper, props);

        Map<String, List<Integer>> receivedByKey = new ConcurrentHashMap<>();
        Set<String> workerThreads = ConcurrentHashMap.newKeySet();
        AtomicInteger totalReceived = new AtomicInteger();

        Subscription sub = adapter.subscribeBatch(
                "ingress", "postmaster-ingress", 4, 32, 5, OrderedPayload.class, batch -> {
                    workerThreads.add(Thread.currentThread().getName());
                    for (KeyedMessage<OrderedPayload> km : batch) {
                        receivedByKey.computeIfAbsent(km.key(), ignored -> new CopyOnWriteArrayList<>())
                                .add(km.payload().seq());
                        totalReceived.incrementAndGet();
                    }
                });

        try {
            int keys = 16;
            int perKey = 10;
            List<KeyedMessage<byte[]>> toSend = new ArrayList<>(keys * perKey);
            for (int seq = 1; seq <= perKey; seq++) {
                for (int k = 0; k < keys; k++) {
                    String key = "s:u" + k + ":u" + (k + 100);
                    toSend.add(new KeyedMessage<>(key, objectMapper.writeValueAsBytes(new OrderedPayload(key, seq))));
                }
            }
            adapter.sendBatch("ingress", toSend);

            awaitAtMost(Duration.ofSeconds(5), () -> assertThat(totalReceived.get()).isEqualTo(keys * perKey));
            assertThat(workerThreads.size()).isGreaterThan(1);
            List<Integer> expected = List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10);
            for (int k = 0; k < keys; k++) {
                String key = "s:u" + k + ":u" + (k + 100);
                assertThat(receivedByKey.get(key)).containsExactlyElementsOf(expected);
            }
        } finally {
            sub.unsubscribe();
        }
    }

    @Test
    void shouldPreservePerKeyOrderAcrossShardedPartitionsWithConcurrentSingleConsumers(@TempDir Path tempDir)
            throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        QueueProperties props = queueProperties(tempDir);
        props.getChronicle().setPartitions(4);
        ChronicleQueueAdapter adapter = new ChronicleQueueAdapter(objectMapper, props);

        Map<String, List<Integer>> receivedByKey = new ConcurrentHashMap<>();
        AtomicInteger totalReceived = new AtomicInteger();

        Subscription sub = adapter.subscribe("offlinepush", "push-offline", 4, OrderedPayload.class, payload -> {
            receivedByKey.computeIfAbsent(payload.key(), ignored -> new CopyOnWriteArrayList<>())
                    .add(payload.seq());
            totalReceived.incrementAndGet();
        });

        try {
            for (int seq = 1; seq <= 8; seq++) {
                for (int k = 0; k < 8; k++) {
                    String key = "s:a" + k + ":b" + k;
                    adapter.send("offlinepush", key, objectMapper.writeValueAsBytes(new OrderedPayload(key, seq)));
                }
            }

            awaitAtMost(Duration.ofSeconds(5), () -> assertThat(totalReceived.get()).isEqualTo(64));
            List<Integer> expected = List.of(1, 2, 3, 4, 5, 6, 7, 8);
            for (int k = 0; k < 8; k++) {
                assertThat(receivedByKey.get("s:a" + k + ":b" + k)).containsExactlyElementsOf(expected);
            }
        } finally {
            sub.unsubscribe();
        }
    }

    @Test
    void shouldWakeConsumerPromptlyWhenMessagePublished(@TempDir Path tempDir) throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        QueueProperties props = queueProperties(tempDir);
        props.setPollIntervalMillis(5000);
        props.getChronicle().setPartitions(2);
        ChronicleQueueAdapter adapter = new ChronicleQueueAdapter(objectMapper, props);
        List<String> received = new CopyOnWriteArrayList<>();

        Subscription sub = adapter.subscribe("offlinepush", "fast-wake", 2, DemoPayload.class,
                payload -> received.add(payload.value()));
        try {
            // 让 worker 进入空闲 park 状态
            Thread.sleep(50);
            long startedNs = System.nanoTime();
            adapter.send("offlinepush", "k1", objectMapper.writeValueAsBytes(new DemoPayload("fast")));
            awaitAtMost(Duration.ofMillis(800), () -> assertThat(received).containsExactly("fast"));
            long elapsedMs = Duration.ofNanos(System.nanoTime() - startedNs).toMillis();
            assertThat(elapsedMs).isLessThan(800L);
        } finally {
            long stopStarted = System.nanoTime();
            sub.unsubscribe();
            assertThat(Duration.ofNanos(System.nanoTime() - stopStarted).toMillis()).isLessThan(1000L);
        }
    }

    private static void awaitAtMost(Duration duration, AssertionRunnable assertion) throws Exception {
        long deadline = System.nanoTime() + duration.toNanos();
        AssertionError lastError = null;
        while (System.nanoTime() < deadline) {
            try {
                assertion.run();
                return;
            } catch (AssertionError error) {
                lastError = error;
                Thread.sleep(10);
            }
        }
        if (lastError != null) {
            throw lastError;
        }
        assertion.run();
    }

    @FunctionalInterface
    interface AssertionRunnable {
        void run() throws Exception;
    }

    private static QueueProperties queueProperties(Path tempDir) {
        QueueProperties queueProperties = new QueueProperties();
        queueProperties.setDataDir(tempDir.resolve("queue").toString());
        return queueProperties;
    }

    record DemoPayload(String value) {
    }

    record OrderedPayload(String key, int seq) {
    }

    private static final class CountingChronicleQueueAdapter extends ChronicleQueueAdapter {

        private final AtomicInteger createAppenderCalls = new AtomicInteger();

        private CountingChronicleQueueAdapter(ObjectMapper objectMapper, QueueProperties queueProperties) {
            super(objectMapper, queueProperties);
        }

        @Override
        protected ExcerptAppender createAppender(ChronicleQueue queue) {
            createAppenderCalls.incrementAndGet();
            return super.createAppender(queue);
        }

        private int createAppenderCalls() {
            return createAppenderCalls.get();
        }
    }
}
