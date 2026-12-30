package com.cheeseocean.im.opscenter;

import com.cheeseocean.im.opscenter.config.OpsRuntimeConfigRepository;
import com.cheeseocean.im.opscenter.filter.OpsFilterRuleRepository;
import com.cheeseocean.im.opscenter.web.OpsCenterController;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;

import static org.junit.jupiter.api.Assertions.assertNotNull;

@SpringBootTest(
        classes = OpsCenterApplication.class,
        properties = {
            "spring.datasource.url=jdbc:h2:mem:ops_ctx_test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.sql.init.mode=always",
            "spring.sql.init.schema-locations=file:../../../distro/postgres/schema-ops.sql",
            "cheeseim.storage.enabled-domains=none",
            "cheeseim.ops.center.consul-enabled=false",
            "cheeseim.object-storage.enabled=true",
            "cheeseim.queue.type=chronicle"
        })
class OpsCenterContextStartupTest {

    @Test
    void opsCenterContextStartsCleanly(ApplicationContext context) {
        assertNotNull(context.getBean(OpsRuntimeConfigRepository.class));
        assertNotNull(context.getBean(OpsFilterRuleRepository.class));
        assertNotNull(context.getBean(OpsCenterController.class));
    }
}
