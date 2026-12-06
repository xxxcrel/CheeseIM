import React, { useEffect, useState } from "react";
import {
  AlertTriangle,
  ChevronDown,
  ChevronUp,
  Eye,
  EyeOff,
  KeyRound,
  Loader2,
  Lock,
  Moon,
  Server,
  Smartphone,
  Sun,
} from "lucide-react";
import { AuthService } from "../../bindings/github.com/cheeseim/cheesedesk/internal/service";
import { avatarGradient, resolveEffectiveTheme, useDeskStore } from "../stores/deskStore";

const DEMO_ACCOUNTS = [
  { label: "账号 A", phone: "13800138001", password: "138001" },
  { label: "账号 B", phone: "13800138002", password: "138002" },
];

export const LoginView: React.FC = () => {
  const [mode, setMode] = useState<"phone" | "token">("phone");
  const [phone, setPhone] = useState("13800138001");
  const [password, setPassword] = useState("138001");
  const [showPassword, setShowPassword] = useState(false);
  const [imToken, setImToken] = useState("");
  const [apiBaseUrl, setApiBaseUrl] = useState("http://127.0.0.1:18079");
  const [tcpAddr, setTcpAddr] = useState("127.0.0.1:5148");
  const [deviceInfo, setDeviceInfo] = useState("");
  const [showAdvanced, setShowAdvanced] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState("");

  const preferences = useDeskStore((s) => s.preferences);
  const savePreferences = useDeskStore((s) => s.savePreferences);
  const forceLogoutNotice = useDeskStore((s) => s.forceLogoutNotice);
  const clearForceLogoutNotice = useDeskStore((s) => s.clearForceLogoutNotice);
  const hydrateFromBackend = useDeskStore((s) => s.hydrateFromBackend);

  useEffect(() => {
    AuthService.GetDefaults()
      .then((defaults) => {
        setApiBaseUrl(defaults.apiBaseUrl);
        setTcpAddr(defaults.tcpAddr);
        setDeviceInfo(`${defaults.platform} · ${defaults.deviceId}`);
      })
      .catch(() => {});
  }, []);

  const handlePhoneChange = (nextPhone: string) => {
    const cleaned = nextPhone.trim();
    const prevAutoPassword = phone.length >= 6 ? phone.slice(-6) : "";
    setPhone(nextPhone);
    if (!password || password === prevAutoPassword) {
      setPassword(cleaned.length >= 6 ? cleaned.slice(-6) : "");
    }
  };

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setError("");
    clearForceLogoutNotice();
    setSubmitting(true);
    try {
      if (mode === "phone") {
        await AuthService.LoginWithPhone({
          phone,
          password,
          apiBaseUrl,
          tcpAddr,
        });
      } else {
        await AuthService.LoginWithToken({
          imToken,
          apiBaseUrl,
          tcpAddr,
        });
      }
      await hydrateFromBackend();
    } catch (err) {
      setError(String(err));
    } finally {
      setSubmitting(false);
    }
  };

  const isLight = resolveEffectiveTheme(preferences.theme) === "light";

  return (
    <div className="h-full w-full flex flex-col lg-canvas select-none wails-drag">
      {/* 顶部隐形拖拽区 + 主题快速切换 */}
      <div className="h-[46px] pl-[84px] pr-4 shrink-0 flex items-center justify-between">
        <span className="text-xs font-medium tracking-wide lg-text-2">CheeseDesk · Liquid Glass</span>
        <button
          type="button"
          onClick={() => void savePreferences({ theme: isLight ? "dark" : "light" })}
          className="wails-nodrag h-7 w-7 rounded-full lg-pill flex items-center justify-center"
          title={isLight ? "切换深色玻璃" : "切换浅色玻璃"}
        >
          {isLight ? <Moon className="h-3.5 w-3.5" /> : <Sun className="h-3.5 w-3.5" />}
        </button>
      </div>

      <div className="flex-1 flex items-center justify-center p-6 overflow-y-auto">
        <div className="wails-nodrag w-full max-w-[420px] rounded-[26px] lg-modal p-6 space-y-5">
          {/* 顶部品牌与动态头像预览 */}
          <div className="flex items-center gap-3.5">
            <div
              className={`h-13 w-13 rounded-[16px] bg-gradient-to-br ${avatarGradient(phone || "cheese")} flex items-center justify-center text-white font-bold text-base shadow-lg shrink-0`}
            >
              {phone.trim().length >= 4 ? phone.trim().slice(-4) : "IM"}
            </div>
            <div>
              <h1 className="text-[17px] font-semibold tracking-tight lg-text-1">欢迎使用 CheeseDesk</h1>
              <p className="text-xs lg-text-3 mt-0.5">CheeseIM 原生桌面端 · HS256 IM Token 直连</p>
            </div>
          </div>

          {forceLogoutNotice && (
            <div className="rounded-2xl lg-badge-warn px-3.5 py-2.5 text-xs flex items-start gap-2">
              <AlertTriangle className="h-4 w-4 shrink-0 mt-0.5" />
              <span>{forceLogoutNotice}</span>
            </div>
          )}

          {error && (
            <div className="rounded-2xl lg-badge-danger px-3.5 py-2.5 text-xs break-words select-text">
              {error}
            </div>
          )}

          {/* 分段玻璃切换胶囊 */}
          <div className="grid grid-cols-2 gap-1 p-1 rounded-2xl lg-input">
            <button
              type="button"
              onClick={() => setMode("phone")}
              className={`py-1.5 text-xs font-medium rounded-xl transition ${
                mode === "phone" ? "lg-pill-active" : "lg-text-3 hover:opacity-90"
              }`}
            >
              手机号登录
            </button>
            <button
              type="button"
              onClick={() => setMode("token")}
              className={`py-1.5 text-xs font-medium rounded-xl transition ${
                mode === "token" ? "lg-pill-active" : "lg-text-3 hover:opacity-90"
              }`}
            >
              IM Token 直连
            </button>
          </div>

          <form onSubmit={handleSubmit} className="space-y-3.5">
            {mode === "phone" ? (
              <>
                <div className="flex items-center gap-1.5 flex-wrap">
                  <span className="text-[11px] lg-text-3 mr-0.5">快捷填充:</span>
                  {DEMO_ACCOUNTS.map((acc) => (
                    <button
                      key={acc.phone}
                      type="button"
                      onClick={() => {
                        setPhone(acc.phone);
                        setPassword(acc.password);
                      }}
                      className={`px-2.5 py-1 rounded-full text-[11px] font-mono transition ${
                        phone === acc.phone ? "lg-pill-active" : "lg-pill"
                      }`}
                    >
                      {acc.label} ({acc.phone.slice(-4)})
                    </button>
                  ))}
                </div>

                <label className="block space-y-1.5">
                  <span className="text-xs font-medium lg-text-2 flex items-center gap-1.5">
                    <Smartphone className="h-3.5 w-3.5 text-amber-500" />
                    手机号
                  </span>
                  <input
                    value={phone}
                    onChange={(e) => handlePhoneChange(e.target.value)}
                    placeholder="例如 13800138001"
                    className="w-full rounded-2xl lg-input px-3.5 py-2.5 text-sm font-mono outline-none select-text"
                    required
                  />
                </label>

                <label className="block space-y-1.5">
                  <span className="text-xs font-medium lg-text-2 flex items-center gap-1.5">
                    <Lock className="h-3.5 w-3.5 text-emerald-500" />
                    密码
                  </span>
                  <div className="flex items-center rounded-2xl lg-input px-3.5">
                    <input
                      type={showPassword ? "text" : "password"}
                      value={password}
                      onChange={(e) => setPassword(e.target.value)}
                      placeholder="默认密码为手机号后 6 位"
                      className="flex-1 bg-transparent py-2.5 text-sm font-mono outline-none select-text"
                      required
                    />
                    <button
                      type="button"
                      onClick={() => setShowPassword((v) => !v)}
                      className="lg-text-3 hover:opacity-100 p-1"
                      title={showPassword ? "隐藏密码" : "显示密码"}
                    >
                      {showPassword ? <EyeOff className="h-4 w-4" /> : <Eye className="h-4 w-4" />}
                    </button>
                  </div>
                </label>

                <p className="text-[11px] lg-text-3 leading-relaxed">
                  任意 6~20 位手机号均可登录，默认密码为手机号后 6 位；登录时自动同步 IM 资料并经 S2S 签发 IM Token。
                </p>
              </>
            ) : (
              <label className="block space-y-1.5">
                <span className="text-xs font-medium lg-text-2 flex items-center gap-1.5">
                  <KeyRound className="h-3.5 w-3.5 text-amber-500" />
                  IM Token (JWT)
                </span>
                <textarea
                  rows={3}
                  value={imToken}
                  onChange={(e) => setImToken(e.target.value)}
                  placeholder="粘贴业务后端签发的 IM Token（无需 Bearer 前缀）"
                  className="w-full rounded-2xl lg-input px-3.5 py-2.5 text-xs font-mono outline-none resize-none select-text"
                  required
                />
              </label>
            )}

            <div>
              <button
                type="button"
                onClick={() => setShowAdvanced((v) => !v)}
                className="flex items-center gap-1.5 text-xs lg-text-3 hover:opacity-100 transition"
              >
                <Server className="h-3.5 w-3.5" />
                服务器与设备参数
                {showAdvanced ? <ChevronUp className="h-3.5 w-3.5" /> : <ChevronDown className="h-3.5 w-3.5" />}
              </button>

              {showAdvanced && (
                <div className="mt-2.5 space-y-2.5 rounded-2xl lg-card p-3">
                  <label className="block space-y-1">
                    <span className="text-[11px] lg-text-3">HTTP API Base URL</span>
                    <input
                      value={apiBaseUrl}
                      onChange={(e) => setApiBaseUrl(e.target.value)}
                      className="w-full rounded-xl lg-input px-2.5 py-1.5 text-xs font-mono outline-none select-text"
                    />
                  </label>
                  <label className="block space-y-1">
                    <span className="text-[11px] lg-text-3">TCP Gateway Addr</span>
                    <input
                      value={tcpAddr}
                      onChange={(e) => setTcpAddr(e.target.value)}
                      className="w-full rounded-xl lg-input px-2.5 py-1.5 text-xs font-mono outline-none select-text"
                    />
                  </label>
                  {deviceInfo && <div className="text-[11px] lg-text-3 font-mono select-text">Device: {deviceInfo}</div>}
                </div>
              )}
            </div>

            <button
              type="submit"
              disabled={submitting}
              className="w-full rounded-2xl lg-btn-primary disabled:opacity-50 font-semibold text-sm py-2.5 flex items-center justify-center gap-2"
            >
              {submitting && <Loader2 className="h-4 w-4 animate-spin" />}
              {submitting ? "正在认证并同步会话..." : "登录 CheeseDesk"}
            </button>
          </form>
        </div>
      </div>
    </div>
  );
};
