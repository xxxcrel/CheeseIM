package com.cheeseocean.im.common.core.store.sequence.conversation;

import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import com.cheeseocean.im.common.core.cache.BoundedLocalCache;
import com.cheeseocean.im.common.core.store.sequence.SequenceRange;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 会话消息 seq 分配器。
 *
 * <p>持久号段仓储是全局真相源，Redis 缓存已预留号段。
 *
 * <p>这层负责把缓存状态机与持久仓储扩段动作组合成稳定的外部语义：
 * <ul>
 *   <li>{@link #next(String)} 返回单个下一 seq</li>
 *   <li>{@link #allocate(String, int)} 返回一段连续 seq</li>
 *   <li>{@link #getMaxSeq(String)} 返回当前会话的已知最大 seq</li>
 * </ul>
 *
 * <p>允许空洞，但不允许重复或回退。
 *
 * @author xxxcrel
 */
public class ConversationSeqAllocator {

    private static final int HIGH_WATERMARK_MAX_ENTRIES = 200_000;
    private static final long HIGH_WATERMARK_TTL_MS = 86_400_000L;

    private final ConversationSeqCacheStore cacheStore;
    private final ConversationSequenceRepository conversationSequenceRepository;
    private final int singleReserveSize;
    private final int groupReserveSize;
    private final int maxRetries;
    /** 进程内单调最高已签发序号围栏，用于识别 Redis 异步主从切换后的旧 CURR 回退并废弃不可信缓存段。 */
    private final BoundedLocalCache<String, Long> observedHighWatermarks =
            new BoundedLocalCache<>(HIGH_WATERMARK_MAX_ENTRIES);

    public ConversationSeqAllocator(
            ConversationSeqCacheStore cacheStore,
            ConversationSequenceRepository conversationSequenceRepository,
            int singleReserveSize,
            int groupReserveSize,
            int maxRetries) {
        this.cacheStore = Objects.requireNonNull(cacheStore, "cacheStore");
        this.conversationSequenceRepository = Objects.requireNonNull(
                conversationSequenceRepository, "conversationSequenceRepository");
        if (singleReserveSize <= 0 || groupReserveSize <= 0 || maxRetries <= 0) {
            throw new IllegalArgumentException("reserveSize and maxRetries must be positive");
        }
        this.singleReserveSize = singleReserveSize;
        this.groupReserveSize = groupReserveSize;
        this.maxRetries = maxRetries;
    }

    public long next(String conversationId) {
        return allocate(conversationId, 1).startInclusive();
    }

    /**
     * 为会话申请一段连续 seq。
     *
     * <p>对调用方隐藏缓存 miss、锁等待、持久号段预留等细节。
     */
    public SequenceRange allocate(String conversationId, int size) {
        return allocate(conversationId, size, System.currentTimeMillis());
    }

    SequenceRange allocate(String conversationId, int size, long nowMillis) {
        Objects.requireNonNull(conversationId, "conversationId");
        if (size <= 0) {
            throw new IllegalArgumentException("size must be positive");
        }
        // 缓存层可能因为并发扩段而短暂返回 LOCKED，因此这里采用有限重试。
        for (int i = 0; i < maxRetries; i++) {
            ConversationSeqCacheResult result = cacheStore.allocate(conversationId, size, nowMillis);
            switch (result.state()) {
                case ALLOCATED:
                    // 命中缓存段时，currentSeq 是分配前的最大值；若小于已观测高水位说明 Redis 切主发生旧段回退，必须废弃旧段重扩。
                    long startInclusive = result.currentSeq() + 1L;
                    long endInclusive = result.currentSeq() + size;
                    if (isRolledBack(conversationId, startInclusive, nowMillis)) {
                        discardUntrustedSegmentSafely(conversationId, result.lastSeq());
                        waitBriefly(i);
                        break;
                    }
                    recordObservedHighWatermark(conversationId, endInclusive, nowMillis);
                    return new SequenceRange(startInclusive, endInclusive);
                case MISS:
                    // 首次分配或缓存丢失：从持久号段仓储初始化一整段缓存；若安装时锁已丢失则回退重试避免重号。
                    try {
                        return initializeReservedSegment(conversationId, size, nowMillis, result);
                    } catch (ConversationSeqLockLostException conflict) {
                        waitBriefly(i);
                        break;
                    }
                case EXHAUSTED:
                    // 当前调用方获得扩段资格，继续向持久号段仓储预留下一段；若安装时锁已丢失则回退重试避免重号。
                    try {
                        return expandReservedSegment(conversationId, size, result);
                    } catch (ConversationSeqLockLostException conflict) {
                        waitBriefly(i);
                        break;
                    }
                case LOCKED:
                    // 其他调用方正在扩段，带抖动指数退避后重试。
                    waitBriefly(i);
                    break;
                default:
                    throw new IllegalStateException("Unexpected cache state: " + result.state());
            }
        }
        throw new IllegalStateException("Timed out waiting for conversation seq cache lock");
    }

    /**
     * 为多个会话批量申请连续 seq。
     *
     * <p>热会话一次批量扣减缓存段，仅对 MISS/EXHAUSTED/LOCKED 的少数会话回源持久号段仓储或重试。</p>
     */
    public Map<String, SequenceRange> allocateBatch(Map<String, Integer> sizeByConversation) {
        return allocateBatch(sizeByConversation, System.currentTimeMillis());
    }

    Map<String, SequenceRange> allocateBatch(Map<String, Integer> sizeByConversation, long nowMillis) {
        if (sizeByConversation == null || sizeByConversation.isEmpty()) {
            return Map.of();
        }
        if (sizeByConversation.size() == 1) {
            Map.Entry<String, Integer> single = sizeByConversation.entrySet().iterator().next();
            return Map.of(single.getKey(), allocate(single.getKey(), single.getValue(), nowMillis));
        }
        for (Map.Entry<String, Integer> entry : sizeByConversation.entrySet()) {
            Objects.requireNonNull(entry.getKey(), "conversationId");
            if (entry.getValue() == null || entry.getValue() <= 0) {
                throw new IllegalArgumentException("size must be positive for " + entry.getKey());
            }
        }
        Map<String, ConversationSeqCacheResult> cacheResults = cacheStore.allocateBatch(sizeByConversation, nowMillis);
        Map<String, SequenceRange> ranges = new LinkedHashMap<>(sizeByConversation.size());
        Map<String, String> pendingLocks = new LinkedHashMap<>();
        if (cacheResults != null) {
            for (Map.Entry<String, ConversationSeqCacheResult> entry : cacheResults.entrySet()) {
                ConversationSeqCacheResult r = entry.getValue();
                if (r != null && (r.state() == ConversationSeqRangeState.MISS
                        || r.state() == ConversationSeqRangeState.EXHAUSTED)
                        && r.ownerToken() != null) {
                    pendingLocks.put(entry.getKey(), r.ownerToken());
                }
            }
        }
        try {
            for (Map.Entry<String, Integer> entry : sizeByConversation.entrySet()) {
                String conversationId = entry.getKey();
                int size = entry.getValue();
                ConversationSeqCacheResult result = cacheResults == null ? null : cacheResults.get(conversationId);
                if (result == null) {
                    ranges.put(conversationId, allocate(conversationId, size, nowMillis));
                    continue;
                }
                pendingLocks.remove(conversationId);
                SequenceRange range = switch (result.state()) {
                    case ALLOCATED -> {
                        long startInclusive = result.currentSeq() + 1L;
                        long endInclusive = result.currentSeq() + size;
                        if (isRolledBack(conversationId, startInclusive, nowMillis)) {
                            discardUntrustedSegmentSafely(conversationId, result.lastSeq());
                            yield allocate(conversationId, size, nowMillis);
                        }
                        recordObservedHighWatermark(conversationId, endInclusive, nowMillis);
                        yield new SequenceRange(startInclusive, endInclusive);
                    }
                    case MISS -> {
                        try {
                            yield initializeReservedSegment(conversationId, size, nowMillis, result);
                        } catch (ConversationSeqLockLostException conflict) {
                            yield allocate(conversationId, size, nowMillis);
                        }
                    }
                    case EXHAUSTED -> {
                        try {
                            yield expandReservedSegment(conversationId, size, result);
                        } catch (ConversationSeqLockLostException conflict) {
                            yield allocate(conversationId, size, nowMillis);
                        }
                    }
                    case LOCKED -> allocate(conversationId, size, nowMillis);
                };
                ranges.put(conversationId, range);
            }
            return ranges;
        } finally {
            // 若批内前序会话扩段异常，立即释放其余已抢到但尚未处理的会话锁，避免 3s 锁泄漏。
            pendingLocks.forEach(this::releaseLockSafely);
        }
    }

    public long getMaxSeq(String conversationId) {
        return getMaxSeq(conversationId, System.currentTimeMillis());
    }

    /**
     * 获取会话当前 maxSeq。
     *
     * <p>优先读取缓存层；缓存 miss 时回源持久号段仓储，并把结果重新安装回缓存。
     */
    long getMaxSeq(String conversationId, long nowMillis) {
        Objects.requireNonNull(conversationId, "conversationId");
        for (int i = 0; i < maxRetries; i++) {
            ConversationSeqCacheResult result = cacheStore.allocate(conversationId, 0, nowMillis);
            switch (result.state()) {
                case ALLOCATED, EXHAUSTED:
                    // size=0 时 currentSeq 表示缓存层当前可见的 maxSeq。
                    return result.currentSeq();
                case MISS:
                    // 读路径遇到缓存 miss，不扩段，只同步存储层当前值；锁冲突时重试，异常时主动释放扩段锁。
                    try {
                        long maxSeq = conversationSequenceRepository.getMaxSeq(conversationId);
                        cacheStore.install(conversationId, result.ownerToken(), maxSeq, maxSeq, nowMillis);
                        return maxSeq;
                    } catch (ConversationSeqLockLostException conflict) {
                        waitBriefly(i);
                        break;
                    } catch (RuntimeException exception) {
                        releaseLockSafely(conversationId, result.ownerToken());
                        throw exception;
                    }
                case LOCKED:
                    waitBriefly(i);
                    break;
                default:
                    throw new IllegalStateException("Unexpected cache state: " + result.state());
            }
        }
        throw new IllegalStateException("Timed out waiting for conversation max seq");
    }

    private SequenceRange initializeReservedSegment(
            String conversationId,
            int size,
            long nowMillis,
            ConversationSeqCacheResult result) {
        try {
            // ConversationSequenceRepository.allocate 返回分配前的 maxSeq。
            long reserveSize = getReserveSize(conversationId, size);
            long previousMaxSeq = conversationSequenceRepository.allocate(conversationId, reserveSize);
            long startInclusive = previousMaxSeq + 1L;
            long endInclusive = previousMaxSeq + size;
            // currentSeq 安装为“本次已经实际消费完成的末尾”，
            // lastSeq 安装为“整个缓存段的上界”。
            cacheStore.install(
                    conversationId,
                    result.ownerToken(),
                    endInclusive,
                    previousMaxSeq + reserveSize,
                    nowMillis
            );
            recordObservedHighWatermark(conversationId, endInclusive, nowMillis);
            return new SequenceRange(startInclusive, endInclusive);
        } catch (RuntimeException exception) {
            releaseLockSafely(conversationId, result.ownerToken());
            throw exception;
        }
    }

    private SequenceRange expandReservedSegment(String conversationId, int size, ConversationSeqCacheResult result) {
        try {
            long reserveSize = getReserveSize(conversationId, size);
            long previousMaxSeq = conversationSequenceRepository.allocate(conversationId, reserveSize);
            long observedFloor = observedHighWatermark(conversationId, System.currentTimeMillis());
            if (previousMaxSeq == result.lastSeq() && result.currentSeq() >= observedFloor) {
                // 正常路径：持久化旧 maxSeq 与缓存 LAST 对齐且未发生旧 CURR 回退，可从缓存 currentSeq 后续继续分配。
                long startInclusive = result.currentSeq() + 1L;
                long endInclusive = result.currentSeq() + size;
                cacheStore.install(
                        conversationId,
                        result.ownerToken(),
                        endInclusive,
                        previousMaxSeq + reserveSize,
                        result.timestampMillis()
                );
                recordObservedHighWatermark(conversationId, endInclusive, System.currentTimeMillis());
                return new SequenceRange(startInclusive, endInclusive);
            }

            // 修正路径：缓存 LAST 与持久化源不一致或检测到 CURR 回退，以持久化真相源新预留段为准重写缓存（宁可留洞绝不重号）。
            long startInclusive = previousMaxSeq + 1L;
            long endInclusive = previousMaxSeq + size;
            cacheStore.install(
                    conversationId,
                    result.ownerToken(),
                    endInclusive,
                    previousMaxSeq + reserveSize,
                    result.timestampMillis()
            );
            recordObservedHighWatermark(conversationId, endInclusive, System.currentTimeMillis());
            return new SequenceRange(startInclusive, endInclusive);
        } catch (RuntimeException exception) {
            releaseLockSafely(conversationId, result.ownerToken());
            throw exception;
        }
    }

    private boolean isRolledBack(String conversationId, long proposedStartInclusive, long nowMillis) {
        return proposedStartInclusive <= observedHighWatermark(conversationId, nowMillis);
    }

    private long observedHighWatermark(String conversationId, long nowMillis) {
        Long floor = observedHighWatermarks.getIfPresent(conversationId, nowMillis);
        return floor == null ? 0L : floor;
    }

    private void recordObservedHighWatermark(String conversationId, long endInclusive, long nowMillis) {
        Long existing = observedHighWatermarks.getIfPresent(conversationId, nowMillis);
        if (existing == null || endInclusive > existing) {
            observedHighWatermarks.put(conversationId, endInclusive, HIGH_WATERMARK_TTL_MS, nowMillis);
        }
    }

    private void discardUntrustedSegmentSafely(String conversationId, long maxLastSeq) {
        try {
            cacheStore.discardUntrustedSegment(conversationId, maxLastSeq);
        } catch (RuntimeException ignored) {
            // 废弃失败由重试路径重新探活，不提前签发可能重复的旧序号。
        }
    }

    private void releaseLockSafely(String conversationId, String ownerToken) {
        if (ownerToken == null || ownerToken.isBlank()) {
            return;
        }
        try {
            cacheStore.releaseLock(conversationId, ownerToken);
        } catch (RuntimeException ignored) {
            // 锁依赖 lockTtlSeconds 自动过期兜底，释放失败不掩盖原始扩段异常。
        }
    }

    private long getReserveSize(String conversationId, int requestedSize) {
        // 群聊 fanout 更容易形成热点，因此默认缓存段比单聊更大。
        long base = conversationId.startsWith("g:")
                ? groupReserveSize
                : singleReserveSize;
        return base + requestedSize;
    }

    private void waitBriefly(int attempt) {
        try {
            // 指数退避（10ms -> 20ms -> 40ms -> 80ms -> 150ms 上限），25 次总窗口 ~3.8s 大于 3s 锁租约。
            long baseDelayMs = Math.min(150L, 10L << Math.min(attempt, 4));
            long jitterMs = baseDelayMs > 1L
                    ? ThreadLocalRandom.current().nextLong(baseDelayMs / 2L + 1L)
                    : 0L;
            Thread.sleep(baseDelayMs + jitterMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for seq cache lock", e);
        }
    }
}
