package com.cheeseocean.im.business;

import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.Map;

/**
 * CheeseIM Business 业务领域服务启动类。
 *
 * @author xxxcrel
 */
@SpringBootApplication(scanBasePackages = {"com.cheeseocean.im.business", "com.cheeseocean.im.common"})
@EnableDubbo
public class Business {

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(Business.class);
        application.setDefaultProperties(Map.of("spring.config.name", "application-business"));
        application.run(args);
    }
}
