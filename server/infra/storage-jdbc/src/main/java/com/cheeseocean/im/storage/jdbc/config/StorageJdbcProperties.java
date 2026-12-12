package com.cheeseocean.im.storage.jdbc.config;

/**
 * 关系型存储数据源与连接池公共配置基类。
 *
 * <p>{@code url} 为引擎共享地址；当历史库需要与业务库物理拆库时，可通过 {@code historyUrl} 单独覆写。</p>
 *
 * @author xxxcrel
 */
public class StorageJdbcProperties {

    private String url;
    private String historyUrl;
    private String username;
    private String password;
    private String driverClassName;
    private int maximumPoolSize = 32;
    private int minimumIdle = 4;
    private long connectionTimeoutMs = 5_000L;
    private long idleTimeoutMs = 300_000L;
    private long maxLifetimeMs = 1_800_000L;
    private boolean rewriteBatchedInserts = false;
    private boolean schemaInitEnabled = false;

    public String effectiveHistoryUrl() {
        if (historyUrl != null && !historyUrl.isBlank()) {
            return historyUrl;
        }
        return url;
    }

    /**
     * 是否显式指定了独立于业务库的历史库连接地址。
     */
    public boolean hasDedicatedHistoryUrl() {
        if (historyUrl == null || historyUrl.isBlank()) {
            return false;
        }
        return !historyUrl.equals(url);
    }

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public String getHistoryUrl() {
        return historyUrl;
    }

    public void setHistoryUrl(String historyUrl) {
        this.historyUrl = historyUrl;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public String getDriverClassName() {
        return driverClassName;
    }

    public void setDriverClassName(String driverClassName) {
        this.driverClassName = driverClassName;
    }

    public int getMaximumPoolSize() {
        return maximumPoolSize;
    }

    public void setMaximumPoolSize(int maximumPoolSize) {
        this.maximumPoolSize = maximumPoolSize;
    }

    public int getMinimumIdle() {
        return minimumIdle;
    }

    public void setMinimumIdle(int minimumIdle) {
        this.minimumIdle = minimumIdle;
    }

    public long getConnectionTimeoutMs() {
        return connectionTimeoutMs;
    }

    public void setConnectionTimeoutMs(long connectionTimeoutMs) {
        this.connectionTimeoutMs = connectionTimeoutMs;
    }

    public long getIdleTimeoutMs() {
        return idleTimeoutMs;
    }

    public void setIdleTimeoutMs(long idleTimeoutMs) {
        this.idleTimeoutMs = idleTimeoutMs;
    }

    public long getMaxLifetimeMs() {
        return maxLifetimeMs;
    }

    public void setMaxLifetimeMs(long maxLifetimeMs) {
        this.maxLifetimeMs = maxLifetimeMs;
    }

    public boolean isRewriteBatchedInserts() {
        return rewriteBatchedInserts;
    }

    public void setRewriteBatchedInserts(boolean rewriteBatchedInserts) {
        this.rewriteBatchedInserts = rewriteBatchedInserts;
    }

    public boolean isSchemaInitEnabled() {
        return schemaInitEnabled;
    }

    public void setSchemaInitEnabled(boolean schemaInitEnabled) {
        this.schemaInitEnabled = schemaInitEnabled;
    }
}
