package com.cheeseocean.im.common.core.history;

/**
 * 历史原子提交结果状态。
 *
 * <p>本地/领域状态枚举，不作为持久化或 wire code。</p>
 *
 * @author xxxcrel
 */
public enum HistoryCommitStatus {

    /** 首次原子分号并提交历史。 */
    NEWLY_COMMITTED("首次原子分号并提交历史"),
    /** 命中既有已提交映射与历史槽位。 */
    REPLAYED_EXISTING("命中既有已提交映射与历史槽位"),
    /** 命中既有已提交映射且原消息已撤回。 */
    REPLAYED_REVOKED("命中既有已提交映射且原消息已撤回"),
    /** 命中既有已提交映射且历史正文已按保留期过期。 */
    REPLAYED_EXPIRED("命中既有已提交映射且历史正文已按保留期过期");

    private final String desc;

    HistoryCommitStatus(String desc) {
        this.desc = desc;
    }

    /**
     * 返回状态说明。
     */
    public String getDesc() {
        return desc;
    }
}
