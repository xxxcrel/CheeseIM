package com.cheeseocean.im.opscenter.queue;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.core.constants.TopicNames;
import com.cheeseocean.im.common.core.i18n.ErrorMessageResolver;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/**
 * Kafka 消费组分区 Lag 与 DLT 尾位点只读聚合服务。
 *
 * <p>仅在 {@code cheeseim.queue.type=kafka} 且配置了 bootstrap servers 时创建单例 {@link AdminClient}；
 * {@code all-in-one} Chronicle 模式下直接返回 {@code kafkaAvailable=false}。</p>
 *
 * @author xxxcrel
 */
@Service
public class KafkaQueueLagService {

    private static final Logger log = CommonLoggers.OPS;

    private static final Map<String, String> CONSUMER_GROUPS = Map.of(
            OpsConstants.GROUP_POSTMASTER_INGRESS, TopicNames.INGRESS,
            OpsConstants.GROUP_POSTMASTER_GROUP_FANOUT, TopicNames.GROUP_FANOUT,
            OpsConstants.GROUP_PUSH_DELIVERY, TopicNames.DELIVERY,
            OpsConstants.GROUP_PUSH_OFFLINE, TopicNames.OFFLINE_PUSH);

    private final boolean kafkaMode;
    private final String bootstrapServers;
    private volatile AdminClient adminClient;

    public KafkaQueueLagService(
            @Value("${cheeseim.queue.type:chronicle}") String queueType,
            @Value("${spring.kafka.bootstrap-servers:}") String bootstrapServers) {
        this.kafkaMode = "kafka".equalsIgnoreCase(queueType)
                && bootstrapServers != null && !bootstrapServers.isBlank();
        this.bootstrapServers = bootstrapServers;
    }

    public Map<String, Object> snapshotLag() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("kafkaAvailable", kafkaMode);
        if (!kafkaMode) {
            result.put("groups", List.of());
            return result;
        }
        AdminClient client = getOrCreateClient();
        List<Map<String, Object>> groupViews = new ArrayList<>();
        for (Map.Entry<String, String> entry : CONSUMER_GROUPS.entrySet()) {
            String groupId = entry.getKey();
            String topic = entry.getValue();
            Map<String, Object> groupView = new LinkedHashMap<>();
            groupView.put("groupId", groupId);
            groupView.put("topic", topic);
            try {
                Map<TopicPartition, OffsetAndMetadata> committed = client
                        .listConsumerGroupOffsets(groupId)
                        .partitionsToOffsetAndMetadata()
                        .get(3, TimeUnit.SECONDS);
                if (committed == null || committed.isEmpty()) {
                    groupView.put("totalLag", 0L);
                    groupView.put("partitions", List.of());
                } else {
                    Map<TopicPartition, OffsetSpec> req = new LinkedHashMap<>();
                    for (TopicPartition tp : committed.keySet()) {
                        req.put(tp, OffsetSpec.latest());
                    }
                    var latest = client.listOffsets(req).all().get(3, TimeUnit.SECONDS);
                    long totalLag = 0L;
                    List<Map<String, Object>> parts = new ArrayList<>();
                    for (Map.Entry<TopicPartition, OffsetAndMetadata> pair : committed.entrySet()) {
                        TopicPartition tp = pair.getKey();
                        long committedOffset = pair.getValue() == null ? 0L : pair.getValue().offset();
                        long endOffset = latest.containsKey(tp) ? latest.get(tp).offset() : committedOffset;
                        long lag = Math.max(0L, endOffset - committedOffset);
                        totalLag += lag;
                        Map<String, Object> p = new LinkedHashMap<>();
                        p.put("partition", tp.partition());
                        p.put("committedOffset", committedOffset);
                        p.put("endOffset", endOffset);
                        p.put("lag", lag);
                        parts.add(p);
                    }
                    groupView.put("totalLag", totalLag);
                    groupView.put("partitions", parts);
                }
            } catch (Exception ex) {
                log.warn("event=kafka_lag_query_failed group={} errorCode={} exception={}",
                        groupId, ErrorCode.SERVICE_UNAVAILABLE.getCode(), ex.getClass().getSimpleName());
                groupView.put("errorCode", ErrorCode.SERVICE_UNAVAILABLE.getCode());
                groupView.put("error", ErrorMessageResolver.defaultResolver().resolve(ErrorCode.SERVICE_UNAVAILABLE));
            }
            groupViews.add(groupView);
        }
        result.put("groups", groupViews);
        return result;
    }

    private AdminClient getOrCreateClient() {
        if (adminClient == null) {
            synchronized (this) {
                if (adminClient == null) {
                    Properties props = new Properties();
                    props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
                    props.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 3_000);
                    props.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 4_000);
                    adminClient = AdminClient.create(props);
                }
            }
        }
        return adminClient;
    }

    @PreDestroy
    public void shutdown() {
        if (adminClient != null) {
            adminClient.close();
        }
    }
}
