package com.cheeseocean.im.infra.ops.netty;

import com.cheeseocean.im.common.core.logging.CommonLoggers;
import com.cheeseocean.im.common.core.logging.SafeLogSanitizer;
import com.cheeseocean.im.common.ops.OpsAgentHeaders;
import com.cheeseocean.im.common.ops.OpsEndpoints;
import com.cheeseocean.im.common.ops.dto.OpsFilterSnapshotDTO;
import com.cheeseocean.im.common.ops.dto.OpsLifecycleRequest;
import com.cheeseocean.im.common.ops.dto.OpsLogLevelRequest;
import com.cheeseocean.im.common.ops.dto.OpsQueueListenerStateRequest;
import com.cheeseocean.im.common.ops.dto.OpsRuntimeConfigUpdateRequest;
import com.cheeseocean.im.infra.ops.OpsAgentException;
import com.cheeseocean.im.infra.ops.OpsAgentService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.util.ReferenceCountUtil;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.info.InfoEndpoint;
import org.springframework.boot.health.actuate.endpoint.HealthDescriptor;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroup;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroups;
import org.springframework.boot.health.actuate.endpoint.HttpCodeStatusMapper;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;

/**
 * 基于 Netty 的轻量运维管理 HTTP 处理器，在无嵌入式 Servlet 容器的非 Web 服务进程中
 * 统一承载 {@code /ops/**} 与 {@code /actuator/{health,info,prometheus}} 端点。
 *
 * @author xxxcrel
 */
