package com.cheeseocean.im.postman;

import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.Map;

/**
 * CheeseIM PostMan 在线投递服务启动类。
 *
 * <p>专职纯内网在线实时直推（{@code DELIVERY} → {@code GatewayPushServer}）与在线控制通知补偿；
 * 离线时发布 {@code OFFLINE_PUSH} 交由独立 {@code postbox} 服务执行厂商推送。</p>
 *
 * @author xxxcrel
 */
@SpringBootApplication(scanBasePackages = {"com.cheeseocean.im.postman", "com.cheeseocean.im.common"})
@EnableDubbo
public class PostMan {

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(PostMan.class);
        application.setDefaultProperties(Map.of(
                "spring.config.name", "application-postman",
                "spring.banner.location", "classpath:banner-postman.txt"));
        application.run(args);
    }
}
