package com.cheeseocean.im.postbox;

import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.Map;

/**
 * CheeseIM Postbox 离线推送（信箱）服务启动类。
 *
 * <p>消费 {@code OFFLINE_PUSH} 队列，维护离线推送租约状态机、日配额、设备 Token 清理及五厂商推送通道，
 * 与纯内网在线直推服务 {@code postman} 故障域隔离。</p>
 *
 * @author xxxcrel
 */
@SpringBootApplication(scanBasePackages = {"com.cheeseocean.im.postbox", "com.cheeseocean.im.common"})
@EnableDubbo
@EnableScheduling
public class Postbox {

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(Postbox.class);
        application.setDefaultProperties(Map.of("spring.config.name", "application-postbox"));
        application.run(args);
    }
}
