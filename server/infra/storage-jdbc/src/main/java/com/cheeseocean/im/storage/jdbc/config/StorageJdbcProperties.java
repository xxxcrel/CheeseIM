package com.cheeseocean.im.storage.jdbc.config;

/**
 * 关系型存储数据源、超时与连接池公共配置基类。
 *
 * <p>{@code url} 为引擎共享地址；当历史库需要与业务库同构物理拆库时，可通过嵌套 {@code history.*}
 *（或兼容字段 {@code historyUrl}）单独指定地址、凭据与连接池规格。</p>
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
    /** 略低于 PgBouncer 默认 client_idle_timeout（300s），避免服务端先断空闲连接触发连接池竞态。 */
    private long idleTimeoutMs = 240_000L;
    private long maxLifetimeMs = 1_800_000L;
    private int queryTimeoutSeconds = 10;
    private int transactionTimeoutSeconds = 15;
    private long lockTimeoutMs = 5_000L;
    private int socketTimeoutSeconds = 30;
    private int healthCheckTimeoutSeconds = 2;
    private boolean rewriteBatchedInserts = false;
    /** PostgreSQL pgjdbc prepareThreshold；前置 PgBouncer transaction pooling 时设 0 禁用服务端命名预处理缓存漂移；<0 使用驱动默认。 */
    private int prepareThreshold = -1;
    private boolean schemaInitEnabled = false;
    private History history = new History();

    public String effectiveBusinessUrl() {
        return trimToNull(url);
    }

    public String effectiveHistoryUrl() {
        String nested = history != null ? trimToNull(history.getUrl()) : null;
        if (nested != null) {
            return nested;
        }
        String legacy = trimToNull(historyUrl);
        if (legacy != null) {
            return legacy;
        }
        return trimToNull(url);
    }

    /**
     * 是否显式指定了独立于业务库的历史库连接地址。
     */
    public boolean hasDedicatedHistoryUrl() {
        String candidate = history != null ? trimToNull(history.getUrl()) : null;
        if (candidate == null) {
            candidate = trimToNull(historyUrl);
        }
        if (candidate == null) {
            return false;
        }
        return !candidate.equals(trimToNull(url));
    }

    public String effectiveHistoryUsername() {
        String nested = history != null ? trimToNull(history.getUsername()) : null;
        return nested != null ? nested : username;
    }

    public String effectiveHistoryPassword() {
        if (history != null && history.getPassword() != null && !history.getPassword().isEmpty()) {
            return history.getPassword();
        }
        return password;
    }

    public int effectiveHistoryMaximumPoolSize() {
        if (history != null && history.getMaximumPoolSize() != null && history.getMaximumPoolSize() > 0) {
            return history.getMaximumPoolSize();
        }
        return maximumPoolSize;
    }

    public int effectiveHistoryMinimumIdle() {
        if (history != null && history.getMinimumIdle() != null && history.getMinimumIdle() >= 0) {
            return history.getMinimumIdle();
        }
        return minimumIdle;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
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

    public int getQueryTimeoutSeconds() {
        return queryTimeoutSeconds;
    }

    public void setQueryTimeoutSeconds(int queryTimeoutSeconds) {
        this.queryTimeoutSeconds = queryTimeoutSeconds;
    }

    public int getTransactionTimeoutSeconds() {
        return transactionTimeoutSeconds;
    }

    public void setTransactionTimeoutSeconds(int transactionTimeoutSeconds) {
        this.transactionTimeoutSeconds = transactionTimeoutSeconds;
    }

    public long getLockTimeoutMs() {
        return lockTimeoutMs;
    }

    public void setLockTimeoutMs(long lockTimeoutMs) {
        this.lockTimeoutMs = lockTimeoutMs;
    }

    public int getSocketTimeoutSeconds() {
        return socketTimeoutSeconds;
    }

    public void setSocketTimeoutSeconds(int socketTimeoutSeconds) {
        this.socketTimeoutSeconds = socketTimeoutSeconds;
    }

    public int getHealthCheckTimeoutSeconds() {
        return healthCheckTimeoutSeconds;
    }

    public void setHealthCheckTimeoutSeconds(int healthCheckTimeoutSeconds) {
        this.healthCheckTimeoutSeconds = healthCheckTimeoutSeconds;
    }

    public boolean isRewriteBatchedInserts() {
        return rewriteBatchedInserts;
    }

    public void setRewriteBatchedInserts(boolean rewriteBatchedInserts) {
        this.rewriteBatchedInserts = rewriteBatchedInserts;
    }

    public int getPrepareThreshold() {
        return prepareThreshold;
    }

    public void setPrepareThreshold(int prepareThreshold) {
        this.prepareThreshold = prepareThreshold;
    }

    public boolean isSchemaInitEnabled() {
        return schemaInitEnabled;
    }

    public void setSchemaInitEnabled(boolean schemaInitEnabled) {
        this.schemaInitEnabled = schemaInitEnabled;
    }

    public History getHistory() {
        return history;
    }

    public void setHistory(History history) {
        this.history = history == null ? new History() : history;
    }

    /**
     * 同构物理拆库时的独立历史库连接与池规格覆写配置。
     */
    public static class History {

        private String url;
        private String username;
        private String password;
        private Integer maximumPoolSize;
        private Integer minimumIdle;

        public String getUrl() {
            return url;
        }

        public void setUrl(String url) {
            this.url = url;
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

        public Integer getMaximumPoolSize() {
            return maximumPoolSize;
        }

        public void setMaximumPoolSize(Integer maximumPoolSize) {
            this.maximumPoolSize = maximumPoolSize;
        }

        public Integer getMinimumIdle() {
            return minimumIdle;
        }

        public void setMinimumIdle(Integer minimumIdle) {
            this.minimumIdle = minimumIdle;
        }
    }
}
