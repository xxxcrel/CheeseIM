package com.cheeseocean.im.infra.queue.kafka;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.dto.message.MessageOptions;
import com.cheeseocean.im.common.api.enums.ChatType;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.protocol.QueueMessageMapper;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.common.core.queue.NonRetryableQueueFailure;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.queue.QueueListenerControl;
import com.cheeseocean.im.common.core.queue.Subscription;
import com.cheeseocean.im.infra.queue.config.QueueProperties;
import com.cheeseocean.im.infra.queue.processor.QueueListenerBeanPostProcessor;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.kafka.support.SendResult;
import org.springframework.kafka.test.EmbeddedKafkaKraftBroker;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * C 层真实嵌入式 KRaft Kafka Broker P0-01 回归测试集。
 *
 * <p>直接基于隔离的 {@link EmbeddedKafkaKraftBroker}、真实 {@link KafkaQueueAdapter}、
 * 真实消费者协调器重平衡与 {@link AdminClient} 消费组位点查询，覆盖 C01–C14 及统一 DLT 隔离路径。</p>
 */
class KafkaQueueAdapterEmbeddedBrokerP001Test {

    private static final int PARTITIONS = 4;
    private static final long FIXED_SEND_TIME = 1_760_000_000_000L;

    private static EmbeddedKafkaKraftBroker broker;
    private static AdminClient adminClient;
    private static DefaultKafkaProducerFactory<String, byte[]> producerFactory;
    private static KafkaTemplate<String, byte[]> realTemplate;

    @BeforeAll
    static void startBroker() throws Exception {
        broker = new EmbeddedKafkaKraftBroker(
                1,
                PARTITIONS,
                TopicNames.INGRESS,
                TopicNames.INGRESS + ".DLT",
                TopicNames.OFFLINE_PUSH,
                TopicNames.OFFLINE_PUSH + ".DLT",
                TopicNames.OFFLINE_PUSH,
                TopicNames.OFFLINE_PUSH + ".DLT");
        broker.brokerProperty("transaction.state.log.replication.factor", "1");
        broker.brokerProperty("transaction.state.log.min.isr", "1");
        broker.brokerProperty("offsets.topic.replication.factor", "1");
        broker.afterPropertiesSet();

        adminClient = AdminClient.create(Map.of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString()));

