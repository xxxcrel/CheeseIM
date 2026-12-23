package com.cheeseocean.im.common.api.enums;

import lombok.Getter;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 通用错误码枚举。
 *
 * <p>枚举名同时作为稳定英文标识与基础语言包键，{@code desc} 仅用于中文开发说明。</p>
 *
 * @author xxxcrel
 */
@Getter
public enum ErrorCode implements IEnum {
    /** 成功。 */
    SUCCESS(0, "成功", ErrorAction.NONE),
    /** 参数非法。 */
    INVALID_PARAM(1001, "参数非法", ErrorAction.REJECT),
    /** 用户不存在。 */
    USER_NOT_FOUND(1002, "用户不存在", ErrorAction.REJECT),
    /** Token 无效。 */
    TOKEN_INVALID(1003, "Token 无效", ErrorAction.REAUTHENTICATE),
    /** 消息发送失败。 */
    MSG_SEND_FAILED(1004, "消息发送失败", ErrorAction.REJECT),
    /** 系统内部错误。 */
    INTERNAL_ERROR(1005, "系统内部错误", ErrorAction.UNKNOWN),
    /** 请求频率超过服务保护阈值。 */
    RATE_LIMITED(1006, "请求过于频繁", ErrorAction.BACKOFF),
    /** 幂等键已被同一请求使用。 */
    IDEMPOTENCY_CONFLICT(1007, "幂等键对应的请求内容冲突", ErrorAction.REJECT),
    /** 相同幂等请求正在由其它执行者处理。 */
    MESSAGE_IN_PROGRESS(1008, "消息正在处理", ErrorAction.BACKOFF),
    /** 登录身份凭据缺失、无效或已被重放。 */
    AUTHENTICATION_FAILED(1009, "身份认证失败", ErrorAction.REJECT),
    /** 用户已被封禁。 */
    USER_BANNED(1010, "用户已被封禁", ErrorAction.REJECT),
    /** 消息内容命中限制策略。 */
    MSG_CONTENT_BLOCKED(1011, "消息内容命中限制策略", ErrorAction.REJECT),
    /** 通用权限拒绝。 */
    ACCESS_DENIED(1012, "无权执行该操作", ErrorAction.REJECT),
    /** 相同幂等请求已提交，当前无法确认处理状态。 */
    REQUEST_ALREADY_SUBMITTED(1013, "请求已提交，请核对处理结果", ErrorAction.UNKNOWN),
    /** 群不存在。 */
    GROUP_NOT_FOUND(1101, "群不存在", ErrorAction.REJECT),
    /** 群已解散或封禁。 */
    GROUP_UNAVAILABLE(1102, "群当前不可用", ErrorAction.REJECT),
    /** 发送者不是群成员。 */
    GROUP_NOT_MEMBER(1103, "发送者不是群成员", ErrorAction.REJECT),
    /** 发送者处于群禁言状态。 */
    GROUP_MEMBER_MUTED(1104, "发送者处于禁言状态", ErrorAction.REJECT),
    /** 无权执行目标群管理操作。 */
    GROUP_PERMISSION_DENIED(1105, "无权执行该群管理操作", ErrorAction.REJECT),
    /** 已认证主体不属于目标会话，或会话访问关系已失效。 */
    CONVERSATION_ACCESS_DENIED(1201, "无权访问该会话", ErrorAction.REJECT),
    /** 媒体对象不存在。 */
    MEDIA_NOT_FOUND(1301, "媒体对象不存在", ErrorAction.REJECT),
    /** 无权访问目标媒体对象。 */
    MEDIA_ACCESS_DENIED(1302, "无权访问该媒体对象", ErrorAction.REJECT),
    /** 媒体对象当前状态不可用。 */
    MEDIA_UNAVAILABLE(1303, "媒体对象当前状态不可用", ErrorAction.UNKNOWN),
    /** 上传会话不存在或已过期。 */
    MEDIA_UPLOAD_SESSION_NOT_FOUND(1304, "上传会话不存在或已过期", ErrorAction.REJECT),
    /** 上传文件类型、大小或校验不合法。 */
    MEDIA_UPLOAD_INVALID(1305, "上传媒体文件不合法", ErrorAction.REJECT),
    /** 底层对象存储当前不可用。 */
    MEDIA_STORAGE_ERROR(1306, "对象存储服务异常", ErrorAction.BACKOFF),
    /** 上传文件超过当前媒体类型允许的大小上限。 */
    MEDIA_FILE_TOO_LARGE(1307, "上传文件超过大小上限", ErrorAction.REJECT),
    /** 消息超出允许撤回的时间窗口。 */
    MESSAGE_REVOKE_WINDOW_EXPIRED(1501, "消息已超过可撤回时间窗口", ErrorAction.REJECT),
    /** 目标消息不存在。 */
    MESSAGE_NOT_FOUND(1502, "目标消息不存在", ErrorAction.REJECT),
    /** 无权撤回目标消息。 */
    MESSAGE_REVOKE_FORBIDDEN(1503, "无权撤回该消息", ErrorAction.REJECT),
    /** 消息变更操作存在并发冲突，可沿用同一幂等标识重试。 */
    MESSAGE_MUTATION_CONFLICT(1504, "消息变更并发冲突", ErrorAction.BACKOFF),
    /** 长连接尚未完成认证即执行受保护命令。 */
    CONNECTION_NOT_AUTHENTICATED(1701, "连接尚未完成认证", ErrorAction.RECONNECT),
    /** 客户端发送的协议帧超过允许上限。 */
    FRAME_TOO_LARGE(1702, "协议帧大小超过上限", ErrorAction.REJECT),
    /** 网关节点正在排空，需重连至可用节点。 */
    NODE_DRAINING(1703, "节点正在排空", ErrorAction.RECONNECT),
    /** 服务处于维护只读或受控关闭状态。 */
    SERVICE_MAINTENANCE(1901, "服务处于维护状态", ErrorAction.BACKOFF),
    /** 下游依赖缺失或暂时不可用。 */
    SERVICE_UNAVAILABLE(1902, "服务暂时不可用", ErrorAction.BACKOFF);

    private static final Map<Integer, ErrorCode> CODE_MAP;

    static {
        Map<Integer, ErrorCode> map = new HashMap<>();
        for (ErrorCode value : values()) {
            if (value.action == null) {
                throw new IllegalStateException("ErrorCode action must not be null: " + value.name());
            }
            ErrorCode previous = map.put(value.code, value);
            if (previous != null) {
                throw new IllegalStateException("Duplicate ErrorCode code: " + value.code);
            }
        }
        CODE_MAP = Map.copyOf(map);
    }

    private final int code;
    private final String desc;
    private final ErrorAction action;

    ErrorCode(int code, String desc, ErrorAction action) {
        this.code = code;
        this.desc = desc;
        this.action = action;
    }

    /**
     * 按数字编码严格反查错误码，未知编码抛出异常。
     */
    public static ErrorCode fromCode(int code) {
        ErrorCode found = CODE_MAP.get(code);
        if (found == null) {
            throw new IllegalArgumentException("Unknown ErrorCode code: " + code);
        }
        return found;
    }

    /**
     * 按数字编码安全查找错误码，未知编码返回空。
     */
    public static Optional<ErrorCode> findByCode(int code) {
        return Optional.ofNullable(CODE_MAP.get(code));
    }

    /**
     * 按数字编码解析默认恢复动作，未知编码返回 {@link ErrorAction#UNKNOWN}。
     */
    public static ErrorAction actionOf(int code) {
        ErrorCode found = CODE_MAP.get(code);
        return found != null ? found.action : ErrorAction.UNKNOWN;
    }
}
