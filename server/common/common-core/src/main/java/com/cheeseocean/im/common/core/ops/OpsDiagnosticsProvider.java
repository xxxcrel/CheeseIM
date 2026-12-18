package com.cheeseocean.im.common.core.ops;

import java.util.Collections;
import java.util.Map;

/**
 * 业务模块只读诊断 SPI（零消息正文泄漏）。
 *
 * <p>各模块按自身职责实现对应方法，仅返回连接元数据、水位、路由与状态标记，
 * 严禁返回聊天正文、Token 明文或个人隐私凭证。</p>
 *
 * @author xxxcrel
 */
public interface OpsDiagnosticsProvider {

    default Map<String, Object> diagnoseUser(String userId) {
        return Collections.emptyMap();
    }

    default Map<String, Object> diagnoseConversation(String conversationId) {
        return Collections.emptyMap();
    }

    default Map<String, Object> diagnoseMessage(String msgId) {
        return Collections.emptyMap();
    }
}
