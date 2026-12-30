package com.cheeseocean.im.postoffice;

import com.cheeseocean.im.common.core.startup.BusinessRuntimeMode;
import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.Map;

/**
 * CheeseIM PostOffice（邮局大厅 / TCP & WebSocket 长连接网关）独立启动类。
 *
 * @author xxxcrel
 */
@SpringBootApplication(scanBasePackages = {"com.cheeseocean.im.postoffice", "com.cheeseocean.im.common"})
@EnableDubbo
public class PostOffice {

    static void main(String[] args) {
        SpringApplication application = new SpringApplication(PostOffice.class);
        application.setDefaultProperties(Map.of(
                "spring.config.name", "application-postoffice",
                "spring.banner.location", "classpath:banner-postoffice.txt"));
        application.addInitializers(context -> BusinessRuntimeMode.service(context.getEnvironment()));
        application.run(args);
    }
}
