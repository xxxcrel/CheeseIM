package com.cheeseocean.im.infra.ops.filter;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.ContentType;
import com.cheeseocean.im.common.api.enums.FilterActionEnum;
import com.cheeseocean.im.common.api.enums.FilterRuleTypeEnum;
import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.ops.OpsConstants;
import com.cheeseocean.im.common.core.send.MessageContentFilter;
import com.cheeseocean.im.common.ops.dto.OpsFilterRuleDTO;
import com.cheeseocean.im.common.ops.dto.OpsFilterSnapshotDTO;
import com.cheeseocean.im.common.ops.dto.OpsFilterStatusDTO;
import com.google.re2j.Pattern;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 进程内不可变消息内容过滤引擎（Aho-Corasick + Google RE2J）。
 *
 * <p>规则更新时后台编译新快照并经 {@link AtomicReference} 原子切换；
 * {@code MARK} 命中事件写入有界内存队列并异步刷入 Redis Stream {@code ops:filter:marked}（best-effort）。</p>
 *
 * @author xxxcrel
 */
public class ContentFilterEngine implements MessageContentFilter {

    private static final Logger log = CommonLoggers.OPS;

    public static final int MAX_KEYWORD_RULES = 10_000;
    public static final int MAX_REGEX_RULES = 200;
    public static final int MARK_QUEUE_CAPACITY = 4_096;
    public static final String MARK_STREAM_KEY = OpsConstants.REDIS_FILTER_MARKED_STREAM;

    private final OpsFilterProperties properties;
    private final StringRedisTemplate redisTemplate;
    private final AtomicReference<CompiledSnapshot> snapshotRef = new AtomicReference<>(CompiledSnapshot.EMPTY);
    private final ArrayBlockingQueue<MarkEvent> markQueue = new ArrayBlockingQueue<>(MARK_QUEUE_CAPACITY);
    private final AtomicLong markDroppedTotal = new AtomicLong();
    private final Counter markDroppedCounter;
    private final ScheduledExecutorService markFlushScheduler;

