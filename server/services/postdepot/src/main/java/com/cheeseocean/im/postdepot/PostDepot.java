package com.cheeseocean.im.postdepot;

import com.cheeseocean.im.common.core.startup.BusinessRuntimeMode;
import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.Map;

/**
 * CheeseIM PostDepot（包裹仓 / 媒体管理服务）独立部署启动入口（Dubbo 20886 / Management 19086）。
 *
 * @author xxxcrel
 */
@SpringBootApplication(scanBasePackages = "com.cheeseocean.im.postdepot")
@EnableDubbo(scanBasePackages = "com.cheeseocean.im.postdepot")
@EnableScheduling
public class PostDepot {

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(PostDepot.class);
        application.setDefaultProperties(Map.of(
                "spring.config.name", "application-postdepot",
                "spring.banner.location", "classpath:banner-postdepot.txt"));
        application.addInitializers(context -> BusinessRuntimeMode.service(context.getEnvironment()));
        application.run(args);
    }
}
