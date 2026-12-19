package com.cheeseocean.im.infra.ops;

import com.cheeseocean.im.common.core.node.DrainParticipant;
import com.cheeseocean.im.common.core.node.NodeIdentityProvider;
import com.cheeseocean.im.common.core.node.NodeLifecycleState;
import com.cheeseocean.im.common.core.queue.QueueListenerControl;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LifecycleControllerOrderTest {

    @Test
    void executesDrainAndStopInStrictDeterministicOrderOnContextClose() {
        List<String> events = new ArrayList<>();
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        ctx.registerBean("events", List.class, () -> events);
        ctx.register(TestConfig.class);
        ctx.refresh();

        LifecycleController controller = ctx.getBean(LifecycleController.class);
        assertEquals(NodeLifecycleState.SERVING, controller.getLifecycleState());

        ctx.close();

        assertEquals(NodeLifecycleState.STOPPING, controller.getLifecycleState());
        assertEquals(List.of(
                "readiness:REFUSING_TRAFFIC",
                "participant:onDrainStart",
                "queue:pauseAll",
                "queue:awaitAllInFlight",
                "participant:awaitFlush",
                "queue:stopAll",
                "participant:onStop"), events);
    }

    @Configuration
    static class TestConfig {

        @Bean
        NodeIdentityProvider nodeIdentityProvider() {
            return new NodeIdentityProvider(
                    "test-node-1", "", "cheese-im-postmaster", "default", "1.0.0", "sha", "standalone", "standalone");
        }

        @Bean
        QueueListenerControl queueListenerControl(List<String> events) {
            return new QueueListenerControl() {
                @Override
                public List<ListenerSnapshot> list() {
                    return List.of();
                }

                @Override
                public ListenerSnapshot pause(String listenerId) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public ListenerSnapshot resume(String listenerId) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public void pauseAll() {
                    events.add("queue:pauseAll");
                }

                @Override
                public boolean awaitAllInFlight(Duration timeout) {
                    events.add("queue:awaitAllInFlight");
                    return true;
                }

                @Override
                public void stopAll() {
                    events.add("queue:stopAll");
                }
            };
        }

        @Bean
        DrainParticipant drainParticipant(List<String> events) {
            return new DrainParticipant() {
                @Override
                public String name() {
                    return "test-participant";
                }

                @Override
                public void onDrainStart(Duration deadline) {
                    events.add("participant:onDrainStart");
                }

                @Override
                public void awaitFlush(Duration timeout) {
                    events.add("participant:awaitFlush");
                }

                @Override
                public void onStop() {
                    events.add("participant:onStop");
                }
            };
        }

        @Bean
        ReadinessRecorder readinessRecorder(List<String> events) {
            return new ReadinessRecorder(events);
        }

        @Bean
        LifecycleController lifecycleController(
                NodeIdentityProvider identityProvider,
                ApplicationEventPublisher publisher,
                ObjectProvider<QueueListenerControl> queueControlProvider,
                ObjectProvider<DrainParticipant> participantsProvider) {
            return new LifecycleController(identityProvider, publisher, queueControlProvider, participantsProvider);
        }
    }

    static class ReadinessRecorder {

        private final List<String> events;

        ReadinessRecorder(List<String> events) {
            this.events = events;
        }

        @EventListener
        public void onAvailability(AvailabilityChangeEvent<ReadinessState> event) {
            events.add("readiness:" + event.getState().name());
        }
    }
}
