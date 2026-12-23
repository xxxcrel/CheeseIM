package com.cheeseocean.im.infra.ops;

import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.core.node.DrainParticipant;
import com.cheeseocean.im.common.core.node.LifecycleStateProvider;
import com.cheeseocean.im.common.core.node.NodeIdentityProvider;
import com.cheeseocean.im.common.core.node.NodeLifecycleState;
import com.cheeseocean.im.common.core.queue.QueueListenerControl;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.SmartLifecycle;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 进程内生命周期与显式排空编排器。
 *
 * <p>{@code phase = Integer.MAX_VALUE - 50}，严格早于 {@code QueueListenerBeanPostProcessor}
 * （{@code Integer.MAX_VALUE - 100}）执行停机；内部按固定顺序显式编排：
 * readiness 置 {@code REFUSING_TRAFFIC} → {@code DrainParticipant.onDrainStart} →
 * {@code QueueListenerControl.pauseAll} → {@code awaitAllInFlight} →
 * {@code DrainParticipant.awaitFlush} → {@code QueueListenerControl.stopAll} →
 * {@code DrainParticipant.onStop} → {@code STOPPING}。</p>
 *
 * @author xxxcrel
 */
public class LifecycleController implements SmartLifecycle, LifecycleStateProvider {

    public static final int LIFECYCLE_PHASE = Integer.MAX_VALUE - 50;
    private static final int DEFAULT_DRAIN_DEADLINE_SECONDS = 60;

    private final NodeIdentityProvider identityProvider;
    private final ApplicationEventPublisher eventPublisher;
    private final ObjectProvider<QueueListenerControl> queueListenerControlProvider;
    private final ObjectProvider<DrainParticipant> drainParticipantsProvider;
    private final AtomicReference<NodeLifecycleState> state = new AtomicReference<>(NodeLifecycleState.STARTING);
    private volatile boolean running;

    public LifecycleController(
            NodeIdentityProvider identityProvider,
            ApplicationEventPublisher eventPublisher,
            ObjectProvider<QueueListenerControl> queueListenerControlProvider,
            ObjectProvider<DrainParticipant> drainParticipantsProvider) {
        this.identityProvider = identityProvider;
        this.eventPublisher = eventPublisher;
        this.queueListenerControlProvider = queueListenerControlProvider;
        this.drainParticipantsProvider = drainParticipantsProvider;
    }

    @Override
    public void start() {
        running = true;
        state.compareAndSet(NodeLifecycleState.STARTING, NodeLifecycleState.SERVING);
    }

    @Override
    public void stop() {
        executeDrainAndStop(Duration.ofSeconds(DEFAULT_DRAIN_DEADLINE_SECONDS), "SIGTERM", true);
        running = false;
    }

    @Override
    public void stop(Runnable callback) {
        try {
            stop();
        } finally {
            callback.run();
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

    @Override
    public NodeLifecycleState getLifecycleState() {
        return state.get();
    }

    /**
     * 目标态幂等触发节点排空（{@code PUT /ops/lifecycle} 调用）。
     */
    public NodeLifecycleState triggerDrain(int deadlineSeconds, String reason, String operator) {
        int clamped = Math.max(5, Math.min(600, deadlineSeconds));
        CommonLoggers.OPS.info(
                "Ops drain requested: nodeId={}, deadlineSeconds={}, operator={}, reason={}",
                identityProvider.getNodeId(), clamped, operator, reason);
        executeDrainAndStop(Duration.ofSeconds(clamped), reason == null ? "ops-drain" : reason, false);
        return state.get();
    }

    synchronized void executeDrainAndStop(Duration deadline, String reason, boolean transitionToStopping) {
        NodeLifecycleState current = state.get();
        if (current == NodeLifecycleState.STOPPING) {
            return;
        }
        boolean enteredDrain = state.compareAndSet(NodeLifecycleState.SERVING, NodeLifecycleState.DRAINING)
                || state.compareAndSet(NodeLifecycleState.STARTING, NodeLifecycleState.DRAINING);

        List<DrainParticipant> participants = orderedParticipants();
        QueueListenerControl queueControl = queueListenerControlProvider.getIfAvailable();

        if (enteredDrain) {
            CommonLoggers.OPS.info(
                    "Lifecycle entering DRAINING: nodeId={}, deadlineSeconds={}, reason={}",
                    identityProvider.getNodeId(), deadline.toSeconds(), reason);
            // Step 1: 立即拒绝新流量准入
            AvailabilityChangeEvent.publish(eventPublisher, this, ReadinessState.REFUSING_TRAFFIC);

            // Step 2: 触发模块前置摘流（如 postoffice 广播 SERVER_GOAWAY）
            for (DrainParticipant participant : participants) {
                safeRun(participant.name(), "onDrainStart", () -> participant.onDrainStart(deadline));
            }

            // Step 3: 暂停全部队列监听器拉取新批次
            if (queueControl != null) {
                queueControl.pauseAll();
            }

            // Step 4: 等待在途消费批次处理完毕
            if (queueControl != null) {
                Duration inFlightTimeout = Duration.ofSeconds(Math.min(30L, Math.max(5L, deadline.toSeconds())));
                boolean drained = queueControl.awaitAllInFlight(inFlightTimeout);
                if (!drained) {
                    CommonLoggers.OPS.warn("Queue listeners still had in-flight tasks after {}s: nodeId={}",
                            inFlightTimeout.toSeconds(), identityProvider.getNodeId());
                }
            }

            // Step 5: 排空进程内异步 Writer / 缓存失效队列
            Duration flushTimeout = Duration.ofSeconds(Math.min(30L, Math.max(5L, deadline.toSeconds())));
            for (DrainParticipant participant : participants) {
                safeRun(participant.name(), "awaitFlush", () -> participant.awaitFlush(flushTimeout));
            }
        }

        if (transitionToStopping) {
            // Step 6: 停止消费监听并同步提交最终位点
            if (queueControl != null) {
                queueControl.stopAll();
            }
            // Step 7: 收尾关闭残余资源
            for (DrainParticipant participant : participants) {
                safeRun(participant.name(), "onStop", participant::onStop);
            }
            // Step 8: 切入 STOPPING
            state.set(NodeLifecycleState.STOPPING);
            CommonLoggers.OPS.info("Lifecycle reached STOPPING: nodeId={}", identityProvider.getNodeId());
        }
    }

    private List<DrainParticipant> orderedParticipants() {
        List<DrainParticipant> list = new ArrayList<>();
        drainParticipantsProvider.orderedStream().forEach(list::add);
        list.sort(Comparator.comparingInt(DrainParticipant::order));
        return list;
    }

    private void safeRun(String name, String step, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException ex) {
            CommonLoggers.OPS.warn("event=drain_participant_failed participant={} step={}",
                    name, step, SafeLogSanitizer.sanitizeThrowable(ex));
        }
    }
}
