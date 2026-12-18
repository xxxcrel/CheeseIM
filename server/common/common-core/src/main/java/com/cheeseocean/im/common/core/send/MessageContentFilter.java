package com.cheeseocean.im.common.core.send;

import com.cheeseocean.im.common.api.dto.message.Message;
import com.cheeseocean.im.common.api.enums.FilterActionEnum;

/**
 * 消息发送管线内容过滤端口。
 *
 * <p>在 {@link MessageSendPipeline} 幂等占位成功之后、权限检查之前执行，严禁阻塞 Netty I/O 线程。</p>
 *
 * @author xxxcrel
 */
public interface MessageContentFilter {

    /**
     * 对即将发送的消息执行内容过滤。
     *
     * @param message        待发送消息（已分配 serverMsgId）
     * @param conversationId 所属会话 ID
     * @return 过滤结果；{@code action == BLOCK} 时阻断发送
     */
    FilterDecision evaluate(Message message, String conversationId);

    /**
     * 内容过滤判定结果。
     */
    record FilterDecision(FilterActionEnum action, Long matchedRuleId) {

        private static final FilterDecision ALLOW = new FilterDecision(null, null);

        public static FilterDecision allow() {
            return ALLOW;
        }

        public static FilterDecision block(Long ruleId) {
            return new FilterDecision(FilterActionEnum.BLOCK, ruleId);
        }

        public static FilterDecision mark(Long ruleId) {
            return new FilterDecision(FilterActionEnum.MARK, ruleId);
        }

        public boolean isBlocked() {
            return action == FilterActionEnum.BLOCK;
        }
    }
}
