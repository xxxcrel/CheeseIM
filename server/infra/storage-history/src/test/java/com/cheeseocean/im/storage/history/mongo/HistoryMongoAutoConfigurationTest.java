package com.cheeseocean.im.storage.history.mongo;

import com.cheeseocean.im.common.core.history.MessageHistoryRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.mongodb.core.MongoTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 验证 Mongo 历史自动装配在默认、全局切换与平面覆写时的条件边界。
 *
 * @author xxxcrel
 */
class HistoryMongoAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(HistoryMongoAutoConfiguration.class))
            .withBean(MongoTemplate.class, () -> mock(MongoTemplate.class))
            .withBean(ObjectMapper.class, ObjectMapper::new);

    @Test
    void shouldActivateByDefaultAndWhenHistoryIsMongo() {
        contextRunner.run(context -> {
            assertThat(context).hasSingleBean(MessageHistoryRepository.class);
            assertThat(context.getBean(MessageHistoryRepository.class))
                    .isInstanceOf(MongoMessageHistoryRepository.class);
        });

        contextRunner
                .withPropertyValues("cheeseim.storage.type=postgres", "cheeseim.storage.history.type=mongo")
                .run(context -> {
                    assertThat(context).hasSingleBean(MessageHistoryRepository.class);
                    assertThat(context.getBean(MessageHistoryRepository.class))
                            .isInstanceOf(MongoMessageHistoryRepository.class);
                });
    }

    @Test
    void shouldBackOffWhenHistoryIsPostgresOrMysql() {
        contextRunner
                .withPropertyValues("cheeseim.storage.type=postgres")
                .run(context -> assertThat(context).doesNotHaveBean(MessageHistoryRepository.class));

        contextRunner
                .withPropertyValues("cheeseim.storage.history.type=mysql")
                .run(context -> assertThat(context).doesNotHaveBean(MessageHistoryRepository.class));
    }
}
