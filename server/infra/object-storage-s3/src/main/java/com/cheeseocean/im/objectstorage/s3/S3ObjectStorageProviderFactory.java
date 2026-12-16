package com.cheeseocean.im.objectstorage.s3;

import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProvider;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderFactory;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageProviderProperties;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.retry.RetryMode;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;
import java.time.Duration;
import java.util.Map;

/**
 * S3 兼容对象存储 Provider 工厂，对应 {@code provider=s3}。
 *
 * <p>强制校验必填端点与凭据，支持内网 {@code endpoint} 与客户端直连 {@code publicEndpoint} 分离配置。</p>
 *
 * @author xxxcrel
 */
public class S3ObjectStorageProviderFactory implements ObjectStorageProviderFactory {

    private static final long DEFAULT_CONNECT_TIMEOUT_MS = 5_000L;
    private static final long DEFAULT_SOCKET_TIMEOUT_MS = 15_000L;
    private static final long DEFAULT_API_CALL_TIMEOUT_MS = 30_000L;
    private static final String DEFAULT_REGION = "us-east-1";

    @Override
    public String providerId() {
        return S3ObjectStorageProvider.PROVIDER_ID;
    }

    @Override
    public ObjectStorageProvider create(String profile, ObjectStorageProviderProperties properties) {
        if (properties == null) {
            throw new IllegalStateException("S3 object storage config must not be null for profile: " + profile);
        }
        String endpoint = requireNonBlank(properties.getEndpoint(), "endpoint", profile);
        String publicEndpoint = (properties.getPublicEndpoint() == null || properties.getPublicEndpoint().isBlank())
                ? endpoint
                : properties.getPublicEndpoint().trim();
        ObjectStorageProviderProperties.Credentials credentials = properties.getCredentials();
        String accessKey = requireNonBlank(credentials == null ? null : credentials.getAccessKey(), "credentials.access-key", profile);
        String secretKey = requireNonBlank(credentials == null ? null : credentials.getSecretKey(), "credentials.secret-key", profile);
        String regionName = (properties.getRegion() == null || properties.getRegion().isBlank())
                ? DEFAULT_REGION
                : properties.getRegion().trim();

        URI internalUri = parseUri(endpoint, "endpoint", profile);
        URI publicUri = parseUri(publicEndpoint, "public-endpoint", profile);
        Region region = Region.of(regionName);
        StaticCredentialsProvider credentialsProvider = StaticCredentialsProvider.create(
                AwsBasicCredentials.create(accessKey, secretKey));
        S3Configuration s3Config = S3Configuration.builder()
                .pathStyleAccessEnabled(properties.isPathStyleAccess())
                .chunkedEncodingEnabled(false)
                .build();

        Map<String, String> extra = properties.getExtra();
        Duration connectTimeout = Duration.ofMillis(parsePositiveLong(extra, "connect-timeout-ms", DEFAULT_CONNECT_TIMEOUT_MS));
        Duration socketTimeout = Duration.ofMillis(parsePositiveLong(extra, "socket-timeout-ms", DEFAULT_SOCKET_TIMEOUT_MS));
        Duration apiCallTimeout = Duration.ofMillis(parsePositiveLong(extra, "api-call-timeout-ms", DEFAULT_API_CALL_TIMEOUT_MS));

        S3Client s3Client = S3Client.builder()
                .endpointOverride(internalUri)
                .region(region)
                .credentialsProvider(credentialsProvider)
                .serviceConfiguration(s3Config)
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .httpClientBuilder(UrlConnectionHttpClient.builder()
                        .connectionTimeout(connectTimeout)
                        .socketTimeout(socketTimeout))
                .overrideConfiguration(ClientOverrideConfiguration.builder()
                        .apiCallTimeout(apiCallTimeout)
                        .retryStrategy(RetryMode.STANDARD)
                        .build())
                .build();

        S3Presigner s3Presigner = S3Presigner.builder()
                .endpointOverride(publicUri)
                .region(region)
                .credentialsProvider(credentialsProvider)
                .serviceConfiguration(s3Config)
                .build();

        return new S3ObjectStorageProvider(profile, properties.getBucket(), s3Client, s3Presigner);
    }

    private static String requireNonBlank(String value, String field, String profile) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                    "cheeseim.object-storage.providers." + profile + "." + field + " must be configured for s3 provider");
        }
        return value.trim();
    }

    private static URI parseUri(String raw, String field, String profile) {
        URI uri;
        try {
            uri = URI.create(raw);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(
                    "Invalid URI for cheeseim.object-storage.providers." + profile + "." + field + ": " + raw, ex);
        }
        if (uri.getScheme() == null || uri.getHost() == null) {
            throw new IllegalStateException(
                    "URI must include scheme and host for cheeseim.object-storage.providers." + profile + "." + field + ": " + raw);
        }
        return uri;
    }

    private static long parsePositiveLong(Map<String, String> extra, String key, long defaultValue) {
        if (extra == null || !extra.containsKey(key)) {
            return defaultValue;
        }
        String raw = extra.get(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            long parsed = Long.parseLong(raw.trim());
            return parsed > 0L ? parsed : defaultValue;
        } catch (NumberFormatException ex) {
            return defaultValue;
        }
    }
}
