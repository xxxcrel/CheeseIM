package com.cheeseocean.im.infra.ops.netty;

import java.util.Set;

/**
 * 可选 Prometheus 指标抓取适配接口，避免在未引入 Prometheus 依赖的最小运行时类路径上触发类加载异常。
 *
 * @author xxxcrel
 */
@FunctionalInterface
public interface OpsPrometheusScraper {

    /**
     * 按请求头与指标过滤集合抓取 Prometheus 文本载荷。
     */
    ScrapeResult scrape(String acceptHeader, Set<String> includedNames);

    /**
     * Prometheus 抓取结果。
     */
    record ScrapeResult(
            int statusCode,
            String contentType,
            byte[] body) {
    }
}