@ChannelHandler.Sharable
public class NettyOpsHttpHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

    private static final String JSON_CONTENT_TYPE = "application/json; charset=utf-8";
    private static final String ACTUATOR_JSON_CONTENT_TYPE = "application/vnd.spring-boot.actuator.v3+json; charset=utf-8";
    private static final String ACTUATOR_HEALTH = "/actuator/health";
    private static final String ACTUATOR_HEALTH_PREFIX = "/actuator/health/";
    private static final String ACTUATOR_INFO = "/actuator/info";
    private static final String ACTUATOR_PROMETHEUS = "/actuator/prometheus";
    private static final String QUEUE_LISTENERS_PREFIX = OpsEndpoints.QUEUE_LISTENERS + "/";
    private static final String QUEUE_LISTENERS_STATE_SUFFIX = "/state";
    private static final String DIAG_USER_PREFIX = OpsEndpoints.DIAGNOSTICS_PREFIX + "user/";
    private static final String DIAG_CONVERSATION_PREFIX = OpsEndpoints.DIAGNOSTICS_PREFIX + "conversation/";
    private static final String DIAG_MESSAGE_PREFIX = OpsEndpoints.DIAGNOSTICS_PREFIX + "message/";

    private final OpsAgentService opsAgentService;
    private final ObjectMapper objectMapper;
    private final ObjectProvider<HealthEndpoint> healthEndpointProvider;
    private final ObjectProvider<HealthEndpointGroups> healthGroupsProvider;
    private final ObjectProvider<InfoEndpoint> infoEndpointProvider;
    private final ObjectProvider<OpsPrometheusScraper> prometheusScraperProvider;
    private final ExecutorService dispatchExecutor;

    public NettyOpsHttpHandler(
            OpsAgentService opsAgentService,
            ObjectMapper objectMapper,
            ObjectProvider<HealthEndpoint> healthEndpointProvider,
            ObjectProvider<HealthEndpointGroups> healthGroupsProvider,
            ObjectProvider<InfoEndpoint> infoEndpointProvider,
            ObjectProvider<OpsPrometheusScraper> prometheusScraperProvider,
            ExecutorService dispatchExecutor) {
        this.opsAgentService = opsAgentService;
        this.objectMapper = objectMapper;
        this.healthEndpointProvider = healthEndpointProvider;
        this.healthGroupsProvider = healthGroupsProvider;
        this.infoEndpointProvider = infoEndpointProvider;
        this.prometheusScraperProvider = prometheusScraperProvider;
        this.dispatchExecutor = dispatchExecutor;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) {
        if (!request.decoderResult().isSuccess()) {
            writeResponse(ctx, HttpVersion.HTTP_1_1, false, HttpMethod.GET,
                    jsonError(HttpResponseStatus.BAD_REQUEST, "Invalid HTTP request"));
            return;
        }
        HttpVersion version = request.protocolVersion();
        boolean keepAlive = HttpUtil.isKeepAlive(request);
        HttpMethod method = request.method();
        FullHttpRequest retained = request.retainedDuplicate();
        dispatchExecutor.execute(() -> {
            try {
                ResponsePayload payload = handleRequest(retained);
                writeResponse(ctx, version, keepAlive, method, payload);
            } catch (OpsAgentException ex) {
                HttpResponseStatus status = HttpResponseStatus.valueOf(ex.getStatusCode());
                writeResponse(ctx, version, keepAlive, method, jsonError(status, ex.getMessage()));
            } catch (Exception ex) {
                CommonLoggers.OPS.warn("event=netty_ops_request_failed method={} uri={} exception={}",
                        method.name(), retained.uri(), SafeLogSanitizer.exceptionSummary(ex));
                writeResponse(ctx, version, keepAlive, method,
                        jsonError(HttpResponseStatus.INTERNAL_SERVER_ERROR, "Internal management error"));
            } finally {
                ReferenceCountUtil.release(retained);
            }
        });
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        CommonLoggers.OPS.warn("event=netty_ops_channel_error exception={}",
                SafeLogSanitizer.exceptionSummary(cause));
        ctx.close();
    }

    private ResponsePayload handleRequest(FullHttpRequest request) {
        HttpMethod method = request.method();
        QueryStringDecoder queryDecoder = new QueryStringDecoder(request.uri(), StandardCharsets.UTF_8);
        String rawPath = stripTrailingSlash(queryDecoder.rawPath());
        String decodedPath = stripTrailingSlash(queryDecoder.path());

        if (ACTUATOR_HEALTH.equals(decodedPath) || decodedPath.startsWith(ACTUATOR_HEALTH_PREFIX)) {
            requireMethod(method, HttpMethod.GET, HttpMethod.HEAD);
            return handleHealth(decodedPath);
        }
        if (ACTUATOR_INFO.equals(decodedPath)) {
            requireMethod(method, HttpMethod.GET, HttpMethod.HEAD);
            return handleInfo();
        }
        if (ACTUATOR_PROMETHEUS.equals(decodedPath)) {
            requireMethod(method, HttpMethod.GET, HttpMethod.HEAD);
            return handlePrometheus(request, queryDecoder);
        }

        if (OpsEndpoints.NODE.equals(decodedPath)) {
            requireMethod(method, HttpMethod.GET);
            return jsonOk(opsAgentService.getNodeInfo());
        }
        if (OpsEndpoints.LIFECYCLE.equals(decodedPath)) {
            requireMethod(method, HttpMethod.PUT);
            OpsLifecycleRequest body = readJson(request, OpsLifecycleRequest.class);
            String operator = headerOrDefault(request, OpsAgentHeaders.OPERATOR, "dev");
            return jsonOk(opsAgentService.updateLifecycle(body, operator));
        }
        if (OpsEndpoints.QUEUE_LISTENERS.equals(decodedPath)) {
            requireMethod(method, HttpMethod.GET);
            return jsonOk(opsAgentService.listQueueListeners());
        }
        if (rawPath.startsWith(QUEUE_LISTENERS_PREFIX) && rawPath.endsWith(QUEUE_LISTENERS_STATE_SUFFIX)) {
            requireMethod(method, HttpMethod.PUT);
            String encodedId = rawPath.substring(
                    QUEUE_LISTENERS_PREFIX.length(),
                    rawPath.length() - QUEUE_LISTENERS_STATE_SUFFIX.length());
            if (encodedId.isBlank() || encodedId.contains("/")) {
                throw new OpsAgentException(404, "Endpoint not found");
            }
            String listenerId = decodeSegment(encodedId);
            OpsQueueListenerStateRequest body = readJson(request, OpsQueueListenerStateRequest.class);
            return jsonOk(opsAgentService.updateQueueListenerState(listenerId, body));
        }
        if (OpsEndpoints.LOG_LEVEL.equals(decodedPath)) {
            requireMethod(method, HttpMethod.PUT);
            OpsLogLevelRequest body = readJson(request, OpsLogLevelRequest.class);
            String operator = headerOrDefault(request, OpsAgentHeaders.OPERATOR, "dev");
            return jsonOk(opsAgentService.updateLogLevel(body, operator));
        }
        if (OpsEndpoints.CONNECTIONS_SUMMARY.equals(decodedPath)) {
            requireMethod(method, HttpMethod.GET);
            return jsonOk(opsAgentService.getConnectionSummary());
        }
        if (OpsEndpoints.RUNTIME_CONFIG.equals(decodedPath)) {
            if (HttpMethod.GET.equals(method)) {
                return jsonOk(opsAgentService.getRuntimeConfig());
            }
            if (HttpMethod.PUT.equals(method)) {
                OpsRuntimeConfigUpdateRequest body = readJson(request, OpsRuntimeConfigUpdateRequest.class);
                return jsonOk(opsAgentService.applyRuntimeConfig(body));
            }
            throw new OpsAgentException(405, "Method not allowed");
        }
        if (OpsEndpoints.FILTER_STATUS.equals(decodedPath)) {
            requireMethod(method, HttpMethod.GET);
            return jsonOk(opsAgentService.getFilterStatus());
        }
        if (OpsEndpoints.FILTER_SNAPSHOT.equals(decodedPath)) {
            requireMethod(method, HttpMethod.PUT);
            OpsFilterSnapshotDTO body = readJson(request, OpsFilterSnapshotDTO.class);
            return jsonOk(opsAgentService.applyFilterSnapshot(body));
        }
        if (OpsEndpoints.FILTER_MARKED.equals(decodedPath)) {
            requireMethod(method, HttpMethod.GET);
            int limit = parseIntParam(queryDecoder, "limit", 50);
            return jsonOk(opsAgentService.listMarkedFilterHits(limit));
        }
        if (rawPath.startsWith(DIAG_USER_PREFIX)) {
            requireMethod(method, HttpMethod.GET);
            String userId = extractSingleSegment(rawPath, DIAG_USER_PREFIX);
            return jsonOk(opsAgentService.diagnoseUser(userId));
        }
        if (rawPath.startsWith(DIAG_CONVERSATION_PREFIX)) {
            requireMethod(method, HttpMethod.GET);
            String conversationId = extractSingleSegment(rawPath, DIAG_CONVERSATION_PREFIX);
            return jsonOk(opsAgentService.diagnoseConversation(conversationId));
        }
        if (rawPath.startsWith(DIAG_MESSAGE_PREFIX)) {
            requireMethod(method, HttpMethod.GET);
            String msgId = extractSingleSegment(rawPath, DIAG_MESSAGE_PREFIX);
            return jsonOk(opsAgentService.diagnoseMessage(msgId));
        }
        if (rawPath.startsWith(OpsEndpoints.REPAIR_SEQ_CACHE_PREFIX)) {
            requireMethod(method, HttpMethod.POST);
            String conversationId = extractSingleSegment(rawPath, OpsEndpoints.REPAIR_SEQ_CACHE_PREFIX);
            return jsonOk(opsAgentService.evictSeqCache(conversationId));
        }
        throw new OpsAgentException(404, "Endpoint not found");
    }

    private ResponsePayload handleHealth(String decodedPath) {
        HealthEndpoint healthEndpoint = getIfAvailable(healthEndpointProvider);
        if (healthEndpoint == null) {
            throw new OpsAgentException(404, "HealthEndpoint not available");
        }
        HealthDescriptor descriptor;
        String groupName = null;
        if (ACTUATOR_HEALTH.equals(decodedPath)) {
            descriptor = healthEndpoint.health();
        } else {
            String subPath = decodedPath.substring(ACTUATOR_HEALTH_PREFIX.length());
            String[] segments = subPath.split("/");
            groupName = segments.length > 0 ? segments[0] : null;
            descriptor = healthEndpoint.healthForPath(segments);
        }
        if (descriptor == null) {
            throw new OpsAgentException(404, "Health component not found");
        }
        HttpCodeStatusMapper mapper = resolveStatusMapper(groupName);
        int statusCode = mapper.getStatusCode(descriptor.getStatus());
        return jsonPayload(HttpResponseStatus.valueOf(statusCode), ACTUATOR_JSON_CONTENT_TYPE, descriptor);
    }

    private HttpCodeStatusMapper resolveStatusMapper(String groupName) {
        HealthEndpointGroups groups = getIfAvailable(healthGroupsProvider);
        if (groups == null) {
            return HttpCodeStatusMapper.getDefault();
        }
        HealthEndpointGroup group = groupName == null ? groups.getPrimary() : groups.get(groupName);
        if (group == null) {
            group = groups.getPrimary();
        }
        return group != null && group.getHttpCodeStatusMapper() != null
                ? group.getHttpCodeStatusMapper()
                : HttpCodeStatusMapper.getDefault();
    }

    private ResponsePayload handleInfo() {
        InfoEndpoint infoEndpoint = getIfAvailable(infoEndpointProvider);
        Map<String, Object> info = infoEndpoint == null ? Map.of() : infoEndpoint.info();
        return jsonPayload(HttpResponseStatus.OK, ACTUATOR_JSON_CONTENT_TYPE, info);
    }

    private ResponsePayload handlePrometheus(FullHttpRequest request, QueryStringDecoder queryDecoder) {
        OpsPrometheusScraper scraper = getIfAvailable(prometheusScraperProvider);
        if (scraper == null) {
            throw new OpsAgentException(404, "Prometheus endpoint not available");
        }
        String accept = request.headers().get(HttpHeaderNames.ACCEPT);
        Set<String> includedNames = parseIncludedNames(queryDecoder);
        OpsPrometheusScraper.ScrapeResult result = scraper.scrape(accept, includedNames);
        return new ResponsePayload(
                HttpResponseStatus.valueOf(result.statusCode()),
                result.contentType(),
                result.body());
    }

    private Set<String> parseIncludedNames(QueryStringDecoder queryDecoder) {
        List<String> rawValues = queryDecoder.parameters().get("includedNames");
        if (rawValues == null || rawValues.isEmpty()) {
            return null;
        }
        Set<String> names = new LinkedHashSet<>();
        for (String raw : rawValues) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            for (String part : raw.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    names.add(trimmed);
                }
            }
        }
        return names.isEmpty() ? null : names;
    }

    private <T> T readJson(FullHttpRequest request, Class<T> targetType) {
        ByteBuf content = request.content();
        if (content == null || !content.isReadable()) {
            throw new OpsAgentException(400, "Request body is empty");
        }
        byte[] bytes = new byte[content.readableBytes()];
        content.getBytes(content.readerIndex(), bytes);
        try {
            return objectMapper.readValue(bytes, targetType);
        } catch (IOException ex) {
            throw new OpsAgentException(400, "Invalid JSON request body", ex);
        }
    }

    private ResponsePayload jsonOk(Object body) {
        return jsonPayload(HttpResponseStatus.OK, JSON_CONTENT_TYPE, body);
    }

    private ResponsePayload jsonError(HttpResponseStatus status, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", status.code());
        body.put("error", status.reasonPhrase());
        if (message != null && !message.isBlank()) {
            body.put("message", message);
        }
        return jsonPayload(status, JSON_CONTENT_TYPE, body);
    }

    private ResponsePayload jsonPayload(HttpResponseStatus status, String contentType, Object body) {
        try {
            byte[] bytes = objectMapper.writeValueAsBytes(body);
            return new ResponsePayload(status, contentType, bytes);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize management response", ex);
        }
    }

    private void writeResponse(
            ChannelHandlerContext ctx,
            HttpVersion version,
            boolean keepAlive,
            HttpMethod requestMethod,
            ResponsePayload payload) {
        if (!ctx.channel().isActive()) {
            return;
        }
        byte[] bytes = payload.body() == null ? new byte[0] : payload.body();
        ByteBuf buffer = HttpMethod.HEAD.equals(requestMethod)
                ? Unpooled.EMPTY_BUFFER
                : Unpooled.wrappedBuffer(bytes);
        FullHttpResponse response = new DefaultFullHttpResponse(version, payload.status(), buffer);
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, payload.contentType());
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
        if (keepAlive) {
            response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
            ctx.writeAndFlush(response);
        } else {
            response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
            ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
        }
    }

    private static void requireMethod(HttpMethod actual, HttpMethod... allowed) {
        for (HttpMethod candidate : allowed) {
            if (candidate.equals(actual)) {
                return;
            }
        }
        throw new OpsAgentException(405, "Method not allowed");
    }

    private static String extractSingleSegment(String rawPath, String prefix) {
        String tail = rawPath.substring(prefix.length());
        if (tail.isBlank() || tail.contains("/")) {
            throw new OpsAgentException(404, "Endpoint not found");
        }
        return decodeSegment(tail);
    }

    private static String decodeSegment(String encoded) {
        try {
            return URLDecoder.decode(encoded, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            throw new OpsAgentException(400, "Invalid URL encoding", ex);
        }
    }

    private static String headerOrDefault(FullHttpRequest request, String name, String fallback) {
        String value = request.headers().get(name);
        return (value == null || value.isBlank()) ? fallback : value;
    }

    private static int parseIntParam(QueryStringDecoder decoder, String name, int fallback) {
        List<String> values = decoder.parameters().get(name);
        if (values == null || values.isEmpty()) {
            return fallback;
        }
        String raw = values.getFirst();
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            throw new OpsAgentException(400, "Invalid integer query parameter: " + name, ex);
        }
    }

    private static String stripTrailingSlash(String path) {
        if (path == null || path.isEmpty()) {
            return "/";
        }
        if (path.length() > 1 && path.endsWith("/")) {
            return path.substring(0, path.length() - 1);
        }
        return path;
    }

    private static <T> T getIfAvailable(ObjectProvider<T> provider) {
        return provider == null ? null : provider.getIfAvailable();
    }

    private record ResponsePayload(
            HttpResponseStatus status,
            String contentType,
            byte[] body) {
    }
}
