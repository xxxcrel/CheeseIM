package com.cheeseocean.im.postoffice.codec;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.api.protocol.ProtoEnvelopeMapper;
import com.cheeseocean.im.common.api.protocol.ServerEnvelope;
import com.cheeseocean.im.common.api.protocol.proto.ProtoErrorResponse;
import com.cheeseocean.im.common.api.protocol.proto.ProtoServerEnvelope;
import com.cheeseocean.im.common.core.util.ObjectMapperFactory;
import com.cheeseocean.im.postoffice.handler.GatewayErrorMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 校验并验证 {@code contracts/errors/fixtures} 下的 TCP/WS 跨语言二进制错误样本。
 *
 * @author xxxcrel
 */
class CrossLanguageWireErrorFixtureTest {

    private static final long FIXED_TIMESTAMP_MS = 1735000000000L;
    private static final Path FIXTURES_DIR = Path.of("../../../contracts/errors/fixtures")
            .toAbsolutePath().normalize();

    private record WireScenario(
            String name,
            ErrorCode errorCode,
            String requestId,
            String tcpFile,
            String wsFile
    ) {
    }

    private static final List<WireScenario> SCENARIOS = List.of(
            new WireScenario(
                    "revoke_window_expired",
                    ErrorCode.MESSAGE_REVOKE_WINDOW_EXPIRED,
                    "req-revoke-1501",
                    "tcp-error-90.bin",
                    "ws-error-envelope.bin"),
            new WireScenario(
                    "rate_limited",
                    ErrorCode.RATE_LIMITED,
                    "req-rate-1006",
                    "tcp-error-90-rate-1006.bin",
                    "ws-error-envelope-rate-1006.bin"),
            new WireScenario(
                    "node_draining",
                    ErrorCode.NODE_DRAINING,
                    "req-drain-1703",
                    "tcp-error-90-drain-1703.bin",
                    "ws-error-envelope-drain-1703.bin"),
            new WireScenario(
                    "connection_not_authenticated",
                    ErrorCode.CONNECTION_NOT_AUTHENTICATED,
                    "req-unauth-1701",
                    null,
                    null),
            new WireScenario(
                    "frame_too_large",
                    ErrorCode.FRAME_TOO_LARGE,
                    "req-large-1702",
                    null,
                    null),
            new WireScenario(
                    "decode_failure_without_request_id",
                    ErrorCode.INVALID_PARAM,
                    null,
                    null,
                    null)
    );

    @Test
    void generatedTcpAndWsErrorFixturesShouldMatchAndDecodeConsistently() throws Exception {
        boolean generate = "true".equalsIgnoreCase(System.getenv("CHEESEIM_GENERATE_FIXTURES"));
        if (generate) {
            Files.createDirectories(FIXTURES_DIR);
        }

        List<Map<String, Object>> manifest = new ArrayList<>();
        for (WireScenario scenario : SCENARIOS) {
            ServerEnvelope envelope = GatewayErrorMapper.toErrorEnvelope(scenario.requestId(), scenario.errorCode());
            byte[] tcpBytes = TcpEnvelopeCodecSupport.encode(envelope, FIXED_TIMESTAMP_MS);
            byte[] wsBytes = ProtoEnvelopeMapper.toProto(envelope).toByteArray();

            if (generate) {
                if (scenario.tcpFile() != null) {
                    Files.write(FIXTURES_DIR.resolve(scenario.tcpFile()), tcpBytes);
                }
                if (scenario.wsFile() != null) {
                    Files.write(FIXTURES_DIR.resolve(scenario.wsFile()), wsBytes);
                }
            } else {
                if (scenario.tcpFile() != null) {
                    byte[] expectedTcp = Files.readAllBytes(FIXTURES_DIR.resolve(scenario.tcpFile()));
                    assertArrayEquals(expectedTcp, tcpBytes, () -> "TCP fixture drift: " + scenario.tcpFile());
                }
                if (scenario.wsFile() != null) {
                    byte[] expectedWs = Files.readAllBytes(FIXTURES_DIR.resolve(scenario.wsFile()));
                    assertArrayEquals(expectedWs, wsBytes, () -> "WS fixture drift: " + scenario.wsFile());
                }
            }

            // 解码校验 TCP 命令 90 帧
            ByteBuffer buf = ByteBuffer.wrap(tcpBytes);
            assertEquals(TcpEnvelopeCodecSupport.MAGIC, buf.getShort());
            assertEquals(TcpEnvelopeCodecSupport.VERSION, buf.get());
            assertEquals(TcpEnvelopeCodecSupport.TCP_ERROR_RESP, buf.get());
            int payloadLen = buf.getInt();
            byte[] reqIdBytes = new byte[16];
            buf.get(reqIdBytes);
            String decodedTcpReqId = new String(reqIdBytes, StandardCharsets.UTF_8).replace("\0", "");
            assertEquals(scenario.requestId() == null ? "" : scenario.requestId(), decodedTcpReqId);
            assertEquals(FIXED_TIMESTAMP_MS, buf.getLong());
            byte[] errorPayload = new byte[payloadLen];
            buf.get(errorPayload);
            ProtoErrorResponse tcpError = ProtoErrorResponse.parseFrom(errorPayload);
            assertEquals(scenario.errorCode().getCode(), tcpError.getCode());
            assertTrue(!tcpError.getMessage().isBlank());

            // 解码校验 WS ProtoServerEnvelope
            ProtoServerEnvelope wsEnvelope = ProtoServerEnvelope.parseFrom(wsBytes);
            assertEquals(90, wsEnvelope.getCommand());
            assertEquals(scenario.requestId() == null ? "" : scenario.requestId(), wsEnvelope.getRequestId());
            assertEquals(scenario.errorCode().getCode(), wsEnvelope.getError().getCode());
            assertEquals(tcpError.getMessage(), wsEnvelope.getError().getMessage());

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", scenario.name());
            item.put("code", scenario.errorCode().getCode());
            item.put("errorName", scenario.errorCode().name());
            item.put("action", scenario.errorCode().getAction().name());
            item.put("requestId", scenario.requestId() == null ? "" : scenario.requestId());
            item.put("message", tcpError.getMessage());
            item.put("tcpFile", scenario.tcpFile());
            item.put("tcpBase64", Base64.getEncoder().encodeToString(tcpBytes));
            item.put("tcpHex", HexFormat.of().formatHex(tcpBytes));
            item.put("wsFile", scenario.wsFile());
            item.put("wsBase64", Base64.getEncoder().encodeToString(wsBytes));
            item.put("wsHex", HexFormat.of().formatHex(wsBytes));
            manifest.add(item);
        }

        ObjectMapper mapper = ObjectMapperFactory.createDefaultMapper()
                .copy()
                .enable(SerializationFeature.INDENT_OUTPUT);
        byte[] manifestBytes = (mapper.writeValueAsString(manifest) + "\n").getBytes(StandardCharsets.UTF_8);
        Path manifestPath = FIXTURES_DIR.resolve("wire-error-samples.json");
        if (generate) {
            Files.write(manifestPath, manifestBytes);
        } else {
            byte[] existingManifest = Files.readAllBytes(manifestPath);
            assertEquals(
                    mapper.readTree(existingManifest),
                    mapper.readTree(manifestBytes),
                    "wire-error-samples.json fixture drift");
        }
    }
}
