import Foundation

/// 经业务服务端代签并确认的账号身份，用于本地库归属核对与离线解锁。
public struct VerifiedIdentity: Sendable, Codable, Equatable, Hashable {
    /// 部署环境标识（例如 dev / staging / prod）。
    public let env: String
    /// 业务应用标识。
    public let appID: String
    /// 经服务端核实的用户 ID。
    public let userID: String
    /// 稳定安装设备 ID，须与令牌签发值一致。
    public let deviceID: String
    /// 平台标识（iOS 1、Android 2）。
    public let platformID: Int
    /// 本地离线访问授权截止时间；过期或缺失时拒绝离线解锁。
    public let offlineAuthorizedUntil: Date?
    /// 是否已处于退出或强退状态；为 true 时禁止离线打开。
    public let isLoggedOut: Bool
    /// 当前会话令牌（可选，仅联网恢复时使用）。
    public let sessionEpoch: Int64

    public init(
        env: String,
        appID: String,
        userID: String,
        deviceID: String,
        platformID: Int = 1,
        offlineAuthorizedUntil: Date?,
        isLoggedOut: Bool = false,
        sessionEpoch: Int64 = 1
    ) {
        self.env = env
        self.appID = appID
        self.userID = userID
        self.deviceID = deviceID
        self.platformID = platformID
        self.offlineAuthorizedUntil = offlineAuthorizedUntil
        self.isLoggedOut = isLoggedOut
        self.sessionEpoch = sessionEpoch
    }

    /// 校验身份是否满足本地离线解锁条件。
    public func isOfflineValid(at now: Date = Date()) -> Bool {
        guard !env.isEmpty,
              !appID.isEmpty,
              !userID.isEmpty,
              !deviceID.isEmpty,
              !isLoggedOut,
              let deadline = offlineAuthorizedUntil else {
            return false
        }
        return deadline > now
    }

    /// 账号级目录与本地数据库归属键。
    public var accountScopeKey: String {
        "\(env)|\(appID)|\(userID)|\(deviceID)"
    }
}

/// 账号目录内的受保护文件引用，仅传递相对路径与校验元数据。
public struct AccountFile: Sendable, Codable, Equatable, Hashable {
    /// 相对当前账号持久目录的路径。
    public let relativePath: String
    /// 文件 MIME 类型（例如 image/jpeg）。
    public let mimeType: String
    /// 实际字节数。
    public let byteSize: Int64
    /// 内容 SHA-256 十六进制摘要。
    public let sha256: String
    /// 图像宽度（像素）。
    public let width: Int?
    /// 图像高度（像素）。
    public let height: Int?

    public init(
        relativePath: String,
        mimeType: String,
        byteSize: Int64,
        sha256: String,
        width: Int? = nil,
        height: Int? = nil
    ) {
        self.relativePath = relativePath
        self.mimeType = mimeType
        self.byteSize = byteSize
        self.sha256 = sha256
        self.width = width
        self.height = height
    }
}

/// 客户端连接与恢复状态。
public enum ConnectionState: String, Sendable, Codable, Equatable {
    case locked
    case localOnly
    case connecting
    case online
    case reconnecting
    case loggedOut
    case closed
}
