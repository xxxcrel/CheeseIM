import Foundation

/// 对齐 `contracts/errors/error-codes.json` 的错误恢复动作语义。
public enum IMErrorAction: String, Sendable, Codable, Equatable {
    case none = "NONE"
    case reject = "REJECT"
    case reauthenticate = "REAUTHENTICATE"
    case backoff = "BACKOFF"
    case reconnect = "RECONNECT"
    case resync = "RESYNC"
    case unknown = "UNKNOWN"
}

/// 跨语言公共错误码及本地客户端错误码。
public enum IMErrorCode: Int, Sendable, Codable, Equatable {
    case success = 0
    case invalidParam = 1001
    case userNotFound = 1002
    case tokenInvalid = 1003
    case msgSendFailed = 1004
    case internalError = 1005
    case rateLimited = 1006
    case idempotencyConflict = 1007
    case messageInProgress = 1008
    case authenticationFailed = 1009
    case userBanned = 1010
    case msgContentBlocked = 1011
    case accessDenied = 1012
    case requestAlreadySubmitted = 1013
    case groupNotFound = 1101
    case groupUnavailable = 1102
    case groupNotMember = 1103
    case groupMemberMuted = 1104
    case groupPermissionDenied = 1105
    case conversationAccessDenied = 1201
    case mediaNotFound = 1301
    case mediaAccessDenied = 1302
    case mediaUnavailable = 1303
    case mediaUploadSessionNotFound = 1304
    case mediaUploadInvalid = 1305
    case mediaStorageError = 1306
    case mediaFileTooLarge = 1307
    case messageRevokeWindowExpired = 1501
    case messageNotFound = 1502
    case messageRevokeForbidden = 1503
    case messageMutationConflict = 1504
    case connectionNotAuthenticated = 1701
    case frameTooLarge = 1702
    case nodeDraining = 1703
    case serviceMaintenance = 1901
    case serviceUnavailable = 1902

    // 本地 SDK / 桥接边界错误（负值避免与公共错误码冲突）。
    case localOffline = -1001
    case localLocked = -1002
    case localIdentityMismatch = -1003
    case localIdentityExpired = -1004
    case localBridgeBusy = -1005
    case localClientClosed = -1006
    case localProtocolIncompatible = -1007
    case localStorageFailure = -1008
    case localCancelled = -1009
    case localSendOutcomeUnknown = -1010

    /// 对应 `contracts/errors/error-codes.json` 的默认恢复动作。
    public var defaultAction: IMErrorAction {
        switch self {
        case .success:
            return .none
        case .tokenInvalid, .localLocked, .localIdentityExpired:
            return .reauthenticate
        case .rateLimited, .messageInProgress, .mediaStorageError,
             .messageMutationConflict, .serviceMaintenance, .serviceUnavailable,
             .localBridgeBusy:
            return .backoff
        case .connectionNotAuthenticated, .nodeDraining:
            return .reconnect
        case .internalError, .requestAlreadySubmitted, .mediaUnavailable,
             .localSendOutcomeUnknown:
            return .unknown
        case .localOffline, .localCancelled:
            return .none
        default:
            return .reject
        }
    }
}

/// 跨桥与 SDK 统一错误模型；未知错误码保留原始整数值并停止自动重发。
public struct IMError: Error, Sendable, Codable, Equatable {
    public let code: Int
    public let action: IMErrorAction
    public let message: String
    public let requestID: String?
    public let retryAfter: TimeInterval?
    public let httpStatus: Int?

    public init(
        code: Int,
        action: IMErrorAction,
        message: String,
        requestID: String? = nil,
        retryAfter: TimeInterval? = nil,
        httpStatus: Int? = nil
    ) {
        self.code = code
        self.action = action
        self.message = message
        self.requestID = requestID
        self.retryAfter = retryAfter
        self.httpStatus = httpStatus
    }

    public init(
        _ knownCode: IMErrorCode,
        message: String,
        action: IMErrorAction? = nil,
        requestID: String? = nil,
        retryAfter: TimeInterval? = nil,
        httpStatus: Int? = nil
    ) {
        self.init(
            code: knownCode.rawValue,
            action: action ?? knownCode.defaultAction,
            message: message,
            requestID: requestID,
            retryAfter: retryAfter,
            httpStatus: httpStatus
        )
    }

    /// 根据原始错误码构建错误对象；未知码映射为 `.unknown`，不触发自动重发。
    public static func fromRawCode(
        _ rawCode: Int,
        message: String,
        requestID: String? = nil,
        retryAfter: TimeInterval? = nil,
        httpStatus: Int? = nil
    ) -> IMError {
        let action = IMErrorCode(rawValue: rawCode)?.defaultAction ?? .unknown
        return IMError(
            code: rawCode,
            action: action,
            message: message,
            requestID: requestID,
            retryAfter: retryAfter,
            httpStatus: httpStatus
        )
    }
}

extension IMError: LocalizedError {
    public var errorDescription: String? {
        message
    }
}
