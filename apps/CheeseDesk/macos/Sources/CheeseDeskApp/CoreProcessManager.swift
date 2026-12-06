import Foundation

/// 负责启动与托管随包内嵌的 Go 核心子进程（Contents/Helpers/cheesecore），并解析 UDS 握手路径。
public final class CoreProcessManager: @unchecked Sendable {
    private var process: Process?
    private var stdinPipe: Pipe?
    private let lock = NSLock()

    public init() {}

    /// 启动 cheesecore helper 并阻塞等待其输出首行 JSON 就绪握手信息。
    public func start() async throws -> String {
        let binURL = try resolveHelperBinary()
        let proc = Process()
        proc.executableURL = binURL
        proc.arguments = ["--parent-stdin"]

        let inPipe = Pipe()
        let outPipe = Pipe()
        let errPipe = Pipe()
        proc.standardInput = inPipe
        proc.standardOutput = outPipe
        proc.standardError = errPipe

        try proc.run()

        lock.withLock {
            self.process = proc
            self.stdinPipe = inPipe
        }

        return try await withCheckedThrowingContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async {
                let handle = outPipe.fileHandleForReading
                var lineData = Data()
                while true {
                    let chunk = handle.readData(ofLength: 1)
                    if chunk.isEmpty { break }
                    if chunk[0] == 0x0A { break }
                    lineData.append(chunk)
                }

                struct ReadyLine: Decodable {
                    let ready: Bool
                    let socket: String
                }
                if let parsed = try? JSONDecoder().decode(ReadyLine.self, from: lineData), parsed.ready, !parsed.socket.isEmpty {
                    continuation.resume(returning: parsed.socket)
                } else {
                    let errData = errPipe.fileHandleForReading.readDataToEndOfFile()
                    let errStr = String(data: errData, encoding: .utf8) ?? "cheesecore 启动失败"
                    continuation.resume(throwing: NSError(
                        domain: "CheeseDeskCore",
                        code: 1,
                        userInfo: [NSLocalizedDescriptionKey: errStr.trimmingCharacters(in: .whitespacesAndNewlines)]
                    ))
                }
            }
        }
    }

    /// 关闭父进程 stdin 管道以触发 cheesecore 优雅退出并清理套接字。
    public func stop() {
        lock.lock()
        let proc = self.process
        let inPipe = self.stdinPipe
        self.process = nil
        self.stdinPipe = nil
        lock.unlock()

        try? inPipe?.fileHandleForWriting.close()
        if let proc, proc.isRunning {
            proc.terminate()
        }
    }

    private func resolveHelperBinary() throws -> URL {
        let fm = FileManager.default
        if let envPath = ProcessInfo.processInfo.environment["CHEESEDESK_CORE_BIN"], !envPath.isEmpty {
            let url = URL(fileURLWithPath: envPath)
            if fm.isExecutableFile(atPath: url.path) { return url }
        }
        let helperInBundle = Bundle.main.bundleURL
            .appendingPathComponent("Contents/Helpers/cheesecore")
        if fm.isExecutableFile(atPath: helperInBundle.path) {
            return helperInBundle
        }
        // 开发态回退：查找工作区 bin/cheesecore
        let cwdHelper = URL(fileURLWithPath: fm.currentDirectoryPath)
            .appendingPathComponent("bin/cheesecore")
        if fm.isExecutableFile(atPath: cwdHelper.path) {
            return cwdHelper
        }
        let parentHelper = URL(fileURLWithPath: fm.currentDirectoryPath)
            .deletingLastPathComponent()
            .appendingPathComponent("bin/cheesecore")
        if fm.isExecutableFile(atPath: parentHelper.path) {
            return parentHelper
        }
        throw NSError(
            domain: "CheeseDeskCore",
            code: 2,
            userInfo: [NSLocalizedDescriptionKey: "未找到 cheesecore 二进制文件，请先运行 task core:build"]
        )
    }
}
