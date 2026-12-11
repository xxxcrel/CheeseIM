package com.cheeseocean.im.business.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * readSeq 写后缓冲配置。
 *
 * @author xxxcrel
 */
@Data
@Component
@ConfigurationProperties(prefix = "cheeseim.business.read-seq-writer")
public class ReadSeqPersistenceWriterProperties {

    private int workerCount = 4;
    private int queueCapacityPerWorker = 10_000;
}
