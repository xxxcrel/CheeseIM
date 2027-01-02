import Foundation

/// 对齐架构文档 §5 的原生移动端客户端协议。
public protocol IMClient: Sendable {
    /// 校验本地归属与离线授权后打开账号库；未验证或过期时拒绝打开。
    func openLocal(_ identity: VerifiedIdentity) async throws
    /// 使用业务代签凭证建立在线连接并核对服务端身份。
    func connect(token: String) async throws
    /// 前台恢复或网络切换后触发增量刷新。
    func resume() async throws
    /// 按复合游标分页读取会话列表。
    func conversations(after: String?, limit: Int) async throws -> ConversationPage
    /// 按窗口读取指定会话消息。
    func messages(in id: String, window: MessageWindow) async throws -> MessagePage
    /// 幂等入队文本消息，返回稳定 `localID`。
    func enqueueText(_ text: String, in id: String, intentID: String) async throws -> String
    /// 幂等入队图片消息，返回稳定 `localID`。
    func enqueueImage(_ file: AccountFile, in id: String, intentID: String) async throws -> String
    /// 提交已读水位边界（保留边界之后的未读）。
    func markRead(in id: String, through seq: Int64) async throws
    /// 订阅当前代际事件流；多订阅者各自拥有有界缓冲。
    func events() async -> AsyncStream<IMEvent>
    /// 主动退出并清理当前会话状态。
    func logout() async throws
    /// 幂等关闭客户端，释放所有等待者与订阅流。
    func close() async
}
