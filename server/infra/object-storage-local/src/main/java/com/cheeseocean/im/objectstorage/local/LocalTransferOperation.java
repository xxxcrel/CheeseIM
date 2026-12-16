package com.cheeseocean.im.objectstorage.local;

import com.cheeseocean.im.common.api.enums.IEnum;

import java.util.Arrays;

/**
 * 本地开发对象存储流式传输令牌操作类型枚举。
 *
 * @author xxxcrel
 */
public enum LocalTransferOperation implements IEnum {
    /** 单次上传对象。 */
    PUT(1, "单次上传"),
    /** 上传分片。 */
    PUT_PART(2, "分片上传"),
    /** 下载对象。 */
    GET(3, "下载");

    private final int code;
    private final String desc;

    LocalTransferOperation(int code, String desc) {
        this.code = code;
        this.desc = desc;
    }

    public int getCode() {
        return code;
    }

    @Override
    public String getDesc() {
        return desc;
    }

    public static LocalTransferOperation fromCode(int code) {
        return Arrays.stream(values())
                .filter(value -> value.code == code)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown LocalTransferOperation code: " + code));
    }
}
