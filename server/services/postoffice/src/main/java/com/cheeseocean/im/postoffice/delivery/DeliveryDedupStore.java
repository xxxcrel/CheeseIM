package com.cheeseocean.im.postoffice.delivery;

import java.util.concurrent.CompletableFuture;

/**
 * 在线投递去重状态机。
 *
 * <p>调用方必须先 claim，传输成功后 commit，失败时 abort。这样发送失败不会留下永久的
 * delivered 标记；同一时刻只有一个调用方能持有 claim。</p>
 *
 * @author xxxcrel
 */
public interface DeliveryDedupStore {

    Claim claim(String deliveryId, String userId, String deviceId);

    boolean commit(Claim claim);

    boolean abort(Claim claim);

    default CompletableFuture<Claim> claimAsync(String deliveryId, String userId, String deviceId) {
        return CompletableFuture.completedFuture(claim(deliveryId, userId, deviceId));
    }

    default CompletableFuture<Boolean> commitAsync(Claim claim) {
        return CompletableFuture.completedFuture(commit(claim));
    }

    default CompletableFuture<Boolean> abortAsync(Claim claim) {
        return CompletableFuture.completedFuture(abort(claim));
    }

    /** 连接关闭时即时释放该连接对应的本地已投递去重状态。 */
    default void evictConnection(String connectionId) {
    }

    /** 投递去重抢占结果状态（本地状态枚举，不作为持久化或 wire code）。 */
    enum ClaimStatus {
        ACQUIRED,
        DELIVERED,
        IN_PROGRESS,
        UNAVAILABLE
    }

    record Claim(ClaimStatus status, String key, String token) {
        public static Claim acquired(String key, String token) {
            return new Claim(ClaimStatus.ACQUIRED, key, token);
        }

        public static Claim status(ClaimStatus status) {
            return new Claim(status, null, null);
        }
    }
}
