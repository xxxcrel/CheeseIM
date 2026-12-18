package com.cheeseocean.im.infra.ops.config;

import com.cheeseocean.im.common.api.enums.RuntimeConfigGroupEnum;
import com.cheeseocean.im.common.core.ops.RuntimeTunable;
import com.cheeseocean.im.common.ops.dto.OpsRuntimeConfigItemDTO;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RuntimeTunableRegistryTest {

    @Data
    @ConfigurationProperties(prefix = "cheeseim.sample")
    static class SampleProps {

        private final NestedConnection connection = new NestedConnection();

        @Min(1)
        @Max(50)
        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.CONNECTION_AND_AUTH,
                description = "单用户最大连接数")
        private volatile int maxConnectionsPerUser = 10;
    }

    @Data
    static class NestedConnection {

        @RuntimeTunable(
                group = RuntimeConfigGroupEnum.CONNECTION_AND_AUTH,
                description = "多端互踢策略",
                confirmRequired = true,
                allowedValues = {"DEFAULT_NOT_KICK", "SAME_TERMINAL_KICK", "SAME_CLASS_KICK"})
        private volatile String multiLoginStrategy = "SAME_TERMINAL_KICK";
    }

    @Test
    void scansValidatesAndAppliesRuntimeConfigAtomically() {
        SampleProps props = new SampleProps();
        RuntimeTunableRegistry registry = new RuntimeTunableRegistry("postoffice", props);

        List<OpsRuntimeConfigItemDTO> items = registry.listItems();
        assertEquals(2, items.size());
        assertEquals("cheeseim.sample.connection.multi-login-strategy", items.get(0).getKey());
        assertTrue(items.get(0).isConfirmRequired());

        registry.apply(5L, Map.of(
                "cheeseim.sample.connection.multi-login-strategy", "SAME_CLASS_KICK",
                "cheeseim.sample.max-connections-per-user", 20));
        assertEquals("SAME_CLASS_KICK", props.getConnection().getMultiLoginStrategy());
        assertEquals(20, props.getMaxConnectionsPerUser());
        assertEquals(5L, registry.activeVersion());

        // 非法范围值应整批拒绝，不产生半生效污染
        assertThrows(IllegalArgumentException.class, () -> registry.apply(6L, Map.of(
                "cheeseim.sample.connection.multi-login-strategy", "DEFAULT_NOT_KICK",
                "cheeseim.sample.max-connections-per-user", 99)));
        assertEquals("SAME_CLASS_KICK", props.getConnection().getMultiLoginStrategy());
        assertEquals(20, props.getMaxConnectionsPerUser());
        assertEquals(5L, registry.activeVersion());
    }

    /** 模拟 Spring @Configuration 生成的 CGLIB 子类（注解仅声明在父类上）。 */
    static class SubclassedSampleProps extends SampleProps {
    }

    @Test
    void scansSubclassedConfigurationPropertiesBean() {
        SubclassedSampleProps props = new SubclassedSampleProps();
        RuntimeTunableRegistry registry = new RuntimeTunableRegistry("postoffice", props);

        List<OpsRuntimeConfigItemDTO> items = registry.listItems();
        assertEquals(2, items.size());
        assertEquals("cheeseim.sample.connection.multi-login-strategy", items.get(0).getKey());
        assertEquals("cheeseim.sample.max-connections-per-user", items.get(1).getKey());
    }
}
