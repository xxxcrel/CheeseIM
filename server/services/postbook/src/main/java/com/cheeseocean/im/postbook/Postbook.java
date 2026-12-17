package com.cheeseocean.im.postbook;

import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.Map;

/**
 * CheeseIM Postbook（名录账簿 / 业务领域服务）独立启动类。
 *
 * @author xxxcrel
 */
@SpringBootApplication(scanBasePackages = {"com.cheeseocean.im.postbook", "com.cheeseocean.im.common"})
@EnableDubbo
public class Postbook {

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(Postbook.class);
        application.setDefaultProperties(Map.of("spring.config.name", "application-postbook"));
        application.run(args);
    }
}
