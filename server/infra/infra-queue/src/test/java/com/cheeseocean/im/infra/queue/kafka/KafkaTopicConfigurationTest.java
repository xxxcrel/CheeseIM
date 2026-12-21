package com.cheeseocean.im.infra.queue.kafka;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.DescribeTopicsResult;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.common.KafkaFuture;
import org.junit.jupiter.api.Test;
import org.springframework.boot.ApplicationArguments;
import org.springframework.core.env.Environment;
import org.springframework.kafka.core.KafkaAdmin;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * @author xxxcrel
 */
class KafkaTopicConfigurationTest {

    @Test
    void shouldDeclareMainAndDltTopicsWithProductionContract() {
        KafkaTopicProperties properties = properties();
        NewTopic[] topics = new KafkaTopicConfiguration().topicDeclarations(properties).toArray(NewTopic[]::new);

        assertEquals(8, topics.length);
        assertTrue(Arrays.stream(topics).noneMatch(topic -> topic.name().startsWith("delivery-outcome")));
        assertTrue(Arrays.stream(topics).anyMatch(topic -> topic.name().equals("ingress.DLT")));
        assertTrue(Arrays.stream(topics).allMatch(topic -> topic.numPartitions() == 12));
        assertTrue(Arrays.stream(topics).allMatch(topic -> topic.replicationFactor() == 3));
        assertTrue(Arrays.stream(topics).allMatch(topic -> "2".equals(topic.configs().get("min.insync.replicas"))));
    }

    @Test
    void shouldExposeDeclarationsThroughKafkaAdminNewTopicsBean() {
        assertTrue(new KafkaTopicConfiguration().cheeseImTopics(properties()) instanceof KafkaAdmin.NewTopics);
    }

    @Test
    void clusterShouldValidateTopicsWhenAutoCreateIsDisabled() {
        KafkaTopicProperties properties = properties();
        properties.setAutoCreateEnabled(false);
        Environment environment = mock(Environment.class);
        when(environment.getProperty("cheeseim.runtime.mode")).thenReturn("cluster");
        when(environment.getProperty(
                "cheeseim.delivery.group-fanout.completed-retention-seconds",
                Long.class,
                691_200L)).thenReturn(691_200L);
        Admin admin = mock(Admin.class);
        DescribeTopicsResult result =
                mock(DescribeTopicsResult.class);
        when(admin.describeTopics(anyCollection())).thenReturn(result);
        when(result.allTopicNames()).thenReturn(
                KafkaFuture.completedFuture(Map.of()));

        assertThrows(IllegalStateException.class, () -> new KafkaTopicConfiguration()
                .kafkaTopicContractValidator(properties, environment, admin)
                .run(mock(ApplicationArguments.class)));
    }

    @Test
    void clusterValidationShouldRejectActualPartitionDrift() {
        KafkaTopicConfiguration configuration = new KafkaTopicConfiguration();
        KafkaTopicProperties properties = properties();
        Admin admin = mock(Admin.class);
        DescribeTopicsResult result =
                mock(DescribeTopicsResult.class);
        Map<String, TopicDescription> drifted = configuration
                .topicDeclarations(properties).stream().collect(Collectors.toMap(NewTopic::name,
                        topic -> new TopicDescription(
                                topic.name(), false, List.of())));
        when(admin.describeTopics(anyCollection())).thenReturn(result);
        when(result.allTopicNames()).thenReturn(KafkaFuture.completedFuture(drifted));

        assertThrows(IllegalStateException.class,
                () -> configuration.validateActualTopics(admin, properties));
    }

    @Test
    void shouldApplyPerTopicPartitionOverridesToBothMainAndDltTopics() {
        KafkaTopicProperties properties = properties();
        properties.setPartitions(12);
        properties.setTopicPartitions(Map.of("ingress", 64, "delivery", 128));

        Map<String, Integer> declared = new KafkaTopicConfiguration().topicDeclarations(properties)
                .stream()
                .collect(Collectors.toMap(NewTopic::name, NewTopic::numPartitions));

        assertEquals(64, declared.get("ingress"));
        assertEquals(64, declared.get("ingress.DLT"));
        assertEquals(128, declared.get("delivery"));
        assertEquals(128, declared.get("delivery.DLT"));
        assertEquals(12, declared.get("offlinepush"));
        assertEquals(12, declared.get("offlinepush.DLT"));
        assertFalse(declared.containsKey("history"));
        assertFalse(declared.containsKey("history.DLT"));
    }

    private static KafkaTopicProperties properties() {
        KafkaTopicProperties properties = new KafkaTopicProperties();
        properties.setAutoCreateEnabled(true);
        return properties;
    }
}
