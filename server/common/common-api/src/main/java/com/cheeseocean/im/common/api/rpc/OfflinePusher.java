package com.cheeseocean.im.common.api.rpc;

import com.cheeseocean.im.common.api.dto.push.OfflinePushReq;
import com.cheeseocean.im.common.api.dto.push.PushResult;

/**
 * 离线推送触发 RPC 契约。
 *
 * @author xxxcrel
 */
public interface OfflinePusher {

    PushResult pushOffline(OfflinePushReq req);

    void cancelPending(String serverMsgId, String userId);
}
