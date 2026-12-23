package com.cheeseocean.im.opscenter.web;

import com.cheeseocean.im.common.api.enums.ErrorCode;
import com.cheeseocean.im.common.ops.OpsAgentHeaders;
import com.cheeseocean.im.common.ops.dto.OpsFilterRuleDTO;
import com.cheeseocean.im.common.ops.dto.OpsNodeViewDTO;
import com.cheeseocean.im.opscenter.OpsCenterProperties;
import com.cheeseocean.im.opscenter.audit.OpsAuditRepository;
import com.cheeseocean.im.opscenter.config.RuntimeConfigPublisherService;
import com.cheeseocean.im.opscenter.filter.FilterRuleService;
import com.cheeseocean.im.opscenter.filter.OpsFilterRuleRepository;
import com.cheeseocean.im.opscenter.node.NodeDiscoveryService;
import com.cheeseocean.im.opscenter.node.OpsAgentClient;
import com.cheeseocean.im.opscenter.queue.KafkaQueueLagService;
import com.cheeseocean.im.opscenter.security.OpsCapabilityAuthorizer;
import com.cheeseocean.im.opscenter.security.OpsCapabilityInterceptor;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 验证 {@code ops-center} 轻量 HTTP 错误适配器、部分成功降级与安全审计失败摘要。
 *
 * @author xxxcrel
 */
class OpsCenterExceptionHandlerTest {

