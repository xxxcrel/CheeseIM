package com.cheeseocean.im.postbook;

import com.cheeseocean.im.common.core.startup.BusinessRuntimeMode;
import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.Map;

/**
 * CheeseIM PostBook（名录账簿 / 业务领域服务）独立启动类。
 *
 * @author xxxcrel
 */
@SpringBootApplication(scanBasePackages = {"com.cheeseocean.im.postbook", "com.cheeseocean.im.common"})
@EnableDubbo
public class PostBook {

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(PostBook.class);
        application.setDefaultProperties(Map.of(
                "spring.config.name", "application-postbook",
                "spring.banner.location", "classpath:banner-postbook.txt"));
        application.addInitializers(context -> BusinessRuntimeMode.service(context.getEnvironment()));
        application.run(args);
    }
}
