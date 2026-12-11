package com.cheeseocean.im.common.core.startup;

import java.util.List;

/**
 * 服务启动摘要信息扩展接口。
 *
 * @author xxxcrel
 */
public interface StartupSummaryContributor {

    List<StartupSummaryItem> contribute();
}
