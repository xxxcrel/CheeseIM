package com.cheeseocean.im.storage.postgres;

import com.cheeseocean.im.storage.jdbc.config.StorageJdbcProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * PostgreSQL 存储配置（{@code cheeseim.storage.postgres.*}）。
 *
 * @author xxxcrel
 */
@ConfigurationProperties(prefix = "cheeseim.storage.postgres")
public class StoragePostgresProperties extends StorageJdbcProperties {
}
