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
class KafkaTopicAutoConfigurationTest {

    @Test
    void shouldDeclareMainAndDltTopicsWithProductionContract() {
        KafkaTopicProperties properties = properties();
        NewTopic[] topics = new KafkaTopicAutoConfiguration().topicDeclarations(properties).toArray(NewTopic[]::new);

        assertEquals(6, topics.length);
        assertTrue(Arrays.stream(topics).noneMatch(topic -> topic.name().startsWith("delivery")));
        assertTrue(Arrays.stream(topics).anyMatch(topic -> topic.name().equals("ingress.DLT")));
        assertTrue(Arrays.stream(topics).allMatch(topic -> topic.numPartitions() == 12));
        assertTrue(Arrays.stream(topics).allMatch(topic -> topic.replicationFactor() == 3));
        assertTrue(Arrays.stream(topics).allMatch(topic -> "2".equals(topic.configs().get("min.insync.replicas"))));
    }

    @Test
    void shouldExposeDeclarationsThroughKafkaAdminNewTopicsBean() {
        assertTrue(new KafkaTopicAutoConfiguration().cheeseImTopics(properties()) instanceof KafkaAdmin.NewTopics);
    }

    @Test
    void clusterShouldValidateTopicsWhenAutoCreateIsDisabled() {
        KafkaTopicProperties properties = properties();
        properties.setAutoCreateEnabled(false);
        Environment environment = mock(Environment.class);
        when(environment.getProperty("cheeseim.runtime.mode")).thenReturn("cluster");
        Admin admin = mock(Admin.class);
        DescribeTopicsResult result =
                mock(DescribeTopicsResult.class);
        when(admin.describeTopics(anyCollection())).thenReturn(result);
        when(result.allTopicNames()).thenReturn(
                KafkaFuture.completedFuture(Map.of()));

        assertThrows(IllegalStateException.class, () -> new KafkaTopicAutoConfiguration()
                .kafkaTopicContractValidator(properties, environment, admin)
                .run(mock(ApplicationArguments.class)));
    }

    @Test
    void clusterValidationShouldRejectActualPartitionDrift() {
        KafkaTopicAutoConfiguration configuration = new KafkaTopicAutoConfiguration();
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
        properties.setTopicPartitions(Map.of("ingress", 64, "group-fanout", 64));

        Map<String, Integer> declared = new KafkaTopicAutoConfiguration().topicDeclarations(properties)
                .stream()
                .collect(Collectors.toMap(NewTopic::name, NewTopic::numPartitions));

        assertEquals(64, declared.get("ingress"));
        assertEquals(64, declared.get("ingress.DLT"));
        assertEquals(64, declared.get("group-fanout"));
        assertEquals(64, declared.get("group-fanout.DLT"));
        assertEquals(12, declared.get("offlinepush"));
        assertEquals(12, declared.get("offlinepush.DLT"));
        assertFalse(declared.containsKey("delivery"));
        assertFalse(declared.containsKey("delivery.DLT"));
        assertFalse(declared.containsKey("history"));
        assertFalse(declared.containsKey("history.DLT"));
    }

    private static KafkaTopicProperties properties() {
        KafkaTopicProperties properties = new KafkaTopicProperties();
        properties.setAutoCreateEnabled(true);
        return properties;
    }
}
