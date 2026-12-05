package com.cheeseocean.im.common.core.store.session;

import com.cheeseocean.im.common.api.session.SessionPrincipal;
import com.cheeseocean.im.common.api.dto.user.WsTicketPrincipal;

import java.util.List;

public interface SessionStateStore {

    void save(SessionPrincipal session, long ttlMs);

    void save(SessionPrincipal session);

    /**
     * 只更新 session 主记录，不改写 user/device 二级索引。
     */
    void updateSession(SessionPrincipal session, long ttlMs);

    SessionPrincipal findBySessionId(String sessionId);

    List<SessionPrincipal> findByUserId(String userId);

    SessionPrincipal findByDevice(String userId, String deviceId);

    void saveWsTicket(WsTicketPrincipal ticket, long ttlMs);

    WsTicketPrincipal findWsTicket(String ticket);

    /**
     * 原子消费一次性长连接 ticket。
     *
     * <p>返回非空表示调用方拿到 ticket 所有权；后续相同 ticket 应返回空，避免 read-then-write 重放窗口。</p>
     */
    WsTicketPrincipal consumeWsTicket(String ticket);

    /**
     * 查询设备当前撤销代际（不存在时返回 0）。
     */
    default long getDeviceGeneration(String userId, String deviceId) {
        return 0L;
    }

    /**
     * 在设备代际未推进（{@code currentGeneration <= expectedGeneration}）的前提下保存会话并登记到同设备会话集合。
     *
     * <p>若并发 {@link #advanceDeviceGeneration(String, String, long)} 已推进代际，返回 {@code false}，
     * 由调用方立即撤销本次登录签发的 refresh family 与会话记录。</p>
     */
    default boolean saveForDeviceGeneration(SessionPrincipal session, long expectedGeneration, long ttlMs) {
        save(session, ttlMs);
        return true;
    }

    /**
     * 原子推进设备撤销代际并返回当前已登记的同设备会话 ID 列表。
     */
    default DeviceRevocationSnapshot advanceDeviceGeneration(String userId, String deviceId, long generationTtlMs) {
        return new DeviceRevocationSnapshot(1L, List.of());
    }

    /**
     * 在单条同设备会话完成撤销后将其从设备会话集合中移除。
     */
    default void removeDeviceSessionIndex(String userId, String deviceId, String sessionId) {
    }

    /**
     * 原子推进同设备撤销代际的返回快照。
     */
    record DeviceRevocationSnapshot(long generation, List<String> sessionIds) {
        public DeviceRevocationSnapshot {
            sessionIds = sessionIds == null ? List.of() : List.copyOf(sessionIds);
        }
    }
}