    @Test
    @SuppressWarnings("unchecked")
    void shouldMapCapabilityDenialNotImplementedAndClearRawMessagesAndAuditSecret() throws Exception {
        NodeDiscoveryService discoveryService = mock(NodeDiscoveryService.class);
        OpsAgentClient agentClient = mock(OpsAgentClient.class);
        OpsAuditRepository auditRepository = new OpsAuditRepository(mock(ObjectProvider.class));
        RuntimeConfigPublisherService configService = mock(RuntimeConfigPublisherService.class);
        FilterRuleService filterRuleService = new FilterRuleService(
                mock(OpsFilterRuleRepository.class),
                auditRepository,
                discoveryService,
                agentClient,
                new ObjectMapper());
        KafkaQueueLagService lagService = mock(KafkaQueueLagService.class);
        ObjectProvider dltProvider = mock(ObjectProvider.class);
        when(dltProvider.getIfAvailable()).thenReturn(null);

        NodeDiscoveryService.DiscoveredNode badNode = new NodeDiscoveryService.DiscoveredNode(
                "gw-1", "postoffice", "127.0.0.1", 19080, "static");
        when(discoveryService.findByNodeId("gw-1")).thenReturn(badNode);
        when(agentClient.updateLogLevel(any(), any(), anyString(), anyString()))
                .thenThrow(new RuntimeException("jdbc:postgresql://secret-host:5432/im password=secret"));

        OpsCenterController controller = new OpsCenterController(
                new OpsCenterProperties(),
                discoveryService,
                agentClient,
                auditRepository,
                configService,
                filterRuleService,
                lagService,
                dltProvider,
                new ObjectMapper());

        OpsCapabilityAuthorizer authorizer = mock(OpsCapabilityAuthorizer.class);
        doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "INTERNAL_ACL_DETAIL"))
                .when(authorizer).checkAllowed("bob", "runtime.log");

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new OpsCenterExceptionHandler())
                .addInterceptors(new OpsCapabilityInterceptor(authorizer))
                .build();

        // 1. 权限拒绝保留 403 并归入 1012，不泄露内部原因
        mockMvc.perform(put("/ops-api/v1/nodes/gw-1/log-level")
                        .header(OpsAgentHeaders.OPERATOR, "bob")
                        .header("X-Request-Id", "ops-req-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loggerName\":\"root\",\"level\":\"DEBUG\",\"reason\":\"test\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.ACCESS_DENIED.getCode()))
                .andExpect(jsonPath("$.message").value("Access denied."))
                .andExpect(jsonPath("$.requestId").value("ops-req-1"))
                .andExpect(content().string(not(containsString("INTERNAL_ACL_DETAIL"))));

        // 2. 下游 agent 异常保留 502 状态码、清除异常原文，并写入脱敏审计摘要
        mockMvc.perform(put("/ops-api/v1/nodes/gw-1/log-level")
                        .header(OpsAgentHeaders.OPERATOR, "alice")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loggerName\":\"root\",\"level\":\"DEBUG\",\"reason\":\"test\"}"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value(ErrorCode.SERVICE_UNAVAILABLE.getCode()))
                .andExpect(jsonPath("$.requestId").isNotEmpty())
                .andExpect(content().string(not(containsString("secret-host"))));

        var logs = auditRepository.listRecent(10);
        assertEquals(1, logs.size());
        assertFalse(logs.get(0).getErrorMessage().contains("secret-host"));
        assertTrue(logs.get(0).getErrorMessage().contains("SERVICE_UNAVAILABLE"));

        // 3. Chronicle 模式 DLT 保留 501 状态码与安全英文提示
        mockMvc.perform(get("/ops-api/v1/dlt/ingress/partitions/0"))
                .andExpect(status().isNotImplemented())
                .andExpect(jsonPath("$.code").value(ErrorCode.SERVICE_UNAVAILABLE.getCode()));

        // 4. FilterRuleService 校验错误保留 400 与 1001
        OpsFilterRuleDTO invalidRule = new OpsFilterRuleDTO();
        invalidRule.setPattern(" ");
        mockMvc.perform(post("/ops-api/v1/filter/rules")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(new ObjectMapper().writeValueAsBytes(invalidRule)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.INVALID_PARAM.getCode()));
    }

    @Test
    @SuppressWarnings("unchecked")
    void nodeProbeAndKafkaLagShouldPreservePartialSuccessWithoutRawExceptionText() throws Exception {
        NodeDiscoveryService discoveryService = mock(NodeDiscoveryService.class);
        OpsAgentClient agentClient = mock(OpsAgentClient.class);
        NodeDiscoveryService.DiscoveredNode downNode = new NodeDiscoveryService.DiscoveredNode(
                "gw-down", "postoffice", "127.0.0.1", 19080, "static");
        when(discoveryService.discoverNodes()).thenReturn(List.of(downNode));
        when(agentClient.fetchNodeInfo(downNode))
                .thenThrow(new RuntimeException("Connection refused: http://internal-secret-ip:19080"));

        OpsCenterController controller = new OpsCenterController(
                new OpsCenterProperties(),
                discoveryService,
                agentClient,
                mock(OpsAuditRepository.class),
                mock(RuntimeConfigPublisherService.class),
                mock(FilterRuleService.class),
                mock(KafkaQueueLagService.class),
                mock(ObjectProvider.class),
                new ObjectMapper());

        List<OpsNodeViewDTO> nodes = controller.listNodes();
        assertEquals(1, nodes.size());
        assertFalse(nodes.get(0).isReachable());
        assertNotNull(nodes.get(0).getProbeError());
        assertFalse(nodes.get(0).getProbeError().contains("internal-secret-ip"));

        KafkaQueueLagService lagService = new KafkaQueueLagService("kafka", "127.0.0.1:9092");
        org.apache.kafka.clients.admin.AdminClient mockAdmin = mock(org.apache.kafka.clients.admin.AdminClient.class);
        when(mockAdmin.listConsumerGroupOffsets(anyString()))
                .thenThrow(new RuntimeException("SASL secret-credential failure"));
        ReflectionTestUtils.setField(lagService, "adminClient", mockAdmin);

        Map<String, Object> lag = lagService.snapshotLag();
        assertEquals(true, lag.get("kafkaAvailable"));
        List<Map<String, Object>> groups = (List<Map<String, Object>>) lag.get("groups");
        assertEquals(4, groups.size());
        for (Map<String, Object> group : groups) {
            assertEquals(ErrorCode.SERVICE_UNAVAILABLE.getCode(), group.get("errorCode"));
            assertFalse(String.valueOf(group.get("error")).contains("secret-credential"));
        }
    }
}
