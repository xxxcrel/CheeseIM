package com.cheeseocean.im.opscenter;

import com.cheeseocean.im.common.core.config.CommonJacksonConfig;
import com.cheeseocean.im.common.core.objectstorage.ObjectStorageAutoConfiguration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Import;

import java.util.Map;

/**
 * CheeseIM 运维管理中心（{@code ops-center}）单实例入口。
 *
 * @author xxxcrel
 */
@SpringBootApplication(exclude = ObjectStorageAutoConfiguration.class)
@EnableConfigurationProperties(OpsCenterProperties.class)
@Import(CommonJacksonConfig.class)
public class OpsCenterApplication {

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(OpsCenterApplication.class);
        application.setDefaultProperties(Map.of("spring.config.name", "application-ops-center"));
        application.run(args);
    }
}
