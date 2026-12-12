package com.cheeseocean.im.storage.mysql;

import com.cheeseocean.im.storage.jdbc.config.StorageJdbcProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * MySQL 存储配置（{@code cheeseim.storage.mysql.*}）。
 *
 * @author xxxcrel
 */
@ConfigurationProperties(prefix = "cheeseim.storage.mysql")
public class StorageMysqlProperties extends StorageJdbcProperties {
}
