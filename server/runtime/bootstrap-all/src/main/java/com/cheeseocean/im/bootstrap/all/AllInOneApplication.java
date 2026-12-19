package com.cheeseocean.im.bootstrap.all;

import com.cheeseocean.im.postbook.PostBook;
import com.cheeseocean.im.postbox.PostBox;
import com.cheeseocean.im.postdepot.PostDepot;
import com.cheeseocean.im.postdesk.PostDesk;
import com.cheeseocean.im.postman.PostMan;
import com.cheeseocean.im.postmaster.PostMaster;
import com.cheeseocean.im.postoffice.PostOffice;
import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.SpringBootApplication;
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
                "com.cheeseocean.im.postdesk",
                "com.cheeseocean.im.postbook",
                "com.cheeseocean.im.postdepot",
                "com.cheeseocean.im.postoffice",
                "com.cheeseocean.im.postmaster",
                "com.cheeseocean.im.postbox",
                "com.cheeseocean.im.postman"
        },
        excludeFilters = {
                @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = PostOffice.class),
                @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = PostMaster.class),
                @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = PostBox.class),
                @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = PostMan.class),
                @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = PostBook.class),
                @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = PostDesk.class),
                @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = PostDepot.class),
                // 排除自动配置类，避免 ComponentScan 在 Mongo/Redis 自动装配前提前注册 adapter 导致 ConditionalOnBean 误判。
                @ComponentScan.Filter(type = FilterType.ANNOTATION, classes = AutoConfiguration.class),
        }
)
@EnableDubbo(scanBasePackages = {
        "com.cheeseocean.im.postbook",
        "com.cheeseocean.im.postdepot",
        "com.cheeseocean.im.postoffice",
        "com.cheeseocean.im.postmaster",
        "com.cheeseocean.im.postman",
        "com.cheeseocean.im.postbox"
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
