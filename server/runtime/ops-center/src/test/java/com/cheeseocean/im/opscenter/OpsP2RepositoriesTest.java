package com.cheeseocean.im.opscenter;

import com.cheeseocean.im.common.api.enums.FilterActionEnum;
import com.cheeseocean.im.common.api.enums.FilterRuleTypeEnum;
import com.cheeseocean.im.common.api.enums.PublishStatusEnum;
import com.cheeseocean.im.common.ops.dto.OpsFilterRuleDTO;
import com.cheeseocean.im.common.ops.dto.OpsRuntimeConfigVersionDTO;
import com.cheeseocean.im.opscenter.config.OpsRuntimeConfigRepository;
import com.cheeseocean.im.opscenter.filter.OpsFilterRuleRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpsP2RepositoriesTest {

    @Test
    void runtimeConfigAndFilterRuleRepositoriesWorkAgainstSchemaOpsSql() throws Exception {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:ops_p2_test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (Connection conn = ds.getConnection()) {
            ScriptUtils.executeSqlScript(
                    conn,
                    new FileSystemResource(Path.of("../../../distro/postgres/schema-ops.sql").toFile()));
        }
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("jdbcTemplate", jdbc);
        ObjectProvider<JdbcTemplate> jdbcProvider = beanFactory.getBeanProvider(JdbcTemplate.class);

        OpsRuntimeConfigRepository configRepo = new OpsRuntimeConfigRepository(jdbcProvider);
        OpsRuntimeConfigVersionDTO v1 = configRepo.createPublishingVersion(
                "postoffice", "{\"k\":\"v1\"}", "{\"k\":\"v1\"}", "alice", "init");
        assertEquals(1L, v1.getVersion());
        assertEquals(PublishStatusEnum.PUBLISHING.getCode(), v1.getPublishStatus());

        configRepo.updatePublishStatus("postoffice", 1L, PublishStatusEnum.PUBLISHED);
        OpsRuntimeConfigVersionDTO loaded = configRepo.findVersion("postoffice", 1L);
        assertNotNull(loaded);
        assertEquals(PublishStatusEnum.PUBLISHED.getCode(), loaded.getPublishStatus());
        assertNotNull(loaded.getPublishedAt());

        // 模拟启动对账收敛停留在 PUBLISHING 的记录
        configRepo.createPublishingVersion("postoffice", "{\"k\":\"v2\"}", "{\"k\":\"v2\"}", "alice", "stuck");
        assertEquals(1, configRepo.failStuckPublishing());
        assertEquals(PublishStatusEnum.FAILED.getCode(), configRepo.findVersion("postoffice", 2L).getPublishStatus());

        OpsFilterRuleRepository filterRepo = new OpsFilterRuleRepository(jdbcProvider);
        OpsFilterRuleDTO rule = new OpsFilterRuleDTO();
        rule.setRuleName("block-spam");
        rule.setRuleType(FilterRuleTypeEnum.KEYWORD.getCode());
        rule.setPattern("spam");
        rule.setAction(FilterActionEnum.BLOCK.getCode());
        rule.setEnabled(true);
        OpsFilterRuleDTO saved = filterRepo.saveRule(rule, "alice");
        assertNotNull(saved.getRuleId());

        List<OpsFilterRuleDTO> rules = filterRepo.listRules();
        assertEquals(1, rules.size());
        assertEquals("spam", rules.get(0).getPattern());

        long snapVer = filterRepo.createPublishingVersion(1, 0, "{}", "alice", "publish");
        assertEquals(1L, snapVer);
        filterRepo.updatePublishStatus(snapVer, PublishStatusEnum.PUBLISHED);

        filterRepo.deleteRule(saved.getRuleId());
        assertTrue(filterRepo.listRules().isEmpty());
    }
}