        Map<String, Object> producerProps = new LinkedHashMap<>();
        producerProps.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString());
        producerProps.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        producerProps.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
        producerProps.put(ProducerConfig.ACKS_CONFIG, "all");
        producerProps.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        producerFactory = new DefaultKafkaProducerFactory<>(producerProps);
        realTemplate = new KafkaTemplate<>(producerFactory);
    }

    @AfterAll
    static void stopBroker() {
        if (producerFactory != null) {
            producerFactory.destroy();
        }
        if (adminClient != null) {
            adminClient.close(Duration.ofSeconds(5));
        }
        if (broker != null) {
            broker.destroy();
        }
    }

    @Test
    void c01_coreAbcConflictCommitsExactStepsAndRestartsCleanly() throws Exception {
        String groupId = uniqueGroup("c01");
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        TopicPartition dltP0 = new TopicPartition(TopicNames.INGRESS + ".DLT", 0);
        long base = endOffset(p0);
        long dltBase = endOffset(dltP0);
        seedGroupOffsetsToEnd(groupId, TopicNames.INGRESS);

        byte[] bytesA = protoBytes("c01-A");
        byte[] bytesB = protoBytes("c01-B-conflict");
        byte[] bytesC = protoBytes("c01-C");
        sendSync(TopicNames.INGRESS, 0, "k-a", bytesA);
        sendSync(TopicNames.INGRESS, 0, "k-b", bytesB);
        sendSync(TopicNames.INGRESS, 0, "k-c", bytesC);

        CountDownLatch enteredA = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        CountDownLatch enteredC = new CountDownLatch(1);
        AtomicBoolean failDlt = new AtomicBoolean(true);
        AtomicBoolean failC = new AtomicBoolean(true);
        Set<String> completed = ConcurrentHashMap.newKeySet();
        List<String> executions = new CopyOnWriteArrayList<>();

        KafkaTemplate<String, byte[]> controlledTemplate = delegatingTemplate(failDlt, null);
        Consumer<List<Message>> listener = messages -> {
            for (int i = 0; i < messages.size(); i++) {
                String id = messages.get(i).getServerMsgId();
                if (completed.contains(id)) {
                    continue;
                }
                if ("c01-A".equals(id)) {
                    enteredA.countDown();
                    awaitLatch(releaseA);
                    completed.add(id);
                    executions.add(id);
                } else if ("c01-B-conflict".equals(id)) {
                    throw BatchMessageProcessingException.nonRetryable(i, "fingerprint conflict on B");
                } else if ("c01-C".equals(id)) {
                    enteredC.countDown();
                    if (failC.get()) {
                        throw new IllegalStateException("simulated failure before C completes");
                    }
                    completed.add(id);
                    executions.add(id);
                }
            }
        };

        try (BrokerApp app1 = startApp(groupId, controlledTemplate, TopicNames.INGRESS, Message.class, listener, 2, 20L, 1)) {
            assertThat(enteredA.await(15, TimeUnit.SECONDS)).isTrue();
            assertThat(committedOffset(groupId, p0)).isEqualTo(base);

            releaseA.countDown();
            awaitAtMost(Duration.ofSeconds(15), () -> {
                assertThat(app1.control().list().get(0).paused()).isTrue();
                assertThat(committedOffset(groupId, p0)).isEqualTo(base + 1);
            });
            assertThat(readRecordsFrom(dltP0, dltBase)).isEmpty();

            failDlt.set(false);
            app1.control().resume(groupId);
            assertThat(enteredC.await(15, TimeUnit.SECONDS)).isTrue();
            awaitAtMost(Duration.ofSeconds(15), () -> {
                assertThat(committedOffset(groupId, p0)).isEqualTo(base + 2);
                assertThat(app1.control().list().get(0).paused()).isTrue();
            });
            List<ConsumerRecord<String, byte[]>> dltAfterB = readRecordsFrom(dltP0, dltBase);
            assertThat(dltAfterB).hasSize(1);
            assertThat(dltAfterB.get(0).key()).isEqualTo("k-b");
            assertThat(dltAfterB.get(0).value()).isEqualTo(bytesB);
            assertDltIdentityHeaders(dltAfterB.get(0), TopicNames.INGRESS, 0, base + 1);
        }

        failC.set(false);
        try (BrokerApp app2 = startApp(groupId, realTemplate, TopicNames.INGRESS, Message.class, listener, 2, 20L, 1)) {
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(committedOffset(groupId, p0)).isEqualTo(base + 3));
            assertThat(executions).containsExactly("c01-A", "c01-C");
            assertThat(readRecordsFrom(dltP0, dltBase)).hasSize(1);
        }
    }

    @Test
    void c02_mixedMalformedAndConflictAcrossPartitionsNeverDuplicatesDlt() throws Exception {
        String groupId = uniqueGroup("c02");
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        TopicPartition p1 = new TopicPartition(TopicNames.INGRESS, 1);
        TopicPartition dltP0 = new TopicPartition(TopicNames.INGRESS + ".DLT", 0);
        TopicPartition dltP1 = new TopicPartition(TopicNames.INGRESS + ".DLT", 1);
        long b0 = endOffset(p0);
        long b1 = endOffset(p1);
        long d0 = endOffset(dltP0);
        long d1 = endOffset(dltP1);
        seedGroupOffsetsToEnd(groupId, TopicNames.INGRESS);

        sendSync(TopicNames.INGRESS, 0, "k-mal-p0", new byte[]{0x7f, 0x01, 0x02});
        sendSync(TopicNames.INGRESS, 0, "k-p0-a", protoBytes("p0-a"));
        sendSync(TopicNames.INGRESS, 0, "k-p0-bad", protoBytes("p0-bad"));
        sendSync(TopicNames.INGRESS, 0, "k-p0-c", protoBytes("p0-c"));
        sendSync(TopicNames.INGRESS, 1, "k-p1-a", protoBytes("p1-a"));
        sendSync(TopicNames.INGRESS, 1, "k-p1-bad", protoBytes("p1-bad"));
        sendSync(TopicNames.INGRESS, 1, "k-p1-c", protoBytes("p1-c"));

        Set<String> processed = ConcurrentHashMap.newKeySet();
        try (BrokerApp app = startApp(groupId, realTemplate, TopicNames.INGRESS, Message.class, messages -> {
            for (int i = 0; i < messages.size(); i++) {
                String id = messages.get(i).getServerMsgId();
                if (id.endsWith("-bad")) {
                    throw BatchMessageProcessingException.nonRetryable(i, "conflict " + id);
                }
                processed.add(id);
            }
        }, 2, 20L, 1)) {
            awaitAtMost(Duration.ofSeconds(15), () -> {
                assertThat(committedOffset(groupId, p0)).isEqualTo(b0 + 4);
                assertThat(committedOffset(groupId, p1)).isEqualTo(b1 + 3);
            });
        }

        assertThat(processed).containsExactlyInAnyOrder("p0-a", "p0-c", "p1-a", "p1-c");
        List<ConsumerRecord<String, byte[]>> dlt0 = readRecordsFrom(dltP0, d0);
        List<ConsumerRecord<String, byte[]>> dlt1 = readRecordsFrom(dltP1, d1);
        assertThat(dlt0).extracting(ConsumerRecord::key).containsExactly("k-mal-p0", "k-p0-bad");
        assertDltIdentityHeaders(dlt0.get(0), TopicNames.INGRESS, 0, b0);
        assertDltIdentityHeaders(dlt0.get(1), TopicNames.INGRESS, 0, b0 + 2);
        assertThat(dlt1).extracting(ConsumerRecord::key).containsExactly("k-p1-bad");
        assertDltIdentityHeaders(dlt1.get(0), TopicNames.INGRESS, 1, b1 + 1);
    }

    @Test
    void c03_invalidIndexNativeBypassSystemErrorAndWrongDltAckAllProtectOffsets() throws Exception {
        String groupId = uniqueGroup("c03");
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        TopicPartition dltP0 = new TopicPartition(TopicNames.INGRESS + ".DLT", 0);
        long base = endOffset(p0);
        long dltBase = endOffset(dltP0);
        seedGroupOffsetsToEnd(groupId, TopicNames.INGRESS);

        sendSync(TopicNames.INGRESS, 0, "k-oob", protoBytes("c03-oob"));
        sendSync(TopicNames.INGRESS, 0, "k-native", protoBytes("c03-native"));
        sendSync(TopicNames.INGRESS, 0, "k-sys", protoBytes("c03-sys"));
        sendSync(TopicNames.INGRESS, 0, "k-wrong-ack", protoBytes("c03-wrong-ack"));

        AtomicBoolean failOob = new AtomicBoolean(true);
        AtomicBoolean failNative = new AtomicBoolean(true);
        AtomicBoolean failSys = new AtomicBoolean(true);
        AtomicBoolean wrongAck = new AtomicBoolean(true);
        Set<String> processed = ConcurrentHashMap.newKeySet();

        KafkaTemplate<String, byte[]> wrongAckTemplate = delegatingTemplate(new AtomicBoolean(false), wrongAck);
        try (BrokerApp app = startApp(groupId, wrongAckTemplate, TopicNames.INGRESS, Message.class, messages -> {
            for (int i = 0; i < messages.size(); i++) {
                String id = messages.get(i).getServerMsgId();
                if ("c03-oob".equals(id) && failOob.get()) {
                    throw BatchMessageProcessingException.nonRetryable(99, "oob index");
                }
                if ("c03-native".equals(id) && failNative.get()) {
                    throw new BatchListenerFailedException("native bypass", 0);
                }
                if ("c03-sys".equals(id) && failSys.get()) {
                    throw new IllegalStateException("downstream unavailable");
                }
                if ("c03-wrong-ack".equals(id)) {
                    throw BatchMessageProcessingException.nonRetryable(i, "deterministic bad");
                }
                processed.add(id);
            }
        }, 2, 20L, 1)) {
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(app.control().list().get(0).paused()).isTrue());
            assertThat(committedOffset(groupId, p0)).isEqualTo(base);
            assertThat(readRecordsFrom(dltP0, dltBase)).isEmpty();

            failOob.set(false);
            app.control().resume(groupId);
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(app.control().list().get(0).paused()).isTrue());
            assertThat(committedOffset(groupId, p0)).isEqualTo(base);
            assertThat(readRecordsFrom(dltP0, dltBase)).isEmpty();

            failNative.set(false);
            app.control().resume(groupId);
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(app.control().list().get(0).paused()).isTrue());
            assertThat(committedOffset(groupId, p0)).isEqualTo(base);
            assertThat(readRecordsFrom(dltP0, dltBase)).isEmpty();

            failSys.set(false);
            app.control().resume(groupId);
            awaitAtMost(Duration.ofSeconds(15), () -> {
                assertThat(app.control().list().get(0).paused()).isTrue();
                assertThat(committedOffset(groupId, p0)).isEqualTo(base + 3);
            });

            wrongAck.set(false);
            app.control().resume(groupId);
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(committedOffset(groupId, p0)).isEqualTo(base + 4));
        }

        assertThat(processed).containsExactlyInAnyOrder("c03-oob", "c03-native", "c03-sys");
        List<ConsumerRecord<String, byte[]>> dltRecords = readRecordsFrom(dltP0, dltBase);
        assertThat(dltRecords).extracting(ConsumerRecord::key).containsOnly("k-wrong-ack");
        assertDltIdentityHeaders(dltRecords.get(dltRecords.size() - 1), TopicNames.INGRESS, 0, base + 3);
    }

    @Test
    void c05_pauseDuringRealRebalancePreservesUncommittedOffsetsAndAllowsPeerConsumption() throws Exception {
        String groupId = uniqueGroup("c05");
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        TopicPartition p1 = new TopicPartition(TopicNames.INGRESS, 1);
        long b0 = endOffset(p0);
        long b1 = endOffset(p1);
        seedGroupOffsetsToEnd(groupId, TopicNames.INGRESS);

        sendSync(TopicNames.INGRESS, 0, "k-p0", protoBytes("c05-p0"));
        AtomicBoolean failP0 = new AtomicBoolean(true);
        Set<String> processedByApp1 = ConcurrentHashMap.newKeySet();
        Set<String> processedByApp2 = ConcurrentHashMap.newKeySet();

        try (BrokerApp app1 = startApp(groupId, realTemplate, TopicNames.INGRESS, Message.class, messages -> {
            for (Message msg : messages) {
                if ("c05-p0".equals(msg.getServerMsgId()) && failP0.get()) {
                    throw new IllegalStateException("app1 transient p0 outage");
                }
                processedByApp1.add(msg.getServerMsgId());
            }
        }, 2, 20L, 1)) {
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(app1.control().list().get(0).paused()).isTrue());
            assertThat(committedOffset(groupId, p0)).isEqualTo(b0);

            try (BrokerApp app2 = startApp(groupId, realTemplate, TopicNames.INGRESS, Message.class, messages -> {
                for (Message msg : messages) {
                    if ("c05-p0".equals(msg.getServerMsgId()) && failP0.get()) {
                        throw new IllegalStateException("p0 still failing on peer");
                    }
                    processedByApp2.add(msg.getServerMsgId());
                }
            }, 2, 20L, 1)) {
                awaitAtMost(Duration.ofSeconds(15), () -> assertThat(app2.assignedPartitions()).isNotEmpty());
                TopicPartition peerTp = app2.assignedPartitions().stream()
                        .filter(tp -> !tp.equals(p0))
                        .findFirst()
                        .orElseThrow();
                long peerBase = endOffset(peerTp);
                sendSync(TopicNames.INGRESS, peerTp.partition(), "k-peer", protoBytes("c05-peer"));

                awaitAtMost(Duration.ofSeconds(15), () -> assertThat(committedOffset(groupId, peerTp)).isEqualTo(peerBase + 1));
                assertThat(committedOffset(groupId, p0)).isEqualTo(b0);

                failP0.set(false);
                app1.control().resume(groupId);
                app2.control().resume(groupId);
                awaitAtMost(Duration.ofSeconds(15), () -> assertThat(committedOffset(groupId, p0)).isEqualTo(b0 + 1));
            }
        }

        Set<String> all = new LinkedHashSet<>();
        all.addAll(processedByApp1);
        all.addAll(processedByApp2);
        assertThat(all).containsExactlyInAnyOrder("c05-p0", "c05-peer");
    }

    @Test
    void c06_precedingRetryDoesNotDuplicateMalformedDltAndUnifiedPipelineHandlesConsecutiveAndMixedMalformed()
            throws Exception {
        String groupId = uniqueGroup("c06");
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        TopicPartition dltP0 = new TopicPartition(TopicNames.INGRESS + ".DLT", 0);
        long base = endOffset(p0);
        long dltBase = endOffset(dltP0);
        seedGroupOffsetsToEnd(groupId, TopicNames.INGRESS);

        // 覆盖：[A(重试2次后成功), malformed1, malformed2, B(业务冲突), C]
        sendSync(TopicNames.INGRESS, 0, "k-a", protoBytes("c06-A"));
        sendSync(TopicNames.INGRESS, 0, "k-mal-1", new byte[]{0x7f, 0x05, 0x01});
        sendSync(TopicNames.INGRESS, 0, "k-mal-2", new byte[]{0x7f, 0x06, 0x02});
        sendSync(TopicNames.INGRESS, 0, "k-b-conflict", protoBytes("c06-B-conflict"));
        sendSync(TopicNames.INGRESS, 0, "k-c", protoBytes("c06-C"));

        AtomicInteger aAttempts = new AtomicInteger();
        AtomicInteger dltAttempts = new AtomicInteger();
        List<String> processed = new CopyOnWriteArrayList<>();

        // 同时验证 malformed 首次发布 DLT 失败后恢复不会拖累健康前缀 A，且最终仅 1 份 DLT。
        KafkaTemplate<String, byte[]> flakyFirstDlt = new KafkaTemplate<>(producerFactory) {
            @Override
            public CompletableFuture<SendResult<String, byte[]>> send(ProducerRecord<String, byte[]> record) {
                if ("k-mal-1".equals(record.key()) && dltAttempts.incrementAndGet() == 1) {
                    return CompletableFuture.failedFuture(new IllegalStateException("transient DLT error on mal-1"));
                }
                return super.send(record);
            }
        };

        try (BrokerApp app = startApp(groupId, flakyFirstDlt, TopicNames.INGRESS, Message.class, messages -> {
            for (int i = 0; i < messages.size(); i++) {
                String id = messages.get(i).getServerMsgId();
                if ("c06-A".equals(id) && aAttempts.incrementAndGet() <= 2) {
                    throw new IllegalStateException("transient A failure #" + aAttempts.get());
                }
                if ("c06-B-conflict".equals(id)) {
                    throw BatchMessageProcessingException.nonRetryable(i, "business conflict on B");
                }
                processed.add(id);
            }
        }, 3, 20L, 1)) {
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(committedOffset(groupId, p0)).isEqualTo(base + 5));
        }

        assertThat(processed).containsExactly("c06-A", "c06-C");
        List<ConsumerRecord<String, byte[]>> dltRecords = readRecordsFrom(dltP0, dltBase);
        assertThat(dltRecords).extracting(ConsumerRecord::key)
                .containsExactly("k-mal-1", "k-mal-2", "k-b-conflict");
        assertDltIdentityHeaders(dltRecords.get(0), TopicNames.INGRESS, 0, base + 1);
        assertDltIdentityHeaders(dltRecords.get(1), TopicNames.INGRESS, 0, base + 2);
        assertDltIdentityHeaders(dltRecords.get(2), TopicNames.INGRESS, 0, base + 3);
    }

    @Test
    void consecutiveLeadingMalformedRecordsAreIsolatedIndividuallyBeforeHealthyA() throws Exception {
        String groupId = uniqueGroup("mal-lead");
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        TopicPartition dltP0 = new TopicPartition(TopicNames.INGRESS + ".DLT", 0);
        long base = endOffset(p0);
        long dltBase = endOffset(dltP0);
        seedGroupOffsetsToEnd(groupId, TopicNames.INGRESS);

        sendSync(TopicNames.INGRESS, 0, "k-lead-mal-1", new byte[]{0x7f, 0x10});
        sendSync(TopicNames.INGRESS, 0, "k-lead-mal-2", new byte[]{0x7f, 0x11});
        sendSync(TopicNames.INGRESS, 0, "k-lead-healthy-a", protoBytes("lead-healthy-A"));

        List<String> processed = new CopyOnWriteArrayList<>();
        try (BrokerApp app = startApp(groupId, realTemplate, TopicNames.INGRESS, Message.class, messages -> {
            for (Message msg : messages) {
                processed.add(msg.getServerMsgId());
            }
        }, 2, 20L, 1)) {
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(committedOffset(groupId, p0)).isEqualTo(base + 3));
        }

        assertThat(processed).containsExactly("lead-healthy-A");
        List<ConsumerRecord<String, byte[]>> dltRecords = readRecordsFrom(dltP0, dltBase);
        assertThat(dltRecords).extracting(ConsumerRecord::key).containsExactly("k-lead-mal-1", "k-lead-mal-2");
        assertDltIdentityHeaders(dltRecords.get(0), TopicNames.INGRESS, 0, base);
        assertDltIdentityHeaders(dltRecords.get(1), TopicNames.INGRESS, 0, base + 1);
    }

    @Test
    void c07_singlePartitionFailureWithConcurrency2DoesNotFreezeHealthyPartitionsAndCanResumeViaControl()
            throws Exception {
        String groupId = uniqueGroup("c07");
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        TopicPartition p1 = new TopicPartition(TopicNames.INGRESS, 1);
        TopicPartition p2 = new TopicPartition(TopicNames.INGRESS, 2);
        TopicPartition p3 = new TopicPartition(TopicNames.INGRESS, 3);
        long b0 = endOffset(p0);
        long b1 = endOffset(p1);
        long b2 = endOffset(p2);
        long b3 = endOffset(p3);
        seedGroupOffsetsToEnd(groupId, TopicNames.INGRESS);

        sendSync(TopicNames.INGRESS, 0, "k-p0-bad", protoBytes("c07-p0-fail"));
        AtomicBoolean failP0 = new AtomicBoolean(true);
        Set<String> processed = ConcurrentHashMap.newKeySet();

        try (BrokerApp app = startApp(groupId, realTemplate, TopicNames.INGRESS, Message.class, messages -> {
            for (Message msg : messages) {
                if ("c07-p0-fail".equals(msg.getServerMsgId()) && failP0.get()) {
                    throw new IllegalStateException("persistent p0 dependency failure");
                }
                processed.add(msg.getServerMsgId());
            }
        }, 2, 20L, 2)) {
            awaitAtMost(Duration.ofSeconds(15), () -> {
                assertThat(app.container().isPartitionPaused(p0)).isTrue();
                assertThat(app.control().list().get(0).paused()).isTrue();
            });
            assertThat(committedOffset(groupId, p0)).isEqualTo(b0);

            // p0 暂停后，向健康分区 p1/p2/p3 写入新消息，健康分区应持续消费不受连坐。
            sendSync(TopicNames.INGRESS, 1, "k-p1", protoBytes("c07-healthy-1"));
            sendSync(TopicNames.INGRESS, 2, "k-p2", protoBytes("c07-healthy-2"));
            sendSync(TopicNames.INGRESS, 3, "k-p3", protoBytes("c07-healthy-3"));

            awaitAtMost(Duration.ofSeconds(15), () -> {
                assertThat(committedOffset(groupId, p1)).isEqualTo(b1 + 1);
                assertThat(committedOffset(groupId, p2)).isEqualTo(b2 + 1);
                assertThat(committedOffset(groupId, p3)).isEqualTo(b3 + 1);
            });
            assertThat(processed).containsExactlyInAnyOrder("c07-healthy-1", "c07-healthy-2", "c07-healthy-3");
            assertThat(committedOffset(groupId, p0)).isEqualTo(b0);

            failP0.set(false);
            QueueListenerControl.ListenerSnapshot resumed = app.control().resume(groupId);
            assertThat(resumed.paused()).isFalse();
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(committedOffset(groupId, p0)).isEqualTo(b0 + 1));
            assertThat(processed).contains("c07-p0-fail");
        }
    }

    @Test
    void c10_offlinePushSingleItemTerminalSkipsBackoffWhileTemporaryRetriesAndMultiItemProtectsHealthy()
            throws Exception {
        String groupId = uniqueGroup("c10");
        TopicPartition p0 = new TopicPartition(TopicNames.OFFLINE_PUSH, 0);
        TopicPartition dltP0 = new TopicPartition(TopicNames.OFFLINE_PUSH + ".DLT", 0);
        long base = endOffset(p0);
        long dltBase = endOffset(dltP0);
        seedGroupOffsetsToEnd(groupId, TopicNames.OFFLINE_PUSH);

        // 10a: batch.size == 1 且抛出明确 TERMINAL_FAILED (NonRetryableQueueFailure)，0 次额外重试直接 DLT。
        AtomicInteger terminalCalls = new AtomicInteger();
        AtomicInteger retryableCalls = new AtomicInteger();
        AtomicInteger multiBatchCalls = new AtomicInteger();
        List<String> succeededKeys = new CopyOnWriteArrayList<>();

        try (BrokerApp app = startApp(groupId, realTemplate, TopicNames.OFFLINE_PUSH, byte[].class, payloads -> {
            String first = new String(payloads.get(0), StandardCharsets.UTF_8);
            if (payloads.size() == 1 && "terminal-1".equals(first)) {
                terminalCalls.incrementAndGet();
                throw new TerminalTestFailure("device token invalid");
            }
            if (payloads.size() == 1 && "retryable-1".equals(first)) {
                if (retryableCalls.incrementAndGet() <= 2) {
                    throw new IllegalStateException("apns transient 503");
                }
                succeededKeys.add(first);
                return;
            }
            if (payloads.size() >= 2 && "multi-healthy".equals(first)) {
                if (multiBatchCalls.incrementAndGet() == 1) {
                    throw new TerminalTestFailure("unindexed non-retryable on multi-record batch");
                }
                for (byte[] payload : payloads) {
                    succeededKeys.add(new String(payload, StandardCharsets.UTF_8));
                }
                return;
            }
            for (byte[] payload : payloads) {
                succeededKeys.add(new String(payload, StandardCharsets.UTF_8));
            }
        }, 4, 25L, 1)) {
            awaitAtMost(Duration.ofSeconds(10), () -> assertThat(app.assignedPartitions()).isNotEmpty());

            sendSync(TopicNames.OFFLINE_PUSH, 0, "k-term", "terminal-1".getBytes(StandardCharsets.UTF_8));
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(committedOffset(groupId, p0)).isEqualTo(base + 1));
            assertThat(terminalCalls.get()).isEqualTo(1);
            List<ConsumerRecord<String, byte[]>> dltAfterTerm = readRecordsFrom(dltP0, dltBase);
            assertThat(dltAfterTerm).extracting(ConsumerRecord::key).containsExactly("k-term");

            // 10b: 单条临时错误仍按有界退避重试成功，不进 DLT。
            sendSync(TopicNames.OFFLINE_PUSH, 0, "k-retry", "retryable-1".getBytes(StandardCharsets.UTF_8));
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(committedOffset(groupId, p0)).isEqualTo(base + 2));
            assertThat(retryableCalls.get()).isEqualTo(3);
            assertThat(succeededKeys).contains("retryable-1");
            assertThat(readRecordsFrom(dltP0, dltBase)).hasSize(1);

            // 10c: 无索引多条批次抛出 NonRetryableQueueFailure 不得 0 退避直接将健康前序送入 DLT。
            // 预先写入两条消息再启动独立消费组，保证首轮 poll 稳定拉到 size == 2 的多条批次。
            String multiGroup = uniqueGroup("c10-multi");
            long multiBase = endOffset(p0);
            seedGroupOffsetsToEnd(multiGroup, TopicNames.OFFLINE_PUSH);
            sendSync(TopicNames.OFFLINE_PUSH, 0, "k-multi-a", "multi-healthy".getBytes(StandardCharsets.UTF_8));
            sendSync(TopicNames.OFFLINE_PUSH, 0, "k-multi-b", "multi-other".getBytes(StandardCharsets.UTF_8));

            try (BrokerApp multiApp = startApp(multiGroup, realTemplate, TopicNames.OFFLINE_PUSH, byte[].class, payloads -> {
                assertThat(payloads).hasSize(2);
                if (multiBatchCalls.incrementAndGet() == 1) {
                    throw new TerminalTestFailure("unindexed non-retryable on multi-record batch");
                }
                for (byte[] payload : payloads) {
                    succeededKeys.add(new String(payload, StandardCharsets.UTF_8));
                }
            }, 4, 25L, 1)) {
                awaitAtMost(Duration.ofSeconds(15), () ->
                        assertThat(committedOffset(multiGroup, p0)).isEqualTo(multiBase + 2));
            }
            assertThat(multiBatchCalls.get()).isEqualTo(2);
            assertThat(succeededKeys).contains("multi-healthy", "multi-other");
            assertThat(readRecordsFrom(dltP0, dltBase)).hasSize(1);
        }
    }

    @Test
    void c04_dltAckSucceededThenCommitSyncFailsAndRestartRecoversWithStableIdentity() throws Exception {
        String groupId = uniqueGroup("c04");
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        TopicPartition dltP0 = new TopicPartition(TopicNames.INGRESS + ".DLT", 0);
        long base = endOffset(p0);
        long dltBase = endOffset(dltP0);
        seedGroupOffsetsToEnd(groupId, TopicNames.INGRESS);

        sendSync(TopicNames.INGRESS, 0, "k-a", protoBytes("c04-A"));
        sendSync(TopicNames.INGRESS, 0, "k-b", protoBytes("c04-B-conflict"));
        sendSync(TopicNames.INGRESS, 0, "k-c", protoBytes("c04-C"));

        AtomicBoolean failRecoveredCommit = new AtomicBoolean(true);
        Set<String> completed = ConcurrentHashMap.newKeySet();
        List<String> executions = new CopyOnWriteArrayList<>();
        Consumer<List<Message>> listener = messages -> {
            for (int i = 0; i < messages.size(); i++) {
                String id = messages.get(i).getServerMsgId();
                if (completed.contains(id)) {
                    continue;
                }
                if ("c04-B-conflict".equals(id)) {
                    throw BatchMessageProcessingException.nonRetryable(i, "deterministic conflict on c04-B");
                }
                completed.add(id);
                executions.add(id);
            }
        };

        try (BrokerApp app1 = startAppWithCommitHook(
                groupId,
                realTemplate,
                TopicNames.INGRESS,
                Message.class,
                listener,
                2,
                20L,
                1,
                offsets -> {
                    OffsetAndMetadata oam = offsets.get(p0);
                    if (oam != null && oam.offset() == base + 2 && failRecoveredCommit.compareAndSet(true, false)) {
                        throw new org.apache.kafka.common.errors.TimeoutException("injected commitSync failure after DLT ACK");
                    }
                })) {
            awaitAtMost(Duration.ofSeconds(15), () -> {
                assertThat(app1.container().isPartitionPaused(p0)).isTrue();
                assertThat(app1.control().list().get(0).paused()).isTrue();
            });
            // A 已提交至 base+1；B 的 DLT ACK 成功但 commitSync(base+2) 失败，真实 Broker 位点停在 base+1。
            assertThat(committedOffset(groupId, p0)).isEqualTo(base + 1);
            List<ConsumerRecord<String, byte[]>> dltBeforeRestart = readRecordsFrom(dltP0, dltBase);
            assertThat(dltBeforeRestart).hasSize(1);
            assertDltIdentityHeaders(dltBeforeRestart.get(0), TopicNames.INGRESS, 0, base + 1);
        }

        // 重启同 groupId 新实例后恢复完成 C，A 业务层不重复，at-least-once DLT 保持一致原始身份头。
        try (BrokerApp app2 = startApp(groupId, realTemplate, TopicNames.INGRESS, Message.class, listener, 2, 20L, 1)) {
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(committedOffset(groupId, p0)).isEqualTo(base + 3));
        }

        assertThat(executions).containsExactly("c04-A", "c04-C");
        List<ConsumerRecord<String, byte[]>> allDlt = readRecordsFrom(dltP0, dltBase);
        assertThat(allDlt).hasSizeGreaterThanOrEqualTo(1);
        for (ConsumerRecord<String, byte[]> dltRecord : allDlt) {
            assertThat(dltRecord.key()).isEqualTo("k-b");
            assertDltIdentityHeaders(dltRecord, TopicNames.INGRESS, 0, base + 1);
        }
    }

    @Test
    void c12_realCooperativeRebalanceDuringRetrySleepNeverLosesMessagesOrCommitsUnprocessed() throws Exception {
        String groupId = uniqueGroup("c12");
        Map<Integer, Long> baseOffsets = new LinkedHashMap<>();
        Map<Integer, Long> dltBaseOffsets = new LinkedHashMap<>();
        for (int p = 0; p < PARTITIONS; p++) {
            baseOffsets.put(p, endOffset(new TopicPartition(TopicNames.INGRESS, p)));
            dltBaseOffsets.put(p, endOffset(new TopicPartition(TopicNames.INGRESS + ".DLT", p)));
        }
        seedGroupOffsetsToEnd(groupId, TopicNames.INGRESS);

        for (int p = 0; p < PARTITIONS; p++) {
            sendSync(TopicNames.INGRESS, p, "k-" + p + "-0", protoBytes("m-" + p + "-0"));
        }

        CountDownLatch c1EnteredRetry = new CountDownLatch(1);
        AtomicBoolean c1Fail = new AtomicBoolean(true);
        AtomicInteger c1Attempts = new AtomicInteger();
        Set<String> processedByC1 = ConcurrentHashMap.newKeySet();
        Set<String> processedByC2 = ConcurrentHashMap.newKeySet();

        try (BrokerApp c1 = startApp(groupId, realTemplate, TopicNames.INGRESS, Message.class, messages -> {
            int attempt = c1Attempts.incrementAndGet();
            if (attempt == 1) {
                c1EnteredRetry.countDown();
            }
            if (c1Fail.get()) {
                throw new IllegalStateException("c1 transient failure attempt=" + attempt);
            }
            for (Message msg : messages) {
                processedByC1.add(msg.getServerMsgId());
            }
        }, 2, 1_500L, 1)) {
            assertThat(c1EnteredRetry.await(15, TimeUnit.SECONDS)).isTrue();
            // c1 正在重试休眠中，加入 c2 触发真实 CooperativeSticky 重平衡撤销 c1 部分分区。
            try (BrokerApp c2 = startApp(groupId, realTemplate, TopicNames.INGRESS, Message.class, messages -> {
                for (Message msg : messages) {
                    processedByC2.add(msg.getServerMsgId());
                }
            }, 2, 100L, 1)) {
                awaitAtMost(Duration.ofSeconds(15), () -> {
                    assertThat(c2.assignedPartitions()).isNotEmpty();
                    assertThat(c1.assignedPartitions().size()).isLessThan(PARTITIONS);
                    assertThat(processedByC2.size()).isEqualTo(c2.assignedPartitions().size());
                });

                // 等待 c1 完成重平衡回拨/暂停或下轮拉取后放行 c1，并向全部 4 个分区写入第 2 批消息。
                c1Fail.set(false);
                if (c1.control().list().get(0).paused()) {
                    c1.control().resume(groupId);
                }
                for (int p = 0; p < PARTITIONS; p++) {
                    sendSync(TopicNames.INGRESS, p, "k-" + p + "-1", protoBytes("m-" + p + "-1"));
                }

                awaitAtMost(Duration.ofSeconds(20), () -> {
                    if (c1.control().list().get(0).paused()) {
                        c1.control().resume(groupId);
                    }
                    for (int p = 0; p < PARTITIONS; p++) {
                        assertThat(committedOffset(groupId, new TopicPartition(TopicNames.INGRESS, p)))
                                .isEqualTo(baseOffsets.get(p) + 2);
                    }
                });
            }
        }

        Set<String> allProcessed = new LinkedHashSet<>();
        allProcessed.addAll(processedByC1);
        allProcessed.addAll(processedByC2);
        assertThat(allProcessed).containsExactlyInAnyOrder(
                "m-0-0", "m-1-0", "m-2-0", "m-3-0",
                "m-0-1", "m-1-1", "m-2-1", "m-3-1");
        for (int p = 0; p < PARTITIONS; p++) {
            assertThat(readRecordsFrom(new TopicPartition(TopicNames.INGRESS + ".DLT", p), dltBaseOffsets.get(p)))
                    .isEmpty();
        }
    }

    @Test
    void c13_newlyAssignedPartitionsDuringRetrySleepMustResumeWhileExternallyPausedStaysPaused() throws Exception {
        String groupId = uniqueGroup("c13");
        seedGroupOffsetsToEnd(groupId, TopicNames.INGRESS);

        CountDownLatch c1EnteredRetry = new CountDownLatch(1);
        AtomicBoolean c1FailOnce = new AtomicBoolean(false);
        Set<String> c1Processed = ConcurrentHashMap.newKeySet();
        Set<String> c2Processed = ConcurrentHashMap.newKeySet();

        BrokerApp c2 = startApp(groupId, realTemplate, TopicNames.INGRESS, Message.class, messages -> {
            for (Message msg : messages) {
                c2Processed.add(msg.getServerMsgId());
            }
        }, 2, 100L, 1);

        try (BrokerApp c1 = startApp(groupId, realTemplate, TopicNames.INGRESS, Message.class, messages -> {
            if (c1FailOnce.compareAndSet(true, false)) {
                c1EnteredRetry.countDown();
                throw new IllegalStateException("c1 transient once during scale-down");
            }
            for (Message msg : messages) {
                c1Processed.add(msg.getServerMsgId());
            }
        }, 2, 1_500L, 1)) {
            awaitAtMost(Duration.ofSeconds(15), () -> {
                assertThat(c1.assignedPartitions().size()).isGreaterThanOrEqualTo(2);
                assertThat(c2.assignedPartitions()).isNotEmpty();
                assertThat(c1.assignedPartitions().size() + c2.assignedPartitions().size()).isEqualTo(PARTITIONS);
            });

            List<TopicPartition> c1Before = new ArrayList<>(c1.assignedPartitions());
            List<TopicPartition> c2Before = new ArrayList<>(c2.assignedPartitions());
            TopicPartition triggerTp = c1Before.get(0);
            TopicPartition externallyPausedTp = c1Before.get(1);

            // 运维/外部显式暂停 c1 持有的一个分区，验证重试恢复不会错误解除外部暂停。
            c1.container().pausePartition(externallyPausedTp);
            awaitAtMost(Duration.ofSeconds(10), () -> assertThat(c1.container().isPartitionPaused(externallyPausedTp)).isTrue());

            c1FailOnce.set(true);
            sendSync(TopicNames.INGRESS, triggerTp.partition(), "k-trigger", protoBytes("c13-trigger"));
            assertThat(c1EnteredRetry.await(15, TimeUnit.SECONDS)).isTrue();

            // 在 c1 重试休眠期间关闭 c2，触发真实重平衡将 c2 分区分配给 c1。
            c2.close();

            awaitAtMost(Duration.ofSeconds(20), () -> {
                assertThat(c1.assignedPartitions()).hasSize(PARTITIONS);
                assertThat(c1Processed).contains("c13-trigger");
            });

            List<String> expectedNewIds = new ArrayList<>();
            Map<TopicPartition, Long> expectedNewOffsets = new LinkedHashMap<>();
            for (TopicPartition newTp : c2Before) {
                long beforeOffset = endOffset(newTp);
                String id = "c13-new-p" + newTp.partition();
                expectedNewIds.add(id);
                expectedNewOffsets.put(newTp, beforeOffset + 1);
                sendSync(TopicNames.INGRESS, newTp.partition(), "k-" + id, protoBytes(id));
            }
            long extBefore = endOffset(externallyPausedTp);
            sendSync(TopicNames.INGRESS, externallyPausedTp.partition(), "k-ext", protoBytes("c13-ext-paused"));

            awaitAtMost(Duration.ofSeconds(15), () -> {
                assertThat(c1Processed).containsAll(expectedNewIds);
                for (Map.Entry<TopicPartition, Long> entry : expectedNewOffsets.entrySet()) {
                    assertThat(committedOffset(groupId, entry.getKey())).isEqualTo(entry.getValue());
                }
            });

            // 外部显式暂停的分区必须仍处于 paused 状态，未错误恢复消费。
            assertThat(c1.container().isPartitionPaused(externallyPausedTp)).isTrue();
            assertThat(c1Processed).doesNotContain("c13-ext-paused");

            // 显式解除外部暂停后应立即恢复消费并提交位点。
            c1.container().resumePartition(externallyPausedTp);
            awaitAtMost(Duration.ofSeconds(15), () -> {
                assertThat(c1Processed).contains("c13-ext-paused");
                assertThat(committedOffset(groupId, externallyPausedTp)).isEqualTo(extBefore + 1);
            });
        } finally {
            c2.close();
        }
    }

    @Test
    void c14_nonIngressDeliveryMalformedDltTransientFailureNeverDragsHealthyRecordToDlt() throws Exception {
        String groupId = uniqueGroup("c14");
        TopicPartition p0 = new TopicPartition(TopicNames.OFFLINE_PUSH, 0);
        TopicPartition dltP0 = new TopicPartition(TopicNames.OFFLINE_PUSH + ".DLT", 0);
        long base = endOffset(p0);
        long dltBase = endOffset(dltP0);
        seedGroupOffsetsToEnd(groupId, TopicNames.OFFLINE_PUSH);

        sendSync(TopicNames.OFFLINE_PUSH, 0, "k-healthyA", protoBytes("deliv-healthy-A"));
        sendSync(TopicNames.OFFLINE_PUSH, 0, "k-malformed", new byte[]{0x7f, 0x05, 0x01});

        AtomicInteger dltSendCount = new AtomicInteger();
        KafkaTemplate<String, byte[]> flakyDlt = new KafkaTemplate<>(producerFactory) {
            @Override
            public CompletableFuture<SendResult<String, byte[]>> send(ProducerRecord<String, byte[]> record) {
                if (dltSendCount.incrementAndGet() <= 2) {
                    return CompletableFuture.failedFuture(new IllegalStateException("transient DLT failure #" + dltSendCount.get()));
                }
                return super.send(record);
            }
        };

        List<String> handlerReceived = new CopyOnWriteArrayList<>();
        try (BrokerApp app = startApp(groupId, flakyDlt, TopicNames.OFFLINE_PUSH, Message.class, messages -> {
            for (Message msg : messages) {
                handlerReceived.add(msg.getServerMsgId());
            }
        }, 2, 25L, 1)) {
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(committedOffset(groupId, p0)).isEqualTo(base + 2));
        }

        assertThat(handlerReceived).containsExactly("deliv-healthy-A");
        List<ConsumerRecord<String, byte[]>> dltRecords = readRecordsFrom(dltP0, dltBase);
        assertThat(dltRecords).extracting(ConsumerRecord::key).containsExactly("k-malformed");
        assertDltIdentityHeaders(dltRecords.get(0), TopicNames.OFFLINE_PUSH, 0, base + 1);
    }

    private static <T> BrokerApp startApp(
            String groupId,
            KafkaTemplate<String, byte[]> template,
            String topic,
            Class<T> payloadType,
            Consumer<List<T>> action,
            int maxAttempts,
            long retryIntervalMillis,
            int concurrency) {
        return startAppWithCommitHook(
                groupId, template, topic, payloadType, action, maxAttempts, retryIntervalMillis, concurrency, null);
    }

    private static <T> BrokerApp startAppWithCommitHook(
            String groupId,
            KafkaTemplate<String, byte[]> template,
            String topic,
            Class<T> payloadType,
            Consumer<List<T>> action,
            int maxAttempts,
            long retryIntervalMillis,
            int concurrency,
            Consumer<Map<TopicPartition, OffsetAndMetadata>> beforeCommitSync) {
        KafkaProperties kp = new KafkaProperties();
        kp.setBootstrapServers(List.of(broker.getBrokersAsString()));
        kp.getConsumer().setAutoOffsetReset("earliest");
        kp.getConsumer().getProperties().put(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, "6000");
        kp.getConsumer().getProperties().put(ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG, "300");

        QueueProperties qp = new QueueProperties();
        qp.getKafka().setTransactionalSend(false);
        qp.getConsumer().setMaxAttempts(maxAttempts);
        qp.getConsumer().setRetryIntervalMillis(retryIntervalMillis);

        KafkaQueueAdapter adapter = beforeCommitSync == null
                ? new KafkaQueueAdapter(template, new ObjectMapper(), kp, qp)
                : new KafkaQueueAdapter(template, new ObjectMapper(), kp, qp) {
                    @Override
                    org.springframework.kafka.core.ConsumerFactory<String, byte[]> consumerFactory(
                            String group, Integer maxPollRecords, long batchIntervalMs) {
                        org.springframework.kafka.core.ConsumerFactory<String, byte[]> delegate =
                                super.consumerFactory(group, maxPollRecords, batchIntervalMs);
                        return new org.springframework.kafka.core.ConsumerFactory<>() {
                            @Override
                            public org.apache.kafka.clients.consumer.Consumer<String, byte[]> createConsumer(
                                    String groupIdArg,
                                    String clientIdPrefix,
                                    String clientIdSuffix,
                                    java.util.Properties properties) {
                                org.apache.kafka.clients.consumer.Consumer<String, byte[]> raw =
                                        delegate.createConsumer(groupIdArg, clientIdPrefix, clientIdSuffix, properties);
                                return (org.apache.kafka.clients.consumer.Consumer<String, byte[]>)
                                        java.lang.reflect.Proxy.newProxyInstance(
                                                org.apache.kafka.clients.consumer.Consumer.class.getClassLoader(),
                                                new Class<?>[]{org.apache.kafka.clients.consumer.Consumer.class},
                                                (proxy, method, args) -> {
                                                    if ("commitSync".equals(method.getName())
                                                            && args != null
                                                            && args.length >= 1
                                                            && args[0] instanceof Map<?, ?> map) {
                                                        @SuppressWarnings("unchecked")
                                                        Map<TopicPartition, OffsetAndMetadata> offsets =
                                                                (Map<TopicPartition, OffsetAndMetadata>) map;
                                                        beforeCommitSync.accept(offsets);
                                                    }
                                                    try {
                                                        return method.invoke(raw, args);
                                                    } catch (java.lang.reflect.InvocationTargetException ite) {
                                                        throw ite.getCause();
                                                    }
                                                });
                            }

                            @Override
                            public boolean isAutoCommit() {
                                return delegate.isAutoCommit();
                            }

                            @Override
                            public Map<String, Object> getConfigurationProperties() {
                                return delegate.getConfigurationProperties();
                            }
                        };
                    }
                };
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        ctx.registerBean(QueueProperties.class, () -> qp);
        ctx.registerBean(QueueAdapter.class, () -> adapter);
        ctx.registerBean(QueueListenerBeanPostProcessor.class);
        ctx.refresh();

        QueueListenerBeanPostProcessor processor = ctx.getBean(QueueListenerBeanPostProcessor.class);
        Subscription subscription = adapter.subscribeBatch(
                topic, groupId, concurrency, 100, 5L, payloadType, keyed -> {
                    List<T> payloads = new ArrayList<>(keyed.size());
                    keyed.forEach(km -> payloads.add(km.payload()));
                    action.accept(payloads);
                });
        @SuppressWarnings("unchecked")
        List<Subscription> tracked = (List<Subscription>) ReflectionTestUtils.getField(processor, "subscriptions");
        tracked.add(subscription);
        return new BrokerApp(ctx, subscription);
    }

    private static KafkaTemplate<String, byte[]> delegatingTemplate(
            AtomicBoolean failAll,
            AtomicBoolean wrongPartitionAck) {
        return new KafkaTemplate<>(producerFactory) {
            @Override
            public CompletableFuture<SendResult<String, byte[]>> send(ProducerRecord<String, byte[]> record) {
                if (failAll != null && failAll.get()) {
                    return CompletableFuture.failedFuture(new IllegalStateException("injected DLT send failure"));
                }
                if (wrongPartitionAck != null && wrongPartitionAck.get()) {
                    int wrongPart = (record.partition() == null ? 0 : record.partition()) == 0 ? 1 : 0;
                    RecordMetadata bogus = new RecordMetadata(
                            new TopicPartition(record.topic(), wrongPart), 0L, 0, 0L, 0, 0);
                    return CompletableFuture.completedFuture(new SendResult<>(record, bogus));
                }
                return super.send(record);
            }
        };
    }

    private static RecordMetadata sendSync(String topic, int partition, String key, byte[] payload) throws Exception {
        return realTemplate.send(new ProducerRecord<>(topic, partition, key, payload))
                .get(10, TimeUnit.SECONDS)
                .getRecordMetadata();
    }

    private static void seedGroupOffsetsToEnd(String groupId, String topic) throws Exception {
        Map<TopicPartition, OffsetAndMetadata> offsets = new LinkedHashMap<>();
        for (int p = 0; p < PARTITIONS; p++) {
            TopicPartition tp = new TopicPartition(topic, p);
            offsets.put(tp, new OffsetAndMetadata(endOffset(tp)));
        }
        adminClient.alterConsumerGroupOffsets(groupId, offsets).all().get(10, TimeUnit.SECONDS);
    }

    private static long endOffset(TopicPartition tp) {
        try (KafkaConsumer<String, byte[]> consumer = createReadOnlyConsumer()) {
            return consumer.endOffsets(List.of(tp)).getOrDefault(tp, 0L);
        }
    }

    private static long committedOffset(String groupId, TopicPartition tp) throws Exception {
        Map<TopicPartition, OffsetAndMetadata> offsets = adminClient.listConsumerGroupOffsets(groupId)
                .partitionsToOffsetAndMetadata()
                .get(10, TimeUnit.SECONDS);
        OffsetAndMetadata oam = offsets.get(tp);
        return oam == null ? -1L : oam.offset();
    }

    private static List<ConsumerRecord<String, byte[]>> readRecordsFrom(TopicPartition tp, long fromOffset) {
        long end = endOffset(tp);
        if (end <= fromOffset) {
            return List.of();
        }
        List<ConsumerRecord<String, byte[]>> results = new ArrayList<>();
        try (KafkaConsumer<String, byte[]> consumer = createReadOnlyConsumer()) {
            consumer.assign(List.of(tp));
            consumer.seek(tp, fromOffset);
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (System.nanoTime() < deadline) {
                ConsumerRecords<String, byte[]> polled = consumer.poll(Duration.ofMillis(100));
                for (ConsumerRecord<String, byte[]> record : polled.records(tp)) {
                    results.add(record);
                }
                if (consumer.position(tp) >= end) {
                    break;
                }
            }
        }
        return results;
    }

    private static KafkaConsumer<String, byte[]> createReadOnlyConsumer() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString());
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        props.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        return new KafkaConsumer<>(props);
    }

    private static byte[] protoBytes(String serverMsgId) {
        Message message = new Message();
        message.setServerMsgId(serverMsgId);
        message.setClientMsgId("cli-" + serverMsgId);
        message.setSenderId("u1");
        message.setReceiverId("u2");
        message.setConversationId("s:u1:u2");
        message.setChatType(ChatType.PRIVATE);
        message.setContentType(ContentType.TEXT);
        message.setContent(("body-" + serverMsgId).getBytes(StandardCharsets.UTF_8));
        message.setSendTime(FIXED_SEND_TIME);
        message.setOptions(new MessageOptions());
        return QueueMessageMapper.toProto(message).toByteArray();
    }

    private static void assertDltIdentityHeaders(
            ConsumerRecord<String, byte[]> record,
            String expectedTopic,
            int expectedPartition,
            long expectedOffset) {
        Header topicHeader = record.headers().lastHeader(KafkaHeaders.DLT_ORIGINAL_TOPIC);
        Header partHeader = record.headers().lastHeader(KafkaHeaders.DLT_ORIGINAL_PARTITION);
        Header offsetHeader = record.headers().lastHeader(KafkaHeaders.DLT_ORIGINAL_OFFSET);
        assertThat(topicHeader).isNotNull();
        assertThat(partHeader).isNotNull();
        assertThat(offsetHeader).isNotNull();
        assertThat(new String(topicHeader.value(), StandardCharsets.UTF_8)).isEqualTo(expectedTopic);
        assertThat(ByteBuffer.wrap(partHeader.value()).getInt()).isEqualTo(expectedPartition);
        assertThat(ByteBuffer.wrap(offsetHeader.value()).getLong()).isEqualTo(expectedOffset);
    }

    private static String uniqueGroup(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(15, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out awaiting latch");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private static void awaitAtMost(Duration timeout, ThrowingRunnable assertion) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        Throwable lastFailure = null;
        while (System.nanoTime() < deadline) {
            try {
                assertion.run();
                return;
            } catch (Throwable failure) {
                lastFailure = failure;
                Thread.sleep(50L);
            }
        }
        if (lastFailure instanceof Exception exception) {
            throw exception;
        }
        if (lastFailure instanceof Error error) {
            throw error;
        }
        throw new AssertionError("Condition not met within " + timeout, lastFailure);
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static final class TerminalTestFailure extends RuntimeException implements NonRetryableQueueFailure {

        private TerminalTestFailure(String message) {
            super(message);
        }

        @Override
        public boolean isNonRetryable() {
            return true;
        }
    }

    private static final class BrokerApp implements AutoCloseable {

        private final AnnotationConfigApplicationContext context;
        private final Subscription subscription;

        private BrokerApp(AnnotationConfigApplicationContext context, Subscription subscription) {
            this.context = context;
            this.subscription = subscription;
        }

        private QueueListenerControl control() {
            return context.getBean(QueueListenerControl.class);
        }

        @SuppressWarnings("unchecked")
        private ConcurrentMessageListenerContainer<String, byte[]> container() {
            return (ConcurrentMessageListenerContainer<String, byte[]>)
                    ReflectionTestUtils.getField(subscription, "container");
        }

        private Collection<TopicPartition> assignedPartitions() {
            Collection<TopicPartition> assigned = container().getAssignedPartitions();
            return assigned == null ? List.of() : assigned;
        }

        @Override
        public void close() {
            context.close();
        }
    }
}
