package com.cheeseocean.im.common.core.cache;

import java.util.Collection;

/**
 * 缓存或派生状态区域的最小提交后失效契约。
 *
 * <p>仅暴露失效与低基数区域标识能力，使无需读写方法的专用状态失效器可以直接接入
 * {@link PostCommitCacheInvalidator}，避免实现无意义的读写方法。</p>
 *
 * @author xxxcrel
 */
public interface CacheInvalidationRegion {

    void evict(String key);

    void evictAll(Collection<String> keys);

    /**
     * 低基数缓存区域标识（通常为固定 key 前缀），仅用于指标标签与失效补偿归类。
     */
    default String name() {
        return getClass().getSimpleName();
    }
}
