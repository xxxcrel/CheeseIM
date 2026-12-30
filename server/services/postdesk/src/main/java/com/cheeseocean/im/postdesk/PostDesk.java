package com.cheeseocean.im.postdesk;

import com.cheeseocean.im.common.core.startup.BusinessRuntimeMode;
import org.apache.dubbo.config.spring.context.annotation.EnableDubboConfig;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.Map;

/**
 * CheeseIM PostDesk（前台柜台 / HTTP API 入口）独立生产启动类。
 *
 * <p>只扫描 HTTP adapter，自身不装配存储适配器、Kafka、Chronicle 或 RocksDB。
 * 领域操作均经 common-api Dubbo 契约调用对应服务。</p>
 *
 * @author xxxcrel
 */
@SpringBootApplication(scanBasePackages = "com.cheeseocean.im.postdesk")
@EnableDubboConfig
public class PostDesk {

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(PostDesk.class);
        application.setDefaultProperties(Map.of(
                "spring.config.name", "application-postdesk",
                "spring.banner.location", "classpath:banner-postdesk.txt"));
        application.addInitializers(context -> BusinessRuntimeMode.service(context.getEnvironment()));
        application.run(args);
    }
}
