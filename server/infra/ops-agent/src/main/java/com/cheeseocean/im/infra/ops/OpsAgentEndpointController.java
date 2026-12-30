package com.cheeseocean.im.infra.ops;

import com.cheeseocean.im.common.ops.OpsAgentHeaders;
import com.cheeseocean.im.common.ops.OpsEndpoints;
import com.cheeseocean.im.common.ops.dto.OpsConnectionSummaryDTO;
import com.cheeseocean.im.common.ops.dto.OpsFilterSnapshotDTO;
import com.cheeseocean.im.common.ops.dto.OpsFilterStatusDTO;
import com.cheeseocean.im.common.ops.dto.OpsLifecycleRequest;
import com.cheeseocean.im.common.ops.dto.OpsLifecycleResponse;
import com.cheeseocean.im.common.ops.dto.OpsListeningPortDTO;
import com.cheeseocean.im.common.ops.dto.OpsLogLevelRequest;
import com.cheeseocean.im.common.ops.dto.OpsLogLevelResponse;
import com.cheeseocean.im.common.ops.dto.OpsNodeInfoDTO;
import com.cheeseocean.im.common.ops.dto.OpsQueueListenerDTO;
import com.cheeseocean.im.common.ops.dto.OpsQueueListenerStateRequest;
import com.cheeseocean.im.common.ops.dto.OpsRuntimeConfigItemDTO;
import com.cheeseocean.im.common.ops.dto.OpsRuntimeConfigUpdateRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 业务节点管理端口内嵌运维控制器（仅在 Servlet Web 服务中挂载于管理子上下文 {@code /ops/**}）。
 *
 * @author xxxcrel
 */
@RestController
@RequestMapping(OpsEndpoints.BASE)
public class OpsAgentEndpointController {

    private final OpsAgentService opsAgentService;

    public OpsAgentEndpointController(OpsAgentService opsAgentService) {
        this.opsAgentService = opsAgentService;
    }

    @GetMapping("/node")
    public OpsNodeInfoDTO getNodeInfo() {
        return invoke(opsAgentService::getNodeInfo);
    }

    List<OpsListeningPortDTO> collectListeningPorts(String moduleKey) {
        return opsAgentService.collectListeningPorts(moduleKey);
    }

    @PutMapping("/lifecycle")
    public OpsLifecycleResponse updateLifecycle(
            @Valid @RequestBody OpsLifecycleRequest request,
            @RequestHeader(value = OpsAgentHeaders.OPERATOR, defaultValue = "dev") String operator) {
        return invoke(() -> opsAgentService.updateLifecycle(request, operator));
    }

    @GetMapping("/queue/listeners")
    public List<OpsQueueListenerDTO> listQueueListeners() {
        return invoke(opsAgentService::listQueueListeners);
    }

    @PutMapping("/queue/listeners/{id}/state")
    public OpsQueueListenerDTO updateQueueListenerState(
            @PathVariable("id") String listenerId,
            @RequestBody OpsQueueListenerStateRequest request) {
        return invoke(() -> opsAgentService.updateQueueListenerState(listenerId, request));
    }

    @PutMapping("/log-level")
    public OpsLogLevelResponse updateLogLevel(
            @Valid @RequestBody OpsLogLevelRequest request,
            @RequestHeader(value = OpsAgentHeaders.OPERATOR, defaultValue = "dev") String operator) {
        return invoke(() -> opsAgentService.updateLogLevel(request, operator));
    }

    @GetMapping("/connections/summary")
    public OpsConnectionSummaryDTO getConnectionSummary() {
        return invoke(opsAgentService::getConnectionSummary);
    }

    @GetMapping("/runtime-config")
    public List<OpsRuntimeConfigItemDTO> getRuntimeConfig() {
        return invoke(opsAgentService::getRuntimeConfig);
    }

    @PutMapping("/runtime-config")
    public List<OpsRuntimeConfigItemDTO> applyRuntimeConfig(
            @RequestBody OpsRuntimeConfigUpdateRequest request) {
        return invoke(() -> opsAgentService.applyRuntimeConfig(request));
    }

    @GetMapping("/filter/status")
    public OpsFilterStatusDTO getFilterStatus() {
        return invoke(opsAgentService::getFilterStatus);
    }

    @PutMapping("/filter/snapshot")
    public OpsFilterStatusDTO applyFilterSnapshot(@RequestBody OpsFilterSnapshotDTO snapshot) {
        return invoke(() -> opsAgentService.applyFilterSnapshot(snapshot));
    }

    @GetMapping("/filter/marked")
    public List<Map<String, Object>> listMarkedFilterHits(
            @RequestParam(defaultValue = "50") int limit) {
        return invoke(() -> opsAgentService.listMarkedFilterHits(limit));
    }

    @GetMapping("/diagnostics/user/{userId}")
    public Map<String, Object> diagnoseUser(@PathVariable String userId) {
        return invoke(() -> opsAgentService.diagnoseUser(userId));
    }

    @GetMapping("/diagnostics/conversation/{conversationId}")
    public Map<String, Object> diagnoseConversation(@PathVariable String conversationId) {
        return invoke(() -> opsAgentService.diagnoseConversation(conversationId));
    }

    @GetMapping("/diagnostics/message/{msgId}")
    public Map<String, Object> diagnoseMessage(@PathVariable String msgId) {
        return invoke(() -> opsAgentService.diagnoseMessage(msgId));
    }

    @PostMapping("/repair/seq-cache/{conversationId}")
    public Map<String, Object> evictSeqCache(@PathVariable String conversationId) {
        return invoke(() -> opsAgentService.evictSeqCache(conversationId));
    }

    private static <T> T invoke(Supplier<T> action) {
        try {
            return action.get();
        } catch (OpsAgentException ex) {
            throw new ResponseStatusException(HttpStatusCode.valueOf(ex.getStatusCode()), ex.getMessage(), ex);
        }
    }
}
