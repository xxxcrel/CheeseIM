import { useState } from "react";
import { LogOut, RefreshCw, ShieldAlert, Terminal } from "lucide-react";
import { useWebStore } from "../store/webStore";
import { ReceiveOption, type DensityMode, type SendKeyMode, type ThemeMode, type WallpaperMode } from "../types/im";

export function SettingsPane() {
  const session = useWebStore((s) => s.session);
  const preferences = useWebStore((s) => s.preferences);
  const updatePreferences = useWebStore((s) => s.updatePreferences);
  const userReceiveOpt = useWebStore((s) => s.userReceiveOpt);
  const updateUserReceiveOpt = useWebStore((s) => s.updateUserReceiveOpt);
  const updateNickname = useWebStore((s) => s.updateNickname);
  const kickoffDevice = useWebStore((s) => s.kickoffDevice);
  const kickoffAllDevices = useWebStore((s) => s.kickoffAllDevices);
  const logout = useWebStore((s) => s.logout);
  const reconnect = useWebStore((s) => s.reconnect);
  const getDiagnostics = useWebStore((s) => s.getDiagnostics);
  const showToast = useWebStore((s) => s.showToast);

  // 订阅实时诊断字段触发刷新
  useWebStore((s) => s.connectionState);
  useWebStore((s) => s.latencyMs);
  useWebStore((s) => s.reconnectAttempts);

  const [nicknameInput, setNicknameInput] = useState(session?.nickname || "");
  const [kickDeviceId, setKickDeviceId] = useState("");
  const [busy, setBusy] = useState(false);

  const diag = getDiagnostics();

  const handleSaveNickname = async () => {
    if (!nicknameInput.trim()) return;
    setBusy(true);
    try {
      await updateNickname(nicknameInput);
    } catch (err) {
      showToast("error", err instanceof Error ? err.message : "更新昵称失败");
    } finally {
      setBusy(false);
    }
  };

  const handleKickDevice = async () => {
    if (!kickDeviceId.trim()) return;
    setBusy(true);
    try {
      await kickoffDevice(kickDeviceId);
      setKickDeviceId("");
    } catch (err) {
      showToast("error", err instanceof Error ? err.message : "踢设备下线失败");
    } finally {
      setBusy(false);
    }
  };

  return (
    <main className="flex-1 h-full overflow-y-auto p-6" style={{ background: "var(--bg-canvas)" }}>
      <div className="max-w-2xl mx-auto space-y-6">
        <div>
          <h1 className="text-base font-semibold m-0">工作台设置</h1>
          <p className="text-xs mt-1 m-0" style={{ color: "var(--ink-secondary)" }}>
            外观偏好、消息接收策略、多端设备安全与网关实时诊断。
          </p>
        </div>

        {/* 外观与交互 */}
        <section
          className="rounded-[8px] p-4 space-y-4"
          style={{ background: "var(--bg-sidebar)", border: "1px solid var(--border-hairline)" }}
        >
          <h2 className="text-xs font-semibold m-0">外观与交互</h2>

          <div className="flex items-center justify-between gap-4">
            <span className="text-xs" style={{ color: "var(--ink-secondary)" }}>主题</span>
            <div className="flex gap-1">
              {(
                [
                  { id: "light", label: "浅色" },
                  { id: "dark", label: "深色" },
                  { id: "system", label: "跟随系统" },
                ] as Array<{ id: ThemeMode; label: string }>
              ).map((item) => (
                <button
                  key={item.id}
                  type="button"
                  onClick={() => updatePreferences({ theme: item.id })}
                  className="px-2.5 py-1 rounded-[6px] text-xs cursor-pointer"
                  style={{
                    background:
                      preferences.theme === item.id ? "var(--accent-soft)" : "var(--bg-canvas)",
                    color: preferences.theme === item.id ? "var(--accent)" : "var(--ink-secondary)",
                    border: `1px solid ${
                      preferences.theme === item.id ? "var(--accent)" : "var(--border-hairline)"
                    }`,
                  }}
                >
                  {item.label}
                </button>
              ))}
            </div>
          </div>

          <div className="flex items-center justify-between gap-4">
            <span className="text-xs" style={{ color: "var(--ink-secondary)" }}>舞台背景</span>
            <div className="flex gap-1">
              {(
                [
                  { id: "mist", label: "晨雾山影" },
                  { id: "solid", label: "纯色极简" },
                ] as Array<{ id: WallpaperMode; label: string }>
              ).map((item) => (
                <button
                  key={item.id}
                  type="button"
                  onClick={() => updatePreferences({ wallpaper: item.id })}
                  className="px-2.5 py-1 rounded-[6px] text-xs cursor-pointer"
                  style={{
                    background:
                      preferences.wallpaper === item.id ? "var(--accent-soft)" : "var(--bg-canvas)",
                    color: preferences.wallpaper === item.id ? "var(--accent)" : "var(--ink-secondary)",
                    border: `1px solid ${
                      preferences.wallpaper === item.id ? "var(--accent)" : "var(--border-hairline)"
                    }`,
                  }}
                >
                  {item.label}
                </button>
              ))}
            </div>
          </div>

          <div className="flex items-center justify-between gap-4">
            <span className="text-xs" style={{ color: "var(--ink-secondary)" }}>列表与消息密度</span>
            <div className="flex gap-1">
              {(
                [
                  { id: "comfortable", label: "舒适" },
                  { id: "compact", label: "紧凑" },
                ] as Array<{ id: DensityMode; label: string }>
              ).map((item) => (
                <button
                  key={item.id}
                  type="button"
                  onClick={() => updatePreferences({ density: item.id })}
                  className="px-2.5 py-1 rounded-[6px] text-xs cursor-pointer"
                  style={{
                    background:
                      preferences.density === item.id ? "var(--accent-soft)" : "var(--bg-canvas)",
                    color:
                      preferences.density === item.id ? "var(--accent)" : "var(--ink-secondary)",
                    border: `1px solid ${
                      preferences.density === item.id ? "var(--accent)" : "var(--border-hairline)"
                    }`,
                  }}
                >
                  {item.label}
                </button>
              ))}
            </div>
          </div>

          <div className="flex items-center justify-between gap-4">
            <span className="text-xs" style={{ color: "var(--ink-secondary)" }}>发送快捷键</span>
            <div className="flex gap-1">
              {(
                [
                  { id: "enter", label: "Enter 发送" },
                  { id: "mod+enter", label: "⌘/Ctrl+Enter" },
                ] as Array<{ id: SendKeyMode; label: string }>
              ).map((item) => (
                <button
                  key={item.id}
                  type="button"
                  onClick={() => updatePreferences({ sendKey: item.id })}
                  className="px-2.5 py-1 rounded-[6px] text-xs cursor-pointer"
                  style={{
                    background:
                      preferences.sendKey === item.id ? "var(--accent-soft)" : "var(--bg-canvas)",
                    color:
                      preferences.sendKey === item.id ? "var(--accent)" : "var(--ink-secondary)",
                    border: `1px solid ${
                      preferences.sendKey === item.id ? "var(--accent)" : "var(--border-hairline)"
                    }`,
                  }}
                >
                  {item.label}
                </button>
              ))}
            </div>
          </div>

          <div className="flex items-center justify-between gap-4">
            <span className="text-xs" style={{ color: "var(--ink-secondary)" }}>新消息轻提示音</span>
            <input
              type="checkbox"
              checked={preferences.soundEnabled}
              onChange={(e) => updatePreferences({ soundEnabled: e.target.checked })}
            />
          </div>
        </section>

        {/* 账号与全局接收策略 */}
        <section
          className="rounded-[8px] p-4 space-y-4"
          style={{ background: "var(--bg-sidebar)", border: "1px solid var(--border-hairline)" }}
        >
          <h2 className="text-xs font-semibold m-0">账号与全局接收选项</h2>

          <div className="flex items-center gap-2">
            <input
              className="editorial-input flex-1"
              value={nicknameInput}
              onChange={(e) => setNicknameInput(e.target.value)}
              placeholder="修改昵称（本地 S2S 模式）"
            />
            <button
              type="button"
              disabled={busy || !nicknameInput.trim()}
              onClick={() => void handleSaveNickname()}
              className="editorial-btn-secondary text-xs shrink-0"
            >
              更新昵称
            </button>
          </div>

          <div className="flex items-center justify-between gap-4">
            <span className="text-xs" style={{ color: "var(--ink-secondary)" }}>全局消息接收选项</span>
            <div className="flex gap-1">
              {[
                { opt: ReceiveOption.RECEIVE, label: "正常接收" },
                { opt: ReceiveOption.DO_NOT_DISTURB, label: "全局勿扰" },
                { opt: ReceiveOption.BLOCK, label: "全局屏蔽" },
              ].map((item) => (
                <button
                  key={item.opt}
                  type="button"
                  onClick={() => void updateUserReceiveOpt(item.opt)}
                  className="px-2.5 py-1 rounded-[6px] text-xs cursor-pointer"
                  style={{
                    background:
                      userReceiveOpt === item.opt ? "var(--accent-soft)" : "var(--bg-canvas)",
                    color: userReceiveOpt === item.opt ? "var(--accent)" : "var(--ink-secondary)",
                    border: `1px solid ${
                      userReceiveOpt === item.opt ? "var(--accent)" : "var(--border-hairline)"
                    }`,
                  }}
                >
                  {item.label}
                </button>
              ))}
            </div>
          </div>
        </section>

        {/* 多端会话安全 */}
        <section
          className="rounded-[8px] p-4 space-y-3"
          style={{ background: "var(--bg-sidebar)", border: "1px solid var(--border-hairline)" }}
        >
          <h2 className="text-xs font-semibold m-0 flex items-center gap-1.5">
            <ShieldAlert size={14} />
            多端设备与会话安全
          </h2>

          <div className="flex items-center gap-2">
            <input
              className="editorial-input font-mono-tabular flex-1"
              value={kickDeviceId}
              onChange={(e) => setKickDeviceId(e.target.value)}
              placeholder="输入要踢下线的 Device ID"
            />
            <button
              type="button"
              disabled={busy || !kickDeviceId.trim()}
              onClick={() => void handleKickDevice()}
              className="editorial-btn-secondary text-xs shrink-0"
            >
              踢出设备
            </button>
          </div>

          <div className="flex items-center gap-2 pt-1">
            <button
              type="button"
              onClick={() => void kickoffAllDevices()}
              className="editorial-btn-danger text-xs"
            >
              强制全端下线
            </button>
            <button
              type="button"
              onClick={() => void logout(true)}
              className="editorial-btn-secondary text-xs"
            >
              <LogOut size={13} />
              退出当前登录
            </button>
          </div>
        </section>

        {/* 网关实时诊断 */}
        <section
          className="rounded-[8px] p-4 space-y-3"
          style={{ background: "var(--bg-sidebar)", border: "1px solid var(--border-hairline)" }}
        >
          <div className="flex items-center justify-between">
            <h2 className="text-xs font-semibold m-0 flex items-center gap-1.5">
              <Terminal size={14} />
              连接与同步诊断
            </h2>
            <button
              type="button"
              onClick={() => reconnect()}
              className="editorial-btn-secondary text-xs py-1"
            >
              <RefreshCw size={12} />
              重连网关
            </button>
          </div>

          <div
            className="rounded-[6px] p-3 grid grid-cols-2 gap-y-2 gap-x-4 text-xs font-mono-tabular"
            style={{ background: "var(--bg-canvas)", border: "1px solid var(--border-hairline)" }}
          >
            <div>
              <span style={{ color: "var(--ink-tertiary)" }}>WS State: </span>
              <span>{diag.connectionState}</span>
            </div>
            <div>
              <span style={{ color: "var(--ink-tertiary)" }}>Latency: </span>
              <span>{diag.latencyMs !== null ? `${diag.latencyMs} ms` : "--"}</span>
            </div>
            <div className="col-span-2 truncate">
              <span style={{ color: "var(--ink-tertiary)" }}>WS Endpoint: </span>
              <span>{diag.wsUrl}</span>
            </div>
            <div className="col-span-2 truncate">
              <span style={{ color: "var(--ink-tertiary)" }}>HTTP API: </span>
              <span>{diag.apiBaseUrl}</span>
            </div>
            <div>
              <span style={{ color: "var(--ink-tertiary)" }}>User ID: </span>
              <span>{diag.userId}</span>
            </div>
            <div>
              <span style={{ color: "var(--ink-tertiary)" }}>Device ID: </span>
              <span>{diag.deviceId}</span>
            </div>
            <div>
              <span style={{ color: "var(--ink-tertiary)" }}>Conversations: </span>
              <span>{diag.conversationCount}</span>
            </div>
            <div>
              <span style={{ color: "var(--ink-tertiary)" }}>Cached Msgs: </span>
              <span>{diag.cachedMessageCount}</span>
            </div>
            <div>
              <span style={{ color: "var(--ink-tertiary)" }}>Ctrl Cursor: </span>
              <span>{diag.controlEventCursor}</span>
            </div>
            <div>
              <span style={{ color: "var(--ink-tertiary)" }}>Reconnects: </span>
              <span>{diag.reconnectAttempts}</span>
            </div>
          </div>
        </section>
      </div>
    </main>
  );
}
