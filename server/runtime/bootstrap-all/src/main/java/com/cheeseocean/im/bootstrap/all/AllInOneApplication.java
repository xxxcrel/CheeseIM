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
 * <p>扫描各业务服务时排除独立启动类与 {@link AutoConfiguration}，
 * 避免提前注册适配器导致持久存储与 Redis 自动装配的 {@code ConditionalOnBean} 误判。</p>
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
