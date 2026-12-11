package com.cheeseocean.im.postmaster.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * user maxSeq 写后缓冲配置。
 *
 * @author xxxcrel
 */
@Data
@Component
@ConfigurationProperties(prefix = "cheeseim.postmaster.user-max-seq-writer")
public class UserMaxSeqPersistenceWriterProperties {

    private int workerCount = 8;
    private int queueCapacityPerWorker = 50_000;
}
