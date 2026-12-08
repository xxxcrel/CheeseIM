import { useEffect, useState } from "react";
import {
  Bell,
  LogOut,
  Palette,
  RefreshCw,
  ShieldAlert,
  Terminal,
  User,
} from "lucide-react";
import { useIMPlatform, useIMStore } from "../context/IMStoreContext";
import {
  ReceiveOption,
  type DensityMode,
  type SendKeyMode,
  type ThemeMode,
} from "../types/im";
import { Avatar } from "./ui/Avatar";
import { WallpaperSettingsSection } from "./WallpaperSettingsSection";

type SettingsSection = "appearance" | "messaging" | "account" | "security" | "diagnostics";

interface SectionNavItem {
  id: SettingsSection;
  label: string;
  desc: string;
  icon: typeof Palette;
}

/**
 * 统一分栏设置视图：左侧 300px 栏目目录，右侧分卡片配置项；
 * 平台独有项（Web 舞台壁纸 / 桌面端系统通知与托盘释放 WebView）经 IMPlatformConfig 按需挂载。
 */
export function SettingsPane() {
  const platform = useIMPlatform();
  const session = useIMStore((s) => s.session);
  const preferences = useIMStore((s) => s.preferences);
  const updatePreferences = useIMStore((s) => s.updatePreferences);
  const userReceiveOpt = useIMStore((s) => s.userReceiveOpt);
  const updateUserReceiveOpt = useIMStore((s) => s.updateUserReceiveOpt);
  const updateNickname = useIMStore((s) => s.updateNickname);
  const kickoffDevice = useIMStore((s) => s.kickoffDevice);
  const kickoffAllDevices = useIMStore((s) => s.kickoffAllDevices);
  const logout = useIMStore((s) => s.logout);
  const reconnect = useIMStore((s) => s.reconnect);
  const getUIDiagnostics = useIMStore((s) => s.getUIDiagnostics);
  const refreshDiagnostics = useIMStore((s) => s.refreshDiagnostics);
  const showToast = useIMStore((s) => s.showToast);

  useIMStore((s) => s.connectionState);
  useIMStore((s) => s.latencyMs);
  useIMStore((s) => s.reconnectAttempts);

  const [section, setSection] = useState<SettingsSection>("appearance");
  const [nicknameInput, setNicknameInput] = useState(session?.nickname || "");
  const [kickDeviceId, setKickDeviceId] = useState("");
  const [confirmKickAll, setConfirmKickAll] = useState(false);
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    setNicknameInput(session?.nickname || "");
  }, [session?.nickname]);

  useEffect(() => {
    if (section === "diagnostics" || section === "security") {
      void refreshDiagnostics?.();
    }
  }, [section, refreshDiagnostics]);

  const diag = getUIDiagnostics();

  const sectionItems: SectionNavItem[] = [
    {
      id: "appearance",
      label: "外观与背景",
      desc: "主题配色、壁纸与动态光影",
      icon: Palette,
    },
    { id: "messaging", label: "聊天与通知", desc: "发送键、提示音与全局勿扰", icon: Bell },
    { id: "account", label: "个人资料", desc: "账号信息与昵称设置", icon: User },
    { id: "security", label: "多端与安全", desc: "设备踢线与凭证撤销", icon: ShieldAlert },
    {
      id: "diagnostics",
      label: "连接与诊断",
      desc: platform.endpointMode === "web" ? "WS 网关延迟与同步状态" : "TCP 网关与本地存储诊断",
      icon: Terminal,
    },
  ];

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
    <div className="flex-1 min-w-0 h-full flex">
      <aside
        aria-label="设置栏目"
        className="w-[300px] shrink-0 h-full flex flex-col"
        style={{
          background: "var(--bg-sidebar)",
          borderRight: "1px solid var(--border-hairline)",
        }}
      >
        <div
          className="h-14 px-4 shrink-0 flex items-center justify-between wails-drag"
          style={{ borderBottom: "1px solid var(--border-hairline)" }}
        >
          <h1 className="text-[15px] font-semibold tracking-tight m-0">设置</h1>
          <span className="text-[11px] font-mono-tabular" style={{ color: "var(--ink-tertiary)" }}>
            {platform.brandName}
          </span>
        </div>

        <nav className="flex-1 overflow-y-auto px-2.5 py-2.5 space-y-1">
          {sectionItems.map((item) => {
            const Icon = item.icon;
            const active = section === item.id;
            return (
              <button
                key={item.id}
                type="button"
                aria-current={active ? "page" : undefined}
                onClick={() => setSection(item.id)}
                className={`w-full px-3 py-2.5 rounded-[10px] flex items-center gap-3 text-left cursor-pointer transition-all ${
                  active ? "conv-item-active" : "conv-item-idle"
                }`}
              >
                <span
                  className="w-8 h-8 rounded-[8px] flex items-center justify-center shrink-0"
                  style={{
                    background: active ? "var(--accent-soft)" : "var(--bg-surface)",
                    color: active ? "var(--accent)" : "var(--ink-secondary)",
                  }}
                >
                  <Icon size={16} />
                </span>
                <span className="min-w-0 flex-1">
                  <span
                    className="block text-[13.5px] font-medium truncate"
                    style={{ color: "var(--ink-primary)" }}
                  >
                    {item.label}
                  </span>
                  <span
                    className="block text-[11.5px] truncate mt-0.5"
                    style={{ color: "var(--ink-tertiary)" }}
                  >
                    {item.desc}
                  </span>
                </span>
              </button>
            );
          })}
        </nav>

        <div
          className="p-3 shrink-0 flex items-center justify-between gap-2"
          style={{ borderTop: "1px solid var(--border-hairline)" }}
        >
          <div className="flex items-center gap-2.5 min-w-0">
            <Avatar
              seed={session?.userId || "me"}
              label={session?.nickname || session?.userId || "U"}
              size="sm"
            />
            <div className="min-w-0">
              <div className="text-xs font-semibold truncate">
                {session?.nickname || session?.userId}
              </div>
              <div
                className="text-[11px] font-mono-tabular truncate"
                style={{ color: "var(--ink-tertiary)" }}
              >
                {session?.userId}
              </div>
            </div>
          </div>
          <button
            type="button"
            onClick={() => void logout(true)}
            aria-label="退出登录"
            title="退出登录"
            className="editorial-icon-btn shrink-0"
          >
            <LogOut size={15} />
          </button>
        </div>
      </aside>

      <main
        className="flex-1 min-w-0 h-full overflow-y-auto p-6"
        style={{ background: "var(--bg-canvas-subtle)" }}
      >
        <div className="max-w-2xl mx-auto space-y-5">
          {/* 1. 外观与背景 */}
          {section === "appearance" && (
            <>
              <h2 className="text-[16px] font-semibold m-0">外观与背景</h2>

              <section
                className="rounded-[12px] p-5 flex flex-col gap-4"
                style={{
                  background: "var(--bg-canvas)",
                  border: "1px solid var(--border-hairline)",
                  boxShadow: "var(--shadow-subtle)",
                }}
              >
                <div className="flex items-center justify-between gap-4">
                  <span className="text-[13px] font-medium" style={{ color: "var(--ink-primary)" }}>
                    主题配色
                  </span>
                  <div className="segmented-control" role="radiogroup" aria-label="主题配色">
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
                        role="radio"
                        aria-checked={preferences.theme === item.id}
                        onClick={() => void updatePreferences({ theme: item.id })}
                        className={`segmented-item ${
                          preferences.theme === item.id ? "segmented-item--active" : ""
                        }`}
                      >
                        {item.label}
                      </button>
                    ))}
                  </div>
                </div>

                <div className="flex items-center justify-between gap-4">
                  <span className="text-[13px] font-medium" style={{ color: "var(--ink-primary)" }}>
                    信息密度
                  </span>
                  <div className="segmented-control" role="radiogroup" aria-label="信息密度">
                    {(
                      [
                        { id: "comfortable", label: "舒适" },
                        { id: "compact", label: "紧凑" },
                      ] as Array<{ id: DensityMode; label: string }>
                    ).map((item) => (
                      <button
                        key={item.id}
                        type="button"
                        role="radio"
                        aria-checked={preferences.density === item.id}
                        onClick={() => void updatePreferences({ density: item.id })}
                        className={`segmented-item ${
                          preferences.density === item.id ? "segmented-item--active" : ""
                        }`}
                      >
                        {item.label}
                      </button>
                    ))}
                  </div>
                </div>
              </section>

              <WallpaperSettingsSection />
              {platform.renderAppearanceExtra?.()}
            </>
          )}

          {/* 2. 聊天与通知 */}
          {section === "messaging" && (
            <>
              <h2 className="text-[16px] font-semibold m-0">聊天与通知</h2>

              <section
                className="rounded-[12px] p-5 flex flex-col gap-4"
                style={{
                  background: "var(--bg-canvas)",
                  border: "1px solid var(--border-hairline)",
                  boxShadow: "var(--shadow-subtle)",
                }}
              >
                <div className="flex items-center justify-between gap-4">
                  <span className="text-[13px] font-medium">发送快捷键</span>
                  <div className="segmented-control" role="radiogroup" aria-label="发送快捷键">
                    {(
                      [
                        { id: "enter", label: "Enter 发送" },
                        { id: "mod+enter", label: "⌘/Ctrl+Enter" },
                      ] as Array<{ id: SendKeyMode; label: string }>
                    ).map((item) => (
                      <button
                        key={item.id}
                        type="button"
                        role="radio"
                        aria-checked={preferences.sendKey === item.id}
                        onClick={() => void updatePreferences({ sendKey: item.id })}
                        className={`segmented-item ${
                          preferences.sendKey === item.id ? "segmented-item--active" : ""
                        }`}
                      >
                        {item.label}
                      </button>
                    ))}
                  </div>
                </div>

                <div
                  className="flex items-center justify-between gap-4 pt-4"
                  style={{ borderTop: "1px solid var(--border-hairline)" }}
                >
                  <span className="text-[13px] font-medium">新消息提示音</span>
                  <button
                    type="button"
                    role="switch"
                    aria-checked={preferences.soundEnabled}
                    aria-label="新消息提示音"
                    onClick={() =>
                      void updatePreferences({ soundEnabled: !preferences.soundEnabled })
                    }
                    className={`toggle-switch ${preferences.soundEnabled ? "toggle-switch--on" : ""}`}
                  >
                    <span className="toggle-switch__thumb" />
                  </button>
                </div>

                {platform.showDesktopNotificationsToggle && (
                  <div
                    className="flex items-center justify-between gap-4 pt-4"
                    style={{ borderTop: "1px solid var(--border-hairline)" }}
                  >
                    <div>
                      <div className="text-[13px] font-medium">系统通知横幅</div>
                      <div className="text-[11.5px] mt-0.5" style={{ color: "var(--ink-tertiary)" }}>
                        后台或非当前聚焦会话收到新消息时推送桌面通知
                      </div>
                    </div>
                    <button
                      type="button"
                      role="switch"
                      aria-checked={Boolean(preferences.desktopNotifications)}
                      aria-label="系统通知横幅"
                      onClick={() =>
                        void updatePreferences({
                          desktopNotifications: !preferences.desktopNotifications,
                        })
                      }
                      className={`toggle-switch ${
                        preferences.desktopNotifications ? "toggle-switch--on" : ""
                      }`}
                    >
                      <span className="toggle-switch__thumb" />
                    </button>
                  </div>
                )}

                {platform.showReleaseWebViewToggle && (
                  <div
                    className="flex items-center justify-between gap-4 pt-4"
                    style={{ borderTop: "1px solid var(--border-hairline)" }}
                  >
                    <div>
                      <div className="text-[13px] font-medium">关闭主窗释放界面内存</div>
                      <div className="text-[11.5px] mt-0.5" style={{ color: "var(--ink-tertiary)" }}>
                        关闭主窗时保持后台 Go TCP 引擎托盘在线并回收 WebView 渲染内存
                      </div>
                    </div>
                    <button
                      type="button"
                      role="switch"
                      aria-checked={Boolean(preferences.releaseWebViewOnClose)}
                      aria-label="关闭主窗释放界面内存"
                      onClick={() =>
                        void updatePreferences({
                          releaseWebViewOnClose: !preferences.releaseWebViewOnClose,
                        })
                      }
                      className={`toggle-switch ${
                        preferences.releaseWebViewOnClose ? "toggle-switch--on" : ""
                      }`}
                    >
                      <span className="toggle-switch__thumb" />
                    </button>
                  </div>
                )}

                <div
                  className="flex items-center justify-between gap-4 pt-4"
                  style={{ borderTop: "1px solid var(--border-hairline)" }}
                >
                  <span className="text-[13px] font-medium">全局消息接收</span>
                  <div className="segmented-control" role="radiogroup" aria-label="全局接收选项">
                    {[
                      { opt: ReceiveOption.RECEIVE, label: "正常接收" },
                      { opt: ReceiveOption.DO_NOT_DISTURB, label: "全局勿扰" },
                      { opt: ReceiveOption.BLOCK, label: "全局屏蔽" },
                    ].map((item) => (
                      <button
                        key={item.opt}
                        type="button"
                        role="radio"
                        aria-checked={userReceiveOpt === item.opt}
                        onClick={() => void updateUserReceiveOpt(item.opt)}
                        className={`segmented-item ${
                          userReceiveOpt === item.opt ? "segmented-item--active" : ""
                        }`}
                      >
                        {item.label}
                      </button>
                    ))}
                  </div>
                </div>
              </section>
            </>
          )}

          {/* 3. 个人资料 */}
          {section === "account" && (
            <>
              <h2 className="text-[16px] font-semibold m-0">个人资料</h2>

              <section
                className="rounded-[12px] p-5 flex flex-col gap-5"
                style={{
                  background: "var(--bg-canvas)",
                  border: "1px solid var(--border-hairline)",
                  boxShadow: "var(--shadow-subtle)",
                }}
              >
                <div className="flex items-center gap-4">
                  <Avatar
                    seed={session?.userId || "me"}
                    label={session?.nickname || session?.userId || "U"}
                    size="xl"
                    className="rounded-[14px]"
                  />
                  <div className="min-w-0">
                    <div className="text-[15px] font-semibold truncate">
                      {session?.nickname || session?.userId}
                    </div>
                    <div
                      className="text-xs font-mono-tabular mt-0.5"
                      style={{ color: "var(--ink-secondary)" }}
                    >
                      User ID: {session?.userId}
                    </div>
                  </div>
                </div>

                <div
                  className="pt-4 space-y-2"
                  style={{ borderTop: "1px solid var(--border-hairline)" }}
                >
                  <label
                    htmlFor="settings-nickname"
                    className="block text-xs font-medium"
                    style={{ color: "var(--ink-secondary)" }}
                  >
                    用户昵称
                  </label>
                  <div className="flex items-center gap-2">
                    <input
                      id="settings-nickname"
                      className="editorial-input flex-1"
                      value={nicknameInput}
                      onChange={(e) => setNicknameInput(e.target.value)}
                      placeholder="输入新的展示昵称"
                    />
                    <button
                      type="button"
                      disabled={busy || !nicknameInput.trim()}
                      onClick={() => void handleSaveNickname()}
                      className="editorial-btn-primary shrink-0"
                    >
                      保存昵称
                    </button>
                  </div>
                </div>
              </section>
            </>
          )}

          {/* 4. 多端与安全 */}
          {section === "security" && (
            <>
              <h2 className="text-[16px] font-semibold m-0">多端与安全</h2>

              <section
                className="rounded-[12px] p-5 flex flex-col gap-4"
                style={{
                  background: "var(--bg-canvas)",
                  border: "1px solid var(--border-hairline)",
                  boxShadow: "var(--shadow-subtle)",
                }}
              >
                <div className="flex items-center justify-between text-xs">
                  <span style={{ color: "var(--ink-secondary)" }}>当前设备 ID</span>
                  <span className="font-mono-tabular font-medium">{diag.deviceId || "-"}</span>
                </div>

                <div
                  className="pt-4 space-y-2"
                  style={{ borderTop: "1px solid var(--border-hairline)" }}
                >
                  <label
                    htmlFor="settings-kick-device"
                    className="block text-xs font-medium"
                    style={{ color: "var(--ink-secondary)" }}
                  >
                    踢出指定设备
                  </label>
                  <div className="flex items-center gap-2">
                    <input
                      id="settings-kick-device"
                      className="editorial-input font-mono-tabular flex-1"
                      value={kickDeviceId}
                      onChange={(e) => setKickDeviceId(e.target.value)}
                      placeholder="输入要踢下线的 Device ID"
                    />
                    <button
                      type="button"
                      disabled={busy || !kickDeviceId.trim()}
                      onClick={() => void handleKickDevice()}
                      className="editorial-btn-secondary shrink-0"
                    >
                      踢出设备
                    </button>
                  </div>
                </div>

                <div
                  className="pt-4 flex flex-wrap items-center gap-2"
                  style={{ borderTop: "1px solid var(--border-hairline)" }}
                >
                  {confirmKickAll ? (
                    <div className="flex items-center gap-2">
                      <span
                        className="text-xs font-medium"
                        style={{ color: "var(--status-danger)" }}
                      >
                        确认撤销所有终端凭证？
                      </span>
                      <button
                        type="button"
                        className="editorial-btn-secondary text-xs py-1.5"
                        onClick={() => setConfirmKickAll(false)}
                      >
                        取消
                      </button>
                      <button
                        type="button"
                        className="editorial-btn-danger text-xs py-1.5"
                        onClick={() => {
                          setConfirmKickAll(false);
                          void kickoffAllDevices();
                        }}
                      >
                        确认全端下线
                      </button>
                    </div>
                  ) : (
                    <button
                      type="button"
                      onClick={() => setConfirmKickAll(true)}
                      className="editorial-btn-danger text-xs"
                    >
                      强制全端下线
                    </button>
                  )}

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
            </>
          )}

          {/* 5. 连接与诊断 */}
          {section === "diagnostics" && (
            <>
              <div className="flex items-center justify-between">
                <h2 className="text-[16px] font-semibold m-0">连接与诊断</h2>
                <button
                  type="button"
                  onClick={() => void reconnect()}
                  className="editorial-btn-secondary text-xs"
                >
                  <RefreshCw size={13} />
                  重连网关
                </button>
              </div>

              <section
                className="rounded-[12px] p-5"
                style={{
                  background: "var(--bg-canvas)",
                  border: "1px solid var(--border-hairline)",
                  boxShadow: "var(--shadow-subtle)",
                }}
              >
                <div className="grid grid-cols-2 gap-y-3 gap-x-4 text-xs font-mono-tabular">
                  {diag.rows.map((row) => (
                    <div
                      key={row.label}
                      className={row.fullWidth ? "col-span-2 truncate" : "truncate"}
                      title={row.value}
                    >
                      <span style={{ color: "var(--ink-tertiary)" }}>{row.label}: </span>
                      <span>{row.value}</span>
                    </div>
                  ))}
                </div>
              </section>
            </>
          )}
        </div>
      </main>
    </div>
  );
}
