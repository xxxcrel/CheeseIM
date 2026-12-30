package com.cheeseocean.im.postmaster;

import com.cheeseocean.im.common.core.startup.BusinessRuntimeMode;
import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.Map;

/**
 * CheeseIM PostMaster（邮局局长 / 定序、历史与群扩散服务）独立启动类。
 *
 * @author xxxcrel
 */
@SpringBootApplication(scanBasePackages = {"com.cheeseocean.im.postmaster", "com.cheeseocean.im.common"})
@EnableDubbo
public class PostMaster {

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(PostMaster.class);
        application.setDefaultProperties(Map.of(
                "spring.config.name", "application-postmaster",
                "spring.banner.location", "classpath:banner-postmaster.txt"));
        application.addInitializers(context -> BusinessRuntimeMode.service(context.getEnvironment()));
        application.run(args);
    }
}
