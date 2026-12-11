package com.cheeseocean.im.common.core.store.sequence;

/**
 * 会话序列号批量分配结果区间（含起止 seq 与首次建会话标记）。
 *
 * @author xxxcrel
 */
public record SequenceRange(long startInclusive, long endInclusive) {

    public SequenceRange {
        if (endInclusive < startInclusive) {
            throw new IllegalArgumentException("endInclusive must be greater than or equal to startInclusive");
        }
    }

    public long size() {
        return endInclusive - startInclusive + 1L;
    }
}
