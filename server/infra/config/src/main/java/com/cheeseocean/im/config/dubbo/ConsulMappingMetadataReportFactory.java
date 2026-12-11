package com.cheeseocean.im.config.dubbo;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.metadata.report.MetadataReport;
import org.apache.dubbo.metadata.report.support.AbstractMetadataReportFactory;

/**
 * 创建支持 ServiceAppMapping 的 Consul 元数据中心客户端。
 *
 * @author xxxcrel
 */
public class ConsulMappingMetadataReportFactory extends AbstractMetadataReportFactory {

    @Override
    protected MetadataReport createMetadataReport(URL url) {
        return new ConsulMappingMetadataReport(url);
    }
}
