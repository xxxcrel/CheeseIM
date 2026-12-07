import { useMemo, useState } from "react";
import { ChevronDown, ChevronRight, KeyRound, Moon, Phone, Server, Sun } from "lucide-react";
import { decodeImTokenClaims } from "../protocol/jwt";
import { resolveEffectiveTheme, useWebStore } from "../store/webStore";

type LoginTab = "phone" | "token";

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

  const [tab, setTab] = useState<LoginTab>("phone");
  const [phone, setPhone] = useState("13800138001");
  const [password, setPassword] = useState("138001");
  const [rawToken, setRawToken] = useState("");
  const [endpointOpen, setEndpointOpen] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const effectiveTheme = resolveEffectiveTheme(preferences.theme);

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

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setError(null);
    clearForceLogoutNotice();
    try {
      if (tab === "phone") {
        await loginWithPhone(phone, password);
      } else {
        await loginWithToken(rawToken);
      }
    } catch (err) {
      setError(err instanceof Error ? err.message : "登录失败");
    }
  };

  return (
    <div
      className={`web-stage ${preferences.wallpaper === "mist" ? "web-stage--mist" : ""}`}
      style={{ color: "var(--ink-primary)" }}
    >
      <div className="w-full max-w-[440px] flex flex-col gap-3">
        <div className="flex items-center justify-between px-1">
          <div className="flex items-center gap-2.5">
            <div
              className="w-7 h-7 rounded-[7px] flex items-center justify-center text-xs font-semibold"
              style={{
                background: "var(--ink-primary)",
                color: "var(--bg-canvas)",
                boxShadow: "var(--shadow-modal)",
              }}
            >
              C
            </div>
            <span className="text-sm font-semibold tracking-tight">CheeseWeb</span>
            <span
              className="text-[11px] px-1.5 py-0.5 rounded-[4px] font-mono-tabular"
              style={{
                background: "var(--bg-elevated)",
                color: "var(--ink-secondary)",
                border: "1px solid var(--border-hairline)",
              }}
            >
              Protobuf WS
            </span>
          </div>
          <button
            type="button"
            className="editorial-icon-btn"
            title="切换主题"
            style={{ background: "var(--bg-elevated)", border: "1px solid var(--border-hairline)" }}
            onClick={() => updatePreferences({ theme: effectiveTheme === "dark" ? "light" : "dark" })}
          >
            {effectiveTheme === "dark" ? <Sun size={16} /> : <Moon size={16} />}
          </button>
        </div>

        <div
          className="w-full rounded-[12px] p-6"
          style={{
            background: "var(--bg-canvas)",
            border: "1px solid var(--border-hairline)",
            boxShadow: "var(--shadow-shell)",
          }}
        >
          <div className="mb-5">
            <h1 className="text-base font-semibold tracking-tight m-0">连接到 CheeseIM 工作台</h1>
            <p className="text-xs mt-1 m-0" style={{ color: "var(--ink-secondary)" }}>
              使用无状态 HS256 IM Token 或本地开发快捷账号接入实时网关。
            </p>
          </div>

          {forceLogoutNotice && (
            <div
              className="mb-4 px-3 py-2 rounded-[6px] text-xs"
              style={{
                background: "var(--status-warn-bg)",
                color: "var(--status-warn)",
                border: "1px solid var(--border-hairline)",
              }}
            >
              {forceLogoutNotice}
            </div>
          )}

          {/* 登录方式切换 */}
          <div
            className="grid grid-cols-2 p-0.5 rounded-[6px] mb-5"
            style={{ background: "var(--bg-surface)" }}
          >
            <button
              type="button"
              onClick={() => {
                setTab("phone");
                setError(null);
              }}
              className="flex items-center justify-center gap-1.5 py-1.5 text-xs font-medium rounded-[5px] cursor-pointer transition-colors"
              style={{
                background: tab === "phone" ? "var(--bg-canvas)" : "transparent",
                color: tab === "phone" ? "var(--ink-primary)" : "var(--ink-secondary)",
                border: tab === "phone" ? "1px solid var(--border-hairline)" : "1px solid transparent",
              }}
            >
              <Phone size={13} />
              开发快捷登录
            </button>
            <button
              type="button"
              onClick={() => {
                setTab("token");
                setError(null);
              }}
              className="flex items-center justify-center gap-1.5 py-1.5 text-xs font-medium rounded-[5px] cursor-pointer transition-colors"
              style={{
                background: tab === "token" ? "var(--bg-canvas)" : "transparent",
                color: tab === "token" ? "var(--ink-primary)" : "var(--ink-secondary)",
                border: tab === "token" ? "1px solid var(--border-hairline)" : "1px solid transparent",
              }}
            >
              <KeyRound size={13} />
              IM Token 直连
            </button>
          </div>

          <form onSubmit={handleSubmit} className="space-y-3.5">
            {tab === "phone" ? (
              <>
                <div>
                  <label
                    className="block text-xs font-medium mb-1"
                    style={{ color: "var(--ink-secondary)" }}
                  >
                    手机号（User ID）
                  </label>
                  <input
                    className="editorial-input font-mono-tabular"
                    value={phone}
                    onChange={(e) => handlePhoneChange(e.target.value)}
                    placeholder="例如 13800138001"
                    autoFocus
                  />
                </div>
                <div>
                  <label
                    className="block text-xs font-medium mb-1"
                    style={{ color: "var(--ink-secondary)" }}
                  >
                    密码（默认手机号后 6 位）
                  </label>
                  <input
                    type="password"
                    className="editorial-input font-mono-tabular"
                    value={password}
                    onChange={(e) => setPassword(e.target.value)}
                    placeholder="后 6 位数字"
                  />
                </div>
              </>
            ) : (
              <div>
                <label
                  className="block text-xs font-medium mb-1"
                  style={{ color: "var(--ink-secondary)" }}
                >
                  HS256 IM Token
                </label>
                <textarea
                  rows={4}
                  className="editorial-input font-mono-tabular resize-none"
                  value={rawToken}
                  onChange={(e) => setRawToken(e.target.value)}
                  placeholder="粘贴业务后端签发的 eyJhbGciOiJIUzI1NiJ9..."
                  autoFocus
                />
                {tokenPreview && (
                  <div
                    className="mt-2 px-2.5 py-2 rounded-[6px] text-xs font-mono-tabular"
                    style={{
                      background: tokenPreview.ok ? "var(--bg-surface)" : "var(--status-danger-bg)",
                      color: tokenPreview.ok ? "var(--ink-secondary)" : "var(--status-danger)",
                    }}
                  >
                    {tokenPreview.ok ? (
                      <div className="space-y-0.5">
                        <div>sub: {tokenPreview.claims.sub}</div>
                        <div>
                          did: {tokenPreview.claims.did} · pid: {tokenPreview.claims.pid}
                        </div>
                      </div>
                    ) : (
                      tokenPreview.message
                    )}
                  </div>
                )}
              </div>
            )}

            {error && (
              <div
                className="px-3 py-2 rounded-[6px] text-xs"
                style={{ background: "var(--status-danger-bg)", color: "var(--status-danger)" }}
              >
                {error}
              </div>
            )}

            <button
              type="submit"
              disabled={authBusy || (tab === "token" && (!tokenPreview || !tokenPreview.ok))}
              className="editorial-btn-primary w-full py-2"
            >
              {authBusy ? "正在连接..." : "登录并建立连接"}
            </button>
          </form>

          {/* 折叠式服务端点配置 */}
          <div
            className="mt-5 pt-4"
            style={{ borderTop: "1px solid var(--border-hairline)" }}
          >
            <button
              type="button"
              onClick={() => setEndpointOpen((v) => !v)}
              className="w-full flex items-center justify-between text-xs font-medium cursor-pointer bg-transparent border-0 p-0"
              style={{ color: "var(--ink-secondary)" }}
            >
              <span className="flex items-center gap-1.5">
                <Server size={13} />
                服务端点配置
              </span>
              {endpointOpen ? <ChevronDown size={14} /> : <ChevronRight size={14} />}
            </button>

            {endpointOpen && (
              <div className="mt-3 space-y-2.5">
                <div>
                  <label
                    className="block text-[11px] mb-1"
                    style={{ color: "var(--ink-tertiary)" }}
                  >
                    HTTP API Base URL（留空走 Vite 代理 /api → 127.0.0.1:18079）
                  </label>
                  <input
                    className="editorial-input font-mono-tabular text-xs"
                    value={endpoints.apiBaseUrl}
                    onChange={(e) => updateEndpoints({ apiBaseUrl: e.target.value })}
                    placeholder="留空默认同源代理，或填 http://127.0.0.1:18079"
                  />
                </div>
                <div>
                  <label
                    className="block text-[11px] mb-1"
                    style={{ color: "var(--ink-tertiary)" }}
                  >
                    WebSocket URL（留空走 Vite 代理 /ws → 127.0.0.1:5147/ws）
                  </label>
                  <input
                    className="editorial-input font-mono-tabular text-xs"
                    value={endpoints.wsUrl}
                    onChange={(e) => updateEndpoints({ wsUrl: e.target.value })}
                    placeholder="留空默认 /ws，或填 ws://127.0.0.1:5147/ws"
                  />
                </div>
                <div>
                  <label
                    className="block text-[11px] mb-1"
                    style={{ color: "var(--ink-tertiary)" }}
                  >
                    X-IM-Server-Secret（仅本地快捷登录与建群使用）
                  </label>
                  <input
                    type="password"
                    className="editorial-input font-mono-tabular text-xs"
                    value={endpoints.serverApiSecret}
                    onChange={(e) => updateEndpoints({ serverApiSecret: e.target.value })}
                  />
                </div>
              </div>
            )}
          </div>
        </div>
      </div>
    </div>
  );
}
