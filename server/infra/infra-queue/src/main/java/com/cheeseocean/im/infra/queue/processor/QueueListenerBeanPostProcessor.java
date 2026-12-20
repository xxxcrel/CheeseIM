package com.cheeseocean.im.infra.queue.processor;

import com.cheeseocean.im.common.core.queue.BatchMessageProcessingException;
import com.cheeseocean.im.common.core.queue.KeyedMessage;
import com.cheeseocean.im.common.core.queue.QueueAdapter;
import com.cheeseocean.im.common.core.queue.QueueListenerControl;
import com.cheeseocean.im.common.core.queue.QueueMessageHandler;
import com.cheeseocean.im.common.core.queue.Subscription;
import com.cheeseocean.im.common.core.queue.annotation.QueueListener;
import com.cheeseocean.im.infra.queue.config.QueueProperties;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.MethodIntrospector;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.util.ReflectionUtils;

import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 扫描并注册 {@code QueueListener} 消费者的处理器。
 *
 * <p>在 Bean 初始化阶段仅收集监听定义，通过 {@link SmartLifecycle} 延后至全部 Bean、主题校验与
 * RPC 订阅就绪后统一启动，并在优雅停机时最先停止消费（早于 DB/Redis/Kafka Producer 关闭）。</p>
 *
 * @author xxxcrel
 */
public class QueueListenerBeanPostProcessor implements BeanPostProcessor, ApplicationContextAware, SmartLifecycle, QueueListenerControl {

    private static final Logger logger = LoggerFactory.getLogger(QueueListenerBeanPostProcessor.class);
    private static final int LIFECYCLE_PHASE = Integer.MAX_VALUE - 100;

    private ApplicationContext applicationContext;
    private final List<ListenerBinding> pendingBindings = new ArrayList<>();
    private final List<Subscription> subscriptions = new ArrayList<>();
    private volatile boolean running;
    private boolean destroyed;

    private record ListenerBinding(Object bean, Method method, QueueListener listener) {
    }

    @Override
    public void setApplicationContext(@NonNull ApplicationContext applicationContext) {
        this.applicationContext = applicationContext;
    }

    @Override
    public Object postProcessAfterInitialization(@NonNull Object bean, @NonNull String beanName) throws BeansException {
        Map<Method, QueueListener> listenerMethods = MethodIntrospector.selectMethods(
                bean.getClass(),
                (MethodIntrospector.MetadataLookup<QueueListener>) method ->
                        AnnotatedElementUtils.findMergedAnnotation(method, QueueListener.class)
        );

        if (listenerMethods.isEmpty()) {
            return bean;
        }

        synchronized (this) {
            if (running) {
                QueueAdapter queueAdapter = applicationContext.getBean(QueueAdapter.class);
                listenerMethods.forEach((method, listener) -> registerListener(bean, method, listener, queueAdapter));
            } else {
                listenerMethods.forEach((method, listener) -> pendingBindings.add(new ListenerBinding(bean, method, listener)));
            }
        }
        return bean;
    }

    @Override
    public synchronized void start() {
        if (running || destroyed) {
            return;
        }
        if (!pendingBindings.isEmpty()) {
            QueueAdapter queueAdapter = applicationContext.getBean(QueueAdapter.class);
            List<ListenerBinding> toStart = new ArrayList<>(pendingBindings);
            pendingBindings.clear();
            for (ListenerBinding binding : toStart) {
                registerListener(binding.bean(), binding.method(), binding.listener(), queueAdapter);
            }
        }
        running = true;
    }

