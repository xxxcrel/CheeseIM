package com.cheeseocean.im.infra.ops;

import com.cheeseocean.im.common.ops.dto.OpsListeningPortDTO;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpsAgentEndpointControllerPortsTest {

    @Test
    void collectsAllInOneListeningPortsWithLogicalModules() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("server.port", "18079")
                .withProperty("cheeseim.postoffice.websocket.enabled", "true")
                .withProperty("cheeseim.postoffice.websocket.port", "5147")
                .withProperty("cheeseim.postoffice.tcp.enabled", "true")
                .withProperty("cheeseim.postoffice.tcp.port", "5148")
                .withProperty("cheeseim.postoffice.direct-push.enabled", "true")
                .withProperty("cheeseim.postoffice.direct-push.port", "5149")
                .withProperty("dubbo.protocol.port", "-1")
                .withProperty("management.server.port", "19079");

        OpsAgentEndpointController controller = new OpsAgentEndpointController(
                new OpsAgentService(null, null, null, null, null, null, null, null, null, null, env));

        List<OpsListeningPortDTO> ports = controller.collectListeningPorts("all");
        assertEquals(5, ports.size());
        assertTrue(ports.stream().anyMatch(p -> "postdesk".equals(p.getModule()) && p.getPort() == 18079 && "HTTP".equals(p.getProtocol())));
        assertTrue(ports.stream().anyMatch(p -> "postoffice".equals(p.getModule()) && p.getPort() == 5147 && "WS".equals(p.getProtocol())));
        assertTrue(ports.stream().anyMatch(p -> "postoffice".equals(p.getModule()) && p.getPort() == 5148 && "TCP".equals(p.getProtocol())));
        assertTrue(ports.stream().anyMatch(p -> "postoffice".equals(p.getModule()) && p.getPort() == 5149 && "PUSH".equals(p.getProtocol())));
        assertTrue(ports.stream().anyMatch(p -> "all".equals(p.getModule()) && p.getPort() == 19079 && "OPS".equals(p.getProtocol())));
    }

    @Test
    void collectsStandalonePostOfficeCustomPortsIncludingDubbo() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("server.port", "-1")
                .withProperty("cheeseim.postoffice.websocket.port", "6147")
                .withProperty("cheeseim.postoffice.tcp.port", "6148")
                .withProperty("cheeseim.postoffice.direct-push.port", "6149")
                .withProperty("dubbo.protocol.port", "20890")
                .withProperty("management.server.port", "19090");

        OpsAgentEndpointController controller = new OpsAgentEndpointController(
                new OpsAgentService(null, null, null, null, null, null, null, null, null, null, env));

        List<OpsListeningPortDTO> ports = controller.collectListeningPorts("postoffice");
        assertEquals(5, ports.size());
        assertTrue(ports.stream().anyMatch(p -> p.getPort() == 6147 && "WS".equals(p.getProtocol())));
        assertTrue(ports.stream().anyMatch(p -> p.getPort() == 6148 && "TCP".equals(p.getProtocol())));
        assertTrue(ports.stream().anyMatch(p -> p.getPort() == 6149 && "PUSH".equals(p.getProtocol())));
        assertTrue(ports.stream().anyMatch(p -> p.getPort() == 20890 && "DUBBO".equals(p.getProtocol())));
        assertTrue(ports.stream().anyMatch(p -> p.getPort() == 19090 && "OPS".equals(p.getProtocol())));
    }
}
