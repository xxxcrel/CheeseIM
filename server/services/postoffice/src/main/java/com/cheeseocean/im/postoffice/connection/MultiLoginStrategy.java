package com.cheeseocean.im.postoffice.connection;

import com.cheeseocean.im.common.api.enums.PlatformType;

import java.util.List;

/**
 * 网关多端登录冲突处理策略（本地策略枚举，不作为持久化或 wire code）。
 *
 * @author xxxcrel
 */
public enum MultiLoginStrategy {

    /**
     * 默认不踢策略 - 允许所有平台同时在线。
     */
    DEFAULT_NOT_KICK(0, "默认不踢", "允许所有平台同时在线，不进行任何连接冲突处理"),

    /**
     * PC和其他策略 - PC端享有特殊权限，不被踢下线。
     */
    PC_AND_OTHER(1, "PC和其他", "PC端享有特殊权限不被踢下线，其他平台按同终端踢下线策略处理"),

    /**
     * 同终端踢下线策略 - 同一平台类型只能有一个连接。
     */
    SAME_TERMINAL_KICK(2, "同终端踢下线", "同一平台类型只能有一个连接，新连接会踢掉旧连接"),

    /**
     * 同类别踢下线策略 - 同一设备类别只能有一个连接。
     */
    SAME_CLASS_KICK(3, "同类别踢下线", "同一设备类别只能有一个连接，移动端、PC端、Web端分别只能有一个");

    private final int code;
    private final String name;
    private final String description;

    MultiLoginStrategy(int code, String name, String description) {
        this.code = code;
        this.name = name;
        this.description = description;
    }

    public int getCode() {
        return code;
    }

    public String getName() {
        return name;
    }

    /**
     * 按策略编码解析对应枚举值，未命中时回退 {@link #DEFAULT_NOT_KICK}。
     */
    public static MultiLoginStrategy fromCode(int code) {
        for (MultiLoginStrategy strategy : values()) {
            if (strategy.code == code) {
                return strategy;
            }
        }
        return DEFAULT_NOT_KICK;
    }

    /**
     * 计算新连接上线时需要踢下线的已有连接集合。
     */
    public List<UserConnection> getConnectionsToKick(
            UserConnection newConnection,
            List<UserConnection> existingConnections) {
        switch (this) {
            case DEFAULT_NOT_KICK:
                return handleDefaultNotKick(newConnection, existingConnections);

            case PC_AND_OTHER:
                return handlePCAndOther(newConnection, existingConnections);

            case SAME_TERMINAL_KICK:
                return handleSameTerminalKick(newConnection, existingConnections);

            case SAME_CLASS_KICK:
                return handleSameClassKick(newConnection, existingConnections);

            default:
                return List.of();
        }
    }

    private List<UserConnection> handleDefaultNotKick(
            UserConnection newConnection,
            List<UserConnection> existingConnections) {
        return List.of();
    }

    private List<UserConnection> handlePCAndOther(
            UserConnection newConnection,
            List<UserConnection> existingConnections) {
        if (isPCPlatform(newConnection.getPlatformType())) {
            return List.of();
        }

        return handleSameTerminalKick(newConnection, existingConnections);
    }

    private List<UserConnection> handleSameTerminalKick(
            UserConnection newConnection,
            List<UserConnection> existingConnections) {
        return existingConnections.stream()
                .filter(conn -> conn.getPlatformType().equals(newConnection.getPlatformType()))
                .toList();
    }

    private List<UserConnection> handleSameClassKick(
            UserConnection newConnection,
            List<UserConnection> existingConnections) {
        PlatformClass newPlatformClass = getPlatformClass(newConnection.getPlatformType());
        return existingConnections.stream()
                .filter(conn -> getPlatformClass(conn.getPlatformType()) == newPlatformClass)
                .toList();
    }

    static String platformClassName(PlatformType platformType) {
        return getPlatformClass(platformType).name();
    }

    private boolean isPCPlatform(PlatformType platformType) {
        return platformType != null && platformType.isPc();
    }

    private static PlatformClass getPlatformClass(PlatformType platformType) {
        if (platformType == null) {
            return PlatformClass.UNKNOWN;
        }
        if (platformType.isMobile()) {
            return PlatformClass.MOBILE;
        }
        if (platformType.isPc()) {
            return PlatformClass.PC;
        }
        if (platformType.isWeb()) {
            return PlatformClass.WEB;
        }
        return PlatformClass.UNKNOWN;
    }

    /** 仅用于本地多端策略分类的内部枚举，不作为持久化或 wire code。 */
    private enum PlatformClass {
        MOBILE,
        PC,
        WEB,
        UNKNOWN
    }

    @Override
    public String toString() {
        return "MultiLoginStrategy{" +
                "code=" + code +
                ", name='" + name + '\'' +
                ", description='" + description + '\'' +
                '}';
    }
}
