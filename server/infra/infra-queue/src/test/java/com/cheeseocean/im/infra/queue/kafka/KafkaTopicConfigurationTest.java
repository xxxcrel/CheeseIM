package com.cheeseocean.im.infra.queue.kafka;

import org.apache.kafka.clients.admin.NewTopic;
import org.junit.jupiter.api.Test;
import org.springframework.boot.ApplicationArguments;
import org.springframework.core.env.Environment;
import org.apache.kafka.clients.admin.Admin;
import org.springframework.kafka.core.KafkaAdmin;

import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.anyCollection;

/**
 * @author xxxcrel
 */
class KafkaTopicConfigurationTest {

    @Test
    void shouldDeclareMainAndDltTopicsWithProductionContract() {
        KafkaTopicProperties properties = properties();
        NewTopic[] topics = new KafkaTopicConfiguration().topicDeclarations(properties).toArray(NewTopic[]::new);

        assertEquals(10, topics.length);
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
        org.apache.kafka.clients.admin.DescribeTopicsResult result =
                mock(org.apache.kafka.clients.admin.DescribeTopicsResult.class);
        when(admin.describeTopics(anyCollection())).thenReturn(result);
        when(result.allTopicNames()).thenReturn(
                org.apache.kafka.common.KafkaFuture.completedFuture(Map.of()));

        assertThrows(IllegalStateException.class, () -> new KafkaTopicConfiguration()
                .kafkaTopicContractValidator(properties, environment, admin)
                .run(mock(ApplicationArguments.class)));
    }

    @Test
    void clusterValidationShouldRejectActualPartitionDrift() {
        KafkaTopicConfiguration configuration = new KafkaTopicConfiguration();
        KafkaTopicProperties properties = properties();
        Admin admin = mock(Admin.class);
        org.apache.kafka.clients.admin.DescribeTopicsResult result =
                mock(org.apache.kafka.clients.admin.DescribeTopicsResult.class);
        Map<String, org.apache.kafka.clients.admin.TopicDescription> drifted = configuration
                .topicDeclarations(properties).stream().collect(Collectors.toMap(NewTopic::name,
                        topic -> new org.apache.kafka.clients.admin.TopicDescription(
                                topic.name(), false, java.util.List.of())));
        when(admin.describeTopics(anyCollection())).thenReturn(result);
        when(result.allTopicNames()).thenReturn(org.apache.kafka.common.KafkaFuture.completedFuture(drifted));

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
        assertEquals(12, declared.get("history"));
        assertEquals(12, declared.get("history.DLT"));
    }

    private static KafkaTopicProperties properties() {
        KafkaTopicProperties properties = new KafkaTopicProperties();
        properties.setAutoCreateEnabled(true);
        return properties;
    }
}
