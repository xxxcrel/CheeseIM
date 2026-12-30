package com.cheeseocean.im.infra.ops.netty;

import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnNotWebApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.prometheus.PrometheusMetricsExportAutoConfiguration;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.prometheus.PrometheusOutputFormat;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.prometheus.PrometheusScrapeEndpoint;
import org.springframework.context.annotation.Bean;

import java.nio.charset.StandardCharsets;

/**
 * 仅在非 Web 服务且存在 Prometheus 依赖时装配 {@link OpsPrometheusScraper}，
 * 供 Netty 运维管理端口暴露 {@code /actuator/prometheus}。
 *
 * @author xxxcrel
 */
@AutoConfiguration(after = PrometheusMetricsExportAutoConfiguration.class)
@ConditionalOnNotWebApplication
@ConditionalOnClass({PrometheusMeterRegistry.class, PrometheusScrapeEndpoint.class})
@ConditionalOnProperty(prefix = "cheeseim.ops.agent", name = "enabled", havingValue = "true", matchIfMissing = true)
public class NettyOpsPrometheusAutoConfiguration {

    private static final String DEFAULT_PROMETHEUS_CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";

    @Bean
    @ConditionalOnMissingBean(OpsPrometheusScraper.class)
    public OpsPrometheusScraper opsPrometheusScraper(
            ObjectProvider<PrometheusScrapeEndpoint> scrapeEndpointProvider,
            ObjectProvider<PrometheusMeterRegistry> prometheusRegistryProvider) {
        return (acceptHeader, includedNames) -> {
            PrometheusScrapeEndpoint endpoint = scrapeEndpointProvider.getIfAvailable();
            if (endpoint != null) {
                PrometheusOutputFormat format = resolveOutputFormat(acceptHeader);
                WebEndpointResponse<byte[]> response = endpoint.scrape(format, includedNames);
                byte[] body = response.getBody() == null ? new byte[0] : response.getBody();
                String contentType = format.getProducedMimeType().toString();
                return new OpsPrometheusScraper.ScrapeResult(response.getStatus(), contentType, body);
            }
            PrometheusMeterRegistry registry = prometheusRegistryProvider.getIfAvailable();
            if (registry != null) {
                String contentType = DEFAULT_PROMETHEUS_CONTENT_TYPE;
                String text = includedNames == null
                        ? registry.scrape(contentType)
                        : registry.scrape(contentType, includedNames);
                return new OpsPrometheusScraper.ScrapeResult(
                        200, contentType, text.getBytes(StandardCharsets.UTF_8));
            }
            return new OpsPrometheusScraper.ScrapeResult(
                    404, "application/json; charset=utf-8",
                    "{\"status\":404,\"error\":\"Not Found\"}".getBytes(StandardCharsets.UTF_8));
        };
    }

    private static PrometheusOutputFormat resolveOutputFormat(String acceptHeader) {
        if (acceptHeader != null && acceptHeader.contains("application/openmetrics-text")) {
            return PrometheusOutputFormat.CONTENT_TYPE_OPENMETRICS_100;
        }
        return PrometheusOutputFormat.CONTENT_TYPE_004;
    }
}
