import { useMemo, useState } from "react";
import {
  ArrowLeft,
  Eye,
  EyeOff,
  Image,
  KeyRound,
  Languages,
  Lock,
  Moon,
  Phone,
  SlidersHorizontal,
  Sparkles,
  Sun,
  UserRound,
} from "lucide-react";
import {
  extractStructuredError,
  formatErrorDisplay,
  normalizeAppLocale,
  type StructuredErrorInfo,
} from "../../../i18n/errors/index";
import { useIMPlatform, useIMStore } from "../context/IMStoreContext";
import { resolveEffectiveTheme } from "../utils/format";
import { getWallpaperPreset, nextWallpaperMode } from "../utils/wallpapers";
import { StageBackdrop } from "./StageBackdrop";
import { Avatar } from "./ui/Avatar";
import {
  AdaptiveButton,
  AdaptiveButtonGroup,
  AdaptiveCard,
  AdaptiveCheckbox,
  AdaptiveInput,
} from "./ui/glass/AdaptiveControls";

type CardView = "login" | "config" | "token";

function loadRememberedPhone(storageKey: string): { phone: string; remember: boolean } {
  try {
    const saved = localStorage.getItem(storageKey);
    if (saved) return { phone: saved, remember: true };
  } catch {
    // 忽略本地存储权限错误
  }
  return { phone: "13800138001", remember: true };
}

/**
 * 统一跨端登录页：Web 端渲染在带背景舞台容器内，桌面端渲染在原生窗口纯净底面上。
 * 连接参数按宿主 endpointMode 自动适配（Web: HTTP+WS+S2S / Desktop: HTTP+TCP）。
 */
