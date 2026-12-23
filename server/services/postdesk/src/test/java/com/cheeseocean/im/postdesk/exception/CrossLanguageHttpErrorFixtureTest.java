package com.cheeseocean.im.postdesk.exception;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.core.util.ObjectMapperFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 校验 {@code contracts/errors/fixtures/http-error-samples.json} 与 {@link HttpErrorMapper} 输出完全一致。
 *
 * @author xxxcrel
 */
class CrossLanguageHttpErrorFixtureTest {

    private static final Path FIXTURES_DIR = Path.of("../../../contracts/errors/fixtures")
            .toAbsolutePath().normalize();

    @Test
    void httpErrorSamplesShouldMatchMapperAndRoundTrip() throws Exception {
        boolean generate = "true".equalsIgnoreCase(System.getenv("CHEESEIM_GENERATE_FIXTURES"));
        if (generate) {
            Files.createDirectories(FIXTURES_DIR);
        }

        ObjectMapper compactMapper = ObjectMapperFactory.createDefaultMapper();
        ObjectMapper prettyMapper = compactMapper.copy().enable(SerializationFeature.INDENT_OUTPUT);

        List<Map<String, Object>> samples = new ArrayList<>();
        samples.add(buildSample(compactMapper, "revoke_window_expired", ErrorCode.MESSAGE_REVOKE_WINDOW_EXPIRED,
                "req-revoke-1501", Map.of(), null));
        samples.add(buildSample(compactMapper, "rate_limited", ErrorCode.RATE_LIMITED,
                "req-rate-1006", Map.of("Retry-After", "60"), null));
        samples.add(buildSample(compactMapper, "node_draining", ErrorCode.NODE_DRAINING,
                "req-drain-1703", Map.of(), null));
        samples.add(buildSample(compactMapper, "validation_invalid_param", ErrorCode.INVALID_PARAM,
                "r-42", Map.of(), List.of(new ApiErrorResponse.FieldError("groupId", "REQUIRED"))));
        samples.add(buildSample(compactMapper, "idempotency_already_submitted", ErrorCode.REQUEST_ALREADY_SUBMITTED,
                "req-idem-1013", Map.of(), null));
        samples.add(buildSample(compactMapper, "token_invalid", ErrorCode.TOKEN_INVALID,
                "req-auth-1003", Map.of(), null));
        samples.add(buildSample(compactMapper, "access_denied", ErrorCode.ACCESS_DENIED,
                "req-acl-1012", Map.of(), null));
        samples.add(buildSample(compactMapper, "internal_error", ErrorCode.INTERNAL_ERROR,
                "req-err-1005", Map.of(), null));

        byte[] content = (prettyMapper.writeValueAsString(samples) + "\n").getBytes(StandardCharsets.UTF_8);
        Path samplesPath = FIXTURES_DIR.resolve("http-error-samples.json");
        if (generate) {
            Files.write(samplesPath, content);
        } else {
            JsonNode expected = prettyMapper.readTree(Files.readAllBytes(samplesPath));
            JsonNode actual = prettyMapper.readTree(content);
            assertEquals(expected, actual, "http-error-samples.json fixture drift");
        }

        // 反序列化校验
        JsonNode root = prettyMapper.readTree(Files.readAllBytes(samplesPath));
        assertEquals(8, root.size());
        for (JsonNode item : root) {
            String bodyJson = item.get("bodyJson").asText();
            ApiErrorResponse decoded = compactMapper.readValue(bodyJson, ApiErrorResponse.class);
            assertEquals(item.get("body").get("code").asInt(), decoded.getCode());
            assertEquals(item.get("body").get("requestId").asText(), decoded.getRequestId());
            assertNotNull(decoded.getMessage());
        }
    }

    private static Map<String, Object> buildSample(
            ObjectMapper mapper,
            String name,
            ErrorCode errorCode,
            String requestId,
            Map<String, String> extraHeaders,
            List<ApiErrorResponse.FieldError> fieldErrors) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(HttpErrorMapper.REQUEST_ID_HEADER, requestId);

        ResponseEntity<ApiErrorResponse> responseEntity = fieldErrors == null
                ? HttpErrorMapper.toResponse(errorCode, request)
                : HttpErrorMapper.toValidationResponse(fieldErrors, request);

        ApiErrorResponse body = responseEntity.getBody();
        String bodyJson = mapper.writeValueAsString(body);

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(HttpErrorMapper.REQUEST_ID_HEADER, requestId);
        headers.putAll(extraHeaders);

        Map<String, Object> sample = new LinkedHashMap<>();
        sample.put("name", name);
        sample.put("httpStatus", responseEntity.getStatusCode().value());
        sample.put("headers", headers);
        sample.put("body", mapper.readTree(bodyJson));
        sample.put("bodyJson", bodyJson);
        sample.put("expectedCode", errorCode.getCode());
        sample.put("expectedName", errorCode.name());
        sample.put("expectedAction", errorCode.getAction().name());
        return sample;
    }
}
