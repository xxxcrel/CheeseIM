package com.cheeseocean.im.common.core.objectstorage;

import com.cheeseocean.im.common.api.enums.IEnum;

import java.util.Arrays;

/**
 * 对象存储上传模式枚举，区分单次直传与分片上传。
 *
 * @author xxxcrel
 */
public enum UploadMode implements IEnum {
    /** 单次 HTTP PUT 直传，适用于头像、图片与中小文件。 */
    PUT(1, "单次直传"),
    /** S3 兼容分片上传，适用于大文件断点续传与并发上传。 */
    MULTIPART(2, "分片上传");

    private final int code;
    private final String desc;

    UploadMode(int code, String desc) {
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

    public static UploadMode fromCode(int code) {
        return Arrays.stream(values())
                .filter(value -> value.code == code)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown UploadMode code: " + code));
    }
}
