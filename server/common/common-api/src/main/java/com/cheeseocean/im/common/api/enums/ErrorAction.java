package com.cheeseocean.im.common.api.enums;

import java.util.HashMap;
import java.util.Map;

/**
 * 公共错误码对应的默认恢复动作。
 *
 * <p>供服务端契约导出与客户端 SDK 恢复策略映射使用，禁止按 {@code ordinal} 序列化。</p>
 *
 * @author xxxcrel
 */
public enum ErrorAction implements IEnum {
    /** 已确认成功，无需错误恢复。 */
    NONE(0, "已确认成功"),
    /** 明确业务或校验拒绝，停止本次自动重试。 */
    REJECT(1, "结束本次自动重试，保留手动操作"),
    /** 暂时不可用或并发限流，在既有幂等身份与退避预算内重试。 */
    BACKOFF(2, "按既有退避与上限策略重试"),
    /** 当前持有的认证凭证失效，合并一次凭证恢复后重试或转登录。 */
    REAUTHENTICATE(3, "凭证失效，恢复凭证后重试或转登录"),
    /** 连接未认证或网关节点排空，按连接状态机重连。 */
    RECONNECT(4, "按连接状态机重连"),
    /** 同步游标失效，触发既有同步流程补齐状态。 */
    RESYNC(5, "游标失效，走既有同步入口恢复"),
    /** 未知码或无法安全判定结果，保留诊断信息由上层核对。 */
    UNKNOWN(6, "未知错误动作，保留诊断信息并提示核对结果");

    private static final Map<Integer, ErrorAction> CODE_MAP;

    static {
        Map<Integer, ErrorAction> map = new HashMap<>();
        for (ErrorAction value : values()) {
            ErrorAction previous = map.put(value.code, value);
            if (previous != null) {
                throw new IllegalStateException("Duplicate ErrorAction code: " + value.code);
            }
        }
        CODE_MAP = Map.copyOf(map);
    }

    private final int code;
    private final String desc;

    ErrorAction(int code, String desc) {
        this.code = code;
        this.desc = desc;
    }

    /**
     * 返回稳定动作编码。
     */
    public int getCode() {
        return code;
    }

    @Override
    public String getDesc() {
        return desc;
    }

    /**
     * 按数字编码严格反查错误动作，未知编码抛出异常。
     */
    public static ErrorAction fromCode(int code) {
        ErrorAction found = CODE_MAP.get(code);
        if (found == null) {
            throw new IllegalArgumentException("Unknown ErrorAction code: " + code);
        }
        return found;
    }

    /**
     * 按数字编码安全反查错误动作，未知编码回退为 {@link #UNKNOWN}。
     */
    public static ErrorAction fromCodeOrUnknown(int code) {
        return CODE_MAP.getOrDefault(code, UNKNOWN);
    }
}
