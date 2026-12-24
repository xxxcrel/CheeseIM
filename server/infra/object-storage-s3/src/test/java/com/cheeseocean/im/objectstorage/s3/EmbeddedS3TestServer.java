package com.cheeseocean.im.objectstorage.s3;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 内存嵌入式 S3 兼容 HTTP 测试服务，用于在无外部 MinIO/Ceph 依赖的 CI 环境下
 * 端到端验证真实 AWS SDK v2 {@code S3Client}、{@code S3Presigner} 与 HTTP 直传/直下链路。
 *
 * @author xxxcrel
 */
final class EmbeddedS3TestServer implements AutoCloseable {

    private static final Pattern PART_BLOCK_PATTERN = Pattern.compile("<Part>(.*?)</Part>", Pattern.DOTALL);
    private static final Pattern PART_NUMBER_PATTERN = Pattern.compile("<PartNumber>(\\d+)</PartNumber>");
    private static final Pattern PART_ETAG_PATTERN = Pattern.compile("<ETag>([^<]+)</ETag>");
    private static final Pattern RANGE_PATTERN = Pattern.compile("bytes=(\\d+)-(\\d*)");

    private final HttpServer server;
    private final Map<String, StoredObject> objects = new ConcurrentHashMap<>();
    private final Map<String, MultipartSession> multiparts = new ConcurrentHashMap<>();
    private final AtomicBoolean bucketAvailable = new AtomicBoolean(true);
    private final Set<String> missingBuckets = ConcurrentHashMap.newKeySet();
    private final AtomicInteger createBucketCount = new AtomicInteger();

    EmbeddedS3TestServer() throws IOException {
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.createContext("/", this::handle);
        this.server.start();
    }

    String endpointUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    void setBucketAvailable(boolean available) {
        bucketAvailable.set(available);
    }

    void markBucketMissing(String bucket) {
        missingBuckets.add(bucket);
    }

    boolean isBucketMissing(String bucket) {
        return missingBuckets.contains(bucket);
    }

    int getCreateBucketCount() {
        return createBucketCount.get();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
            String rawPath = exchange.getRequestURI().getRawPath();
            String path = rawPath.startsWith("/") ? rawPath.substring(1) : rawPath;
            Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());

            int slash = path.indexOf('/');
            if (slash < 0 || slash == path.length() - 1) {
                String bucketName = slash < 0 ? decode(path) : decode(path.substring(0, slash));
                if ("HEAD".equals(method)) {
                    if (bucketAvailable.get() && !missingBuckets.contains(bucketName)) {
                        sendEmpty(exchange, 200);
                    } else {
                        sendEmpty(exchange, 404);
                    }
                    return;
                }
                if ("PUT".equals(method) && !bucketName.isEmpty()) {
                    createBucketCount.incrementAndGet();
                    missingBuckets.remove(bucketName);
                    sendEmpty(exchange, 200);
                    return;
                }
                sendXml(exchange, 200, "<ListAllMyBucketsResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><Buckets/></ListAllMyBucketsResult>");
                return;
            }

            String bucket = decode(path.substring(0, slash));
            String key = decode(path.substring(slash + 1));
            String fullKey = bucket + "/" + key;

