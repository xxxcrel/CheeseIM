package com.cheeseocean.im.common.api.business.domain;

import lombok.Data;

import java.io.Serializable;

/**
 * 用户-会话同步位点领域对象。
 *
 * <p>记录单个用户在某条会话中的五个正交序列水位线，其中 {@code readSeq}/{@code maxSeq}/{@code minSeq}/{@code deliveredSeq}
 * 默认值为 0L，{@code deletedSeq} 默认值为 -1L（表示从未执行过逻辑删除）：
 * <ul>
 *     <li>{@code readSeq}：用户已读进度（单调推进）；</li>
 *     <li>{@code maxSeq}：用户最高消息进度（单调推进，已下发/记录给该用户的最新 seq）；</li>
 *     <li>{@code minSeq}：用户历史可见下界（清空历史推进的不可见水位，拉取历史从 {@code minSeq + 1} 起）；</li>
 *     <li>{@code deletedSeq}：用户主动删除会话的消息边界（单调推进，仅按该用户自身可证明进度写入，
 *         消息序号 {@code <= max(deletedSeq, minSeq)} 不得复活已删除会话）；</li>
 *     <li>{@code deliveredSeq}：会话级送达高水位（单调推进，用户任一设备确认送达的最高 seq）。</li>
 * </ul>
 *
 * @author xxxcrel
 */
@Data
public class UserConversationSyncPoint implements Serializable {

    /**
     * 文档唯一标识（"{userId}:{conversationId}"）
     */
    private String id;
    /**
     * 用户 ID
     */
    private String userId;
    /**
     * 会话 ID
     */
    private String conversationId;
    /**
     * 用户已读水位线（用户明确已读到的最大序列号）。
     * 默认值 0L。
     */
    private long readSeq = 0L;
    /**
     * 用户收到的最大序列号（已下发到该用户设备的最新 seq）。
     * 默认值 0L。
     */
    private long maxSeq = 0L;
    /**
     * 用户历史可见下界（清空历史截止序列号，历史查询从 {@code minSeq + 1} 起可见）。
     * 默认值 0L。
     */
    private long minSeq = 0L;
    /**
     * 用户主动删除会话的消息边界（单调递增，删除前的旧重放不得复活会话）。
     * 默认值 -1L（未删除）；{@code >= 0L} 时按 {@code visiblePublishedMaxSeq <= deletedSeq} 逻辑隐藏。
     */
    private long deletedSeq = -1L;
    /**
     * 会话级送达高水位（用户任一设备已确认送达的最高 seq，单调递增）。
     * 默认值 0L。
     */
    private long deliveredSeq = 0L;

    // ── 领域方法 ─────────────────────────────────────────────────────────────

    /**
     * 返回最大水位与已读水位的序列跨度（不含发送者过滤、撤回与 seq 空洞排除）；
     * 精确未读数由热未读状态或持久化历史统计提供。
     */
    public long getUnreadCount() {
        return Math.max(0L, maxSeq - readSeq);
    }

}
