import { useCallback, useEffect, useRef, useState } from "react";
import {
  Bell,
  Camera,
  ChevronDown,
  ChevronUp,
  Globe,
  LogOut,
  Monitor,
  Palette,
  RefreshCw,
  ShieldAlert,
  Smartphone,
  Terminal,
  User,
} from "lucide-react";
import {
  extractStructuredError,
  formatErrorDisplay,
  normalizeAppLocale,
  type AppLocale,
} from "../../../i18n/errors/index";
import { useIMPlatform, useIMStore } from "../context/IMStoreContext";
import {
  PlatformType,
  ReceiveOption,
  type DensityMode,
  type OnlineDeviceRecord,
  type SendKeyMode,
  type ThemeMode,
} from "../types/im";
import { formatListTimestamp } from "../utils/format";
import { Avatar } from "./ui/Avatar";
import {
  AdaptiveButton,
  AdaptiveInput,
  AdaptiveSegmentedControl,
  AdaptiveSwitch,
} from "./ui/glass/AdaptiveControls";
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
  const updateProfile = useIMStore((s) => s.updateProfile);
  const uploadAvatar = useIMStore((s) => s.uploadAvatar);
  const listOnlineDevices = useIMStore((s) => s.listOnlineDevices);
  const kickoffDevice = useIMStore((s) => s.kickoffDevice);
  const kickoffAllDevices = useIMStore((s) => s.kickoffAllDevices);
  const logout = useIMStore((s) => s.logout);
  const reconnect = useIMStore((s) => s.reconnect);
  const getUIDiagnostics = useIMStore((s) => s.getUIDiagnostics);
  const refreshDiagnostics = useIMStore((s) => s.refreshDiagnostics);
  const showToast = useIMStore((s) => s.showToast);
  const locale = normalizeAppLocale(preferences.locale);

  useIMStore((s) => s.connectionState);
  useIMStore((s) => s.latencyMs);
  useIMStore((s) => s.reconnectAttempts);

  const [section, setSection] = useState<SettingsSection>("appearance");
  const [nicknameInput, setNicknameInput] = useState(session?.nickname || "");
  const [avatarBusy, setAvatarBusy] = useState(false);
  const [onlineDevices, setOnlineDevices] = useState<OnlineDeviceRecord[]>([]);
  const [devicesLoading, setDevicesLoading] = useState(false);
  const [devicesError, setDevicesError] = useState<string | null>(null);
  const [kickingDeviceId, setKickingDeviceId] = useState<string | null>(null);
  const [showManualKick, setShowManualKick] = useState(false);
  const [kickDeviceId, setKickDeviceId] = useState("");
  const [confirmKickAll, setConfirmKickAll] = useState(false);
  const [busy, setBusy] = useState(false);
  const avatarFileInputRef = useRef<HTMLInputElement | null>(null);

  useEffect(() => {
    setNicknameInput(session?.nickname || "");
  }, [session?.nickname]);

  const refreshOnlineDevices = useCallback(async () => {
    if (!listOnlineDevices) {
      setDevicesError("当前客户端版本尚未加载在线设备接口，请刷新页面");
      return;
    }
    setDevicesLoading(true);
    setDevicesError(null);
    try {
      const devices = await listOnlineDevices();
      setOnlineDevices(devices ?? []);
    } catch (err) {
      const info = extractStructuredError(err);
      const msg = formatErrorDisplay(locale, info);
      setDevicesError(msg);
      showToast("error", msg, info);
    } finally {
      setDevicesLoading(false);
    }
  }, [listOnlineDevices, showToast]);

  useEffect(() => {
    if (section === "diagnostics" || section === "security") {
      void refreshDiagnostics?.();
    }
    if (section === "security") {
      void refreshOnlineDevices();
    }
  }, [section, refreshDiagnostics, refreshOnlineDevices]);

  const diag = getUIDiagnostics();

  const sectionItems: SectionNavItem[] = [
    {
      id: "appearance",
      label: "外观与背景",
      desc: "主题配色、壁纸与动态光影",
      icon: Palette,
    },
    { id: "messaging", label: "聊天与通知", desc: "发送键、提示音与全局勿扰", icon: Bell },
    { id: "account", label: "个人资料", desc: "头像、昵称与账号信息", icon: User },
    { id: "security", label: "多端与安全", desc: "在线终端列表与设备踢线", icon: ShieldAlert },
    {
      id: "diagnostics",
      label: "连接与诊断",
      desc: platform.endpointMode === "web" ? "WS 网关延迟与同步状态" : "TCP 网关与本地存储诊断",
      icon: Terminal,
    },
  ];

  const handleSaveNickname = async () => {
    const clean = nicknameInput.trim();
    if (!clean) return;
    setBusy(true);
    try {
      if (updateProfile) {
        await updateProfile({ nickname: clean });
      } else {
        await updateNickname(clean);
      }
    } catch (err) {
      const info = extractStructuredError(err);
      showToast("error", formatErrorDisplay(locale, info), info);
    } finally {
      setBusy(false);
    }
  };

  const handleAvatarSelected = async (file: File) => {
    if (!uploadAvatar || !updateProfile) {
      showToast("warn", "当前端暂未启用头像上传能力");
      return;
    }
    if (!file.type.startsWith("image/")) {
      showToast("warn", "请选择图片文件（PNG / JPG / WebP）");
      return;
    }
    if (file.size > 5 * 1024 * 1024) {
      showToast("warn", "头像图片不能超过 5 MB");
      return;
    }
    setAvatarBusy(true);
    try {
      const avatarUrl = await uploadAvatar(file);
      await updateProfile({ avatarUrl });
    } catch (err) {
      const info = extractStructuredError(err);
      showToast("error", formatErrorDisplay(locale, info), info);
    } finally {
      setAvatarBusy(false);
    }
  };

  const handleKickSpecificDevice = async (targetDeviceId: string) => {
    const clean = targetDeviceId.trim();
    if (!clean) return;
    setKickingDeviceId(clean);
    try {
      await kickoffDevice(clean);
      setKickDeviceId("");
      await refreshOnlineDevices();
    } catch (err) {
      const info = extractStructuredError(err);
      showToast("error", formatErrorDisplay(locale, info), info);
    } finally {
      setKickingDeviceId(null);
    }
  };

  const renderPlatformIcon = (platformId: number) => {
    if (platformId === PlatformType.IOS || platformId === PlatformType.ANDROID) {
      return <Smartphone size={16} />;
    }
    if (platformId === PlatformType.WEB || platformId === PlatformType.MINI_WEB) {
      return <Globe size={16} />;
    }
    if (platformId === PlatformType.CLI) {
      return <Terminal size={16} />;
    }
    return <Monitor size={16} />;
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
          className="h-[60px] px-4 shrink-0 flex items-center justify-between wails-drag"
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
                    background: active ? "var(--selection-bg)" : "var(--bg-surface)",
                    border: `1px solid ${active ? "var(--selection-border)" : "var(--border-hairline)"}`,
                    color: active ? "var(--selection-ink)" : "var(--ink-secondary)",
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
              src={session?.avatarUrl}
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
          <AdaptiveButton
            variant="subtle"
            glassSize="sm"
            glassIconOnly
            onClick={() => void logout(true)}
            aria-label="退出登录"
            title="退出登录"
            className="shrink-0"
          >
            <LogOut size={15} />
          </AdaptiveButton>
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
                  <AdaptiveSegmentedControl<ThemeMode>
                    ariaLabel="主题配色"
                    value={preferences.theme}
                    onValueChange={(theme) => void updatePreferences({ theme })}
                    options={[
                      { value: "light", label: "浅色" },
                      { value: "dark", label: "深色" },
                      { value: "system", label: "跟随系统" },
                    ]}
                  />
                </div>

                <div className="flex items-center justify-between gap-4">
                  <span className="text-[13px] font-medium" style={{ color: "var(--ink-primary)" }}>
                    {locale === "en-US" ? "Language" : "界面语言"}
                  </span>
                  <AdaptiveSegmentedControl<AppLocale>
                    ariaLabel={locale === "en-US" ? "Language" : "界面语言"}
                    value={locale}
                    onValueChange={(nextLocale) => void updatePreferences({ locale: nextLocale })}
                    options={[
                      { value: "zh-CN", label: "中文" },
                      { value: "en-US", label: "English" },
                    ]}
                  />
                </div>

                <div className="flex items-center justify-between gap-4">
                  <span className="text-[13px] font-medium" style={{ color: "var(--ink-primary)" }}>
                    信息密度
                  </span>
                  <AdaptiveSegmentedControl<DensityMode>
                    ariaLabel="信息密度"
                    value={preferences.density}
                    onValueChange={(density) => void updatePreferences({ density })}
                    options={[
                      { value: "comfortable", label: "舒适" },
                      { value: "compact", label: "紧凑" },
                    ]}
                  />
                </div>

                <div
                  className="flex items-center justify-between gap-4 pt-4"
                  style={{ borderTop: "1px solid var(--border-hairline)" }}
                >
                  <div>
                    <div className="text-[13px] font-medium" style={{ color: "var(--ink-primary)" }}>
                      液态玻璃效果（Liquid Glass）
                    </div>
                    <div className="text-[11.5px] mt-0.5" style={{ color: "var(--ink-tertiary)" }}>
                      为控件与浮层启用 WebGL2 实时折射材质，关闭时保持零图形开销
                    </div>
                  </div>
                  <AdaptiveSwitch
                    checked={Boolean(preferences.liquidGlass)}
                    ariaLabel="液态玻璃效果"
                    onChange={(liquidGlass) => void updatePreferences({ liquidGlass })}
                  />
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
                  <AdaptiveSegmentedControl<SendKeyMode>
                    ariaLabel="发送快捷键"
                    value={preferences.sendKey}
                    onValueChange={(sendKey) => void updatePreferences({ sendKey })}
                    options={[
                      { value: "enter", label: "Enter 发送" },
                      { value: "mod+enter", label: "⌘/Ctrl+Enter" },
                    ]}
                  />
                </div>

                <div
                  className="flex items-center justify-between gap-4 pt-4"
                  style={{ borderTop: "1px solid var(--border-hairline)" }}
                >
                  <span className="text-[13px] font-medium">新消息提示音</span>
                  <AdaptiveSwitch
                    checked={preferences.soundEnabled}
                    ariaLabel="新消息提示音"
                    onChange={(soundEnabled) => void updatePreferences({ soundEnabled })}
                  />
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
                    <AdaptiveSwitch
                      checked={Boolean(preferences.desktopNotifications)}
                      ariaLabel="系统通知横幅"
                      onChange={(desktopNotifications) =>
                        void updatePreferences({ desktopNotifications })
                      }
                    />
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
                    <AdaptiveSwitch
                      checked={Boolean(preferences.releaseWebViewOnClose)}
                      ariaLabel="关闭主窗释放界面内存"
                      onChange={(releaseWebViewOnClose) =>
                        void updatePreferences({ releaseWebViewOnClose })
                      }
                    />
                  </div>
                )}

                <div
                  className="flex items-center justify-between gap-4 pt-4"
                  style={{ borderTop: "1px solid var(--border-hairline)" }}
                >
                  <span className="text-[13px] font-medium">全局消息接收</span>
                  <AdaptiveSegmentedControl<string>
                    ariaLabel="全局接收选项"
                    value={String(userReceiveOpt)}
                    onValueChange={(next) => void updateUserReceiveOpt(Number(next))}
                    options={[
                      { value: String(ReceiveOption.RECEIVE), label: "正常接收" },
                      { value: String(ReceiveOption.DO_NOT_DISTURB), label: "全局勿扰" },
                      { value: String(ReceiveOption.BLOCK), label: "全局屏蔽" },
                    ]}
                  />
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
                <div className="flex items-center justify-between gap-4">
                  <div className="flex items-center gap-4 min-w-0">
                    <button
                      type="button"
                      disabled={avatarBusy}
                      onClick={() => avatarFileInputRef.current?.click()}
                      aria-label="更换头像"
                      title="点击更换头像"
                      className="relative group p-0 border-0 bg-transparent rounded-[14px] cursor-pointer disabled:cursor-wait shrink-0"
                    >
                      <Avatar
                        seed={session?.userId || "me"}
                        label={session?.nickname || session?.userId || "U"}
                        src={session?.avatarUrl}
                        size="xl"
                        className="w-16 h-16 rounded-[14px]"
                      />
                      <span
                        className="absolute inset-0 rounded-[14px] flex items-center justify-center opacity-0 group-hover:opacity-100 transition-opacity"
                        style={{ background: "rgba(0, 0, 0, 0.48)", color: "#ffffff" }}
                      >
                        <Camera size={18} />
                      </span>
                    </button>
                    <input
                      ref={avatarFileInputRef}
                      type="file"
                      accept="image/png,image/jpeg,image/webp,image/gif"
                      className="hidden"
                      onChange={(e) => {
                        const file = e.target.files?.[0];
                        e.target.value = "";
                        if (file) void handleAvatarSelected(file);
                      }}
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
                      <div className="text-[11px] mt-1" style={{ color: "var(--ink-tertiary)" }}>
                        支持 PNG / JPG / WebP，最大 5 MB
                      </div>
                    </div>
                  </div>
                  <AdaptiveButton
                    variant="secondary"
                    glassSize="md"
                    className="shrink-0"
                    disabled={avatarBusy}
                    onClick={() => avatarFileInputRef.current?.click()}
                  >
                    <Camera size={14} />
                    {avatarBusy ? "上传中..." : "更换头像"}
                  </AdaptiveButton>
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
                  <div className="flex items-center gap-2.5">
                    <AdaptiveInput
                      id="settings-nickname"
                      value={nicknameInput}
                      onValueChange={setNicknameInput}
                      placeholder="输入新的展示昵称"
                      ariaLabel="用户昵称"
                      className="flex-1 min-w-0"
                    />
                    <AdaptiveButton
                      variant="primary"
                      glassSize="md"
                      disabled={busy || !nicknameInput.trim()}
                      onClick={() => void handleSaveNickname()}
                      className="shrink-0"
                    >
                      保存昵称
                    </AdaptiveButton>
                  </div>
                </div>
              </section>
            </>
          )}

          {/* 4. 多端与安全 */}
          {section === "security" && (
            <>
              <div className="flex items-center justify-between gap-3">
                <h2 className="text-[16px] font-semibold m-0">多端与安全</h2>
                <AdaptiveButton
                  variant="secondary"
                  glassSize="sm"
                  disabled={devicesLoading}
                  onClick={() => void refreshOnlineDevices()}
                >
                  <RefreshCw size={13} className={devicesLoading ? "animate-spin" : ""} />
                  刷新在线设备
                </AdaptiveButton>
              </div>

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

                {/* 在线终端列表（列出当前设备与其他端设备） */}
                <div
                  className="pt-4 space-y-2.5"
                  style={{ borderTop: "1px solid var(--border-hairline)" }}
                >
                  <div className="flex items-center justify-between">
                    <span className="text-xs font-medium" style={{ color: "var(--ink-secondary)" }}>
                      已登录的在线设备 ({onlineDevices.length})
                    </span>
                    <span className="text-[11px]" style={{ color: "var(--ink-tertiary)" }}>
                      可一键踢出其他在线终端
                    </span>
                  </div>

                  {devicesError ? (
                    <div
                      className="rounded-[10px] px-4 py-4 text-xs flex items-center justify-between gap-3"
                      style={{
                        background: "var(--status-danger-bg)",
                        border: "1px solid var(--status-danger)",
                        color: "var(--status-danger)",
                      }}
                    >
                      <span className="min-w-0 break-words">在线设备加载失败：{devicesError}</span>
                      <AdaptiveButton
                        variant="secondary"
                        glassSize="sm"
                        className="shrink-0"
                        onClick={() => void refreshOnlineDevices()}
                      >
                        重试
                      </AdaptiveButton>
                    </div>
                  ) : devicesLoading && onlineDevices.length === 0 ? (
                      <div
                        className="rounded-[10px] px-4 py-6 text-center text-xs"
                        style={{
                          background: "var(--bg-canvas-subtle)",
                          border: "1px solid var(--border-hairline)",
                          color: "var(--ink-tertiary)",
                        }}
                      >
                        正在加载在线终端...
                      </div>
                    ) : onlineDevices.length === 0 ? (
                      <div
                        className="rounded-[10px] px-4 py-6 text-center text-xs"
                        style={{
                          background: "var(--bg-canvas-subtle)",
                          border: "1px solid var(--border-hairline)",
                          color: "var(--ink-tertiary)",
                        }}
                      >
                        暂未检测到活跃网关连接
                      </div>
                    ) : (
                      <div
                        className="rounded-[10px] divide-y overflow-hidden"
                        style={{
                          background: "var(--bg-canvas-subtle)",
                          border: "1px solid var(--border-hairline)",
                        }}
                      >
                        {onlineDevices.map((dev) => {
                          const isCurrent = dev.current || dev.deviceId === diag.deviceId;
                          const kicking = kickingDeviceId === dev.deviceId;
                          return (
                            <div
                              key={dev.deviceId}
                              className="px-3.5 py-3 flex items-center justify-between gap-3"
                              style={{ borderColor: "var(--border-hairline)" }}
                            >
                              <div className="flex items-center gap-3 min-w-0">
                                <span
                                  className="w-9 h-9 rounded-[9px] flex items-center justify-center shrink-0"
                                  style={{
                                    background: isCurrent ? "var(--selection-bg)" : "var(--bg-surface)",
                                    border: `1px solid ${
                                      isCurrent ? "var(--selection-border)" : "var(--border-hairline)"
                                    }`,
                                    color: isCurrent ? "var(--selection-ink)" : "var(--ink-secondary)",
                                  }}
                                >
                                  {renderPlatformIcon(dev.platformId)}
                                </span>
                                <div className="min-w-0">
                                  <div className="flex items-center gap-2">
                                    <span className="text-[13px] font-medium truncate">
                                      {dev.platformName || "Unknown"}
                                    </span>
                                    {isCurrent ? (
                                      <span
                                        className="text-[10.5px] font-medium px-1.5 py-0.5 rounded-full shrink-0"
                                        style={{
                                          background: "var(--status-ok-bg)",
                                          color: "var(--status-ok)",
                                        }}
                                      >
                                        当前设备
                                      </span>
                                    ) : (
                                      <span
                                        className="text-[10.5px] px-1.5 py-0.5 rounded-full shrink-0"
                                        style={{
                                          background: "var(--bg-surface)",
                                          color: "var(--ink-tertiary)",
                                        }}
                                      >
                                        其他端
                                      </span>
                                    )}
                                  </div>
                                  <div
                                    className="text-[11px] font-mono-tabular truncate mt-0.5"
                                    style={{ color: "var(--ink-tertiary)" }}
                                  >
                                    {dev.deviceId}
                                    {dev.lastActiveTime > 0
                                      ? ` · 最近活跃 ${formatListTimestamp(dev.lastActiveTime)}`
                                      : ""}
                                  </div>
                                </div>
                              </div>

                              {!isCurrent && (
                                <AdaptiveButton
                                  variant="danger"
                                  glassSize="sm"
                                  className="shrink-0"
                                  disabled={kicking}
                                  onClick={() => void handleKickSpecificDevice(dev.deviceId)}
                                >
                                  {kicking ? "踢出中..." : "踢出"}
                                </AdaptiveButton>
                              )}
                            </div>
                          );
                        })}
                      </div>
                    )}

                    {onlineDevices.length > 0 &&
                      onlineDevices.every((d) => d.current || d.deviceId === diag.deviceId) && (
                        <p className="text-[11.5px] m-0" style={{ color: "var(--ink-tertiary)" }}>
                          当前仅本设备在线，暂无其他在线终端
                        </p>
                      )}
                </div>

                {/* 折叠的手动输入 Device ID 兜底项（用于撤销离线历史设备凭证） */}
                <div
                  className="pt-3 space-y-2"
                  style={{ borderTop: "1px solid var(--border-hairline)" }}
                >
                  <button
                    type="button"
                    onClick={() => setShowManualKick((v) => !v)}
                    className="flex items-center gap-1.5 text-xs font-medium bg-transparent border-0 p-0 cursor-pointer"
                    style={{ color: "var(--ink-secondary)" }}
                  >
                    {showManualKick ? <ChevronUp size={13} /> : <ChevronDown size={13} />}
                    按 Device ID 手动撤销设备凭证
                  </button>
                  {showManualKick && (
                    <div className="flex items-center gap-2.5 pt-1">
                      <AdaptiveInput
                        id="settings-kick-device"
                        value={kickDeviceId}
                        onValueChange={setKickDeviceId}
                        placeholder="输入要踢下线的 Device ID"
                        ariaLabel="踢出指定设备"
                        className="flex-1 min-w-0"
                        inputClassName="font-mono-tabular"
                      />
                      <AdaptiveButton
                        variant="danger"
                        glassSize="md"
                        disabled={Boolean(kickingDeviceId) || !kickDeviceId.trim()}
                        onClick={() => void handleKickSpecificDevice(kickDeviceId)}
                        className="shrink-0"
                      >
                        踢出设备
                      </AdaptiveButton>
                    </div>
                  )}
                </div>

                <div
                  className="pt-4 flex flex-wrap items-center gap-3"
                  style={{ borderTop: "1px solid var(--border-hairline)" }}
                >
                  {confirmKickAll ? (
                    <div className="flex items-center gap-2.5">
                      <span
                        className="text-xs font-medium"
                        style={{ color: "var(--status-danger)" }}
                      >
                        确认撤销所有终端凭证？
                      </span>
                      <AdaptiveButton
                        variant="secondary"
                        glassSize="sm"
                        onClick={() => setConfirmKickAll(false)}
                      >
                        取消
                      </AdaptiveButton>
                      <AdaptiveButton
                        variant="danger"
                        glassSize="sm"
                        onClick={() => {
                          setConfirmKickAll(false);
                          void kickoffAllDevices();
                        }}
                      >
                        确认全端下线
                      </AdaptiveButton>
                    </div>
                  ) : (
                    <AdaptiveButton
                      variant="danger"
                      glassSize="md"
                      onClick={() => setConfirmKickAll(true)}
                    >
                      强制全端下线
                    </AdaptiveButton>
                  )}

                  <AdaptiveButton
                    variant="secondary"
                    glassSize="md"
                    onClick={() => void logout(true)}
                  >
                    <LogOut size={14} />
                    退出当前登录
                  </AdaptiveButton>
                </div>
              </section>
            </>
          )}

          {/* 5. 连接与诊断 */}
          {section === "diagnostics" && (
            <>
              <div className="flex items-center justify-between">
                <h2 className="text-[16px] font-semibold m-0">连接与诊断</h2>
                <AdaptiveButton
                  variant="secondary"
                  glassSize="sm"
                  onClick={() => void reconnect()}
                >
                  <RefreshCw size={13} />
                  重连网关
                </AdaptiveButton>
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