    @Override
    public void stop() {
        List<Subscription> active;
        synchronized (this) {
            if (destroyed) {
                return;
            }
            destroyed = true;
            running = false;
            pendingBindings.clear();
            active = new ArrayList<>(subscriptions);
            subscriptions.clear();
        }
        Collections.reverse(active);
        for (Subscription subscription : active) {
            try {
                subscription.unsubscribe();
            } catch (RuntimeException exception) {
                logger.warn("Failed to stop queue subscription during context shutdown", exception);
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public boolean isAutoStartup() {
        return true;
    }

    @Override
    public int getPhase() {
        return LIFECYCLE_PHASE;
    }

    /**
     * 兼容历史直接调用 {@code destroy()} 的单测与手工生命周期管理。
     */
    public void destroy() {
        stop();
    }

    @Override
    public synchronized List<ListenerSnapshot> list() {
        List<ListenerSnapshot> snapshots = new ArrayList<>(subscriptions.size());
        for (Subscription subscription : subscriptions) {
            snapshots.add(toSnapshot(subscription));
        }
        return snapshots;
    }

    @Override
    public ListenerSnapshot pause(String listenerId) {
        Subscription sub = findByListenerId(listenerId);
        if (sub.supportsPause()) {
            sub.pause();
        }
        return toSnapshot(sub);
    }

    @Override
    public ListenerSnapshot resume(String listenerId) {
        Subscription sub = findByListenerId(listenerId);
        if (sub.supportsPause()) {
            sub.resume();
        }
        return toSnapshot(sub);
    }

    @Override
    public void pauseAll() {
        List<Subscription> snapshot;
        synchronized (this) {
            snapshot = new ArrayList<>(subscriptions);
        }
        for (Subscription sub : snapshot) {
            if (sub.supportsPause()) {
                sub.pause();
            }
        }
    }

    @Override
    public boolean awaitAllInFlight(Duration timeout) {
        List<Subscription> snapshot;
        synchronized (this) {
            snapshot = new ArrayList<>(subscriptions);
        }
        long deadlineNanos = System.nanoTime() + Math.max(0L, timeout.toNanos());
        boolean allDrained = true;
        for (Subscription sub : snapshot) {
            long remainingNanos = Math.max(0L, deadlineNanos - System.nanoTime());
            if (!sub.awaitInFlight(Duration.ofNanos(remainingNanos))) {
                allDrained = false;
            }
        }
        return allDrained;
    }

    @Override
    public void stopAll() {
        stop();
    }

    private synchronized Subscription findByListenerId(String listenerId) {
        for (Subscription subscription : subscriptions) {
            if (subscription.listenerId().equals(listenerId)) {
                return subscription;
            }
        }
        throw new IllegalArgumentException("Queue listener not found: " + listenerId);
    }

    private static ListenerSnapshot toSnapshot(Subscription subscription) {
        return new ListenerSnapshot(
                subscription.listenerId(),
                subscription.topic(),
                subscription.backend(),
                subscription.supportsPause(),
                subscription.isPaused(),
                subscription.inFlight());
    }

    private void registerListener(Object bean, Method method, QueueListener listener, QueueAdapter queueAdapter) {
        if (method.getParameterCount() != 1) {
            throw new IllegalStateException("@QueueListener methods must declare exactly one payload parameter: " + method);
        }

        ReflectionUtils.makeAccessible(method);
        QueueProperties queueProperties = applicationContext.getBeanProvider(QueueProperties.class)
                .getIfAvailable(QueueProperties::new);
        QueueProperties.ListenerSettings settings = queueProperties.resolveListener(
                listener.group(),
                listener.concurrency(),
                listener.batchSize(),
                listener.batchIntervalMs());

        if (listener.batch()) {
            registerBatchListener(bean, method, listener, settings, queueAdapter);
        } else {
            Class<?> payloadType = method.getParameterTypes()[0];
            track(queueAdapter.subscribe(
                    listener.topic(),
                    listener.group(),
                    settings.concurrency(),
                    payloadType,
                    createHandler(bean, method)
            ));
        }
    }

    @SuppressWarnings({})
    private void registerBatchListener(
            Object bean,
            Method method,
            QueueListener listener,
            QueueProperties.ListenerSettings settings,
            QueueAdapter queueAdapter) {
        Type paramType = method.getGenericParameterTypes()[0];
        if (!(paramType instanceof ParameterizedType pt) || !List.class.isAssignableFrom((Class<?>) pt.getRawType())) {
            throw new IllegalStateException(
                    "@QueueListener(batch=true) method must declare a List<T> parameter: " + method);
        }
        Class<?> elementType = (Class<?>) pt.getActualTypeArguments()[0];
        track(queueAdapter.subscribeBatch(
                listener.topic(),
                listener.group(),
                settings.concurrency(),
                settings.batchSize(),
                settings.batchIntervalMillis(),
                elementType,
                messages -> {
                    if (messages == null || messages.isEmpty()) {
                        return;
                    }
                    if (!listener.groupByKey()) {
                        List<Object> payloads = new ArrayList<>(messages.size());
                        for (KeyedMessage<?> message : messages) {
                            payloads.add(message.payload());
                        }
                        try {
                            ReflectionUtils.invokeMethod(method, bean, payloads);
                        } catch (BatchMessageProcessingException exception) {
                            int failedIndex = exception.getFailedIndex();
                            if (failedIndex < 0 || failedIndex >= payloads.size()) {
                                throw new BatchFailureMappingException(
                                        "Invalid batch failedIndex=" + failedIndex
                                                + " for batchSize=" + payloads.size()
                                                + ", topic=" + listener.topic()
                                                + ", group=" + listener.group()
                                                + ", detail=" + exception.getMessage());
                            }
                            throw exception;
                        }
                        return;
                    }
                    Map<String, List<Object>> grouped = new LinkedHashMap<>();
                    Map<String, List<Integer>> groupedIndices = new LinkedHashMap<>();
                    for (int i = 0; i < messages.size(); i++) {
                        KeyedMessage<?> message = messages.get(i);
                        grouped.computeIfAbsent(message.key(), ignored -> new ArrayList<>())
                                .add(message.payload());
                        groupedIndices.computeIfAbsent(message.key(), ignored -> new ArrayList<>())
                                .add(i);
                    }
                    boolean[] processed = new boolean[messages.size()];
                    for (Map.Entry<String, List<Object>> entry : grouped.entrySet()) {
                        List<Integer> originalIndices = groupedIndices.get(entry.getKey());
                        try {
                            ReflectionUtils.invokeMethod(method, bean, entry.getValue());
                            for (int idx : originalIndices) {
                                processed[idx] = true;
                            }
                        } catch (BatchMessageProcessingException exception) {
                            int localIdx = exception.getFailedIndex();
                            if (localIdx < 0 || localIdx >= originalIndices.size()) {
                                throw new BatchFailureMappingException(
                                        "Invalid grouped batch failedIndex=" + localIdx
                                                + " for groupSize=" + originalIndices.size()
                                                + ", key=" + entry.getKey()
                                                + ", topic=" + listener.topic()
                                                + ", group=" + listener.group()
                                                + ", detail=" + exception.getMessage());
                            }
                            // 业务契约保证同组 [0, localIdx) 已有处理依据；叠加已完成分组后校验全局前序。
                            for (int i = 0; i < localIdx; i++) {
                                processed[originalIndices.get(i)] = true;
                            }
                            int candidateIdx = originalIndices.get(localIdx);
                            if (!allPriorProcessed(processed, candidateIdx)) {
                                throw new BatchFailureMappingException(
                                        "Cannot isolate interleaved grouped batch failure at originalIndex=" + candidateIdx
                                                + " (localIndex=" + localIdx
                                                + ", key=" + entry.getKey()
                                                + ", topic=" + listener.topic()
                                                + ", group=" + listener.group()
                                                + "): unprocessed prior records exist");
                            }
                            Throwable rootCause = exception.getCause() instanceof BatchMessageProcessingException
                                    ? null
                                    : exception.getCause();
                            if (exception.isNonRetryable()) {
                                throw BatchMessageProcessingException.nonRetryable(
                                        candidateIdx, exception.getMessage(), rootCause);
                            }
                            throw new BatchMessageProcessingException(
                                    candidateIdx, exception.getMessage(), rootCause);
                        }
                    }
                }
        ));
    }

    private static boolean allPriorProcessed(boolean[] processed, int failedIndex) {
        for (int i = 0; i < failedIndex && i < processed.length; i++) {
            if (!processed[i]) {
                return false;
            }
        }
        return true;
    }

    private synchronized void track(Subscription subscription) {
        if (destroyed) {
            subscription.unsubscribe();
            throw new IllegalStateException("Queue listener runtime is already stopping");
        }
        subscriptions.add(subscription);
    }

    private <T> QueueMessageHandler<T> createHandler(Object bean, Method method) {
        return message -> ReflectionUtils.invokeMethod(method, bean, message);
    }
}
