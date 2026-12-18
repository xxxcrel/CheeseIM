package com.cheeseocean.im.common.api.enums;

/**
 * CheeseIM 服务端可运维模块枚举。
 *
 * <p>显式映射短模块键、{@code spring.application.name} 与默认管理端口，
 * 避免直接截取应用名或硬编码端口区间。</p>
 *
 * @author xxxcrel
 */
public enum OpsModuleEnum {

    POSTDESK(1, "postdesk", "cheese-im-postdesk", 19079, "前台柜台（HTTP/S2S）"),
    POSTOFFICE(2, "postoffice", "cheese-im-postoffice", 19080, "邮局大厅（TCP/WS 网关）"),
    POSTMASTER(3, "postmaster", "cheese-im-postmaster", 19081, "邮局局长（定序/历史/扩散）"),
    POSTBOX(4, "postbox", "cheese-im-postbox", 19082, "信箱（离线推送）"),
    POSTMAN(5, "postman", "cheese-im-postman", 19083, "邮递员（内网直推）"),
    POSTBOOK(6, "postbook", "cheese-im-postbook", 19085, "名录账簿（用户/群/会话）"),
    POSTDEPOT(7, "postdepot", "cheese-im-postdepot", 19086, "包裹仓（富媒体存储）"),
    ALL_IN_ONE(8, "all", "cheese-im-all-in-one", 19079, "单机联调全量进程");

    private final int code;
    private final String moduleKey;
    private final String applicationName;
    private final int defaultManagementPort;
    private final String desc;

    OpsModuleEnum(int code, String moduleKey, String applicationName, int defaultManagementPort, String desc) {
        this.code = code;
        this.moduleKey = moduleKey;
        this.applicationName = applicationName;
        this.defaultManagementPort = defaultManagementPort;
        this.desc = desc;
    }

    public int getCode() {
        return code;
    }

    public String getModuleKey() {
        return moduleKey;
    }

    public String getApplicationName() {
        return applicationName;
    }

    public int getDefaultManagementPort() {
        return defaultManagementPort;
    }

    public String getDesc() {
        return desc;
    }

    public static OpsModuleEnum fromCode(int code) {
        for (OpsModuleEnum value : values()) {
            if (value.code == code) {
                return value;
            }
        }
        throw new IllegalArgumentException("Unknown OpsModuleEnum code: " + code);
    }

    public static OpsModuleEnum fromModuleKey(String moduleKey) {
        if (moduleKey == null || moduleKey.isBlank()) {
            return ALL_IN_ONE;
        }
        String normalized = moduleKey.trim().toLowerCase();
        for (OpsModuleEnum value : values()) {
            if (value.moduleKey.equals(normalized)) {
                return value;
            }
        }
        throw new IllegalArgumentException("Unknown OpsModuleEnum moduleKey: " + moduleKey);
    }

    public static OpsModuleEnum fromApplicationName(String applicationName) {
        if (applicationName == null || applicationName.isBlank()) {
            return ALL_IN_ONE;
        }
        String normalized = applicationName.trim().toLowerCase();
        for (OpsModuleEnum value : values()) {
            if (value.applicationName.equals(normalized) || value.moduleKey.equals(normalized)) {
                return value;
            }
        }
        return ALL_IN_ONE;
    }
}