    public ContentFilterEngine(
            OpsFilterProperties properties,
            StringRedisTemplate redisTemplate,
            MeterRegistry meterRegistry) {
        this.properties = properties == null ? new OpsFilterProperties() : properties;
        this.redisTemplate = redisTemplate;
        this.markDroppedCounter = meterRegistry == null
                ? null
                : Counter.builder("cheeseim_ops_mark_dropped_total")
                        .description("Total MARK filter clues dropped due to bounded queue overflow")
                        .register(meterRegistry);
        if (redisTemplate != null) {
            this.markFlushScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "ops-filter-mark-flush");
                t.setDaemon(true);
                return t;
            });
            this.markFlushScheduler.scheduleWithFixedDelay(this::flushMarkBatch, 500L, 500L, TimeUnit.MILLISECONDS);
        } else {
            this.markFlushScheduler = null;
        }
    }

    @Override
    public FilterDecision evaluate(Message message, String conversationId) {
        if (!properties.isEnabled() || message == null || !isTextFilterable(message)) {
            return FilterDecision.allow();
        }
        CompiledSnapshot snapshot = snapshotRef.get();
        if (snapshot.isEmpty()) {
            return FilterDecision.allow();
        }
        String rawText = new String(message.getContent(), StandardCharsets.UTF_8);
        String normalized = AhoCorasickMatcher.normalize(rawText);
        if (normalized.isEmpty()) {
            return FilterDecision.allow();
        }

        Long firstMarkRuleId = null;

        AhoCorasickMatcher.KeywordHit acHit = snapshot.acMatcher().matchNormalized(normalized);
        if (acHit != null) {
            if (acHit.blocking()) {
                return FilterDecision.block(acHit.ruleId());
            }
            firstMarkRuleId = acHit.ruleId();
        }

        for (CompiledRegex regex : snapshot.regexRules()) {
            if (regex.pattern().matcher(normalized).find()) {
                if (regex.blocking()) {
                    return FilterDecision.block(regex.ruleId());
                }
                if (firstMarkRuleId == null) {
                    firstMarkRuleId = regex.ruleId();
                }
            }
        }

        if (firstMarkRuleId != null) {
            offerMarkEvent(message, conversationId, firstMarkRuleId);
            return FilterDecision.mark(firstMarkRuleId);
        }
        return FilterDecision.allow();
    }

    /**
     * 编译并原子切换过滤规则快照。
     */
    public OpsFilterStatusDTO reload(OpsFilterSnapshotDTO snapshot) {
        if (snapshot == null) {
            snapshotRef.set(CompiledSnapshot.EMPTY);
            return status();
        }
        List<AhoCorasickMatcher.KeywordEntry> keywords = new ArrayList<>();
        List<CompiledRegex> regexRules = new ArrayList<>();
        List<OpsFilterRuleDTO> rules = snapshot.getRules() == null ? List.of() : snapshot.getRules();
        for (OpsFilterRuleDTO rule : rules) {
            if (rule == null || !rule.isEnabled() || rule.getPattern() == null || rule.getPattern().isBlank()) {
                continue;
            }
            FilterRuleTypeEnum type = FilterRuleTypeEnum.fromCode(rule.getRuleType());
            FilterActionEnum action = FilterActionEnum.fromCode(rule.getAction());
            boolean blocking = action == FilterActionEnum.BLOCK;
            long ruleId = rule.getRuleId() == null ? 0L : rule.getRuleId();
            if (type == FilterRuleTypeEnum.KEYWORD) {
                keywords.add(new AhoCorasickMatcher.KeywordEntry(ruleId, rule.getPattern(), blocking));
                if (keywords.size() > MAX_KEYWORD_RULES) {
                    throw new IllegalArgumentException("Enabled KEYWORD rules exceed limit: " + MAX_KEYWORD_RULES);
                }
            } else {
                if (regexRules.size() >= MAX_REGEX_RULES) {
                    throw new IllegalArgumentException("Enabled REGEX rules exceed limit: " + MAX_REGEX_RULES);
                }
                Pattern compiled = Pattern.compile(rule.getPattern());
                regexRules.add(new CompiledRegex(ruleId, compiled, blocking));
            }
        }
        AhoCorasickMatcher matcher = AhoCorasickMatcher.compile(keywords);
        snapshotRef.set(new CompiledSnapshot(
                snapshot.getVersion(),
                matcher,
                List.copyOf(regexRules),
                keywords.size()));
        log.info("Reloaded content filter snapshot: version={}, keywords={}, regex={}",
                snapshot.getVersion(), keywords.size(), regexRules.size());
        return status();
    }

    public OpsFilterStatusDTO status() {
        CompiledSnapshot snap = snapshotRef.get();
        OpsFilterStatusDTO dto = new OpsFilterStatusDTO();
        dto.setEnabled(properties.isEnabled());
        dto.setActiveVersion(snap.version());
        dto.setKeywordRuleCount(snap.keywordCount());
        dto.setRegexRuleCount(snap.regexRules().size());
        dto.setMarkQueueSize(markQueue.size());
        dto.setMarkDroppedTotal(markDroppedTotal.get());
        return dto;
    }

    public long activeVersion() {
        return snapshotRef.get().version();
    }

    private boolean isTextFilterable(Message message) {
        if (message.getContent() == null || message.getContent().length == 0) {
            return false;
        }
        ContentType type = message.getContentType();
        return type == ContentType.TEXT || type == ContentType.CUSTOM;
    }

    private void offerMarkEvent(Message message, String conversationId, long ruleId) {
        MarkEvent event = new MarkEvent(
                message.getServerMsgId() == null ? "" : message.getServerMsgId(),
                conversationId == null ? "" : conversationId,
                message.getSenderId() == null ? "" : message.getSenderId(),
                ruleId,
                System.currentTimeMillis());
        if (!markQueue.offer(event)) {
            markDroppedTotal.incrementAndGet();
            if (markDroppedCounter != null) {
                markDroppedCounter.increment();
            }
        }
    }

    void flushMarkBatch() {
        if (redisTemplate == null || markQueue.isEmpty()) {
            return;
        }
        List<MarkEvent> batch = new ArrayList<>(128);
        markQueue.drainTo(batch, 128);
        for (MarkEvent event : batch) {
            try {
                Map<String, String> fields = new LinkedHashMap<>();
                fields.put("serverMsgId", event.serverMsgId());
                fields.put("conversationId", event.conversationId());
                fields.put("senderId", event.senderId());
                fields.put("ruleId", Long.toString(event.ruleId()));
                fields.put("occurredAtMs", Long.toString(event.occurredAtMs()));
                RecordId id = redisTemplate.opsForStream().add(StreamRecords.string(fields).withStreamKey(MARK_STREAM_KEY));
                if (id == null) {
                    log.debug("Redis stream add returned null for marked msgId={}", event.serverMsgId());
                }
            } catch (RuntimeException ex) {
                log.warn("Failed to flush MARK filter clue to Redis stream: msgId={}", event.serverMsgId(), ex);
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        flushMarkBatch();
        if (markFlushScheduler != null) {
            markFlushScheduler.shutdownNow();
        }
    }

    private record CompiledRegex(long ruleId, Pattern pattern, boolean blocking) {
    }

    private record MarkEvent(
            String serverMsgId,
            String conversationId,
            String senderId,
            long ruleId,
            long occurredAtMs) {
    }

    private record CompiledSnapshot(
            long version,
            AhoCorasickMatcher acMatcher,
            List<CompiledRegex> regexRules,
            int keywordCount) {

        private static final CompiledSnapshot EMPTY =
                new CompiledSnapshot(0L, AhoCorasickMatcher.empty(), List.of(), 0);

        boolean isEmpty() {
            return keywordCount == 0 && regexRules.isEmpty();
        }
    }
}
