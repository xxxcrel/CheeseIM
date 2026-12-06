import React, { useEffect, useState } from "react";
import {
  Bell,
  Copy,
  Cpu,
  HardDrive,
  Info,
  Keyboard,
  LogOut,
  Monitor,
  Moon,
  Palette,
  RefreshCw,
  ShieldAlert,
  Smartphone,
  Sparkles,
  Sun,
  UserCircle2,
  Volume2,
} from "lucide-react";
import { WindowService } from "../../bindings/github.com/cheeseim/cheesedesk/internal/service";
import { avatarGradient, useDeskStore } from "../stores/deskStore";

type SettingsSection = "appearance" | "notifications" | "window" | "account" | "about";

export const SettingsPane: React.FC = () => {
  const userId = useDeskStore((s) => s.userId);
  const connectionState = useDeskStore((s) => s.connectionState);
  const preferences = useDeskStore((s) => s.preferences);
  const userReceiveOpt = useDeskStore((s) => s.userReceiveOpt);
  const diagnostics = useDeskStore((s) => s.diagnostics);

  const savePreferences = useDeskStore((s) => s.savePreferences);
  const updateUserReceiveOption = useDeskStore((s) => s.updateUserReceiveOption);
  const updateNickname = useDeskStore((s) => s.updateNickname);
  const kickoffAllDevices = useDeskStore((s) => s.kickoffAllDevices);
  const kickoffDevice = useDeskStore((s) => s.kickoffDevice);
  const refreshDiagnostics = useDeskStore((s) => s.refreshDiagnostics);
  const reconnect = useDeskStore((s) => s.reconnect);
  const logout = useDeskStore((s) => s.logout);
  const setToast = useDeskStore((s) => s.setToast);

  const [section, setSection] = useState<SettingsSection>("appearance");
  const [nickname, setNickname] = useState("");
  const [targetDeviceId, setTargetDeviceId] = useState("");

  useEffect(() => {
    void refreshDiagnostics();
  }, [refreshDiagnostics]);

  const copyValue = (val: string, label: string) => {
    if (!val || val === "-") return;
    void WindowService.CopyText(val).then((ok) => {
      if (!ok) void navigator.clipboard?.writeText(val);
      setToast({ kind: "info", text: `已复制${label}` });
    });
  };

  const sections: { id: SettingsSection; label: string; icon: React.ReactNode; desc: string }[] = [
    { id: "appearance", label: "外观与液态玻璃", icon: <Palette className="h-4 w-4" />, desc: "主题、玻璃通透度与字号" },
    { id: "notifications", label: "消息与通知", icon: <Bell className="h-4 w-4" />, desc: "全局接收策略与快捷键" },
    { id: "window", label: "窗口与存储", icon: <Cpu className="h-4 w-4" />, desc: "托盘省内存与本地数据库" },
    { id: "account", label: "账号与多端安全", icon: <ShieldAlert className="h-4 w-4" />, desc: "资料修改、踢出设备与登出" },
    { id: "about", label: "关于与诊断", icon: <Info className="h-4 w-4" />, desc: "连接协议与运行状态" },
  ];

  return (
    <div className="flex-1 min-w-0 flex gap-2.5 overflow-hidden">
      {/* 左侧设置目录玻璃卡 */}
      <aside className="w-[236px] shrink-0 rounded-[22px] lg-panel p-2.5 flex flex-col gap-1">
        <div className="px-2.5 pt-1 pb-2">
          <h2 className="text-[13.5px] font-semibold lg-text-1">桌面设置</h2>
          <p className="text-[11px] lg-text-3 mt-0.5">偏好实时保存至本地配置</p>
        </div>

        {sections.map((item) => {
          const active = section === item.id;
          return (
            <button
              key={item.id}
              type="button"
              onClick={() => setSection(item.id)}
              className={`w-full rounded-[14px] px-2.5 py-2 text-left flex items-center gap-2.5 transition border ${
                active ? "lg-pill-active" : "border-transparent lg-row-hover lg-text-2"
              }`}
            >
              <span className="shrink-0">{item.icon}</span>
              <div className="min-w-0">
                <div className={`text-xs font-medium truncate ${active ? "lg-text-1" : ""}`}>{item.label}</div>
                <div className="text-[10px] lg-text-3 truncate">{item.desc}</div>
              </div>
            </button>
          );
        })}
      </aside>

      {/* 右侧设置内容玻璃面板 */}
      <main className="flex-1 min-w-0 rounded-[22px] lg-panel-content overflow-y-auto p-5">
        <div className="max-w-2xl space-y-5">
          {section === "appearance" && (
            <>
              <SectionHeader title="外观与 Liquid Glass" subtitle="贴合 macOS 液态玻璃质感，实时调节明暗、透底强度与阅读密度" />

              {/* 实时聊天气泡预览卡片 */}
              <div className="rounded-2xl lg-card p-3.5 space-y-2">
                <div className="text-[10.5px] font-medium lg-text-3">实时排版与材质预览</div>
                <div className="flex flex-col gap-1.5">
                  <div className="self-start max-w-[78%] rounded-[16px] rounded-tl-md lg-bubble-peer px-3.5 py-2">
                    浅色 / 深色双色域与三档液态玻璃透底会实时生效。
                  </div>
                  <div className="self-end max-w-[78%] rounded-[16px] rounded-tr-md lg-bubble-self font-medium px-3.5 py-2">
                    收到，原生右键菜单与 Dock 角标也已同步开启！
                  </div>
                </div>
              </div>

              <SettingCard title="主题模式" desc="支持深色玻璃、浅色玻璃以及跟随 macOS 系统外观">
                <div className="grid grid-cols-3 gap-2">
                  {[
                    { id: "dark", label: "深色玻璃", icon: <Moon className="h-3.5 w-3.5" /> },
                    { id: "light", label: "浅色玻璃", icon: <Sun className="h-3.5 w-3.5" /> },
                    { id: "system", label: "跟随系统", icon: <Monitor className="h-3.5 w-3.5" /> },
                  ].map((opt) => (
                    <button
                      key={opt.id}
                      type="button"
                      onClick={() => void savePreferences({ theme: opt.id })}
                      className={`rounded-xl py-2 px-3 text-xs font-medium flex items-center justify-center gap-2 transition ${
                        preferences.theme === opt.id ? "lg-pill-active" : "lg-pill"
                      }`}
                    >
                      {opt.icon}
                      {opt.label}
                    </button>
                  ))}
                </div>
              </SettingCard>

              <SettingCard title="玻璃通透与折射强度" desc="同步调节原生 NSGlassEffectView 透底程度、模糊半径与色彩饱和度">
                <div className="grid grid-cols-3 gap-2">
                  {[
                    { id: "subtle", label: "沉稳高对比" },
                    { id: "standard", label: "标准液态" },
                    { id: "vivid", label: "通透折射" },
                  ].map((opt) => (
                    <button
                      key={opt.id}
                      type="button"
                      onClick={() => void savePreferences({ glassIntensity: opt.id })}
                      className={`rounded-xl py-2 px-3 text-xs font-medium flex items-center justify-center gap-1.5 transition ${
                        preferences.glassIntensity === opt.id ? "lg-pill-active" : "lg-pill"
                      }`}
                    >
                      <Sparkles className="h-3.5 w-3.5" />
                      {opt.label}
                    </button>
                  ))}
                </div>
              </SettingCard>

              <SettingCard title="聊天排版与字号" desc="适配不同分辨率与阅读习惯">
                <div className="grid grid-cols-2 gap-3">
                  <div className="space-y-1.5">
                    <span className="text-[11px] lg-text-3">消息密度</span>
                    <div className="grid grid-cols-2 gap-1.5">
                      {[
                        { id: "comfortable", label: "舒适" },
                        { id: "compact", label: "紧凑" },
                      ].map((opt) => (
                        <button
                          key={opt.id}
                          type="button"
                          onClick={() => void savePreferences({ density: opt.id })}
                          className={`rounded-xl py-1.5 text-xs font-medium transition ${
                            preferences.density === opt.id ? "lg-pill-active" : "lg-pill"
                          }`}
                        >
                          {opt.label}
                        </button>
                      ))}
                    </div>
                  </div>
                  <div className="space-y-1.5">
                    <span className="text-[11px] lg-text-3">消息字号</span>
                    <div className="grid grid-cols-3 gap-1.5">
                      {[
                        { id: "sm", label: "小" },
                        { id: "md", label: "标准" },
                        { id: "lg", label: "大" },
                      ].map((opt) => (
                        <button
                          key={opt.id}
                          type="button"
                          onClick={() => void savePreferences({ fontSize: opt.id })}
                          className={`rounded-xl py-1.5 text-xs font-medium transition ${
                            preferences.fontSize === opt.id ? "lg-pill-active" : "lg-pill"
                          }`}
                        >
                          {opt.label}
                        </button>
                      ))}
                    </div>
                  </div>
                </div>
              </SettingCard>
            </>
          )}

          {section === "notifications" && (
            <>
              <SectionHeader title="消息与通知" subtitle="管理服务端全局接收策略、原生 macOS 通知横幅和发送快捷键" />

              <SettingCard
                title="服务端全局消息接收策略"
                desc="同步写入 CheeseIM /api/im/user/settings，跨所有登录设备生效"
              >
                <div className="grid grid-cols-3 gap-2">
                  {[
                    { code: 0, label: "正常接收", sub: "投递并提醒" },
                    { code: 2, label: "全局勿扰", sub: "收消息不提醒" },
                    { code: 1, label: "全局屏蔽", sub: "服务端拒收" },
                  ].map((opt) => (
                    <button
                      key={opt.code}
                      type="button"
                      onClick={() => void updateUserReceiveOption(opt.code)}
                      className={`rounded-xl p-3 text-left transition ${
                        userReceiveOpt === opt.code ? "lg-pill-active" : "lg-pill"
                      }`}
                    >
                      <div className="text-xs font-semibold">{opt.label}</div>
                      <div className="text-[10px] opacity-75 mt-0.5">{opt.sub}</div>
                    </button>
                  ))}
                </div>
              </SettingCard>

              <SettingCard title="原生 macOS 通知与音效" desc="后台或非当前聚焦会话收到新消息时触发系统通知横幅与 Dock 红点">
                <div className="space-y-3">
                  <ToggleRow
                    icon={<Volume2 className="h-4 w-4 text-amber-500" />}
                    label="新消息提示音"
                    desc="收到新消息时播放提示音（关闭后系统通知横幅亦静音）"
                    checked={preferences.soundEnabled}
                    onChange={(v) => void savePreferences({ soundEnabled: v })}
                  />
                  <ToggleRow
                    icon={<Bell className="h-4 w-4 text-sky-500" />}
                    label="macOS 通知中心横幅"
                    desc="在窗口后台或切换至其他会话时推送原生横幅，点击直达对应会话"
                    checked={preferences.desktopNotifications}
                    onChange={(v) => void savePreferences({ desktopNotifications: v })}
                  />
                </div>
              </SettingCard>

              <SettingCard title="发送快捷键" desc="自定义聊天输入框的发送行为">
                <div className="grid grid-cols-2 gap-2">
                  {[
                    { id: "enter", label: "Enter 发送", sub: "Shift + Enter 换行" },
                    { id: "mod_enter", label: "⌘ / Ctrl + Enter 发送", sub: "Enter 直接换行" },
                  ].map((opt) => (
                    <button
                      key={opt.id}
                      type="button"
                      onClick={() => void savePreferences({ sendKey: opt.id })}
                      className={`rounded-xl p-3 text-left flex items-start gap-2.5 transition ${
                        preferences.sendKey === opt.id ? "lg-pill-active" : "lg-pill"
                      }`}
                    >
                      <Keyboard className="h-4 w-4 mt-0.5 shrink-0" />
                      <div>
                        <div className="text-xs font-semibold">{opt.label}</div>
                        <div className="text-[10px] opacity-75 mt-0.5">{opt.sub}</div>
                      </div>
                    </button>
                  ))}
                </div>
              </SettingCard>
            </>
          )}

          {section === "window" && (
            <>
              <SectionHeader title="窗口与本地存储" subtitle="利用 Wails v3 架构压低常驻内存，SQLite FTS5 本地持久化聊天记录" />

              <SettingCard title="关闭主窗口行为" desc="关闭主窗时保持 Go TCP 引擎在系统托盘后台在线">
                <ToggleRow
                  icon={<Cpu className="h-4 w-4 text-emerald-500" />}
                  label="托盘省内存模式（销毁 WebView）"
                  desc="关闭主窗时释放渲染进程内存，从托盘点击图标时秒级重建并从 SQLite 恢复"
                  checked={preferences.releaseWebViewOnClose}
                  onChange={(v) => void savePreferences({ releaseWebViewOnClose: v })}
                />
              </SettingCard>

              <SettingCard title="本地 SQLite 与数据目录" desc="每个登录账号独立分库隔离存储，支持 ⌘K 毫秒级全文检索">
                <div className="space-y-2 text-xs">
                  <div className="flex items-center justify-between gap-2 rounded-xl lg-input px-3 py-2">
                    <span className="lg-text-3 flex items-center gap-2 shrink-0">
                      <HardDrive className="h-3.5 w-3.5" /> 本地数据目录
                    </span>
                    <button
                      type="button"
                      onClick={() => copyValue(diagnostics?.dataDir || "", "数据目录路径")}
                      className="font-mono lg-text-1 truncate max-w-[320px] inline-flex items-center gap-1.5 hover:opacity-80 select-text"
                      title="点击复制路径"
                    >
                      <span className="truncate">{diagnostics?.dataDir || "-"}</span>
                      <Copy className="h-3 w-3 shrink-0 opacity-60" />
                    </button>
                  </div>
                  <div className="flex items-center justify-between rounded-xl lg-input px-3 py-2">
                    <span className="lg-text-3">SQLite 磁盘占用</span>
                    <span className="font-mono lg-text-1">{formatBytes(diagnostics?.sqliteSizeBytes ?? 0)}</span>
                  </div>
                </div>
              </SettingCard>
            </>
          )}

          {section === "account" && (
            <>
              <SectionHeader title="账号与多端安全" subtitle="管理个人资料、当前设备会话以及远程强制下线" />

              <div className="rounded-2xl lg-card p-3.5 flex items-center justify-between gap-4">
                <div className="flex items-center gap-3 min-w-0">
                  <div
                    className={`h-11 w-11 rounded-[14px] bg-gradient-to-br ${avatarGradient(userId)} text-white font-bold text-sm flex items-center justify-center shadow-md shrink-0`}
                  >
                    {userId.slice(-4)}
                  </div>
                  <div className="min-w-0">
                    <div className="text-sm font-semibold lg-text-1 truncate select-text">{userId}</div>
                    <button
                      type="button"
                      onClick={() => copyValue(diagnostics?.deviceId || "", "设备 ID")}
                      className="text-[11px] font-mono lg-text-3 truncate inline-flex items-center gap-1 hover:opacity-100 select-text"
                      title="点击复制设备 ID"
                    >
                      {diagnostics?.platform || "macos"} · {diagnostics?.deviceId || "-"}
                      <Copy className="h-2.5 w-2.5 shrink-0 opacity-60" />
                    </button>
                  </div>
                </div>
                <button
                  type="button"
                  onClick={() => void reconnect()}
                  className="px-3 py-1.5 rounded-full lg-pill text-xs font-medium flex items-center gap-1.5 shrink-0"
                >
                  <RefreshCw className="h-3.5 w-3.5" /> 立即重连
                </button>
              </div>

              <SettingCard title="修改昵称" desc="通过 S2S /api/server/users/sync 同步更新 CheeseIM 用户资料">
                <form
                  onSubmit={(e) => {
                    e.preventDefault();
                    if (!nickname.trim()) return;
                    void updateNickname(nickname.trim()).then(() => setNickname(""));
                  }}
                  className="flex gap-2"
                >
                  <div className="flex-1 flex items-center gap-2 rounded-xl lg-input px-3">
                    <UserCircle2 className="h-4 w-4 lg-text-3 shrink-0" />
                    <input
                      value={nickname}
                      onChange={(e) => setNickname(e.target.value)}
                      placeholder="输入新昵称..."
                      className="w-full bg-transparent py-1.5 text-xs outline-none select-text"
                    />
                  </div>
                  <button
                    type="submit"
                    disabled={!nickname.trim()}
                    className="px-4 py-1.5 rounded-xl lg-btn-primary disabled:opacity-40 text-xs font-semibold"
                  >
                    保存昵称
                  </button>
                </form>
              </SettingCard>

              <SettingCard title="多端设备踢线" desc="按设备 ID 吊销指定端，或推进全端撤销水位强制所有终端下线">
                <div className="space-y-3">
                  <form
                    onSubmit={(e) => {
                      e.preventDefault();
                      if (!targetDeviceId.trim()) return;
                      void kickoffDevice(targetDeviceId.trim()).then(() => setTargetDeviceId(""));
                    }}
                    className="flex gap-2"
                  >
                    <div className="flex-1 flex items-center gap-2 rounded-xl lg-input px-3">
                      <Smartphone className="h-4 w-4 lg-text-3 shrink-0" />
                      <input
                        value={targetDeviceId}
                        onChange={(e) => setTargetDeviceId(e.target.value)}
                        placeholder="输入目标设备 ID（例如 desk-xxxx）"
                        className="w-full bg-transparent py-1.5 text-xs font-mono outline-none select-text"
                      />
                    </div>
                    <button
                      type="submit"
                      disabled={!targetDeviceId.trim()}
                      className="px-3.5 py-1.5 rounded-xl lg-pill disabled:opacity-40 text-xs font-medium"
                    >
                      踢出设备
                    </button>
                  </form>

                  <div className="flex items-center justify-between pt-2.5 border-t lg-divider">
                    <div>
                      <div className="text-xs font-medium lg-text-1">强制全端下线</div>
                      <div className="text-[11px] lg-text-3">吊销当前账号全部已签发 IM Token 并断开所有在线连接</div>
                    </div>
                    <button
                      type="button"
                      onClick={() => {
                        void WindowService.ConfirmAction(
                          "强制全端下线",
                          "将立即吊销当前账号所有已签发 IM Token，并踢下线全部终端（包含本机），是否继续？",
                          "确认全端下线",
                          "取消",
                          true,
                        ).then((ok) => {
                          if (ok) void kickoffAllDevices();
                        });
                      }}
                      className="px-3.5 py-1.5 rounded-full lg-btn-danger text-xs font-medium shrink-0"
                    >
                      全端下线...
                    </button>
                  </div>
                </div>
              </SettingCard>

              <div>
                <button
                  type="button"
                  onClick={() => {
                    void WindowService.ConfirmAction(
                      "退出当前账号",
                      `确定退出账号 ${userId} 并吊销当前设备 IM Token 吗？`,
                      "退出登录",
                      "取消",
                      false,
                    ).then((ok) => {
                      if (ok) void logout();
                    });
                  }}
                  className="w-full rounded-2xl py-2.5 lg-btn-danger text-xs font-semibold flex items-center justify-center gap-2"
                >
                  <LogOut className="h-4 w-4" />
                  退出当前账号（吊销 IM Token）
                </button>
              </div>
            </>
          )}

          {section === "about" && (
            <>
              <SectionHeader title="关于 CheeseDesk" subtitle="CheeseIM 开源即时通讯系统原生 macOS Liquid Glass 桌面客户端" />

              <SettingCard title="连接与运行时诊断" desc="当前连接的 CheeseIM 服务地址与协议栈">
                <div className="space-y-1.5 text-xs">
                  <DiagRow label="客户端版本" value={diagnostics?.appVersion || "1.0.0-liquid-glass"} />
                  <DiagRow label="连接状态" value={connectionState} />
                  <DiagRow label="HTTP API" value={diagnostics?.apiBaseUrl || "-"} />
                  <DiagRow label="TCP 网关" value={diagnostics?.tcpAddr || "-"} />
                  <DiagRow label="设备标识" value={diagnostics?.deviceId || "-"} />
                  <DiagRow label="传输协议" value="TCP Binary Protobuf + HS256 IM Token + SQLite FTS5" />
                </div>
              </SettingCard>
            </>
          )}
        </div>
      </main>
    </div>
  );
};

