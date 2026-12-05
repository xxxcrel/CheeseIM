package com.cheeseocean.im.postman.state;

import com.cheeseocean.im.common.api.enums.DeliveryState;
import com.cheeseocean.im.common.api.enums.PushAttemptState;
import com.cheeseocean.im.postman.entity.PushAttempt;

import java.util.Optional;

/**
 * 离线推送的跨副本状态存储。
 *
 * <p>同一服务端消息的推送尝试、租约和投递状态在同一个共享键内原子演进，
 * 保证重试可恢复、成功不重复、模糊结果不无条件删除去重且旧 ownerToken 无法覆盖新租约。</p>
 */
public interface PushStateStore {

    /**
     * 原子申请或按租约恢复一次离线推送尝试。
     */
    PushClaim claimPush(String serverMsgId, String userId);

    /**
     * 按 ownerToken 校验后将尝试提交为成功终态。
     */
    default boolean completeSuccess(String serverMsgId, String userId, String ownerToken) {
        return true;
    }

    /**
     * 按 ownerToken 校验后将尝试标记为可重试失败；若已达重试上限则原子转入 {@link PushAttemptState#TERMINAL_FAILED}。
     */
    default PushAttemptState completeRetryableFailure(String serverMsgId,
                                                      String userId,
                                                      String ownerToken,
                                                      String errorMessage) {
        return PushAttemptState.RETRYABLE_FAILED;
    }

    /**
     * 按 ownerToken 校验后将尝试标记为模糊结果，保留租约与去重记录而不直接删除。
     */
    default boolean completeAmbiguous(String serverMsgId,
                                      String userId,
                                      String ownerToken,
                                      String errorMessage) {
        return true;
    }

    /**
     * 按 ownerToken 校验后将尝试提交为最终失败终态。
     */
    default boolean completeTerminalFailure(String serverMsgId,
                                            String userId,
                                            String ownerToken,
                                            String errorMessage) {
        return true;
    }

    /**
     * 按 ownerToken 校验后将尝试提交为业务跳过终态（如用户关闭离线推送、免打扰、无设备 Token、达到配额上限）。
     */
    default boolean completeSkipped(String serverMsgId,
                                    String userId,
                                    String ownerToken,
                                    String reason) {
        return true;
    }

    /**
     * 取消尚未完成的推送尝试。
     */
    void cancelAttempt(String serverMsgId, String userId);

    /**
     * 记录用户维度的消息投递状态。
     */
    void recordDeliveryState(String serverMsgId, String userId, DeliveryState state);

    /**
     * 查询指定用户的推送尝试。
     */
    Optional<PushAttempt> findAttempt(String serverMsgId, String userId);

    /**
     * 查询同一消息的任一推送尝试，用于兼容未携带 userId 的旧调用。
     */
    Optional<PushAttempt> findAnyAttempt(String serverMsgId);

    /**
     * 原子预占用户当日的一次推送配额。
     */
    boolean claimDailyQuota(String userId, int maxDailyCount);

    /**
     * 归还本次未成功发送的当日推送配额。
     */
    void releaseDailyQuota(String userId);

    /**
     * 返回用户当日已预占的推送次数。
     */
    int getDailyPushCount(String userId);

    /**
     * 本地 claim 判定状态（仅限 postman 进程内分支决策，不单独持久化）。
     */
    enum ClaimStatus {
        CLAIMED("已取得执行租约"),
        ALREADY_CONFIRMED("消息已在线确认或已读"),
        ALREADY_SUCCEEDED("已成功推送"),
        IN_FLIGHT("已有活跃租约执行中"),
        AMBIGUOUS_ACTIVE("上次模糊发送租约尚未到期"),
        TERMINAL_FAILED("已处于最终失败终态"),
        EXHAUSTED("重试次数已耗尽"),
        SKIPPED("业务跳过终态"),
        CANCELLED("已取消"),
        LEGACY_CLAIMED("旧格式已占坑");

        private final String desc;

        ClaimStatus(String desc) {
            this.desc = desc;
        }

        public String getDesc() {
            return desc;
        }
    }

    /**
     * 一次 claim 的原子判定结果。
     */
    record PushClaim(PushAttempt claimedAttempt,
                     DeliveryState deliveryState,
                     boolean duplicateAttempt,
                     ClaimStatus status) {

        public PushClaim(PushAttempt claimedAttempt, DeliveryState deliveryState, boolean duplicateAttempt) {
            this(claimedAttempt, deliveryState, duplicateAttempt,
                    inferStatus(claimedAttempt, deliveryState, duplicateAttempt));
        }

        public boolean claimed() {
            return claimedAttempt != null && status == ClaimStatus.CLAIMED;
        }

        private static ClaimStatus inferStatus(PushAttempt claimedAttempt,
                                               DeliveryState deliveryState,
                                               boolean duplicateAttempt) {
            if (deliveryState == DeliveryState.ONLINE_CONFIRMED || deliveryState == DeliveryState.READ) {
                return ClaimStatus.ALREADY_CONFIRMED;
            }
            if (claimedAttempt != null) {
                return ClaimStatus.CLAIMED;
            }
            return duplicateAttempt ? ClaimStatus.ALREADY_SUCCEEDED : ClaimStatus.CANCELLED;
        }
    }
}
