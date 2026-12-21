package com.cheeseocean.im.storage.mysql;

import com.cheeseocean.im.common.core.business.repository.ConversationSequenceRepository;
import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.cheeseocean.im.common.core.store.sequence.conversation.ConversationSeqAllocator;
import com.cheeseocean.im.storage.jdbc.history.JdbcMessageHistoryRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 MySQL 历史存储自动装配按全局/平面配置精准激活且默认零副作用。
 *
 * @author xxxcrel
 */
class HistoryMysqlAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(HistoryMysqlAutoConfiguration.class))
            .withBean(ObjectMapper.class, ObjectMapper::new);

    @Test
    void shouldNotActivateForDefaultMongoOrPostgres() {
        contextRunner.run(context -> {
            assertThat(context).doesNotHaveBean(MessageHistoryRepository.class);
            assertThat(context).doesNotHaveBean(HistoryMysqlAutoConfiguration.RUNTIME_BEAN);
        });

        contextRunner
                .withPropertyValues("cheeseim.storage.type=postgres")
                .run(context -> assertThat(context).doesNotHaveBean(MessageHistoryRepository.class));
    }

    @Test
    void shouldActivateForGlobalMysqlAndSupportDedicatedHistoryProperties() {
        String dbName = "mysql_auto_" + UUID.randomUUID().toString().replace("-", "");
        contextRunner
                .withPropertyValues(
                        "cheeseim.storage.type=mysql",
                        "cheeseim.storage.enabled-domains=history",
                        "cheeseim.storage.mysql.history.url=jdbc:h2:mem:" + dbName
                                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
                        "cheeseim.storage.mysql.driver-class-name=org.h2.Driver",
                        "cheeseim.storage.mysql.history.username=sa",
                        "cheeseim.storage.mysql.history.password=",
                        "cheeseim.storage.mysql.schema-init-enabled=true")
                .run(context -> {
                    assertThat(context).hasSingleBean(MessageHistoryRepository.class);
                    assertThat(context).hasSingleBean(ConversationSeqAllocator.class);
                    assertThat(context).hasSingleBean(ConversationSequenceRepository.class);
                    assertThat(context.getBean(MessageHistoryRepository.class))
                            .isInstanceOf(JdbcMessageHistoryRepository.class);
                    assertThat(context.getBean(MessageHistoryRepository.class)
                            .findRecentMessages("s:u1:u2", 10)).isEmpty();
                    ConversationSequenceRepository seqRepo = context.getBean(ConversationSequenceRepository.class);
                    seqRepo.setMinSeq("s:u1:u2", 5L);
                    assertThat(seqRepo.getMinSeq("s:u1:u2")).isEqualTo(5L);
                    assertThat(seqRepo.getMaxSeq("s:u1:u2")).isZero();
                });
    }

    @Test
    void shouldFailFastWhenActivatedWithoutUrl() {
        contextRunner
                .withPropertyValues("cheeseim.storage.type=mysql")
                .run(context -> assertThat(context).hasFailed());
    }
}