const SectionHeader: React.FC<{ title: string; subtitle: string }> = ({ title, subtitle }) => (
  <div>
    <h3 className="text-[15px] font-semibold tracking-tight lg-text-1">{title}</h3>
    <p className="text-xs lg-text-3 mt-0.5">{subtitle}</p>
  </div>
);

const SettingCard: React.FC<{ title: string; desc: string; children: React.ReactNode }> = ({
  title,
  desc,
  children,
}) => (
  <section className="rounded-2xl lg-card p-4 space-y-3">
    <div>
      <div className="text-xs font-semibold lg-text-1">{title}</div>
      <div className="text-[11px] lg-text-3 mt-0.5">{desc}</div>
    </div>
    {children}
  </section>
);

const ToggleRow: React.FC<{
  icon: React.ReactNode;
  label: string;
  desc: string;
  checked: boolean;
  onChange: (next: boolean) => void;
}> = ({ icon, label, desc, checked, onChange }) => (
  <div className="flex items-center justify-between gap-4">
    <div className="flex items-start gap-2.5 min-w-0">
      <div className="mt-0.5 shrink-0">{icon}</div>
      <div className="min-w-0">
        <div className="text-xs font-medium lg-text-1">{label}</div>
        <div className="text-[11px] lg-text-3 mt-0.5">{desc}</div>
      </div>
    </div>
    <button
      type="button"
      role="switch"
      aria-checked={checked}
      onClick={() => onChange(!checked)}
      className={`relative h-5 w-9 rounded-full transition shrink-0 ${
        checked ? "bg-amber-400" : "bg-slate-500/35"
      }`}
    >
      <span
        className={`absolute top-0.5 left-0.5 h-4 w-4 rounded-full bg-white shadow-sm transition-transform ${
          checked ? "translate-x-4" : "translate-x-0"
        }`}
      />
    </button>
  </div>
);

const DiagRow: React.FC<{ label: string; value: string }> = ({ label, value }) => (
  <div className="flex items-center justify-between gap-3 rounded-xl lg-input px-3 py-2">
    <span className="lg-text-3 shrink-0">{label}</span>
    <span className="font-mono lg-text-1 truncate select-text">{value}</span>
  </div>
);

function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}