            if ("POST".equals(method) && query.containsKey("uploads")) {
                handleCreateMultipart(exchange, bucket, key);
                return;
            }
            if ("POST".equals(method) && query.containsKey("uploadId")) {
                handleCompleteMultipart(exchange, bucket, key, query.get("uploadId"));
                return;
            }
            if ("DELETE".equals(method) && query.containsKey("uploadId")) {
                handleAbortMultipart(exchange, query.get("uploadId"));
                return;
            }
            if ("PUT".equals(method) && query.containsKey("uploadId") && query.containsKey("partNumber")) {
                handleUploadPart(exchange, query.get("uploadId"), Integer.parseInt(query.get("partNumber")));
                return;
            }
            if ("PUT".equals(method) && exchange.getRequestHeaders().containsKey("x-amz-copy-source")) {
                handleCopyObject(exchange, fullKey);
                return;
            }
            if ("PUT".equals(method)) {
                handlePutObject(exchange, fullKey);
                return;
            }
            if ("HEAD".equals(method)) {
                handleHeadObject(exchange, fullKey);
                return;
            }
            if ("GET".equals(method)) {
                handleGetObject(exchange, fullKey, query);
                return;
            }
            if ("DELETE".equals(method)) {
                objects.remove(fullKey);
                sendEmpty(exchange, 204);
                return;
            }
            sendXml(exchange, 405, errorXml("MethodNotAllowed", "Unsupported method: " + method));
        } catch (Exception ex) {
            sendXml(exchange, 500, errorXml("InternalError", ex.getMessage() == null ? ex.toString() : ex.getMessage()));
        }
    }

    private void handlePutObject(HttpExchange exchange, String fullKey) throws IOException {
        byte[] body = readBody(exchange.getRequestBody());
        String contentType = firstHeader(exchange.getRequestHeaders(), "Content-Type", "application/octet-stream");
        Map<String, String> userMeta = extractUserMetadata(exchange.getRequestHeaders());
        String etag = md5Hex(body);
        objects.put(fullKey, new StoredObject(body, contentType, etag, Instant.now(), userMeta));
        exchange.getResponseHeaders().set("ETag", "\"" + etag + "\"");
        sendEmpty(exchange, 200);
    }

    private void handleCopyObject(HttpExchange exchange, String targetFullKey) throws IOException {
        String rawSource = firstHeader(exchange.getRequestHeaders(), "x-amz-copy-source", "");
        String cleanedSource = decode(rawSource.startsWith("/") ? rawSource.substring(1) : rawSource);
        StoredObject source = objects.get(cleanedSource);
        if (source == null) {
            sendXml(exchange, 404, errorXml("NoSuchKey", "Source object not found"));
            return;
        }
        String directive = firstHeader(exchange.getRequestHeaders(), "x-amz-metadata-directive", "COPY");
        String contentType = "REPLACE".equalsIgnoreCase(directive)
                ? firstHeader(exchange.getRequestHeaders(), "Content-Type", source.contentType())
                : source.contentType();
        Map<String, String> userMeta = "REPLACE".equalsIgnoreCase(directive)
                ? extractUserMetadata(exchange.getRequestHeaders())
                : source.userMetadata();
        Instant now = Instant.now();
        objects.put(targetFullKey, new StoredObject(source.bytes().clone(), contentType, source.etag(), now, userMeta));
        String xml = "<CopyObjectResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">"
                + "<LastModified>" + DateTimeFormatter.ISO_INSTANT.format(now) + "</LastModified>"
                + "<ETag>\"" + source.etag() + "\"</ETag>"
                + "</CopyObjectResult>";
        sendXml(exchange, 200, xml);
    }

    private void handleHeadObject(HttpExchange exchange, String fullKey) throws IOException {
        StoredObject obj = objects.get(fullKey);
        if (obj == null) {
            sendEmpty(exchange, 404);
            return;
        }
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", obj.contentType());
        headers.set("Content-Length", String.valueOf(obj.bytes().length));
        headers.set("ETag", "\"" + obj.etag() + "\"");
        headers.set("Last-Modified", DateTimeFormatter.RFC_1123_DATE_TIME.format(obj.lastModified().atOffset(ZoneOffset.UTC)));
        for (Map.Entry<String, String> entry : obj.userMetadata().entrySet()) {
            headers.set("x-amz-meta-" + entry.getKey(), entry.getValue());
        }
        exchange.sendResponseHeaders(200, -1);
        exchange.close();
    }

    private void handleGetObject(HttpExchange exchange, String fullKey, Map<String, String> query) throws IOException {
        StoredObject obj = objects.get(fullKey);
        if (obj == null) {
            sendXml(exchange, 404, errorXml("NoSuchKey", "The specified key does not exist."));
            return;
        }
        Headers respHeaders = exchange.getResponseHeaders();
        String responseContentType = query.getOrDefault("response-content-type", obj.contentType());
        respHeaders.set("Content-Type", responseContentType);
        if (query.containsKey("response-content-disposition")) {
            respHeaders.set("Content-Disposition", query.get("response-content-disposition"));
        }
        respHeaders.set("ETag", "\"" + obj.etag() + "\"");

        String rangeHeader = firstHeader(exchange.getRequestHeaders(), "Range", null);
        if (rangeHeader != null) {
            Matcher m = RANGE_PATTERN.matcher(rangeHeader.trim());
            if (m.matches()) {
                int start = Integer.parseInt(m.group(1));
                int len = obj.bytes().length;
                if (start >= len) {
                    sendXml(exchange, 416, errorXml("InvalidRange", "The requested range is not satisfiable"));
                    return;
                }
                int requestedEnd = m.group(2).isEmpty() ? len - 1 : Integer.parseInt(m.group(2));
                int actualEnd = Math.min(requestedEnd, len - 1);
                int sliceLen = actualEnd - start + 1;
                byte[] slice = new byte[sliceLen];
                System.arraycopy(obj.bytes(), start, slice, 0, sliceLen);
                respHeaders.set("Content-Range", "bytes " + start + "-" + actualEnd + "/" + len);
                exchange.sendResponseHeaders(206, slice.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(slice);
                }
                return;
            }
        }

        exchange.sendResponseHeaders(200, obj.bytes().length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(obj.bytes());
        }
    }

    private void handleCreateMultipart(HttpExchange exchange, String bucket, String key) throws IOException {
        String uploadId = "s3u-" + UUID.randomUUID().toString().replace("-", "");
        String contentType = firstHeader(exchange.getRequestHeaders(), "Content-Type", "application/octet-stream");
        Map<String, String> userMeta = extractUserMetadata(exchange.getRequestHeaders());
        multiparts.put(uploadId, new MultipartSession(bucket, key, contentType, userMeta));
        String xml = "<InitiateMultipartUploadResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">"
                + "<Bucket>" + bucket + "</Bucket>"
                + "<Key>" + key + "</Key>"
                + "<UploadId>" + uploadId + "</UploadId>"
                + "</InitiateMultipartUploadResult>";
        sendXml(exchange, 200, xml);
    }

    private void handleUploadPart(HttpExchange exchange, String uploadId, int partNumber) throws IOException {
        MultipartSession session = multiparts.get(uploadId);
        if (session == null) {
            sendXml(exchange, 404, errorXml("NoSuchUpload", "The specified upload does not exist."));
            return;
        }
        byte[] body = readBody(exchange.getRequestBody());
        String etag = md5Hex(body);
        session.parts().put(partNumber, new UploadedPart(body, etag));
        exchange.getResponseHeaders().set("ETag", "\"" + etag + "\"");
        sendEmpty(exchange, 200);
    }

    private void handleCompleteMultipart(HttpExchange exchange, String bucket, String key, String uploadId) throws IOException {
        MultipartSession session = multiparts.get(uploadId);
        if (session == null) {
            sendXml(exchange, 404, errorXml("NoSuchUpload", "The specified upload does not exist."));
            return;
        }
        String xmlBody = new String(readBody(exchange.getRequestBody()), StandardCharsets.UTF_8);
        Matcher matcher = PART_BLOCK_PATTERN.matcher(xmlBody);
        List<Integer> requestedPartNumbers = new ArrayList<>();
        ByteArrayOutputStream assembled = new ByteArrayOutputStream();
        while (matcher.find()) {
            String block = matcher.group(1);
            Matcher partNumMatcher = PART_NUMBER_PATTERN.matcher(block);
            Matcher etagMatcher = PART_ETAG_PATTERN.matcher(block);
            if (!partNumMatcher.find() || !etagMatcher.find()) {
                sendXml(exchange, 400, errorXml("InvalidPart", "Malformed Part element"));
                return;
            }
            int partNumber = Integer.parseInt(partNumMatcher.group(1));
            String expectedEtag = stripQuotes(etagMatcher.group(1).replace("&quot;", "\""));
            UploadedPart part = session.parts().get(partNumber);
            if (part == null || !part.etag().equalsIgnoreCase(expectedEtag)) {
                sendXml(exchange, 400, errorXml("InvalidPart", "Part " + partNumber + " missing or ETag mismatch"));
                return;
            }
            requestedPartNumbers.add(partNumber);
            assembled.write(part.bytes());
        }
        if (requestedPartNumbers.isEmpty()) {
            sendXml(exchange, 400, errorXml("InvalidPart", "No parts provided"));
            return;
        }
        byte[] fullBytes = assembled.toByteArray();
        String etag = md5Hex(fullBytes) + "-" + requestedPartNumbers.size();
        objects.put(bucket + "/" + key, new StoredObject(
                fullBytes, session.contentType(), etag, Instant.now(), session.userMetadata()));
        multiparts.remove(uploadId);

        String responseXml = "<CompleteMultipartUploadResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">"
                + "<Location>" + endpointUrl() + "/" + bucket + "/" + key + "</Location>"
                + "<Bucket>" + bucket + "</Bucket>"
                + "<Key>" + key + "</Key>"
                + "<ETag>\"" + etag + "\"</ETag>"
                + "</CompleteMultipartUploadResult>";
        sendXml(exchange, 200, responseXml);
    }

    private void handleAbortMultipart(HttpExchange exchange, String uploadId) throws IOException {
        MultipartSession removed = multiparts.remove(uploadId);
        if (removed == null) {
            sendXml(exchange, 404, errorXml("NoSuchUpload", "The specified upload does not exist."));
            return;
        }
        sendEmpty(exchange, 204);
    }

    private static Map<String, String> extractUserMetadata(Headers headers) {
        Map<String, String> meta = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            String name = entry.getKey();
            if (name != null && name.toLowerCase(Locale.ROOT).startsWith("x-amz-meta-")) {
                String metaKey = name.substring("x-amz-meta-".length()).toLowerCase(Locale.ROOT);
                if (entry.getValue() != null && !entry.getValue().isEmpty()) {
                    meta.put(metaKey, entry.getValue().get(0));
                }
            }
        }
        return Collections.unmodifiableMap(meta);
    }

    private static String firstHeader(Headers headers, String name, String defaultValue) {
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)
                    && entry.getValue() != null && !entry.getValue().isEmpty()) {
                return entry.getValue().get(0);
            }
        }
        return defaultValue;
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> result = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return result;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) {
                result.put(decode(pair), "");
            } else {
                result.put(decode(pair.substring(0, eq)), decode(pair.substring(eq + 1)));
            }
        }
        return result;
    }

    private static String decode(String raw) {
        return URLDecoder.decode(raw, StandardCharsets.UTF_8);
    }

    private static byte[] readBody(InputStream in) throws IOException {
        try (InputStream stream = in) {
            return stream.readAllBytes();
        }
    }

    private static void sendEmpty(HttpExchange exchange, int status) throws IOException {
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
    }

    private static void sendXml(HttpExchange exchange, int status, String xml) throws IOException {
        byte[] bytes = xml.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/xml");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String errorXml(String code, String message) {
        return "<Error><Code>" + code + "</Code><Message>" + message + "</Message></Error>";
    }

    private static String stripQuotes(String value) {
        String trimmed = value.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String md5Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(data));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("MD5 unavailable", ex);
        }
    }

    private record StoredObject(
            byte[] bytes,
            String contentType,
            String etag,
            Instant lastModified,
            Map<String, String> userMetadata
    ) {
    }

    private record UploadedPart(byte[] bytes, String etag) {
    }

    private static final class MultipartSession {
        private final String bucket;
        private final String key;
        private final String contentType;
        private final Map<String, String> userMetadata;
        private final Map<Integer, UploadedPart> parts = new ConcurrentHashMap<>();

        private MultipartSession(String bucket, String key, String contentType, Map<String, String> userMetadata) {
            this.bucket = bucket;
            this.key = key;
            this.contentType = contentType;
            this.userMetadata = userMetadata;
        }

        private String contentType() {
            return contentType;
        }

        private Map<String, String> userMetadata() {
            return userMetadata;
        }

        private Map<Integer, UploadedPart> parts() {
            return parts;
        }
    }
}
