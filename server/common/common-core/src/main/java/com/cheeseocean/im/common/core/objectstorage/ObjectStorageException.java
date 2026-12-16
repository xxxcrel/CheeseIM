package com.cheeseocean.im.common.core.objectstorage;

import java.util.Objects;

/**
 * 对象存储 SPI 统一非受检异常，携带稳定 {@link ObjectStorageErrorCode} 便于上层映射业务错误与重试策略。
 *
 * @author xxxcrel
 */
public class ObjectStorageException extends RuntimeException {

    private final ObjectStorageErrorCode errorCode;

    public ObjectStorageException(ObjectStorageErrorCode errorCode, String message) {
        super(message);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode must not be null");
    }

    public ObjectStorageException(ObjectStorageErrorCode errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode must not be null");
    }

    public ObjectStorageErrorCode getErrorCode() {
        return errorCode;
    }
}
