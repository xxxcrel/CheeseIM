package com.cheeseocean.im.postdepot;

import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.Map;

/**
 * CheeseIM Postdepot（包裹仓 / 媒体管理服务）独立部署启动入口（Dubbo 20886 / Management 19086）。
 *
 * @author xxxcrel
 */
@SpringBootApplication(scanBasePackages = "com.cheeseocean.im.postdepot")
@EnableDubbo(scanBasePackages = "com.cheeseocean.im.postdepot")
@EnableScheduling
public class Postdepot {

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(Postdepot.class);
        application.setDefaultProperties(Map.of("spring.config.name", "application-postdepot"));
        application.run(args);
    }
}
