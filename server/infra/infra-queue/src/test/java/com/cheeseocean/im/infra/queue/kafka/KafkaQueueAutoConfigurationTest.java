package com.cheeseocean.im.infra.queue.kafka;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kafka 生产者事务标识配置测试。
 *
 * @author xxxcrel
 */
class KafkaQueueAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(KafkaQueueAutoConfiguration.class)
            .withPropertyValues(
                    "spring.application.name=postmaster",
                    "cheeseim.queue.type=kafka");

    @Test
    void shouldGenerateInstanceUniqueTransactionPrefixByDefault() {
        contextRunner.run(first -> {
            String firstPrefix = transactionPrefix(first.getBean(ProducerFactory.class));
            assertThat(firstPrefix).startsWith("postmaster-").endsWith("-queue-");

            contextRunner.run(second -> assertThat(transactionPrefix(second.getBean(ProducerFactory.class)))
                    .isNotEqualTo(firstPrefix));
        });
    }

    @Test
    void shouldHonorExplicitTransactionPrefix() {
        contextRunner.withPropertyValues("cheeseim.queue.kafka.transaction-id-prefix=node-a-queue-")
                .run(context -> assertThat(transactionPrefix(context.getBean(ProducerFactory.class)))
                        .isEqualTo("node-a-queue-"));
    }

    @Test
    void shouldAllowSingleIdempotentSendOutsideTransaction() {
        contextRunner.run(context -> assertThat(context.getBean(KafkaTemplate.class).isAllowNonTransactional())
                .isTrue());
    }

    @Test
    void shouldHonorSpringKafkaProducerTuningProperties() {
        contextRunner.withPropertyValues(
                        "spring.kafka.producer.acks=all",
                        "spring.kafka.producer.retries=5",
                        "spring.kafka.producer.batch-size=131072",
                        "spring.kafka.producer.linger-ms=10",
                        "spring.kafka.producer.buffer-memory=67108864",
                        "spring.kafka.producer.compression-type=lz4")
                .run(context -> {
                    DefaultKafkaProducerFactory<?, ?> factory =
                            (DefaultKafkaProducerFactory<?, ?>) context.getBean(ProducerFactory.class);
                    var configs = factory.getConfigurationProperties();
                    assertThat(configs.get("acks")).isEqualTo("all");
                    assertThat(configs.get("retries")).isEqualTo(5);
                    assertThat(configs.get("batch.size")).isEqualTo(131072);
                    assertThat(configs.get("linger.ms")).isEqualTo(10);
                    assertThat(configs.get("buffer.memory")).isEqualTo(67108864L);
                    assertThat(configs.get("compression.type")).isEqualTo("lz4");
                    assertThat(configs.get("enable.idempotence")).isEqualTo(true);
                });
    }

    private String transactionPrefix(ProducerFactory<?, ?> producerFactory) {
        return ((DefaultKafkaProducerFactory<?, ?>) producerFactory).getTransactionIdPrefix();
    }
}
