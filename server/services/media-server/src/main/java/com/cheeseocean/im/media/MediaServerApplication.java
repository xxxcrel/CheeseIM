package com.cheeseocean.im.media;

import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * CheeseIM 媒体管理服务独立部署启动入口（Dubbo 20886 / Management 19086）。
 *
 * @author xxxcrel
 */
@SpringBootApplication(scanBasePackages = "com.cheeseocean.im.media")
@EnableDubbo(scanBasePackages = "com.cheeseocean.im.media")
@EnableScheduling
public class MediaServerApplication {

    public static void main(String[] args) {
        SpringApplication.run(MediaServerApplication.class, args);
    }
}
