package com.cheeseocean.im.bootstrap.all;

import com.cheeseocean.im.apiserver.ApiServerApplication;
import com.cheeseocean.im.postbox.Postbox;
import com.cheeseocean.im.postman.Postman;
import com.cheeseocean.im.postmaster.PostMaster;
import com.cheeseocean.im.postoffice.PostOffice;
import com.cheeseocean.im.business.Business;
import com.cheeseocean.im.media.MediaServerApplication;
import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.Map;

/**
 * CheeseIM 单 JVM 全量集成运行入口（all-in-one 模式）。
 *
 * @author xxxcrel
 */
@SpringBootApplication
@ComponentScan(
        basePackages = {
                "com.cheeseocean.im.common",
                "com.cheeseocean.im.apiserver",
                "com.cheeseocean.im.business",
                "com.cheeseocean.im.postoffice",
                "com.cheeseocean.im.postmaster",
                "com.cheeseocean.im.postbox",
                "com.cheeseocean.im.postman",
                "com.cheeseocean.im.media"
        },
        excludeFilters = {
                @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = PostOffice.class),
                @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = PostMaster.class),
                @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = Postbox.class),
                @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = Postman.class),
                @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = Business.class),
                @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = ApiServerApplication.class),
                @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = MediaServerApplication.class),
                // 排除自动配置类，避免 ComponentScan 在 Mongo/Redis 自动装配前提前注册 adapter 导致 ConditionalOnBean 误判。
                @ComponentScan.Filter(type = FilterType.ANNOTATION, classes = AutoConfiguration.class),
        }
)
@EnableDubbo(scanBasePackages = {
        "com.cheeseocean.im.common",
        "com.cheeseocean.im.apiserver",
        "com.cheeseocean.im.business",
        "com.cheeseocean.im.postoffice",
        "com.cheeseocean.im.postmaster",
        "com.cheeseocean.im.postman",
        "com.cheeseocean.im.postbox",
        "com.cheeseocean.im.media"
})
@EnableScheduling
public class AllInOneApplication {

    static void main(String[] args) {
        SpringApplication application = new SpringApplication(AllInOneApplication.class);
        application.setDefaultProperties(Map.of(
                "spring.config.name", "application-all",
                "cheeseim.queue.type", "chronicle"
        ));
        application.run(args);
    }
}
