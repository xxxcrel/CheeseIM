package com.cheeseocean.im.common.core.objectstorage;

import com.cheeseocean.im.common.core.objectstorage.model.AbortUploadRequest;
import com.cheeseocean.im.common.core.objectstorage.model.CompleteUploadRequest;
import com.cheeseocean.im.common.core.objectstorage.model.CopyObjectRequest;
import com.cheeseocean.im.common.core.objectstorage.model.DownloadGrant;
import com.cheeseocean.im.common.core.objectstorage.model.DownloadRequest;
import com.cheeseocean.im.common.core.objectstorage.model.ObjectKey;
import com.cheeseocean.im.common.core.objectstorage.model.ObjectStorageHealthStatus;
import com.cheeseocean.im.common.core.objectstorage.model.StorageObjectMetadata;
import com.cheeseocean.im.common.core.objectstorage.model.UploadPartPlan;
import com.cheeseocean.im.common.core.objectstorage.model.UploadPartRequest;
import com.cheeseocean.im.common.core.objectstorage.model.UploadPlan;
import com.cheeseocean.im.common.core.objectstorage.model.UploadRequest;

import java.util.Map;

/**
 * 对象存储统一 SPI。业务模块仅依赖本接口，严禁直接依赖具体云厂商或本地文件系统实现。
 *
 * @author xxxcrel
 */
public interface ObjectStorageProvider {

    /**
     * 返回具体实现类型标识（如 {@code s3}、{@code local}），与逻辑 {@code storageProfile} 严格区分。
     */
    String providerId();

    /**
     * 返回当前 Provider 支持的能力边界。
     */
    ObjectStorageCapabilities capabilities();

    /**
     * 创建单次 PUT 或 Multipart 上传计划。
     */
    UploadPlan createUploadPlan(UploadRequest request);

    /**
     * 为 Multipart 会话中的指定分片签发上传授权。
     */
    UploadPartPlan createUploadPartPlan(UploadPartRequest request);

    /**
     * 查询对象物理元数据；对象不存在时抛出 {@link ObjectStorageErrorCode#OBJECT_NOT_FOUND}。
     */
    StorageObjectMetadata headObject(ObjectKey key);

    /**
     * 读取对象指定字节区间，供服务端执行真实文件头（Magic Bytes）检测而无需拉取整文件。
     *
     * @param key    对象定位键
     * @param offset 起始字节偏移（必须大于等于 0）
     * @param length 最大读取字节数（必须大于 0）
     * @return 实际读取到的字节数组；当 {@code offset >= 对象长度} 时返回空数组
     */
    byte[] readRange(ObjectKey key, long offset, int length);

    /**
     * 有界读取完整对象字节（供异步媒体处理器生成缩略图/封面使用），对象超过 {@code maxBytes} 时拒绝加载以防 OOM。
     *
     * @param key      对象定位键
     * @param maxBytes 允许读取的最大字节数（必须大于 0）
     * @return 完整对象字节数组
     */
    default byte[] readBytes(ObjectKey key, int maxBytes) {
        if (key == null) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "key must not be null");
        }
        if (maxBytes <= 0) {
            throw new ObjectStorageException(ObjectStorageErrorCode.INVALID_ARGUMENT, "maxBytes must be positive");
        }
        StorageObjectMetadata metadata = headObject(key);
        if (metadata.contentLength() > maxBytes) {
            throw new ObjectStorageException(
                    ObjectStorageErrorCode.INVALID_ARGUMENT,
                    "Object size " + metadata.contentLength() + " exceeds maxBytes " + maxBytes);
        }
        if (metadata.contentLength() == 0L) {
            return new byte[0];
        }
        return readRange(key, 0L, (int) metadata.contentLength());
    }

    /**
     * 服务端直接写入对象（仅用于后台媒体处理写入缩略图、视频封面等衍生对象；客户端大文件上传必须走客户端直传）。
     */
    void putObject(ObjectKey key, byte[] content, String contentType, Map<String, String> metadata);

    /**
     * 完成 Multipart 分片合并并生成最终对象。
     */
    void completeMultipartUpload(CompleteUploadRequest request);

    /**
     * 终止 Multipart 上传会话并清理未合并分片（幂等）。
     */
    void abortMultipartUpload(AbortUploadRequest request);

    /**
     * 为已存在对象签发短期下载授权。
     */
    DownloadGrant createDownloadGrant(DownloadRequest request);

    /**
     * 删除对象（对象不存在时按幂等成功处理）。
     */
    void deleteObject(ObjectKey key);

    /**
     * 服务端复制对象至目标 Key。
     */
    void copyObject(CopyObjectRequest request);

    /**
     * 确保目标 Bucket 已存在；不存在时按存储实现语义幂等创建。
     *
     * <p>默认实现为空操作；需要显式初始化 Bucket 的存储实现应覆写此方法。</p>
     *
     * @param bucket 目标 Bucket 名称
     */
    default void ensureBucketExists(String bucket) {
    }

    /**
     * 执行对象存储健康探针检查，不抛未受检异常，将失败详情收敛于返回模型。
     */
    ObjectStorageHealthStatus healthCheck();
}
