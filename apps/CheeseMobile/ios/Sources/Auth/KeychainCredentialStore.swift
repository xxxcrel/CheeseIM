import CheeseIMSDK
import Foundation
import Security

/// 基于 iOS Keychain 的账号凭据与离线授权存储。
/// 按 `env|appID|userID|deviceID` 隔离账号目录，数据库与附件排除 iCloud 备份。
public final class KeychainCredentialStore: Sendable {
    public struct StoredCredential: Sendable, Codable, Equatable {
        public let identity: VerifiedIdentity
        public let token: String
        public let savedAt: Date

        public init(identity: VerifiedIdentity, token: String, savedAt: Date = Date()) {
            self.identity = identity
            self.token = token
            self.savedAt = savedAt
        }
    }

    private let service: String
    private let activeAccountKey = "active_account_scope"

    public init(service: String = "com.cheeseim.mobile.credentials") {
        self.service = service
    }

    /// 保存当前账号凭据并更新活动账号索引。
    public func save(_ credential: StoredCredential) throws {
        let data = try JSONEncoder().encode(credential)
        try writeKeychain(account: credential.identity.accountScopeKey, data: data)
        if let keyData = credential.identity.accountScopeKey.data(using: .utf8) {
            try writeKeychain(account: activeAccountKey, data: keyData)
        }
    }

    /// 读取当前活动账号凭据。
    public func loadActive() -> StoredCredential? {
        guard let keyData = readKeychain(account: activeAccountKey),
              let scopeKey = String(data: keyData, encoding: .utf8),
              let data = readKeychain(account: scopeKey) else {
            return nil
        }
        return try? JSONDecoder().decode(StoredCredential.self, from: data)
    }

    /// 校验当前保存的身份是否允许离线解锁。
    public func canUnlockOffline(at now: Date = Date()) -> Bool {
        guard let credential = loadActive() else { return false }
        return credential.identity.isOfflineValid(at: now)
    }

    /// 撤销指定账号的自动登录资格与离线访问权限。
    public func revoke(accountScopeKey: String) {
        deleteKeychain(account: accountScopeKey)
        if let keyData = readKeychain(account: activeAccountKey),
           String(data: keyData, encoding: .utf8) == accountScopeKey {
            deleteKeychain(account: activeAccountKey)
        }
    }

    /// 解析并确保当前账号专属数据目录存在，并排除系统备份。
    public func accountDirectory(for identity: VerifiedIdentity) throws -> URL {
        let base = try FileManager.default.url(
            for: .applicationSupportDirectory,
            in: .userDomainMask,
            appropriateFor: nil,
            create: true
        )
        let safeFolder = identity.accountScopeKey
            .replacingOccurrences(of: "|", with: "_")
            .replacingOccurrences(of: "/", with: "_")
        var dir = base
            .appendingPathComponent("CheeseIMAccounts", isDirectory: true)
            .appendingPathComponent(safeFolder, isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try dir.setResourceValues(values)
        return dir
    }

    /// 删除指定账号的本地目录与凭据。
    public func wipeLocalData(for identity: VerifiedIdentity) throws {
        revoke(accountScopeKey: identity.accountScopeKey)
        let dir = try accountDirectory(for: identity)
        if FileManager.default.fileExists(atPath: dir.path) {
            try FileManager.default.removeItem(at: dir)
        }
    }

    private func writeKeychain(account: String, data: Data) throws {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        SecItemDelete(query as CFDictionary)
        var attributes = query
        attributes[kSecValueData as String] = data
        attributes[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        let status = SecItemAdd(attributes as CFDictionary, nil)
        guard status == errSecSuccess else {
            throw IMError(.localStorageFailure, message: "Keychain 写入失败: \(status)")
        }
    }

    private func readKeychain(account: String) -> Data? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var result: AnyObject?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        guard status == errSecSuccess else { return nil }
        return result as? Data
    }

    private func deleteKeychain(account: String) {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        SecItemDelete(query as CFDictionary)
    }
}
