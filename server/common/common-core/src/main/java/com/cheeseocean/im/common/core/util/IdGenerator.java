package com.cheeseocean.im.common.core.util;

import java.security.SecureRandom;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 分布式唯一 ID 生成工具。
 *
 * <p>消息与操作 ID 嵌入进程启动期随机实例盐（36 位无符号 Base36），确保多副本同时启动、
 * 时钟回拨或容器重建时不会出现 {@code (timestamp, sequence)} 碰撞。</p>
 *
 * @author xxxcrel
 */
public final class IdGenerator {

    private static final AtomicLong SEQUENCE = new AtomicLong(0);
    private static final String INSTANCE_TAG = createInstanceTag();

    private IdGenerator() {
    }

    public static String generateUUID() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    public static String generateMsgId() {
        return "msg_" + System.currentTimeMillis() + "_" + INSTANCE_TAG + "_" + SEQUENCE.incrementAndGet();
    }

    public static String generateOperationId() {
        return "op_" + System.currentTimeMillis() + "_" + INSTANCE_TAG + "_" + SEQUENCE.incrementAndGet();
    }

    public static long generateSeq() {
        return SEQUENCE.incrementAndGet();
    }

    private static String createInstanceTag() {
        long bits = new SecureRandom().nextLong() & 0x0000_FFFF_FFFF_FFFFL;
        return Long.toUnsignedString(bits, 36);
    }
}
