import { useMemo, useState } from "react";
import {
  ArrowLeft,
  Eye,
  EyeOff,
  Image,
  KeyRound,
  Lock,
  Moon,
  Phone,
  SlidersHorizontal,
  Sun,
  UserRound,
} from "lucide-react";
import { decodeImTokenClaims } from "../protocol/jwt";
import { resolveEffectiveTheme, useWebStore } from "../store/webStore";
import { getWallpaperPreset, nextWallpaperMode } from "../utils/wallpapers";
import { StageBackdrop } from "./StageBackdrop";
import { Avatar } from "./ui/Avatar";

type CardView = "login" | "config" | "token";

const LAST_PHONE_KEY = "cheeseweb.last_phone.v1";

function loadRememberedPhone(): { phone: string; remember: boolean } {
  try {
    const saved = localStorage.getItem(LAST_PHONE_KEY);
    if (saved) return { phone: saved, remember: true };
  } catch {
    // ignore storage errors
  }
  return { phone: "13800138001", remember: true };
}

export function LoginView() {
  const endpoints = useWebStore((s) => s.endpoints);
  const updateEndpoints = useWebStore((s) => s.updateEndpoints);
  const preferences = useWebStore((s) => s.preferences);
  const updatePreferences = useWebStore((s) => s.updatePreferences);
  const loginWithPhone = useWebStore((s) => s.loginWithPhone);
  const loginWithToken = useWebStore((s) => s.loginWithToken);
  const authBusy = useWebStore((s) => s.authBusy);
  const forceLogoutNotice = useWebStore((s) => s.forceLogoutNotice);
  const clearForceLogoutNotice = useWebStore((s) => s.clearForceLogoutNotice);

  const initialAccount = useMemo(() => loadRememberedPhone(), []);
  const [view, setView] = useState<CardView>("login");
  const [phone, setPhone] = useState(initialAccount.phone);
  const [password, setPassword] = useState(() => {
    const digits = initialAccount.phone.replace(/\D/g, "");
    return digits.length >= 6 ? digits.slice(-6) : "";
  });
  const [rememberAccount, setRememberAccount] = useState(initialAccount.remember);
  const [showPassword, setShowPassword] = useState(false);
  const [rawToken, setRawToken] = useState("");
  const [error, setError] = useState<string | null>(null);

  const effectiveTheme = resolveEffectiveTheme(preferences.theme);
  const wallpaperPreset = getWallpaperPreset(preferences.wallpaper);
  const trimmedPhone = phone.trim();

  const tokenPreview = useMemo(() => {
    const clean = rawToken.trim().replace(/^Bearer\s+/i, "");
    if (!clean) return null;
    try {
      return { ok: true as const, claims: decodeImTokenClaims(clean) };
    } catch (e) {
      return { ok: false as const, message: e instanceof Error ? e.message : "Token 格式无效" };
    }
  }, [rawToken]);

  const handlePhoneChange = (val: string) => {
    setPhone(val);
    const digits = val.replace(/\D/g, "");
    if (digits.length >= 6) {
      setPassword(digits.slice(-6));
    }
  };

  const handlePhoneSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setError(null);
    clearForceLogoutNotice();
    try {
      try {
        if (rememberAccount && phone.trim()) {
          localStorage.setItem(LAST_PHONE_KEY, phone.trim());
        } else {
          localStorage.removeItem(LAST_PHONE_KEY);
        }
      } catch {
        // ignore storage errors
      }
      await loginWithPhone(phone, password);
    } catch (err) {
      setError(err instanceof Error ? err.message : "登录失败");
    }
  };

  const handleTokenSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setError(null);
    clearForceLogoutNotice();
    try {
      await loginWithToken(rawToken);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Token 登录失败");
    }
  };

  const isDarkStage = effectiveTheme === "dark" || Boolean(wallpaperPreset.isDarkSurface);

  return (
    <div className="web-stage web-stage--login" style={{ color: "var(--ink-primary)" }}>
      <StageBackdrop wallpaper={preferences.wallpaper} effectiveTheme={effectiveTheme} />

      <div className="relative z-10 w-full max-w-[400px] flex flex-col items-center animate-modal-in">
        {/* 框上方居中美术字体标题 */}
        <h1
          className="brand-wordmark m-0 mb-6 text-center"
          style={{
            color: isDarkStage ? "#f8fafc" : "#111827",
            textShadow: isDarkStage
              ? "0 4px 24px rgba(0, 0, 0, 0.45)"
              : "0 2px 16px rgba(255, 255, 255, 0.72)",
          }}
        >
          CheeseWeb
        </h1>

        <div
          className="w-full min-h-[388px] rounded-[20px] px-7 pt-5 pb-6 flex flex-col"
          style={{
            background: "var(--bg-canvas)",
            boxShadow: "var(--shadow-shell)",
          }}
        >
          {/* 卡片顶部角标栏：左上角配置按钮，右上角轻量外观切换 */}
          <div className="flex items-center justify-between mb-2 shrink-0">
          {view === "login" ? (
            <button
              type="button"
              onClick={() => {
                setError(null);
                setView("config");
              }}
              aria-label="服务端点与高级配置"
              title="连接配置"
              className="editorial-icon-btn w-8 h-8"
            >
              <SlidersHorizontal size={15} />
            </button>
          ) : (
            <button
              type="button"
              onClick={() => {
                setError(null);
                setView("login");
              }}
              aria-label="返回登录"
              className="inline-flex items-center gap-1 text-xs font-medium px-2 py-1 rounded-[7px] border-0 bg-transparent cursor-pointer transition-colors"
              style={{ color: "var(--ink-secondary)" }}
            >
              <ArrowLeft size={14} />
              返回
            </button>
          )}

          <div className="flex items-center gap-1">
            <button
              type="button"
              className="editorial-icon-btn w-8 h-8"
              title={`切换背景（${wallpaperPreset.label}）`}
              aria-label="切换舞台背景"
              onClick={() =>
                updatePreferences({ wallpaper: nextWallpaperMode(preferences.wallpaper) })
              }
            >
              <Image size={14} />
            </button>
            <button
              type="button"
              className="editorial-icon-btn w-8 h-8"
              title={effectiveTheme === "dark" ? "切换到浅色模式" : "切换到深色模式"}
              aria-label="切换主题"
              onClick={() =>
                updatePreferences({ theme: effectiveTheme === "dark" ? "light" : "dark" })
              }
            >
              {effectiveTheme === "dark" ? <Sun size={15} /> : <Moon size={15} />}
            </button>
          </div>
        </div>

        {/* 1. 极简主登录视图 */}
        {view === "login" && (
          <div className="flex-1 flex flex-col justify-between px-0.5">
            {/* 顶部动态账号头像预览 */}
            <div className="flex flex-col items-center pt-1 pb-5">
              <Avatar
                seed={trimmedPhone}
                label={trimmedPhone}
                size="xl"
                ring
                emptyIcon={<UserRound size={24} />}
              />
            </div>

            {forceLogoutNotice && (
              <div
                className="mb-4 px-3 py-2 rounded-[9px] text-xs text-center"
                style={{
                  background: "var(--status-warn-bg)",
                  color: "var(--status-warn)",
                }}
              >
                {forceLogoutNotice}
              </div>
            )}

            <form onSubmit={handlePhoneSubmit} className="flex flex-col gap-3.5">
              <label className="input-shell rounded-[11px] h-12 px-3.5 flex items-center gap-2.5 cursor-text">
                <span
                  className="inline-flex items-center gap-1.5 text-[13px] font-medium shrink-0 select-none"
                  style={{ color: "var(--ink-secondary)" }}
                >
                  <Phone size={14} style={{ color: "var(--ink-tertiary)" }} />
                  账号
                </span>
                <span
                  aria-hidden="true"
                  className="w-px h-4 shrink-0"
                  style={{ background: "var(--border-hairline)" }}
                />
                <input
                  aria-label="手机号"
                  className="plain-input flex-1 min-w-0 font-mono-tabular text-[14px]"
                  value={phone}
                  onChange={(e) => handlePhoneChange(e.target.value)}
                  placeholder="请输入手机号"
                  autoFocus
                />
              </label>

              <label className="input-shell rounded-[11px] h-12 pl-3.5 pr-1.5 flex items-center gap-2.5 cursor-text">
                <span
                  className="inline-flex items-center gap-1.5 text-[13px] font-medium shrink-0 select-none"
                  style={{ color: "var(--ink-secondary)" }}
                >
                  <Lock size={14} style={{ color: "var(--ink-tertiary)" }} />
                  密码
                </span>
                <span
                  aria-hidden="true"
                  className="w-px h-4 shrink-0"
                  style={{ background: "var(--border-hairline)" }}
                />
                <input
                  aria-label="密码"
                  type={showPassword ? "text" : "password"}
                  className="plain-input flex-1 min-w-0 font-mono-tabular text-[14px]"
                  value={password}
                  onChange={(e) => setPassword(e.target.value)}
                  placeholder="请输入密码"
                />
                <button
                  type="button"
                  onClick={() => setShowPassword((prev) => !prev)}
                  aria-label={showPassword ? "隐藏密码" : "显示密码"}
                  title={showPassword ? "隐藏密码" : "显示密码"}
                  className="editorial-icon-btn w-8 h-8 shrink-0"
                >
                  {showPassword ? <EyeOff size={15} /> : <Eye size={15} />}
                </button>
              </label>

              {error && (
                <div
                  className="px-3 py-2 rounded-[9px] text-xs"
                  style={{
                    background: "var(--status-danger-bg)",
                    color: "var(--status-danger)",
                  }}
                >
                  {error}
                </div>
              )}

              <button
                type="submit"
                disabled={authBusy}
                className="editorial-btn-primary w-full h-12 mt-2 text-[14px]"
              >
                {authBusy ? "登录中..." : "登录"}
              </button>
            </form>

            {/* 底部轻量操作行 */}
            <div
              className="mt-4 pt-1 flex items-center justify-between text-xs"
              style={{ color: "var(--ink-tertiary)" }}
            >
              <label className="inline-flex items-center gap-1.5 cursor-pointer select-none">
                <input
                  type="checkbox"
                  checked={rememberAccount}
                  onChange={(e) => setRememberAccount(e.target.checked)}
                  className="w-3.5 h-3.5 rounded accent-[var(--accent)] cursor-pointer"
                />
                <span>记住账号</span>
              </label>
              <button
                type="button"
                onClick={() => {
                  setError(null);
                  setView("token");
                }}
                className="border-0 bg-transparent p-0 text-xs cursor-pointer transition-colors hover:underline"
                style={{ color: "var(--ink-secondary)" }}
              >
                IM Token 登录
              </button>
            </div>
          </div>
        )}

        {/* 2. 左上角进入的连接配置面板 */}
        {view === "config" && (
          <div className="px-1 pb-1 space-y-4">
            <div className="flex items-center justify-between">
              <h2 className="text-[14px] font-semibold m-0">连接配置</h2>
              <button
                type="button"
                onClick={() => {
                  setError(null);
                  setView("token");
                }}
                className="inline-flex items-center gap-1 text-xs font-medium px-2.5 py-1 rounded-[7px] border-0 cursor-pointer transition-colors"
                style={{
                  background: "var(--accent-soft)",
                  color: "var(--accent)",
                }}
              >
                <KeyRound size={12} />
                IM Token 直连
              </button>
            </div>

            <div className="space-y-3">
              <div>
                <label
                  htmlFor="cfg-api"
                  className="block text-xs mb-1"
                  style={{ color: "var(--ink-secondary)" }}
                >
                  HTTP API 地址
                </label>
                <input
                  id="cfg-api"
                  className="editorial-input font-mono-tabular text-xs"
                  value={endpoints.apiBaseUrl}
                  onChange={(e) => updateEndpoints({ apiBaseUrl: e.target.value })}
                  placeholder="留空走同源代理 /api"
                />
              </div>

              <div>
                <label
                  htmlFor="cfg-ws"
                  className="block text-xs mb-1"
                  style={{ color: "var(--ink-secondary)" }}
                >
                  WebSocket 地址
                </label>
                <input
                  id="cfg-ws"
                  className="editorial-input font-mono-tabular text-xs"
                  value={endpoints.wsUrl}
                  onChange={(e) => updateEndpoints({ wsUrl: e.target.value })}
                  placeholder="留空走同源代理 /ws"
                />
              </div>

              <div>
                <label
                  htmlFor="cfg-secret"
                  className="block text-xs mb-1"
                  style={{ color: "var(--ink-secondary)" }}
                >
                  S2S Secret
                </label>
                <input
                  id="cfg-secret"
                  type="password"
                  className="editorial-input font-mono-tabular text-xs"
                  value={endpoints.serverApiSecret}
                  onChange={(e) => updateEndpoints({ serverApiSecret: e.target.value })}
                />
              </div>
            </div>

            <button
              type="button"
              onClick={() => setView("login")}
              className="editorial-btn-primary w-full h-9 text-xs"
            >
              完成
            </button>
          </div>
        )}

        {/* 3. 高级：IM Token 直连 */}
        {view === "token" && (
          <form onSubmit={handleTokenSubmit} className="px-1 pb-1 space-y-3.5">
            <h2 className="text-[14px] font-semibold m-0">IM Token 直连</h2>

            <textarea
              aria-label="HS256 IM Token"
              rows={4}
              className="editorial-input font-mono-tabular text-xs resize-none"
              value={rawToken}
              onChange={(e) => setRawToken(e.target.value)}
              placeholder="粘贴 HS256 IM Token..."
              autoFocus
            />

            {tokenPreview && (
              <div
                className="px-3 py-2 rounded-[8px] text-xs font-mono-tabular"
                style={{
                  background: tokenPreview.ok ? "var(--status-ok-bg)" : "var(--status-danger-bg)",
                  color: tokenPreview.ok ? "var(--status-ok)" : "var(--status-danger)",
                }}
              >
                {tokenPreview.ok
                  ? `sub=${tokenPreview.claims.sub} · did=${tokenPreview.claims.did || "-"}`
                  : tokenPreview.message}
              </div>
            )}

            {error && (
              <div
                className="px-3 py-2 rounded-[8px] text-xs"
                style={{
                  background: "var(--status-danger-bg)",
                  color: "var(--status-danger)",
                }}
              >
                {error}
              </div>
            )}

            <button
              type="submit"
              disabled={authBusy || !rawToken.trim()}
              className="editorial-btn-primary w-full h-10 text-[13.5px]"
            >
              {authBusy ? "连接中..." : "使用 Token 登录"}
            </button>
          </form>
        )}
        </div>
      </div>
    </div>
  );
}
