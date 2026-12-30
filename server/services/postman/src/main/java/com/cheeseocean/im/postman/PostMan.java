package com.cheeseocean.im.postman;

import com.cheeseocean.im.common.core.startup.BusinessRuntimeMode;
import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.Map;

/**
 * CheeseIM PostMan 离线推送（邮递员）服务启动类。
 *
 * <p>消费 {@code OFFLINE_PUSH} 队列，维护离线推送租约状态机、日配额、设备 Token 清理及五厂商推送通道，
 * 与内网消息服务 {@code postmaster} 的在线直推链路故障域隔离。</p>
 *
 * @author xxxcrel
 */
@SpringBootApplication(scanBasePackages = {"com.cheeseocean.im.postman", "com.cheeseocean.im.common"})
@EnableDubbo
@EnableScheduling
public class PostMan {

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(PostMan.class);
        application.setDefaultProperties(Map.of(
                "spring.config.name", "application-postman",
                "spring.banner.location", "classpath:banner-postman.txt"));
        application.addInitializers(context -> BusinessRuntimeMode.service(context.getEnvironment()));
        application.run(args);
    }
}
