import { useEffect, useState } from "react";
import type { SettingsStatePayload } from "../../shared/events";
import { getAvatarTone, getInitials } from "../avatar";
import { vscodeBridge } from "../vscodeApi";
import "../settings.css";

const sections = [
  { id: "profile", title: "个人资料" },
  { id: "general", title: "常规设置" },
  { id: "devices", title: "设备管理" },
  { id: "diagnostics", title: "连接与诊断" },
] as const;
type Section = (typeof sections)[number]["id"];

/** 独立设置页从宿主投影读取账号资料、设备与当前生效的偏好。 */
export function SettingsPanel({ settings }: { settings: SettingsStatePayload | null }) {
  const [section, setSection] = useState<Section>("profile");
  const [editedName, setEditedName] = useState<string | null>(null);
  const syncedName = settings?.displayName || "";
  useEffect(() => {
    setEditedName(null);
  }, [syncedName, settings?.userId]);
  if (!settings) return <p className="settings-loading" role="status">正在读取设置…</p>;

  const busy = settings.loading || Boolean(settings.saving);
  const name = syncedName;
  const nickname = editedName ?? name;
  const tone = getAvatarTone(`u:${settings.userId || ""}`);
  const signedIn = Boolean(settings.userId);

  return (
    <main className="personal-settings">
      <h1>设置</h1>
      <div className="settings-layout">
        <nav aria-label="设置分类" className="settings-nav">
          {sections.map(({ id, title }) => (
            <button key={id} type="button" aria-current={section === id ? "page" : undefined}
              onClick={() => setSection(id)}>{title}</button>
          ))}
        </nav>
        <section className="settings-content" aria-labelledby="settings-title">
          <h2 id="settings-title">{sections.find(({ id }) => id === section)?.title}</h2>
          {settings.error && <p role="alert" className="settings-error">{settings.error}</p>}
          {settings.notice && <p role="status" className="settings-notice">{settings.notice}</p>}
          {busy && <p role="status">{settings.saving ? "正在保存…" : "正在刷新…"}</p>}

          {section === "profile" && (signedIn ? (
            <form className="settings-card" onSubmit={(event) => {
              event.preventDefault();
              if (nickname.trim() && nickname.trim() !== name && !busy) {
                vscodeBridge.updateProfile({ nickname: nickname.trim() });
              }
            }}>
              <div className="settings-row">
                <div className="settings-identity">
                  {settings.avatarDataUrl ? <img className="settings-avatar" src={settings.avatarDataUrl} alt="个人头像" /> : (
                    <span className="settings-avatar" aria-hidden="true" style={{ background: tone.bg, color: tone.fg }}>
                      {getInitials(name || settings.userId || "")}
                    </span>
                  )}
                  <div><strong>{name || settings.userId}</strong><small>用户 ID · {settings.userId}</small></div>
                </div>
                <button type="button" className="btn-secondary" disabled={busy}
                  onClick={() => vscodeBridge.uiAction("changeAvatar")}>更换头像</button>
              </div>
              <label className="settings-row"><span>昵称</span>
                <input value={nickname} maxLength={128} disabled={busy} onChange={(e) => setEditedName(e.target.value)} />
              </label>
              <div className="settings-footer">
                <button type="button" className="btn-secondary settings-danger" disabled={busy}
                  onClick={() => vscodeBridge.uiAction("signOut")}>退出登录</button>
                <button type="submit" className="btn-primary" disabled={busy || !nickname.trim() || nickname.trim() === name}>保存昵称</button>
              </div>
            </form>
          ) : <SignIn />)}

          {section === "general" && <div className="settings-card">
            <label className="settings-row">发送快捷键
              <select disabled={busy} value={settings.sendKey}
                onChange={(e) => vscodeBridge.updateSettings({ sendKey: e.target.value === "enter" ? "enter" : "mod+enter" })}>
                <option value="enter">Enter</option><option value="mod+enter">Ctrl / ⌘ + Enter</option>
              </select>
            </label>
            <label className="settings-row">消息密度
              <select disabled={busy} value={settings.density}
                onChange={(e) => vscodeBridge.updateSettings({ density: e.target.value === "compact" ? "compact" : "comfortable" })}>
                <option value="comfortable">舒适</option><option value="compact">紧凑</option>
              </select>
            </label>
            <label className="settings-row">消息接收策略
              <select disabled={busy || !signedIn} value={settings.receiveOpt}
                onChange={(e) => vscodeBridge.updateSettings({ receiveOpt: Number(e.target.value) as 0 | 1 | 2 })}>
                <option value={0}>正常接收</option><option value={2}>全局勿扰</option><option value={1}>全局屏蔽</option>
              </select>
            </label>
            <div className="settings-footer"><button className="btn-secondary" type="button"
              onClick={() => vscodeBridge.uiAction("openVscodeSettings")}>打开 VS Code 扩展设置</button></div>
          </div>}

          {section === "devices" && (signedIn ? <div className="settings-card">
            <div className="settings-row">
              <div><strong>在线设备</strong><small>当前设备 ID · {settings.deviceId || "未知"}</small></div>
              <button className="btn-secondary" type="button" disabled={busy}
                onClick={() => vscodeBridge.deviceAction("refresh")}>刷新列表</button>
            </div>
            {settings.devices.map((device) => {
              const current = device.current || device.deviceId === settings.deviceId;
              return (
                <div className="settings-row" key={device.deviceId}>
                  <div><strong>{device.platformName || "未知平台"}{current && " · 当前设备"}</strong>
                    <small>{device.deviceId}</small>
                    {device.lastActiveTime > 0 && <small>最近活跃 · {new Date(device.lastActiveTime).toLocaleString()}</small>}
                  </div>
                  {!current && <button type="button" className="btn-secondary settings-danger" disabled={busy}
                    onClick={() => vscodeBridge.deviceAction("kickoff", device.deviceId)}>下线设备</button>}
                </div>
              );
            })}
            {!busy && !settings.error && settings.devices.length === 0 && <p>暂无在线设备</p>}
            <div className="settings-footer"><button type="button" className="btn-secondary settings-danger" disabled={busy}
              onClick={() => vscodeBridge.deviceAction("kickoffAll")}>下线全部设备</button></div>
          </div> : <SignIn />)}

          {section === "diagnostics" && <div className="settings-card">
            <dl className="settings-diag">{settings.diagnostics.map((row) => (
              <div key={row.label} className={row.fullWidth ? "settings-wide" : undefined}>
                <dt>{row.label}</dt><dd>{row.value}</dd>
              </div>
            ))}</dl>
            <div className="settings-footer">
              <button type="button" className="btn-secondary" disabled={busy} onClick={() => vscodeBridge.loadSettingsState()}>刷新诊断</button>
              <button type="button" className="btn-secondary" disabled={busy || !signedIn} onClick={() => vscodeBridge.uiAction("reconnect")}>重连网关</button>
            </div>
          </div>}
        </section>
      </div>
    </main>
  );
}

function SignIn() {
  return <button type="button" className="btn-primary" onClick={() => vscodeBridge.uiAction("signIn")}>登录 CheeseIM</button>;
}
