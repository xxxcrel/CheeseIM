package com.cheeseocean.im.common.api.enums;

/**
 * 会话列表消息预览类型枚举。
 *
 * <p>仅作为 HTTP 展示模型按枚举名称序列化，不是持久化或 wire code，禁止使用 ordinal。</p>
 *
 * @author xxxcrel
 */
public enum MessagePreviewType implements IEnum {
    /** 文本预览。 */
    TEXT("文本"),
    /** 图片预览。 */
    IMAGE("图片"),
    /** 语音预览。 */
    VOICE("语音"),
    /** 视频预览。 */
    VIDEO("视频"),
    /** 文件预览。 */
    FILE("文件"),
    /** 已读回执预览。 */
    READ_RECEIPT("已读回执"),
    /** 撤回消息预览。 */
    REVOKE("撤回"),
    /** 系统消息预览。 */
    SYSTEM("系统"),
    /** 安全类消息预览。 */
    SECURITY("安全"),
    /** 隐藏预览。 */
    HIDDEN("隐藏"),
    /** 通知类预览。 */
    NOTIFICATION("通知");

    private final String desc;

    MessagePreviewType(String desc) {
        this.desc = desc;
    }

    @Override
    public String getDesc() {
        return desc;
    }
}
