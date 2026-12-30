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
import com.cheeseocean.im.common.core.queue.annotation.QueueListener;
import com.cheeseocean.im.infra.queue.config.QueueProperties;
import com.cheeseocean.im.infra.queue.processor.BatchFailureMappingException;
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
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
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
 * 第二轮独立复验补充 C 层真实嵌入式 KRaft Broker 探针与回归集。
 *
 * <p>覆盖现有回归集未验证的真实边界：重试休眠期间调用 {@code pausePartition}/{@code resumePartition}、
 * 严格全分区失配撤销与零陈旧重放、DLT 重试休眠期重平衡、{@link QueueListenerBeanPostProcessor}
 * 完整注解链路（{@code groupByKey=true}、单条消费、忠实 {@code OFFLINE_PUSH} 路径）及 C04 原地恢复。</p>
 */
class KafkaQueueAdapterP001Round2IndependentAuditTest {

    private static final int PARTITIONS = 4;
    private static final long FIXED_SEND_TIME = 1_760_000_000_000L;
    private static final String AUDIT_SINGLE_TOPIC = "im-audit-single";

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
                TopicNames.OFFLINE_PUSH + ".DLT",
                AUDIT_SINGLE_TOPIC,
                AUDIT_SINGLE_TOPIC + ".DLT");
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
    void auditProbe1_pausePartitionRequestedDuringRetrySleepMustNotCausePermanentStarvationOnResume()
            throws Exception {
        String groupId = uniqueGroup("audit-p1");
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        TopicPartition p1 = new TopicPartition(TopicNames.INGRESS, 1);
        long b0 = endOffset(p0);
        long b1 = endOffset(p1);
        seedGroupOffsetsToEnd(groupId, TopicNames.INGRESS);

        CountDownLatch enteredRetrySleep = new CountDownLatch(1);
        AtomicBoolean failP0Once = new AtomicBoolean(true);
        Set<String> processed = ConcurrentHashMap.newKeySet();

        try (BrokerApp app = startDirectApp(
                groupId,
                realTemplate,
                TopicNames.INGRESS,
                Message.class,
                messages -> {
                    for (Message msg : messages) {
                        if ("probe1-p0-0".equals(msg.getServerMsgId()) && failP0Once.compareAndSet(true, false)) {
                            enteredRetrySleep.countDown();
                            throw new IllegalStateException("transient failure to enter sleepWithConsumerHeartbeat");
                        }
                        processed.add(msg.getServerMsgId());
                    }
                },
                3,
                1_200L,
                1,
                null)) {
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(app.assignedPartitions()).hasSize(PARTITIONS));

            sendSync(TopicNames.INGRESS, 0, "k-p0-0", protoBytes("probe1-p0-0"));
            assertThat(enteredRetrySleep.await(15, TimeUnit.SECONDS)).isTrue();
            // 等消费线程进入 sleepWithConsumerHeartbeat 并执行 consumer.pause(toPause)。
            Thread.sleep(200L);

            // 在重试休眠期间，对同一消费者已持有的活跃分区 p1 发出单分区暂停请求。
            app.container().pausePartition(p1);

            // 等待 p0 重试完成并提交位点。
            awaitAtMost(Duration.ofSeconds(15), () -> {
                assertThat(processed).contains("probe1-p0-0");
                assertThat(committedOffset(groupId, p0)).isEqualTo(b0 + 1);
            });

            // 解除 p1 暂停并发送新消息：若 ListenerConsumer.pausedPartitions 失同步，p1 将永久饥饿。
            app.container().resumePartition(p1);
            sendSync(TopicNames.INGRESS, 1, "k-p1-after", protoBytes("probe1-p1-after"));

            boolean p1Resumed;
            try {
                awaitAtMost(Duration.ofSeconds(6), () -> {
                    assertThat(processed).contains("probe1-p1-after");
                    assertThat(committedOffset(groupId, p1)).isEqualTo(b1 + 1);
                });
                p1Resumed = true;
            } catch (AssertionError starved) {
                p1Resumed = false;
            }

            System.out.println("AUDIT_PROBE1_RESULT p1Resumed=" + p1Resumed
                    + " isPartitionPauseRequested(p1)=" + app.container().isPartitionPauseRequested(p1)
                    + " isPartitionPaused(p1)=" + app.container().isPartitionPaused(p1)
                    + " committedP1=" + committedOffset(groupId, p1)
                    + " expectedP1=" + (b1 + 1));
            assertThat(p1Resumed)
                    .as("Partition p1 paused via container.pausePartition during retry sleep must resume after resumePartition")
                    .isTrue();
        }
    }

    @Test
    void auditProbe1b_pauseFailingPartitionItselfDuringRetrySleepMustResumeAfterResumePartition() throws Exception {
        String groupId = uniqueGroup("audit-p1b");
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        long b0 = endOffset(p0);
        seedGroupOffsetsToEnd(groupId, TopicNames.INGRESS);

        CountDownLatch enteredRetrySleep = new CountDownLatch(1);
        AtomicBoolean failP0 = new AtomicBoolean(true);
        Set<String> processed = ConcurrentHashMap.newKeySet();

        try (BrokerApp app = startDirectApp(
                groupId,
                realTemplate,
                TopicNames.INGRESS,
                Message.class,
                messages -> {
                    for (Message msg : messages) {
                        if ("probe1b-p0-0".equals(msg.getServerMsgId()) && failP0.get()) {
                            enteredRetrySleep.countDown();
                            throw new IllegalStateException("transient failure on p0");
                        }
                        processed.add(msg.getServerMsgId());
                    }
                },
                3,
                1_200L,
                1,
                null)) {
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(app.assignedPartitions()).hasSize(PARTITIONS));

            sendSync(TopicNames.INGRESS, 0, "k-p0-0", protoBytes("probe1b-p0-0"));
            assertThat(enteredRetrySleep.await(15, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(200L);

            // 在 p0 重试休眠期间暂停 p0 本身，触发 ensureContainerActive 中断重试；随后恢复依赖并解除暂停。
            app.container().pausePartition(p0);
            Thread.sleep(300L);
            failP0.set(false);
            app.container().resumePartition(p0);

            boolean p0Resumed;
            try {
                awaitAtMost(Duration.ofSeconds(6), () -> {
                    assertThat(processed).contains("probe1b-p0-0");
                    assertThat(committedOffset(groupId, p0)).isEqualTo(b0 + 1);
                });
                p0Resumed = true;
            } catch (AssertionError starved) {
                p0Resumed = false;
            }

            System.out.println("AUDIT_PROBE1B_RESULT p0Resumed=" + p0Resumed
                    + " isPartitionPauseRequested(p0)=" + app.container().isPartitionPauseRequested(p0)
                    + " isPartitionPaused(p0)=" + app.container().isPartitionPaused(p0)
                    + " committedP0=" + committedOffset(groupId, p0)
                    + " expectedP0=" + (b0 + 1));
            assertThat(p0Resumed)
                    .as("Failing partition p0 paused via container.pausePartition during retry sleep must resume after resumePartition")
                    .isTrue();
        }
    }

    @Test
    void auditProbe1c_containerWidePauseDuringRetrySleepResumesCleanlyViaControl() throws Exception {
        String groupId = uniqueGroup("audit-p1c");
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        long b0 = endOffset(p0);
        seedGroupOffsetsToEnd(groupId, TopicNames.INGRESS);

        CountDownLatch enteredRetrySleep = new CountDownLatch(1);
        AtomicBoolean failP0 = new AtomicBoolean(true);
        Set<String> processed = ConcurrentHashMap.newKeySet();

        try (BrokerApp app = startDirectApp(
                groupId,
                realTemplate,
                TopicNames.INGRESS,
                Message.class,
                messages -> {
                    for (Message msg : messages) {
                        if ("probe1c-p0-0".equals(msg.getServerMsgId()) && failP0.get()) {
                            enteredRetrySleep.countDown();
                            throw new IllegalStateException("transient failure on p0");
                        }
                        processed.add(msg.getServerMsgId());
                    }
                },
                3,
                1_200L,
                1,
                null)) {
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(app.assignedPartitions()).hasSize(PARTITIONS));

            sendSync(TopicNames.INGRESS, 0, "k-p0-0", protoBytes("probe1c-p0-0"));
            assertThat(enteredRetrySleep.await(15, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(200L);

            app.control().pause(groupId);
            awaitAtMost(Duration.ofSeconds(10), () -> assertThat(app.container().isContainerPaused()).isTrue());
            assertThat(committedOffset(groupId, p0)).isEqualTo(b0);

            failP0.set(false);
            app.control().resume(groupId);
            awaitAtMost(Duration.ofSeconds(15), () -> {
                assertThat(processed).contains("probe1c-p0-0");
                assertThat(committedOffset(groupId, p0)).isEqualTo(b0 + 1);
            });
            System.out.println("AUDIT_PROBE1C_RESULT containerWidePauseResumed=true committedP0=" + committedOffset(groupId, p0));
        }
    }

    @Test
    void auditProbe2_strictC12VerifiesAll4PartitionsInFailingBatchPartialRevocationAndZeroStaleReexecution()
            throws Exception {
        String groupId = uniqueGroup("audit-p2-c12");
        Map<Integer, Long> baseOffsets = new LinkedHashMap<>();
        Map<Integer, Long> dltBaseOffsets = new LinkedHashMap<>();
        for (int p = 0; p < PARTITIONS; p++) {
            baseOffsets.put(p, endOffset(new TopicPartition(TopicNames.INGRESS, p)));
            dltBaseOffsets.put(p, endOffset(new TopicPartition(TopicNames.INGRESS + ".DLT", p)));
        }
        seedGroupOffsetsToEnd(groupId, TopicNames.INGRESS);

        for (int p = 0; p < PARTITIONS; p++) {
            sendSync(TopicNames.INGRESS, p, "k-" + p + "-0", protoBytes("strict-" + p + "-0"));
        }

        CountDownLatch allFourInOneFailingBatch = new CountDownLatch(1);
        AtomicBoolean c1Fail = new AtomicBoolean(true);
        AtomicInteger staleFullBatchAfterRevoke = new AtomicInteger();
        AtomicBoolean c2Joined = new AtomicBoolean(false);
        Set<String> c1Processed = ConcurrentHashMap.newKeySet();
        Set<String> c2Processed = ConcurrentHashMap.newKeySet();
        List<Integer> c1BatchSizes = new CopyOnWriteArrayList<>();

        try (BrokerApp c1 = startDirectApp(
                groupId,
                realTemplate,
                TopicNames.INGRESS,
                Message.class,
                messages -> {
                    c1BatchSizes.add(messages.size());
                    if (messages.size() == PARTITIONS && c2Joined.get()) {
                        staleFullBatchAfterRevoke.incrementAndGet();
                    }
                    if (c1Fail.get()) {
                        if (messages.size() == PARTITIONS) {
                            allFourInOneFailingBatch.countDown();
                        }
                        throw new IllegalStateException("strict c12 transient failure");
                    }
                    for (Message msg : messages) {
                        c1Processed.add(msg.getServerMsgId());
                    }
                },
                3,
                1_500L,
                1,
                null)) {
            assertThat(allFourInOneFailingBatch.await(15, TimeUnit.SECONDS))
                    .as("c1 must observe all 4 partitions in a single failing batch before triggering rebalance")
                    .isTrue();

            try (BrokerApp c2 = startDirectApp(
                    groupId,
                    realTemplate,
                    TopicNames.INGRESS,
                    Message.class,
                    messages -> {
                        for (Message msg : messages) {
                            c2Processed.add(msg.getServerMsgId());
                        }
                    },
                    2,
                    100L,
                    1,
                    null)) {
                awaitAtMost(Duration.ofSeconds(15), () -> {
                    int c2Count = c2.assignedPartitions().size();
                    int c1Count = c1.assignedPartitions().size();
                    assertThat(c2Count).isBetween(1, PARTITIONS - 1);
                    assertThat(c1Count).isEqualTo(PARTITIONS - c2Count);
                    assertThat(c2Processed.size()).isEqualTo(c2Count);
                });
                c2Joined.set(true);

                c1Fail.set(false);
                for (int p = 0; p < PARTITIONS; p++) {
                    sendSync(TopicNames.INGRESS, p, "k-" + p + "-1", protoBytes("strict-" + p + "-1"));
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

        Set<String> all = new LinkedHashSet<>();
        all.addAll(c1Processed);
        all.addAll(c2Processed);
        assertThat(all).containsExactlyInAnyOrder(
                "strict-0-0", "strict-1-0", "strict-2-0", "strict-3-0",
                "strict-0-1", "strict-1-1", "strict-2-1", "strict-3-1");
        assertThat(staleFullBatchAfterRevoke.get()).isZero();
        for (int p = 0; p < PARTITIONS; p++) {
            assertThat(readRecordsFrom(new TopicPartition(TopicNames.INGRESS + ".DLT", p), dltBaseOffsets.get(p)))
                    .isEmpty();
        }
        System.out.println("AUDIT_PROBE2_RESULT c1BatchSizes=" + c1BatchSizes
                + " staleFullBatchAfterRevoke=" + staleFullBatchAfterRevoke.get()
                + " c1Processed=" + c1Processed.size()
                + " c2Processed=" + c2Processed.size());
    }

    @Test
    void auditProbe3_rebalanceDuringDltRetrySleepProtectsAllPartitionsAndIsolatesBadRecordOnce() throws Exception {
        String groupId = uniqueGroup("audit-p3-dlt-rebal");
        Map<Integer, Long> baseOffsets = new LinkedHashMap<>();
        Map<Integer, Long> dltBaseOffsets = new LinkedHashMap<>();
        for (int p = 0; p < PARTITIONS; p++) {
            baseOffsets.put(p, endOffset(new TopicPartition(TopicNames.INGRESS, p)));
            dltBaseOffsets.put(p, endOffset(new TopicPartition(TopicNames.INGRESS + ".DLT", p)));
        }
        seedGroupOffsetsToEnd(groupId, TopicNames.INGRESS);

        sendSync(TopicNames.INGRESS, 0, "k-p0-a", protoBytes("p3-p0-a"));
        sendSync(TopicNames.INGRESS, 0, "k-p0-bad", protoBytes("p3-p0-bad"));
        sendSync(TopicNames.INGRESS, 0, "k-p0-c", protoBytes("p3-p0-c"));
        for (int p = 1; p < PARTITIONS; p++) {
            sendSync(TopicNames.INGRESS, p, "k-p" + p + "-ok", protoBytes("p3-p" + p + "-ok"));
        }

        CountDownLatch dltFirstFailed = new CountDownLatch(1);
        AtomicBoolean failDlt = new AtomicBoolean(true);
        Set<String> completed = ConcurrentHashMap.newKeySet();

        KafkaTemplate<String, byte[]> controlledTemplate = new KafkaTemplate<>(producerFactory) {
            @Override
            public CompletableFuture<SendResult<String, byte[]>> send(ProducerRecord<String, byte[]> record) {
                if (failDlt.get()) {
                    dltFirstFailed.countDown();
                    return CompletableFuture.failedFuture(new IllegalStateException("injected transient DLT failure"));
                }
                return super.send(record);
            }
        };

        Consumer<List<Message>> sharedListener = messages -> {
            for (int i = 0; i < messages.size(); i++) {
                String id = messages.get(i).getServerMsgId();
                if (completed.contains(id)) {
                    continue;
                }
                if ("p3-p0-bad".equals(id)) {
                    throw BatchMessageProcessingException.nonRetryable(i, "deterministic conflict");
                }
                completed.add(id);
            }
        };

        try (BrokerApp c1 = startDirectApp(
                groupId, controlledTemplate, TopicNames.INGRESS, Message.class, sharedListener, 3, 1_500L, 1, null)) {
            assertThat(dltFirstFailed.await(15, TimeUnit.SECONDS)).isTrue();

            // DLT 重试休眠期间加入健康消费者 c2，触发真实协作重平衡。
            try (BrokerApp c2 = startDirectApp(
                    groupId, realTemplate, TopicNames.INGRESS, Message.class, sharedListener, 3, 100L, 1, null)) {
                awaitAtMost(Duration.ofSeconds(15), () -> {
                    assertThat(c2.assignedPartitions()).isNotEmpty();
                    assertThat(c1.assignedPartitions().size()).isLessThan(PARTITIONS);
                });

                failDlt.set(false);
                awaitAtMost(Duration.ofSeconds(20), () -> {
                    if (c1.control().list().get(0).paused()) {
                        c1.control().resume(groupId);
                    }
                    assertThat(committedOffset(groupId, new TopicPartition(TopicNames.INGRESS, 0)))
                            .isEqualTo(baseOffsets.get(0) + 3);
                    for (int p = 1; p < PARTITIONS; p++) {
                        assertThat(committedOffset(groupId, new TopicPartition(TopicNames.INGRESS, p)))
                                .isEqualTo(baseOffsets.get(p) + 1);
                    }
                });
            }
        }

        assertThat(completed).containsExactlyInAnyOrder(
                "p3-p0-a", "p3-p0-c", "p3-p1-ok", "p3-p2-ok", "p3-p3-ok");
        List<ConsumerRecord<String, byte[]>> dlt0 =
                readRecordsFrom(new TopicPartition(TopicNames.INGRESS + ".DLT", 0), dltBaseOffsets.get(0));
        assertThat(dlt0).extracting(ConsumerRecord::key).containsExactly("k-p0-bad");
        assertDltIdentityHeaders(dlt0.get(0), TopicNames.INGRESS, 0, baseOffsets.get(0) + 1);
        for (int p = 1; p < PARTITIONS; p++) {
            assertThat(readRecordsFrom(new TopicPartition(TopicNames.INGRESS + ".DLT", p), dltBaseOffsets.get(p)))
                    .isEmpty();
        }
    }

    @Test
    void auditProbe4_realAnnotationProcessorGroupByKeyInterleavedAndMalformedOnRealBroker() throws Exception {
        String groupId = "audit-p4-grouped";
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        TopicPartition dltP0 = new TopicPartition(TopicNames.INGRESS + ".DLT", 0);
        long base = endOffset(p0);
        long dltBase = endOffset(dltP0);
        seedGroupOffsetsToEnd(groupId, TopicNames.INGRESS);

        // [k1:A@0, k2:B@1, k1:C(fail)@2] -> 交错分组失败不得越过未处理的 k2:B@1。
        sendSync(TopicNames.INGRESS, 0, "k1", protoBytes("g4-A"));
        sendSync(TopicNames.INGRESS, 0, "k2", protoBytes("g4-B"));
        sendSync(TopicNames.INGRESS, 0, "k1", protoBytes("g4-C"));
        sendSync(TopicNames.INGRESS, 0, "k-mal", new byte[]{0x7f, 0x09});
        sendSync(TopicNames.INGRESS, 0, "k1", protoBytes("g4-D"));

        AtomicBoolean failInterleavedC = new AtomicBoolean(true);
        Set<String> processed = ConcurrentHashMap.newKeySet();

        GroupedIngressListener bean = new GroupedIngressListener(messages -> {
            for (int i = 0; i < messages.size(); i++) {
                String id = messages.get(i).getServerMsgId();
                if ("g4-C".equals(id) && failInterleavedC.get()) {
                    throw BatchMessageProcessingException.nonRetryable(i, "interleaved k1 failure");
                }
                processed.add(id);
            }
        });

        try (AnnotatedApp app = startAnnotatedApp(realTemplate, bean, 2, 20L)) {
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(app.control().list().get(0).paused()).isTrue());
            // 交错分组触发 BatchFailureMappingException：不得提交任何位点、不得误写 DLT。
            assertThat(committedOffset(groupId, p0)).isEqualTo(base);
            assertThat(readRecordsFrom(dltP0, dltBase)).isEmpty();

            failInterleavedC.set(false);
            app.control().resume(groupId);
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(committedOffset(groupId, p0)).isEqualTo(base + 5));
        }

        assertThat(processed).containsExactlyInAnyOrder("g4-A", "g4-B", "g4-C", "g4-D");
        List<ConsumerRecord<String, byte[]>> dlt = readRecordsFrom(dltP0, dltBase);
        assertThat(dlt).extracting(ConsumerRecord::key).containsExactly("k-mal");
        assertDltIdentityHeaders(dlt.get(0), TopicNames.INGRESS, 0, base + 3);
    }

    @Test
    void auditProbe5_realAnnotationProcessorOfflinePushFaithfulContractAndMappingFailureRetry() throws Exception {
        String groupId = "audit-p5-offline";
        TopicPartition p0 = new TopicPartition(TopicNames.OFFLINE_PUSH, 0);
        TopicPartition dltP0 = new TopicPartition(TopicNames.OFFLINE_PUSH + ".DLT", 0);
        long base = endOffset(p0);
        long dltBase = endOffset(dltP0);
        seedGroupOffsetsToEnd(groupId, TopicNames.OFFLINE_PUSH);

        AtomicInteger singleTerminalCalls = new AtomicInteger();
        AtomicInteger indexedBatchTerminalCalls = new AtomicInteger();
        AtomicInteger mappingFailureCalls = new AtomicInteger();
        List<String> processed = new CopyOnWriteArrayList<>();

        OfflinePushFaithfulListener bean = new OfflinePushFaithfulListener(payloads -> {
            if (payloads.size() == 1) {
                String text = new String(payloads.get(0), StandardCharsets.UTF_8);
                if ("single-term".equals(text)) {
                    singleTerminalCalls.incrementAndGet();
                    throw new TerminalTestFailure("single TERMINAL_FAILED");
                }
                if ("mapping-err".equals(text)) {
                    if (mappingFailureCalls.incrementAndGet() <= 2) {
                        throw new BatchFailureMappingException("injected mapping error");
                    }
                    processed.add(text);
                    return;
                }
                processed.add(text);
                return;
            }
            for (int i = 0; i < payloads.size(); i++) {
                String text = new String(payloads.get(i), StandardCharsets.UTF_8);
                if ("batch-term".equals(text)) {
                    indexedBatchTerminalCalls.incrementAndGet();
                    throw new BatchMessageProcessingException(
                            i, "batch TERMINAL_FAILED", new TerminalTestFailure("token revoked"));
                }
                processed.add(text);
            }
        });

        try (AnnotatedApp app = startAnnotatedApp(realTemplate, bean, 4, 25L)) {
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(app.assignedPartitions()).isNotEmpty());

            // 1) 单条终态：0 额外重试
            sendSync(TopicNames.OFFLINE_PUSH, 0, "k-single-term", "single-term".getBytes(StandardCharsets.UTF_8));
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(committedOffset(groupId, p0)).isEqualTo(base + 1));
            assertThat(singleTerminalCalls.get()).isEqualTo(1);

            // 2) BatchFailureMappingException：不得被误判为 0 退避永久坏消息，必须走退避重试
            sendSync(TopicNames.OFFLINE_PUSH, 0, "k-map", "mapping-err".getBytes(StandardCharsets.UTF_8));
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(committedOffset(groupId, p0)).isEqualTo(base + 2));
            assertThat(mappingFailureCalls.get()).isEqualTo(3);
            assertThat(processed).contains("mapping-err");
        }

        // 3) 2 条批次中第 2 条抛出带索引的 BatchMessageProcessingException(cause=Terminal) -> 第 1 条提交，第 2 条 0 退避隔离
        long base2 = endOffset(p0);
        sendSync(TopicNames.OFFLINE_PUSH, 0, "k-batch-ok", "batch-ok".getBytes(StandardCharsets.UTF_8));
        sendSync(TopicNames.OFFLINE_PUSH, 0, "k-batch-term", "batch-term".getBytes(StandardCharsets.UTF_8));

        try (AnnotatedApp app2 = startAnnotatedApp(realTemplate, bean, 4, 25L)) {
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(committedOffset(groupId, p0)).isEqualTo(base2 + 2));
        }

        assertThat(indexedBatchTerminalCalls.get()).isEqualTo(1);
        assertThat(processed).contains("batch-ok");
        List<ConsumerRecord<String, byte[]>> dlt = readRecordsFrom(dltP0, dltBase);
        assertThat(dlt).extracting(ConsumerRecord::key).containsExactly("k-single-term", "k-batch-term");
    }

    @Test
    void auditProbe6_singleRecordAnnotationListenerCompatibilityOnRealBroker() throws Exception {
        String groupId = "audit-p6-single";
        TopicPartition p0 = new TopicPartition(AUDIT_SINGLE_TOPIC, 0);
        TopicPartition dltP0 = new TopicPartition(AUDIT_SINGLE_TOPIC + ".DLT", 0);
        long base = endOffset(p0);
        long dltBase = endOffset(dltP0);
        seedGroupOffsetsToEnd(groupId, AUDIT_SINGLE_TOPIC);

        AtomicInteger nonRetryableCalls = new AtomicInteger();
        AtomicInteger retryableCalls = new AtomicInteger();
        List<String> processed = new CopyOnWriteArrayList<>();

        SingleRecordAuditListener bean = new SingleRecordAuditListener(payload -> {
            String text = new String(payload, StandardCharsets.UTF_8);
            if ("single-poison".equals(text)) {
                nonRetryableCalls.incrementAndGet();
                throw new TerminalTestFailure("single poison");
            }
            if ("single-retry".equals(text)) {
                if (retryableCalls.incrementAndGet() <= 2) {
                    throw new IllegalStateException("transient single error");
                }
            }
            processed.add(text);
        });

        try (AnnotatedApp app = startAnnotatedApp(realTemplate, bean, 4, 25L)) {
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(app.assignedPartitions()).isNotEmpty());

            sendSync(AUDIT_SINGLE_TOPIC, 0, "k-poison", "single-poison".getBytes(StandardCharsets.UTF_8));
            sendSync(AUDIT_SINGLE_TOPIC, 0, "k-retry", "single-retry".getBytes(StandardCharsets.UTF_8));

            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(committedOffset(groupId, p0)).isEqualTo(base + 2));
        }

        assertThat(nonRetryableCalls.get()).isEqualTo(1);
        assertThat(retryableCalls.get()).isEqualTo(3);
        assertThat(processed).containsExactly("single-retry");
        List<ConsumerRecord<String, byte[]>> dlt = readRecordsFrom(dltP0, dltBase);
        assertThat(dlt).extracting(ConsumerRecord::key).containsExactly("k-poison");
    }

    @Test
    void auditProbe7_c04SameConsumerControlResumeAfterCommitSyncFailureRecoversCleanly() throws Exception {
        String groupId = uniqueGroup("audit-p7-c04-resume");
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        TopicPartition dltP0 = new TopicPartition(TopicNames.INGRESS + ".DLT", 0);
        long base = endOffset(p0);
        long dltBase = endOffset(dltP0);
        seedGroupOffsetsToEnd(groupId, TopicNames.INGRESS);

        sendSync(TopicNames.INGRESS, 0, "k-a", protoBytes("p7-A"));
        sendSync(TopicNames.INGRESS, 0, "k-b", protoBytes("p7-B-conflict"));
        sendSync(TopicNames.INGRESS, 0, "k-c", protoBytes("p7-C"));

        AtomicBoolean failRecoveredCommit = new AtomicBoolean(true);
        Set<String> completed = ConcurrentHashMap.newKeySet();
        List<String> executions = new CopyOnWriteArrayList<>();

        try (BrokerApp app = startDirectApp(
                groupId,
                realTemplate,
                TopicNames.INGRESS,
                Message.class,
                messages -> {
                    for (int i = 0; i < messages.size(); i++) {
                        String id = messages.get(i).getServerMsgId();
                        if (completed.contains(id)) {
                            continue;
                        }
                        if ("p7-B-conflict".equals(id)) {
                            throw BatchMessageProcessingException.nonRetryable(i, "deterministic conflict");
                        }
                        completed.add(id);
                        executions.add(id);
                    }
                },
                2,
                20L,
                1,
                offsets -> {
                    OffsetAndMetadata oam = offsets.get(p0);
                    if (oam != null && oam.offset() == base + 2 && failRecoveredCommit.compareAndSet(true, false)) {
                        throw new org.apache.kafka.common.errors.TimeoutException("injected commitSync timeout");
                    }
                })) {
            awaitAtMost(Duration.ofSeconds(15), () -> {
                assertThat(app.container().isPartitionPaused(p0)).isTrue();
                assertThat(app.control().list().get(0).paused()).isTrue();
            });
            assertThat(committedOffset(groupId, p0)).isEqualTo(base + 1);

            app.control().resume(groupId);
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(committedOffset(groupId, p0)).isEqualTo(base + 3));
        }

        assertThat(executions).containsExactly("p7-A", "p7-C");
        List<ConsumerRecord<String, byte[]>> allDlt = readRecordsFrom(dltP0, dltBase);
        assertThat(allDlt).hasSizeGreaterThanOrEqualTo(1);
        assertThat(allDlt).allSatisfy(record -> {
            assertThat(record.key()).isEqualTo("k-b");
            assertDltIdentityHeaders(record, TopicNames.INGRESS, 0, base + 1);
        });
    }

    @Test
    void auditProbe8_c07RevokedErrorPausedPartitionStateAfterPeerProcessesIt() throws Exception {
        String groupId = uniqueGroup("audit-p8-c07-revoke");
        Map<Integer, Long> bases = new LinkedHashMap<>();
        for (int p = 0; p < PARTITIONS; p++) {
            bases.put(p, endOffset(new TopicPartition(TopicNames.INGRESS, p)));
        }
        seedGroupOffsetsToEnd(groupId, TopicNames.INGRESS);

        // 先让 app1 的全部 4 个分区均因单机故障暂停，随后加入 app2 必然撤销并接管其中 2 个分区。
        for (int p = 0; p < PARTITIONS; p++) {
            sendSync(TopicNames.INGRESS, p, "k-p" + p, protoBytes("p8-p" + p));
        }
        Set<String> processedByApp2 = ConcurrentHashMap.newKeySet();
        Set<String> processedByApp1AfterReturn = ConcurrentHashMap.newKeySet();
        AtomicBoolean failApp1 = new AtomicBoolean(true);

        try (BrokerApp app1 = startDirectApp(
                groupId,
                realTemplate,
                TopicNames.INGRESS,
                Message.class,
                messages -> {
                    for (Message msg : messages) {
                        if (failApp1.get()) {
                            throw new IllegalStateException("app1-local fault");
                        }
                        processedByApp1AfterReturn.add(msg.getServerMsgId());
                    }
                },
                2,
                20L,
                2,
                null)) {
            awaitAtMost(Duration.ofSeconds(15), () -> {
                for (int p = 0; p < PARTITIONS; p++) {
                    assertThat(app1.container().isPartitionPaused(new TopicPartition(TopicNames.INGRESS, p))).isTrue();
                }
            });

            List<TopicPartition> movedToApp2;
            try (BrokerApp app2 = startDirectApp(
                    groupId,
                    realTemplate,
                    TopicNames.INGRESS,
                    Message.class,
                    messages -> messages.forEach(m -> processedByApp2.add(m.getServerMsgId())),
                    2,
                    20L,
                    2,
                    null)) {
                awaitAtMost(Duration.ofSeconds(15), () -> {
                    assertThat(app2.assignedPartitions()).hasSize(2);
                    for (TopicPartition tp : app2.assignedPartitions()) {
                        assertThat(committedOffset(groupId, tp)).isEqualTo(bases.get(tp.partition()) + 1);
                    }
                });
                movedToApp2 = new ArrayList<>(app2.assignedPartitions());
                // app1 失去 movedToApp2 的所有权后，其 isPartitionPauseRequested 仍保留为 true。
                System.out.println("AUDIT_PROBE8_DURING_SCALE_OUT movedToApp2=" + movedToApp2
                        + " app1Assigned=" + app1.assignedPartitions()
                        + " app1ControlPaused=" + app1.control().list().get(0).paused()
                        + " app1PauseRequestedForMoved0=" + app1.container().isPartitionPauseRequested(movedToApp2.get(0)));
            }

            // app2 关闭后 movedToApp2 回迁到 app1；此时故障已恢复，观察回迁分区是否因旧暂停标志被 app1 自动再暂停。
            failApp1.set(false);
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(app1.assignedPartitions()).hasSize(PARTITIONS));
            TopicPartition returnedTp = movedToApp2.get(0);
            long beforeReturned = endOffset(returnedTp);
            sendSync(TopicNames.INGRESS, returnedTp.partition(), "k-ret", protoBytes("p8-after-return"));
            Thread.sleep(600L);
            boolean autoRepausedOnReturn = app1.container().isPartitionPaused(returnedTp)
                    && !processedByApp1AfterReturn.contains("p8-after-return");
            System.out.println("AUDIT_PROBE8_AFTER_RETURN returnedTp=" + returnedTp
                    + " autoRepausedOnReturn=" + autoRepausedOnReturn
                    + " app1ControlPaused=" + app1.control().list().get(0).paused());

            // 调用控制面 resume 可恢复所有分区（含回迁分区）。
            app1.control().resume(groupId);
            awaitAtMost(Duration.ofSeconds(15), () -> {
                assertThat(processedByApp1AfterReturn).contains("p8-after-return");
                assertThat(committedOffset(groupId, returnedTp)).isEqualTo(beforeReturned + 1);
            });
        }
    }

    @Test
    void auditProbe9_pauseDuringRetrySleepBlocksNewMessagesUntilResumeForBothSiblingAndFailingPartitions()
            throws Exception {
        // 9a: 休眠期间暂停兄弟分区 p1 -> 恢复前向 p1 写入探针消息不得消费或推进位点；恢复后全部消费并精确推进位点。
        String siblingGroup = uniqueGroup("audit-p9a-sibling");
        TopicPartition p0 = new TopicPartition(TopicNames.INGRESS, 0);
        TopicPartition p1 = new TopicPartition(TopicNames.INGRESS, 1);
        long b0 = endOffset(p0);
        long b1 = endOffset(p1);
        seedGroupOffsetsToEnd(siblingGroup, TopicNames.INGRESS);

        CountDownLatch enteredSleepA = new CountDownLatch(1);
        AtomicBoolean failP0Once = new AtomicBoolean(true);
        Set<String> processedA = ConcurrentHashMap.newKeySet();

        try (BrokerApp app = startDirectApp(
                siblingGroup,
                realTemplate,
                TopicNames.INGRESS,
                Message.class,
                messages -> {
                    for (Message msg : messages) {
                        if ("p9a-p0-0".equals(msg.getServerMsgId()) && failP0Once.compareAndSet(true, false)) {
                            enteredSleepA.countDown();
                            throw new IllegalStateException("p9a transient failure on p0");
                        }
                        processedA.add(msg.getServerMsgId());
                    }
                },
                3,
                1_200L,
                1,
                null)) {
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(app.assignedPartitions()).hasSize(PARTITIONS));

            sendSync(TopicNames.INGRESS, 0, "k-p9a-p0", protoBytes("p9a-p0-0"));
            assertThat(enteredSleepA.await(15, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(200L);

            app.container().pausePartition(p1);
            sendSync(TopicNames.INGRESS, 1, "k-p9a-p1-during", protoBytes("p9a-p1-while-paused-1"));

            // 等待 p0 重试完成且框架正式登记 p1 为 paused 状态。
            awaitAtMost(Duration.ofSeconds(15), () -> {
                assertThat(processedA).contains("p9a-p0-0");
                assertThat(committedOffset(siblingGroup, p0)).isEqualTo(b0 + 1);
                assertThat(app.container().isPartitionPaused(p1)).isTrue();
            });

            // 暂停生效后追加第二条探针消息，确认未恢复前零泄漏、位点未推进。
            sendSync(TopicNames.INGRESS, 1, "k-p9a-p1-after-pause", protoBytes("p9a-p1-while-paused-2"));
            Thread.sleep(500L);
            assertThat(processedA).doesNotContain("p9a-p1-while-paused-1", "p9a-p1-while-paused-2");
            assertThat(committedOffset(siblingGroup, p1)).isEqualTo(b1);

            // 正式恢复后两条消息必须完整消费并提交至 b1 + 2。
            app.container().resumePartition(p1);
            awaitAtMost(Duration.ofSeconds(15), () -> {
                assertThat(processedA).contains("p9a-p1-while-paused-1", "p9a-p1-while-paused-2");
                assertThat(committedOffset(siblingGroup, p1)).isEqualTo(b1 + 2);
            });
            assertThat(app.container().isPartitionPaused(p1)).isFalse();
        }

        // 9b: 休眠期间暂停失败分区 p0 自身 -> 即使下游恢复并追加新消息，未 resume 前不得消费或推进位点；resume 后全部处理。
        String selfGroup = uniqueGroup("audit-p9b-self");
        long b0Self = endOffset(p0);
        seedGroupOffsetsToEnd(selfGroup, TopicNames.INGRESS);

        CountDownLatch enteredSleepB = new CountDownLatch(1);
        AtomicBoolean failP0Self = new AtomicBoolean(true);
        Set<String> processedB = ConcurrentHashMap.newKeySet();

        try (BrokerApp app = startDirectApp(
                selfGroup,
                realTemplate,
                TopicNames.INGRESS,
                Message.class,
                messages -> {
                    for (Message msg : messages) {
                        if ("p9b-p0-0".equals(msg.getServerMsgId()) && failP0Self.get()) {
                            enteredSleepB.countDown();
                            throw new IllegalStateException("p9b transient failure on p0");
                        }
                        processedB.add(msg.getServerMsgId());
                    }
                },
                3,
                1_200L,
                1,
                null)) {
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(app.assignedPartitions()).hasSize(PARTITIONS));

            sendSync(TopicNames.INGRESS, 0, "k-p9b-0", protoBytes("p9b-p0-0"));
            assertThat(enteredSleepB.await(15, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(200L);

            app.container().pausePartition(p0);
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(app.container().isPartitionPaused(p0)).isTrue());

            // 故障已恢复且写入新探针消息，但在调用 resumePartition(p0) 前不得发生任何消费或位点推进。
            failP0Self.set(false);
            sendSync(TopicNames.INGRESS, 0, "k-p9b-1", protoBytes("p9b-p0-while-paused"));
            Thread.sleep(500L);
            assertThat(processedB).doesNotContain("p9b-p0-0", "p9b-p0-while-paused");
            assertThat(committedOffset(selfGroup, p0)).isEqualTo(b0Self);

            app.container().resumePartition(p0);
            awaitAtMost(Duration.ofSeconds(15), () -> {
                assertThat(processedB).contains("p9b-p0-0", "p9b-p0-while-paused");
                assertThat(committedOffset(selfGroup, p0)).isEqualTo(b0Self + 2);
            });
            assertThat(app.container().isPartitionPaused(p0)).isFalse();
        }
    }

    @Test
    void auditProbe10_concurrency2PauseDuringRetrySleepBlocksPausedPartitionWhileHealthyContinuesAndResumes()
            throws Exception {
        String groupId = uniqueGroup("audit-p10-conc2");
        Map<Integer, Long> bases = new LinkedHashMap<>();
        for (int p = 0; p < PARTITIONS; p++) {
            bases.put(p, endOffset(new TopicPartition(TopicNames.INGRESS, p)));
        }
        seedGroupOffsetsToEnd(groupId, TopicNames.INGRESS);

        CountDownLatch enteredSleep = new CountDownLatch(1);
        AtomicBoolean failTriggerOnce = new AtomicBoolean(true);
        Set<String> processed = ConcurrentHashMap.newKeySet();

        try (BrokerApp app = startDirectApp(
                groupId,
                realTemplate,
                TopicNames.INGRESS,
                Message.class,
                messages -> {
                    for (Message msg : messages) {
                        if ("p10-trigger".equals(msg.getServerMsgId()) && failTriggerOnce.compareAndSet(true, false)) {
                            enteredSleep.countDown();
                            throw new IllegalStateException("p10 transient failure");
                        }
                        processed.add(msg.getServerMsgId());
                    }
                },
                3,
                1_200L,
                2,
                null)) {
            awaitAtMost(Duration.ofSeconds(15), () -> assertThat(app.assignedPartitions()).hasSize(PARTITIONS));

            // 找出与 p0 归属同一子容器的兄弟分区以及另一子容器持有的健康分区。
            TopicPartition triggerTp = new TopicPartition(TopicNames.INGRESS, 0);
            org.springframework.kafka.listener.MessageListenerContainer triggerChild =
                    app.container().getContainerFor(TopicNames.INGRESS, 0);
            assertThat(triggerChild).isNotNull();

            TopicPartition sameChildSibling = null;
            List<TopicPartition> otherChildPartitions = new ArrayList<>();
            for (int p = 1; p < PARTITIONS; p++) {
                TopicPartition candidate = new TopicPartition(TopicNames.INGRESS, p);
                if (app.container().getContainerFor(TopicNames.INGRESS, p) == triggerChild) {
                    sameChildSibling = candidate;
                } else {
                    otherChildPartitions.add(candidate);
                }
            }
            assertThat(sameChildSibling).isNotNull();
            assertThat(otherChildPartitions).isNotEmpty();

            sendSync(TopicNames.INGRESS, triggerTp.partition(), "k-p10-trig", protoBytes("p10-trigger"));
            assertThat(enteredSleep.await(15, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(200L);

            // 在 triggerChild 重试休眠期间暂停其同子容器兄弟分区，同时向暂停分区与另一子容器健康分区发送消息。
            app.container().pausePartition(sameChildSibling);
            sendSync(TopicNames.INGRESS, sameChildSibling.partition(), "k-p10-paused", protoBytes("p10-sibling-paused"));
            for (TopicPartition healthyTp : otherChildPartitions) {
                sendSync(TopicNames.INGRESS, healthyTp.partition(),
                        "k-p10-ok-" + healthyTp.partition(),
                        protoBytes("p10-healthy-" + healthyTp.partition()));
            }

            // 另一子容器健康分区应不受阻塞立即完成；triggerTp 重试完成；sameChildSibling 保持正式暂停且零泄漏。
            TopicPartition pausedTp = sameChildSibling;
            awaitAtMost(Duration.ofSeconds(15), () -> {
                assertThat(processed).contains("p10-trigger");
                assertThat(committedOffset(groupId, triggerTp)).isEqualTo(bases.get(triggerTp.partition()) + 1);
                assertThat(app.container().isPartitionPaused(pausedTp)).isTrue();
                for (TopicPartition healthyTp : otherChildPartitions) {
                    assertThat(committedOffset(groupId, healthyTp))
                            .isEqualTo(bases.get(healthyTp.partition()) + 1);
                }
            });
            Thread.sleep(400L);
            assertThat(processed).doesNotContain("p10-sibling-paused");
            assertThat(committedOffset(groupId, pausedTp)).isEqualTo(bases.get(pausedTp.partition()));

            // 恢复被暂停分区后，消息必须完整消费并提交位点。
            app.container().resumePartition(pausedTp);
            awaitAtMost(Duration.ofSeconds(15), () -> {
                assertThat(processed).contains("p10-sibling-paused");
                assertThat(committedOffset(groupId, pausedTp)).isEqualTo(bases.get(pausedTp.partition()) + 1);
            });
            assertThat(app.container().isPartitionPaused(pausedTp)).isFalse();
        }
    }

    private static AnnotatedApp startAnnotatedApp(
            KafkaTemplate<String, byte[]> template,
            Object listenerBean,
            int maxAttempts,
            long retryIntervalMillis) {
        KafkaProperties kp = new KafkaProperties();
        kp.setBootstrapServers(List.of(broker.getBrokersAsString()));
        kp.getConsumer().setAutoOffsetReset("earliest");
        kp.getConsumer().getProperties().put(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, "6000");
        kp.getConsumer().getProperties().put(ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG, "300");

        QueueProperties qp = new QueueProperties();
        qp.getKafka().setTransactionalSend(false);
        qp.getConsumer().setMaxAttempts(maxAttempts);
        qp.getConsumer().setRetryIntervalMillis(retryIntervalMillis);

        KafkaQueueAdapter adapter = new KafkaQueueAdapter(template, new ObjectMapper(), kp, qp);
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        ctx.registerBean(QueueProperties.class, () -> qp);
        ctx.registerBean(QueueAdapter.class, () -> adapter);
        ctx.registerBean(QueueListenerBeanPostProcessor.class);
        ctx.registerBean("auditListener", Object.class, () -> listenerBean);
        ctx.refresh();
        return new AnnotatedApp(ctx);
    }

    private static <T> BrokerApp startDirectApp(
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
                    ConsumerFactory<String, byte[]> consumerFactory(
                            String group, Integer maxPollRecords, long batchIntervalMs) {
                        ConsumerFactory<String, byte[]> delegate =
                                super.consumerFactory(group, maxPollRecords, batchIntervalMs);
                        return new ConsumerFactory<>() {
                            @Override
                            @SuppressWarnings("unchecked")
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
                                                        beforeCommitSync.accept((Map<TopicPartition, OffsetAndMetadata>) map);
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

    static final class GroupedIngressListener {

        private final Consumer<List<Message>> action;

        GroupedIngressListener(Consumer<List<Message>> action) {
            this.action = action;
        }

        @QueueListener(
                topic = TopicNames.INGRESS,
                group = "audit-p4-grouped",
                concurrency = 1,
                batch = true,
                batchSize = 100,
                batchIntervalMs = 5,
                groupByKey = true)
        public void onBatch(List<Message> messages) {
            action.accept(messages);
        }
    }

    static final class OfflinePushFaithfulListener {

        private final Consumer<List<byte[]>> action;

        OfflinePushFaithfulListener(Consumer<List<byte[]>> action) {
            this.action = action;
        }

        @QueueListener(
                topic = TopicNames.OFFLINE_PUSH,
                group = "audit-p5-offline",
                concurrency = 1,
                batch = true,
                batchSize = 100,
                batchIntervalMs = 5,
                groupByKey = false)
        public void onBatch(List<byte[]> payloads) {
            action.accept(payloads);
        }
    }

    static final class SingleRecordAuditListener {

        private final Consumer<byte[]> action;

        SingleRecordAuditListener(Consumer<byte[]> action) {
            this.action = action;
        }

        @QueueListener(
                topic = AUDIT_SINGLE_TOPIC,
                group = "audit-p6-single",
                concurrency = 1,
                batch = false)
        public void onSingle(byte[] payload) {
            action.accept(payload);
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

    private static final class AnnotatedApp implements AutoCloseable {

        private final AnnotationConfigApplicationContext context;

        private AnnotatedApp(AnnotationConfigApplicationContext context) {
            this.context = context;
        }

        private QueueListenerControl control() {
            return context.getBean(QueueListenerControl.class);
        }

        @SuppressWarnings("unchecked")
        private Collection<TopicPartition> assignedPartitions() {
            QueueListenerBeanPostProcessor processor = context.getBean(QueueListenerBeanPostProcessor.class);
            List<Subscription> subscriptions =
                    (List<Subscription>) ReflectionTestUtils.getField(processor, "subscriptions");
            ConcurrentMessageListenerContainer<String, byte[]> container =
                    (ConcurrentMessageListenerContainer<String, byte[]>)
                            ReflectionTestUtils.getField(subscriptions.get(0), "container");
            Collection<TopicPartition> assigned = container.getAssignedPartitions();
            return assigned == null ? List.of() : assigned;
        }

        @Override
        public void close() {
            context.close();
        }
    }
}