export function LoginView() {
  const platform = useIMPlatform();
  const endpoints = useIMStore((s) => s.endpoints);
  const updateEndpoints = useIMStore((s) => s.updateEndpoints);
  const preferences = useIMStore((s) => s.preferences);
  const updatePreferences = useIMStore((s) => s.updatePreferences);
  const loginWithPhone = useIMStore((s) => s.loginWithPhone);
  const loginWithToken = useIMStore((s) => s.loginWithToken);
  const authBusy = useIMStore((s) => s.authBusy);
  const forceLogoutNotice = useIMStore((s) => s.forceLogoutNotice);
  const clearForceLogoutNotice = useIMStore((s) => s.clearForceLogoutNotice);

  const storageKey = platform.rememberPhoneStorageKey || "cheeseim.last_phone.v1";
  const initialAccount = useMemo(() => loadRememberedPhone(storageKey), [storageKey]);
  const [view, setView] = useState<CardView>("login");
  const [phone, setPhone] = useState(initialAccount.phone);
  const [password, setPassword] = useState(() => {
    const digits = initialAccount.phone.replace(/\D/g, "");
    return digits.length >= 6 ? digits.slice(-6) : "";
  });
  const [rememberAccount, setRememberAccount] = useState(initialAccount.remember);
  const [showPassword, setShowPassword] = useState(false);
  const [rawToken, setRawToken] = useState("");
  const [errorInfo, setErrorInfo] = useState<StructuredErrorInfo | null>(null);
  const locale = normalizeAppLocale(preferences.locale);
  const error = errorInfo ? formatErrorDisplay(locale, errorInfo) : null;

  const effectiveTheme = resolveEffectiveTheme(preferences.theme);
  const wallpaper = preferences.wallpaper || "mist";
  const wallpaperPreset = wallpaper !== "none" ? getWallpaperPreset(wallpaper) : null;
  const trimmedPhone = phone.trim();

  const tokenPreview = useMemo(() => {
    const clean = rawToken.trim().replace(/^Bearer\s+/i, "");
    if (!clean || !platform.decodeTokenPreview) return null;
    return platform.decodeTokenPreview(clean);
  }, [rawToken, platform]);

  const handlePhoneChange = (val: string) => {
    setPhone(val);
    const digits = val.replace(/\D/g, "");
    if (digits.length >= 6) {
      setPassword(digits.slice(-6));
    }
  };

  const handlePhoneSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setErrorInfo(null);
    clearForceLogoutNotice();
    try {
      try {
        if (rememberAccount && phone.trim()) {
          localStorage.setItem(storageKey, phone.trim());
        } else {
          localStorage.removeItem(storageKey);
        }
      } catch {
        // 忽略本地存储权限错误
      }
      await loginWithPhone(phone, password);
    } catch (err) {
      setErrorInfo(extractStructuredError(err));
    }
  };

  const handleTokenSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setErrorInfo(null);
    clearForceLogoutNotice();
    try {
      await loginWithToken(rawToken);
    } catch (err) {
      setErrorInfo(extractStructuredError(err));
    }
  };

  const isDarkStage =
    platform.isDarkLoginBackdrop !== undefined
      ? platform.isDarkLoginBackdrop
      : effectiveTheme === "dark" || Boolean(wallpaperPreset?.isDarkSurface);

  const stageClassName =
    platform.variant === "web" ? "web-stage web-stage--login" : "desk-login-stage wails-drag";

  return (
    <div className={stageClassName} style={{ color: "var(--ink-primary)" }}>
      {platform.renderLoginBackdrop ? (
        platform.renderLoginBackdrop()
      ) : (
        <StageBackdrop wallpaper={wallpaper} effectiveTheme={effectiveTheme} surface="stage" />
      )}

      <div className="relative z-10 w-full max-w-[400px] flex flex-col items-center animate-modal-in wails-nodrag">
        <h1
          className="brand-wordmark m-0 mb-6 text-center"
          style={{
            color: isDarkStage ? "#f8fafc" : "#111827",
            textShadow: isDarkStage
              ? "0 4px 24px rgba(0, 0, 0, 0.45)"
              : "0 2px 16px rgba(255, 255, 255, 0.72)",
          }}
        >
          {platform.brandName}
        </h1>

        <AdaptiveCard
          glassEnabled={wallpaper !== "none"}
          glassTint={effectiveTheme === "dark" ? 0.58 : 0.76}
          glassBlur={6}
          glassLive={wallpaper.startsWith("dyn-")}
          className="w-full min-h-[388px] rounded-[20px] px-7 pt-5 pb-6 flex flex-col"
          plainStyle={{
            background: "var(--bg-canvas)",
            border: platform.variant === "desktop" ? "1px solid var(--border-hairline)" : undefined,
            boxShadow: "var(--shadow-shell)",
          }}
        >
          {/* 卡片顶部角标栏 */}
          <div className="flex items-center justify-between mb-2 shrink-0">
            {view === "login" ? (
              <AdaptiveButton
                variant="subtle"
                glassSize="md"
                glassIconOnly
                onClick={() => {
                  setErrorInfo(null);
                  setView("config");
                }}
                aria-label="服务端点与高级配置"
                title="连接配置"
                plainClassName="w-8 h-8"
              >
                <SlidersHorizontal size={16} />
              </AdaptiveButton>
            ) : (
              <AdaptiveButton
                variant="subtle"
                glassSize="sm"
                onClick={() => {
                  setErrorInfo(null);
                  setView("login");
                }}
                aria-label="返回登录"
              >
                <ArrowLeft size={14} />
                返回
              </AdaptiveButton>
            )}

            <div className="flex items-center gap-2">
              {platform.renderLoginHeaderActions?.()}
              <AdaptiveButtonGroup
                ariaLabel={platform.renderLoginHeaderActions ? "外观快捷切换" : "外观与背景快捷切换"}
                glassSize="md"
                items={[
                  ...(!platform.renderLoginHeaderActions
                    ? [
                        {
                          key: "wallpaper",
                          ariaLabel: "切换背景壁纸",
                          title: `切换背景（${wallpaperPreset ? wallpaperPreset.label : "无壁纸"}）`,
                          icon: <Image size={16} />,
                          onClick: () =>
                            void updatePreferences({ wallpaper: nextWallpaperMode(wallpaper) }),
                        },
                      ]
                    : []),
                  {
                    key: "liquid-glass",
                    ariaLabel: "切换液态玻璃效果",
                    title: preferences.liquidGlass
                      ? "关闭液态玻璃（Liquid Glass）"
                      : "开启液态玻璃（Liquid Glass）",
                    active: Boolean(preferences.liquidGlass),
                    icon: <Sparkles size={16} />,
                    onClick: () =>
                      void updatePreferences({ liquidGlass: !preferences.liquidGlass }),
                  },
                  {
                    key: "locale",
                    ariaLabel: locale === "zh-CN" ? "Switch to English" : "切换为中文",
                    title: locale === "zh-CN" ? "Switch to English" : "切换为中文",
                    icon: <Languages size={16} />,
                    onClick: () =>
                      void updatePreferences({
                        locale: locale === "zh-CN" ? "en-US" : "zh-CN",
                      }),
                  },
                  {
                    key: "theme",
                    ariaLabel: "切换主题",
                    title: effectiveTheme === "dark" ? "切换到浅色模式" : "切换到深色模式",
                    icon: effectiveTheme === "dark" ? <Sun size={16} /> : <Moon size={16} />,
                    onClick: () =>
                      void updatePreferences({
                        theme: effectiveTheme === "dark" ? "light" : "dark",
                      }),
                  },
                ]}
              />
            </div>
          </div>

          {/* 1. 主登录视图 */}
          {view === "login" && (
            <div className="flex-1 flex flex-col justify-between px-0.5">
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
                    className="px-3 py-2 rounded-[9px] text-xs break-words"
                    style={{
                      background: "var(--status-danger-bg)",
                      color: "var(--status-danger)",
                    }}
                  >
                    {error}
                  </div>
                )}

                <AdaptiveButton
                  type="submit"
                  variant="primary"
                  glassSize="lg"
                  disabled={authBusy}
                  className="w-full mt-2"
                  plainClassName="h-12 text-[14px]"
                  glassClassName="rounded-[14px]"
                >
                  {authBusy ? "登录中..." : "登录"}
                </AdaptiveButton>
              </form>

              <div
                className="mt-4 pt-1 flex items-center justify-between text-xs"
                style={{ color: "var(--ink-tertiary)" }}
              >
                <AdaptiveCheckbox
                  checked={rememberAccount}
                  onChange={setRememberAccount}
                  label="记住账号"
                />
                {platform.allowTokenLogin && (
                  <button
                    type="button"
                    onClick={() => {
                      setErrorInfo(null);
                      setView("token");
                    }}
                    className="border-0 bg-transparent p-0 text-xs cursor-pointer transition-colors hover:underline"
                    style={{ color: "var(--ink-secondary)" }}
                  >
                    IM Token 登录
                  </button>
                )}
              </div>
            </div>
          )}

          {/* 2. 连接配置面板 */}
          {view === "config" && (
            <div className="px-1 pb-1 space-y-4">
              <div className="flex items-center justify-between">
                <h2 className="text-[14px] font-semibold m-0">连接配置</h2>
                {platform.allowTokenLogin && (
                  <button
                    type="button"
                    onClick={() => {
                      setErrorInfo(null);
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
                )}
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
                  <AdaptiveInput
                    id="cfg-api"
                    value={endpoints.apiBaseUrl}
                    onValueChange={(apiBaseUrl) => updateEndpoints({ apiBaseUrl })}
                    placeholder={
                      platform.endpointMode === "web"
                        ? "留空走同源代理 /api"
                        : "例如 http://127.0.0.1:18079"
                    }
                    ariaLabel="HTTP API 地址"
                    inputClassName="font-mono-tabular text-xs"
                  />
                </div>

                {platform.endpointMode === "web" ? (
                  <>
                    <div>
                      <label
                        htmlFor="cfg-ws"
                        className="block text-xs mb-1"
                        style={{ color: "var(--ink-secondary)" }}
                      >
                        WebSocket 地址
                      </label>
                      <AdaptiveInput
                        id="cfg-ws"
                        value={endpoints.wsUrl || ""}
                        onValueChange={(wsUrl) => updateEndpoints({ wsUrl })}
                        placeholder="留空走同源代理 /ws"
                        ariaLabel="WebSocket 地址"
                        inputClassName="font-mono-tabular text-xs"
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
                      <AdaptiveInput
                        id="cfg-secret"
                        type="password"
                        value={endpoints.serverApiSecret || ""}
                        onValueChange={(serverApiSecret) =>
                          updateEndpoints({ serverApiSecret })
                        }
                        ariaLabel="S2S Secret"
                        inputClassName="font-mono-tabular text-xs"
                      />
                    </div>
                  </>
                ) : (
                  <div>
                    <label
                      htmlFor="cfg-tcp"
                      className="block text-xs mb-1"
                      style={{ color: "var(--ink-secondary)" }}
                    >
                      TCP 网关地址
                    </label>
                    <AdaptiveInput
                      id="cfg-tcp"
                      value={endpoints.tcpAddr || ""}
                      onValueChange={(tcpAddr) => updateEndpoints({ tcpAddr })}
                      placeholder="例如 127.0.0.1:5148"
                      ariaLabel="TCP 网关地址"
                      inputClassName="font-mono-tabular text-xs"
                    />
                  </div>
                )}
              </div>

              <AdaptiveButton
                variant="primary"
                glassSize="md"
                onClick={() => setView("login")}
                className="w-full"
              >
                完成
              </AdaptiveButton>
            </div>
          )}

          {/* 3. IM Token 直连 */}
          {view === "token" && platform.allowTokenLogin && (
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
                    background: tokenPreview.ok
                      ? "var(--status-ok-bg)"
                      : "var(--status-danger-bg)",
                    color: tokenPreview.ok ? "var(--status-ok)" : "var(--status-danger)",
                  }}
                >
                  {tokenPreview.ok ? tokenPreview.summary : tokenPreview.message}
                </div>
              )}

              {error && (
                <div
                  className="px-3 py-2 rounded-[8px] text-xs break-words"
                  style={{
                    background: "var(--status-danger-bg)",
                    color: "var(--status-danger)",
                  }}
                >
                  {error}
                </div>
              )}

              <AdaptiveButton
                type="submit"
                variant="primary"
                glassSize="md"
                disabled={authBusy || !rawToken.trim()}
                className="w-full"
              >
                {authBusy ? "连接中..." : "使用 Token 登录"}
              </AdaptiveButton>
            </form>
          )}
        </AdaptiveCard>
      </div>
    </div>
  );
}
