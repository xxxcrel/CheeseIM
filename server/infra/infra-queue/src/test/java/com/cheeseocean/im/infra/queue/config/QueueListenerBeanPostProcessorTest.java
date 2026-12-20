package com.cheeseocean.im.infra.queue.config;

import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.NonRetryableQueueFailure;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.queue.QueueMessageHandler;
import com.cheeseocean.im.common.core.queue.Subscription;
import com.cheeseocean.im.common.core.queue.annotation.QueueListener;
import com.cheeseocean.im.infra.queue.processor.QueueListenerBeanPostProcessor;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * @author xxxcrel
 */
class QueueListenerBeanPostProcessorTest {

    @Test
    void shouldSubscribeAnnotatedMethodUsingPayloadParameterType() {
        TestQueueAdapter adapter = new TestQueueAdapter();

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(QueueAdapter.class, () -> adapter);
            context.registerBean(QueueListenerBeanPostProcessor.class);
            context.registerBean(TestConsumer.class);
            context.refresh();

            adapter.dispatch("topic-a", new DemoPayload("v1"));

            assertThat(context.getBean(TestConsumer.class).received()).containsExactly("v1");
        }
        assertThat(adapter.activeSubscriptionCount()).isZero();
    }

    @Test
    void shouldUseNativeBatchSubscriptionAndPreserveKeyGroups() {
        TestQueueAdapter adapter = new TestQueueAdapter();

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(QueueAdapter.class, () -> adapter);
            context.registerBean(QueueListenerBeanPostProcessor.class);
            context.registerBean(TestBatchConsumer.class);
            context.refresh();

            adapter.dispatchBatch("topic-b", List.of(
                    new KeyedMessage<>("c1", new DemoPayload("v1")),
                    new KeyedMessage<>("c1", new DemoPayload("v2")),
                    new KeyedMessage<>("c2", new DemoPayload("v3"))));

            assertThat(context.getBean(TestBatchConsumer.class).received())
                    .containsExactly(List.of("v1", "v2"), List.of("v3"));
        }
    }

    @Test
    void shouldDeliverFullBatchWithoutKeySplittingWhenGroupByKeyIsFalse() {
        TestQueueAdapter adapter = new TestQueueAdapter();

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(QueueAdapter.class, () -> adapter);
            context.registerBean(QueueListenerBeanPostProcessor.class);
            context.registerBean(TestFullBatchConsumer.class);
            context.refresh();

            adapter.dispatchBatch("topic-full", List.of(
                    new KeyedMessage<>("c1", new DemoPayload("v1")),
                    new KeyedMessage<>("c2", new DemoPayload("v2")),
                    new KeyedMessage<>("c3", new DemoPayload("v3"))));

            assertThat(context.getBean(TestFullBatchConsumer.class).received())
                    .containsExactly(List.of("v1", "v2", "v3"));
        }
    }

    @Test
    void shouldNotGuessFirstIndexWhenGroupedBatchThrowsUnindexedException() {
        TestQueueAdapter adapter = new TestQueueAdapter();
        ConfigurableGroupedBatchConsumer consumer = new ConfigurableGroupedBatchConsumer(payloads -> {
            throw new IllegalStateException("downstream timeout");
        });

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(QueueAdapter.class, () -> adapter);
            context.registerBean(QueueListenerBeanPostProcessor.class);
            context.registerBean(ConfigurableGroupedBatchConsumer.class, () -> consumer);
            context.refresh();

            Throwable thrown = catchThrowable(() -> adapter.dispatchBatch("topic-grouped-err", List.of(
                    new KeyedMessage<>("k1", new DemoPayload("a1")),
                    new KeyedMessage<>("k1", new DemoPayload("a2")),
                    new KeyedMessage<>("k2", new DemoPayload("b1")))));

            assertThat(thrown)
                    .isNotNull()
                    .isNotInstanceOf(BatchMessageProcessingException.class);
            assertThat(BatchMessageProcessingException.unwrap(thrown)).isNull();
        }
    }

    @Test
    void shouldNotGuessFirstIndexWhenGroupedBatchReportsOutOfBoundsOrNegativeIndex() {
        TestQueueAdapter adapter = new TestQueueAdapter();
        ConfigurableGroupedBatchConsumer oobConsumer = new ConfigurableGroupedBatchConsumer(payloads -> {
            throw BatchMessageProcessingException.nonRetryable(2, "out of bounds for group size 2");
        });

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(QueueAdapter.class, () -> adapter);
            context.registerBean(QueueListenerBeanPostProcessor.class);
            context.registerBean(ConfigurableGroupedBatchConsumer.class, () -> oobConsumer);
            context.refresh();

            Throwable thrown = catchThrowable(() -> adapter.dispatchBatch("topic-grouped-err", List.of(
                    new KeyedMessage<>("k1", new DemoPayload("a1")),
                    new KeyedMessage<>("k1", new DemoPayload("a2")))));

            assertThat(thrown)
                    .isNotNull()
                    .isNotInstanceOf(BatchMessageProcessingException.class)
                    .isNotInstanceOf(NonRetryableQueueFailure.class);
            assertThat(BatchMessageProcessingException.unwrap(thrown)).isNull();
        }

        TestQueueAdapter negAdapter = new TestQueueAdapter();
        ConfigurableGroupedBatchConsumer negativeConsumer = new ConfigurableGroupedBatchConsumer(payloads -> {
            throw new NegativeIndexBatchException("forced negative");
        });

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(QueueAdapter.class, () -> negAdapter);
            context.registerBean(QueueListenerBeanPostProcessor.class);
            context.registerBean(ConfigurableGroupedBatchConsumer.class, () -> negativeConsumer);
            context.refresh();

            Throwable thrown = catchThrowable(() -> negAdapter.dispatchBatch("topic-grouped-err", List.of(
                    new KeyedMessage<>("k1", new DemoPayload("a1")),
                    new KeyedMessage<>("k1", new DemoPayload("a2")))));

            assertThat(thrown)
                    .isNotNull()
                    .isNotInstanceOf(BatchMessageProcessingException.class)
                    .isNotInstanceOf(NonRetryableQueueFailure.class);
            assertThat(BatchMessageProcessingException.unwrap(thrown)).isNull();
        }
    }

    @Test
    void shouldRejectInterleavedGroupFailureWhenEarlierRecordOfAnotherKeyIsUnprocessed() {
        TestQueueAdapter adapter = new TestQueueAdapter();
        ConfigurableGroupedBatchConsumer consumer = new ConfigurableGroupedBatchConsumer(payloads -> {
            if ("a1".equals(payloads.get(0).value())) {
                throw BatchMessageProcessingException.nonRetryable(1, "a2 failed while b1 is unprocessed");
            }
        });

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(QueueAdapter.class, () -> adapter);
            context.registerBean(QueueListenerBeanPostProcessor.class);
            context.registerBean(ConfigurableGroupedBatchConsumer.class, () -> consumer);
            context.refresh();

            Throwable thrown = catchThrowable(() -> adapter.dispatchBatch("topic-grouped-err", List.of(
                    new KeyedMessage<>("k1", new DemoPayload("a1")),
                    new KeyedMessage<>("k2", new DemoPayload("b1")),
                    new KeyedMessage<>("k1", new DemoPayload("a2")))));

            assertThat(thrown)
                    .isNotNull()
                    .isNotInstanceOf(BatchMessageProcessingException.class)
                    .isNotInstanceOf(NonRetryableQueueFailure.class);
            assertThat(BatchMessageProcessingException.unwrap(thrown)).isNull();
        }
    }

    @Test
    void shouldNotExtractStaleIndexWhenBatchListenerWrapsBatchException() {
        TestQueueAdapter groupedAdapter = new TestQueueAdapter();
        ConfigurableGroupedBatchConsumer groupedConsumer = new ConfigurableGroupedBatchConsumer(payloads -> {
            throw new IllegalStateException(
                    "wrapped group failure",
                    BatchMessageProcessingException.nonRetryable(0, "stale inner index"));
        });

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(QueueAdapter.class, () -> groupedAdapter);
            context.registerBean(QueueListenerBeanPostProcessor.class);
            context.registerBean(ConfigurableGroupedBatchConsumer.class, () -> groupedConsumer);
            context.refresh();

            Throwable thrown = catchThrowable(() -> groupedAdapter.dispatchBatch("topic-grouped-err", List.of(
                    new KeyedMessage<>("k1", new DemoPayload("a1")),
                    new KeyedMessage<>("k2", new DemoPayload("b1")))));

            assertThat(thrown)
                    .isNotNull()
                    .isNotInstanceOf(BatchMessageProcessingException.class);
            assertThat(BatchMessageProcessingException.unwrap(thrown)).isNull();
        }

        TestQueueAdapter fullAdapter = new TestQueueAdapter();
        ConfigurableFullBatchConsumer fullConsumer = new ConfigurableFullBatchConsumer(payloads -> {
            throw new IllegalStateException(
                    "wrapped full batch failure",
                    BatchMessageProcessingException.nonRetryable(1, "stale inner index"));
        });

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(QueueAdapter.class, () -> fullAdapter);
            context.registerBean(QueueListenerBeanPostProcessor.class);
            context.registerBean(ConfigurableFullBatchConsumer.class, () -> fullConsumer);
            context.refresh();

            Throwable thrown = catchThrowable(() -> fullAdapter.dispatchBatch("topic-full-err", List.of(
                    new KeyedMessage<>("k1", new DemoPayload("a1")),
                    new KeyedMessage<>("k2", new DemoPayload("b1")))));

            assertThat(thrown)
                    .isNotNull()
                    .isNotInstanceOf(BatchMessageProcessingException.class);
            assertThat(BatchMessageProcessingException.unwrap(thrown)).isNull();
        }
    }

    @Test
    void shouldMapGroupedFailureIndexOnlyWhenAllPriorRecordsHaveProcessingEvidence() {
        TestQueueAdapter contiguousAdapter = new TestQueueAdapter();
        ConfigurableGroupedBatchConsumer contiguousConsumer = new ConfigurableGroupedBatchConsumer(payloads -> {
            if ("a1".equals(payloads.get(0).value())) {
                throw BatchMessageProcessingException.nonRetryable(1, "a2 terminal");
            }
        });

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(QueueAdapter.class, () -> contiguousAdapter);
            context.registerBean(QueueListenerBeanPostProcessor.class);
            context.registerBean(ConfigurableGroupedBatchConsumer.class, () -> contiguousConsumer);
            context.refresh();

            Throwable thrown = catchThrowable(() -> contiguousAdapter.dispatchBatch("topic-grouped-err", List.of(
                    new KeyedMessage<>("k1", new DemoPayload("a1")),
                    new KeyedMessage<>("k1", new DemoPayload("a2")),
                    new KeyedMessage<>("k2", new DemoPayload("b1")))));

            assertThat(thrown).isInstanceOf(BatchMessageProcessingException.class);
            BatchMessageProcessingException mapped = (BatchMessageProcessingException) thrown;
            assertThat(mapped.getFailedIndex()).isEqualTo(1);
            assertThat(mapped.isNonRetryable()).isTrue();
        }

        TestQueueAdapter interleavedCompletedAdapter = new TestQueueAdapter();
        ConfigurableGroupedBatchConsumer secondGroupFailing = new ConfigurableGroupedBatchConsumer(payloads -> {
            if ("b1".equals(payloads.get(0).value())) {
                throw BatchMessageProcessingException.nonRetryable(1, "b2 terminal after k1 finished");
            }
        });

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(QueueAdapter.class, () -> interleavedCompletedAdapter);
            context.registerBean(QueueListenerBeanPostProcessor.class);
            context.registerBean(ConfigurableGroupedBatchConsumer.class, () -> secondGroupFailing);
            context.refresh();

            Throwable thrown = catchThrowable(() -> interleavedCompletedAdapter.dispatchBatch("topic-grouped-err", List.of(
                    new KeyedMessage<>("k1", new DemoPayload("a1")),
                    new KeyedMessage<>("k2", new DemoPayload("b1")),
                    new KeyedMessage<>("k1", new DemoPayload("a2")),
                    new KeyedMessage<>("k2", new DemoPayload("b2")))));

            assertThat(thrown).isInstanceOf(BatchMessageProcessingException.class);
            BatchMessageProcessingException mapped = (BatchMessageProcessingException) thrown;
            assertThat(mapped.getFailedIndex()).isEqualTo(3);
            assertThat(mapped.isNonRetryable()).isTrue();
        }
    }

    @Test
    void shouldRejectOutOfBoundsIndexForFullBatchGroupByKeyFalse() {
        TestQueueAdapter adapter = new TestQueueAdapter();
        ConfigurableFullBatchConsumer consumer = new ConfigurableFullBatchConsumer(payloads -> {
            throw BatchMessageProcessingException.nonRetryable(2, "out of bounds for size 2");
        });

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(QueueAdapter.class, () -> adapter);
            context.registerBean(QueueListenerBeanPostProcessor.class);
            context.registerBean(ConfigurableFullBatchConsumer.class, () -> consumer);
            context.refresh();

            Throwable thrown = catchThrowable(() -> adapter.dispatchBatch("topic-full-err", List.of(
                    new KeyedMessage<>("k1", new DemoPayload("a1")),
                    new KeyedMessage<>("k2", new DemoPayload("b1")))));

            assertThat(thrown)
                    .isNotNull()
                    .isNotInstanceOf(BatchMessageProcessingException.class)
                    .isNotInstanceOf(NonRetryableQueueFailure.class);
            assertThat(BatchMessageProcessingException.unwrap(thrown)).isNull();
        }
    }

    static final class TestQueueAdapter implements QueueAdapter {
        private final List<SubscriptionRequest> subscriptions = new CopyOnWriteArrayList<>();

        @Override
        public void send(String topic, String key, byte[] message) {
            for (SubscriptionRequest subscription : subscriptions) {
                if (subscription.topic().equals(topic)) {
                    // This test uses a simple dispatch without deserialization
                }
            }
        }

        @Override
        public <T> Subscription subscribe(String topic, String group, int concurrency, Class<T> payloadType, QueueMessageHandler<T> handler) {
            subscriptions.add(new SubscriptionRequest(topic, group, concurrency, payloadType, handler));
            return () -> subscriptions.removeIf(subscription -> subscription.handler() == handler);
        }

        @Override
        public <T> Subscription subscribeBatch(
                String topic, String group, int concurrency, int batchSize,
                long batchIntervalMs, Class<T> payloadType,
                QueueMessageHandler<List<KeyedMessage<T>>> handler) {
            subscriptions.add(new SubscriptionRequest(topic, group, concurrency, payloadType, handler));
            return () -> subscriptions.removeIf(subscription -> subscription.handler() == handler);
        }

        void dispatch(String topic, DemoPayload payload) {
            // 直接调用 handler，不走 send 方法
            for (SubscriptionRequest subscription : subscriptions) {
                if (subscription.topic().equals(topic)) {
                    @SuppressWarnings("unchecked")
                    QueueMessageHandler<DemoPayload> handler = (QueueMessageHandler<DemoPayload>) subscription.handler();
                    handler.handle(payload);
                }
            }
        }

        void dispatchBatch(String topic, List<KeyedMessage<DemoPayload>> payloads) {
            for (SubscriptionRequest subscription : subscriptions) {
                if (subscription.topic().equals(topic)) {
                    @SuppressWarnings("unchecked")
                    QueueMessageHandler<List<KeyedMessage<DemoPayload>>> handler =
                            (QueueMessageHandler<List<KeyedMessage<DemoPayload>>>) subscription.handler();
                    handler.handle(payloads);
                }
            }
        }

        int activeSubscriptionCount() {
            return subscriptions.size();
        }
    }

    record SubscriptionRequest(String topic, String group, int concurrency, Class<?> payloadType, QueueMessageHandler<?> handler) {
    }

    static final class TestConsumer {
        private final List<String> received = new CopyOnWriteArrayList<>();

        @QueueListener(topic = "topic-a", group = "g1", concurrency = 1)
        public void handle(DemoPayload payload) {
            received.add(payload.value());
        }

        List<String> received() {
            return received;
        }
    }

    static final class TestBatchConsumer {
        private final List<List<String>> received = new CopyOnWriteArrayList<>();

        @QueueListener(topic = "topic-b", group = "g2", concurrency = 2, batch = true, batchSize = 3)
        public void consume(List<DemoPayload> payloads) {
            received.add(payloads.stream().map(DemoPayload::value).toList());
        }

        List<List<String>> received() {
            return received;
        }
    }

    static final class TestFullBatchConsumer {
        private final List<List<String>> received = new CopyOnWriteArrayList<>();

        @QueueListener(topic = "topic-full", group = "g3", concurrency = 1, batch = true, batchSize = 500, groupByKey = false)
        public void consume(List<DemoPayload> payloads) {
            received.add(payloads.stream().map(DemoPayload::value).toList());
        }

        List<List<String>> received() {
            return received;
        }
    }

    record DemoPayload(String value) {
    }

    static final class ConfigurableGroupedBatchConsumer {

        private final Consumer<List<DemoPayload>> action;

        ConfigurableGroupedBatchConsumer(Consumer<List<DemoPayload>> action) {
            this.action = action;
        }

        @QueueListener(topic = "topic-grouped-err", group = "g-grouped-err", concurrency = 1, batch = true, batchSize = 10)
        public void consume(List<DemoPayload> payloads) {
            action.accept(payloads);
        }
    }

    static final class ConfigurableFullBatchConsumer {

        private final Consumer<List<DemoPayload>> action;

        ConfigurableFullBatchConsumer(Consumer<List<DemoPayload>> action) {
            this.action = action;
        }

        @QueueListener(topic = "topic-full-err", group = "g-full-err", concurrency = 1, batch = true, batchSize = 10, groupByKey = false)
        public void consume(List<DemoPayload> payloads) {
            action.accept(payloads);
        }
    }

    static final class NegativeIndexBatchException extends BatchMessageProcessingException {

        NegativeIndexBatchException(String message) {
            super(0, message);
        }

        @Override
        public int getFailedIndex() {
            return -1;
        }
    }
}
