import Foundation

/// 历史登录账号记录。
struct LoginHistoryRecord: Codable, Identifiable, Equatable, Sendable {
    var id: String { phone }
    let phone: String
    var rememberPassword: Bool
    var savedPassword: String?
    var lastLoginAt: Date
}

/// 本地登录历史与密码记忆存储（0600 私有文件，随 `CHEESEDESK_DATA_DIR` 隔离）。
@MainActor
final class LoginHistoryStore {
    private let fileURL: URL

    init() {
        let env = ProcessInfo.processInfo.environment
        let baseDir: URL
        if let customDir = env["CHEESEDESK_DATA_DIR"], !customDir.isEmpty {
            baseDir = URL(fileURLWithPath: customDir, isDirectory: true)
        } else {
            let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
                ?? URL(fileURLWithPath: NSHomeDirectory(), isDirectory: true)
            baseDir = appSupport.appendingPathComponent("CheeseDesk", isDirectory: true)
        }
        self.fileURL = baseDir.appendingPathComponent("login_history.json")
    }

    /// 读取按最近登录时间降序排列的历史账号列表。
    func load() -> [LoginHistoryRecord] {
        guard let data = try? Data(contentsOf: fileURL) else {
            return []
        }
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .iso8601
        guard let records = try? decoder.decode([LoginHistoryRecord].self, from: data) else {
            return []
        }
        return records.sorted { $0.lastLoginAt > $1.lastLoginAt }
    }

    /// 记录一次成功登录，按 `rememberPassword` 决定是否保存密码。
    @discardableResult
    func recordLogin(phone: String, password: String, rememberPassword: Bool) -> [LoginHistoryRecord] {
        let normalized = phone.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !normalized.isEmpty else { return load() }

        var records = load().filter { $0.phone != normalized }
        let entry = LoginHistoryRecord(
            phone: normalized,
            rememberPassword: rememberPassword,
            savedPassword: rememberPassword ? password : nil,
            lastLoginAt: Date()
        )
        records.insert(entry, at: 0)
        if records.count > 10 {
            records = Array(records.prefix(10))
        }
        save(records)
        return records
    }

    /// 删除单条历史登录记录。
    @discardableResult
    func remove(phone: String) -> [LoginHistoryRecord] {
        let records = load().filter { $0.phone != phone }
        save(records)
        return records
    }

    private func save(_ records: [LoginHistoryRecord]) {
        let dir = fileURL.deletingLastPathComponent()
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)

        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        encoder.dateEncodingStrategy = .iso8601
        guard let data = try? encoder.encode(records) else { return }

        try? data.write(to: fileURL, options: .atomic)
        try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: fileURL.path)
    }
}
