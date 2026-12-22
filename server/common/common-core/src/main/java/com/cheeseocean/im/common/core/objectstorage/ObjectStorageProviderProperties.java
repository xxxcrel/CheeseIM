package com.cheeseocean.im.common.core.objectstorage;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 单个逻辑存储 Profile 的通用配置模型，不绑定具体云厂商 SDK 类型。
 *
 * @author xxxcrel
 */
public class ObjectStorageProviderProperties {

    /** 实现类型标识（如 {@code s3}、{@code local}）。 */
    private String provider;
    /** 内网服务端访问端点（S3 兼容存储必填）。 */
    private String endpoint;
    /** 客户端直传/直下使用的公网端点（未配置时回退 {@link #endpoint}）。 */
    private String publicEndpoint;
    /** 对象存储区域。 */
    private String region;
    /** 默认 Bucket 名称。 */
    private String bucket;
    /** 是否强制使用 Path-Style 访问（Ceph RGW / MinIO 推荐开启）。 */
    private boolean pathStyleAccess = true;
    /** 本地开发 Provider 根目录（仅 {@code local} 使用）。 */
    private String rootPath;
    /** 本地开发流式传输基础路径（仅 {@code local} 使用）。 */
    private String transferBaseUrl = "/api/im/media/local-transfer";
    /** 本地开发传输令牌签名密钥（仅 {@code local} 使用，至少 32 字节）。 */
    private String transferTokenSecret;
    /** 认证凭据。 */
    private Credentials credentials = new Credentials();
    /** 供具体 Provider 扩展使用的键值参数。 */
    private Map<String, String> extra = new LinkedHashMap<>();

    public String getProvider() {
        return provider;
    }

    public void setProvider(String provider) {
        this.provider = provider;
    }

    public String getEndpoint() {
        return endpoint;
    }

    public void setEndpoint(String endpoint) {
        this.endpoint = endpoint;
    }

    public String getPublicEndpoint() {
        return publicEndpoint;
    }

    public void setPublicEndpoint(String publicEndpoint) {
        this.publicEndpoint = publicEndpoint;
    }

    public String getRegion() {
        return region;
    }

    public void setRegion(String region) {
        this.region = region;
    }

    public String getBucket() {
        return bucket;
    }

    public void setBucket(String bucket) {
        this.bucket = bucket;
    }

    public boolean isPathStyleAccess() {
        return pathStyleAccess;
    }

    public void setPathStyleAccess(boolean pathStyleAccess) {
        this.pathStyleAccess = pathStyleAccess;
    }

    public String getRootPath() {
        return rootPath;
    }

    public void setRootPath(String rootPath) {
        this.rootPath = rootPath;
    }

    public String getTransferBaseUrl() {
        return transferBaseUrl;
    }

    public void setTransferBaseUrl(String transferBaseUrl) {
        this.transferBaseUrl = transferBaseUrl;
    }

    public String getTransferTokenSecret() {
        return transferTokenSecret;
    }

    public void setTransferTokenSecret(String transferTokenSecret) {
        this.transferTokenSecret = transferTokenSecret;
    }

    public Credentials getCredentials() {
        return credentials;
    }

    public void setCredentials(Credentials credentials) {
        this.credentials = credentials == null ? new Credentials() : credentials;
    }

    public Map<String, String> getExtra() {
        return extra;
    }

    public void setExtra(Map<String, String> extra) {
        this.extra = extra == null ? new LinkedHashMap<>() : new LinkedHashMap<>(extra);
    }

    /**
     * 对象存储访问凭据配置；生产环境必须经环境变量或 Secret 注入，禁止硬编码。
     */
    public static class Credentials {
        /** 访问密钥 ID（Access Key）。 */
        private String accessKey;
        /** 访问密钥 Secret（Secret Key）。 */
        private String secretKey;

        public String getAccessKey() {
            return accessKey;
        }

        public void setAccessKey(String accessKey) {
            this.accessKey = accessKey;
        }

        public String getSecretKey() {
            return secretKey;
        }

        public void setSecretKey(String secretKey) {
            this.secretKey = secretKey;
        }
    }
}
