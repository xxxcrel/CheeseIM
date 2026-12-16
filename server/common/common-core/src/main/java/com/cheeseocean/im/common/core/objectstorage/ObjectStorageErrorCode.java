package com.cheeseocean.im.common.core.objectstorage;

import com.cheeseocean.im.common.api.enums.IEnum;

import java.util.Arrays;

/**
 * 对象存储 SPI 统一错误码，隔离底层存储产品专属异常类型。
 *
 * @author xxxcrel
 */
public enum ObjectStorageErrorCode implements IEnum {
    /** 参数非法或路径越界。 */
    INVALID_ARGUMENT(1, "非法参数"),
    /** 目标对象不存在。 */
    OBJECT_NOT_FOUND(2, "对象不存在"),
    /** 分片上传会话不存在或已终止。 */
    UPLOAD_SESSION_NOT_FOUND(3, "上传会话不存在"),
    /** 分片缺失、编号非法或 ETag 不匹配。 */
    PART_INVALID(4, "分片校验失败"),
    /** 未找到指定的逻辑存储 Profile 或 Provider。 */
    PROFILE_NOT_FOUND(5, "存储配置不存在"),
    /** 当前 Provider 不支持请求的能力。 */
    CAPABILITY_UNSUPPORTED(6, "存储能力不支持"),
    /** 底层存储读写或网络 IO 失败。 */
    IO_ERROR(7, "对象存储读写失败"),
    /** 校验和不匹配。 */
    CHECKSUM_MISMATCH(8, "对象校验和不匹配"),
    /** 本地传输令牌或附件令牌无效、过期。 */
    INVALID_TOKEN(9, "签名令牌无效");

    private final int code;
    private final String desc;

    ObjectStorageErrorCode(int code, String desc) {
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

    public static ObjectStorageErrorCode fromCode(int code) {
        return Arrays.stream(values())
                .filter(value -> value.code == code)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown ObjectStorageErrorCode code: " + code));
    }
}
