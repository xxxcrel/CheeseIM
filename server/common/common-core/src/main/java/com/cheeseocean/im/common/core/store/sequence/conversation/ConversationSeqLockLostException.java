package com.cheeseocean.im.common.core.store.sequence.conversation;

/**
 * 扩段回写缓存时发现分布式扩段锁已丢失（被其他节点接管或因过期失效）抛出的可重试冲突异常。
 *
 * <p>调用方捕获后应重新走号段分配循环，放弃当前可能与新缓存重叠的号段（产生可接受空洞，禁止重复发号）。</p>
 *
 * @author xxxcrel
 */
public class ConversationSeqLockLostException extends IllegalStateException {

    public ConversationSeqLockLostException(String conversationId) {
        super("Conversation seq expansion lock lost before install: " + conversationId);
    }
}
