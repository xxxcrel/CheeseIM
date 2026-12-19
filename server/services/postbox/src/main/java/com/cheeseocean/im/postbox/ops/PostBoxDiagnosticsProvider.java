package com.cheeseocean.im.postbox.ops;

import com.cheeseocean.im.common.core.ops.OpsDiagnosticsProvider;
import com.cheeseocean.im.postbox.service.impl.DeviceTokenServiceImpl;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code postbox} 只读离线推送设备 Token 诊断提供者（Token 一律脱敏掩码展示）。
 *
 * @author xxxcrel
 */
@Component
public class PostBoxDiagnosticsProvider implements OpsDiagnosticsProvider {

    private final DeviceTokenServiceImpl deviceTokenService;

    public PostBoxDiagnosticsProvider(ObjectProvider<DeviceTokenServiceImpl> deviceTokenServiceProvider) {
        this.deviceTokenService = deviceTokenServiceProvider.getIfAvailable();
    }

    @Override
    public Map<String, Object> diagnoseUser(String userId) {
        if (deviceTokenService == null) {
            return Map.of();
        }
        List<DeviceTokenServiceImpl.DeviceTokenEntry> entries = deviceTokenService.getUserDeviceTokenEntries(userId);
        List<Map<String, Object>> views = new ArrayList<>(entries.size());
        for (DeviceTokenServiceImpl.DeviceTokenEntry entry : entries) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("platformId", entry.platformId());
            item.put("vendor", entry.vendor());
            item.put("maskedToken", maskToken(entry.deviceToken()));
            views.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pushDeviceCount", views.size());
        out.put("pushDevices", views);
        return out;
    }

    private static String maskToken(String token) {
        if (token == null || token.isBlank()) {
            return "";
        }
        if (token.length() <= 8) {
            return "****";
        }
        return token.substring(0, 4) + "***" + token.substring(token.length() - 4);
    }
}
