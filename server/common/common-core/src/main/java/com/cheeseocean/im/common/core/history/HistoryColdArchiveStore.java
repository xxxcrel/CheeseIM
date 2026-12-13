package com.cheeseocean.im.common.core.history;

import com.cheeseocean.im.common.core.history.model.MessageSlot;

import java.util.List;

/**
 * 消息历史冷归档层扩展点（S3 / OSS / MinIO 压缩块存储）。
 *
 * <p>在线热路径仅写入同构在线历史库；当历史分区沉降至对象存储并 {@code DROP PARTITION} 后，
 * 读路径可按会话热水位透明回源本接口补齐早于热水位的消息区间。</p>
 *
 * @author xxxcrel
 */
public interface HistoryColdArchiveStore {

    /**
     * 返回指定会话当前已归档的最大 seq（0 表示该会话暂无冷归档数据）。
     */
    long archivedMaxSeq(String conversationId);

    /**
     * 按 seq 升序从冷归档块读取 {@code [beginSeq, endSeq]} 范围内的消息，受 {@code limit} 上限约束。
     */
    List<MessageSlot> findMessagesBySeqRange(String conversationId, long beginSeq, long endSeq, int limit);

    /**
     * 按 {@code (conversationId, seq)} 从冷归档块点查单条消息；未命中返回 {@code null}。
     */
    MessageSlot findSlot(String conversationId, long seq);
}
