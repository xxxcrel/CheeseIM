package com.cheeseocean.im.common.api.dto.message;

import lombok.Data;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * 有界 seq 区间历史查询分页结果。
 *
 * <p>{@code coveredEndSeq} 表示本次受限扫描实际已覆盖的最高 seq；
 * 当命中块扫描预算或条目上限导致 {@code completed=false} 时，
 * 调用方可从 {@code nextBeginSeq}（即 {@code coveredEndSeq + 1}）继续续拉，避免稀疏空洞漏拉或死循环。</p>
 *
 * @author xxxcrel
 */
@Data
public class SeqRangePage implements Serializable {

    private List<Message> messages = new ArrayList<>();
    private long coveredEndSeq;
    private long nextBeginSeq;
    private boolean completed;
    private int scannedBlocks;
}
