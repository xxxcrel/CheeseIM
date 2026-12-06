import React, { useEffect, useState } from "react";
import { AlertTriangle, ChevronDown, ChevronUp, KeyRound, Loader2, Lock, Server, Smartphone } from "lucide-react";
import { AuthService } from "../../bindings/github.com/cheeseim/cheesedesk/internal/service";
import { useDeskStore } from "../stores/deskStore";

export const LoginView: React.FC = () => {
  const [mode, setMode] = useState<"phone" | "token">("phone");
  const [phone, setPhone] = useState("13800138001");
  const [password, setPassword] = useState("138001");
  const [imToken, setImToken] = useState("");
  const [apiBaseUrl, setApiBaseUrl] = useState("http://127.0.0.1:18079");
  const [tcpAddr, setTcpAddr] = useState("127.0.0.1:5148");
  const [deviceInfo, setDeviceInfo] = useState("");
  const [showAdvanced, setShowAdvanced] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState("");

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

  return (
    <div className="h-full w-full flex flex-col bg-slate-950/90 text-slate-100">
      <div className="h-10 wails-drag shrink-0 flex items-center justify-center border-b border-white/5">
        <span className="text-xs font-medium tracking-wider text-slate-400">CheeseDesk · CheeseIM</span>
      </div>

      <div className="flex-1 flex items-center justify-center p-6 overflow-y-auto">
        <div className="w-full max-w-md rounded-2xl border border-white/10 bg-slate-900/80 backdrop-blur-xl shadow-2xl p-6 space-y-5">
          <div className="flex items-center gap-3">
            <div className="h-11 w-11 rounded-xl bg-gradient-to-br from-amber-400 to-orange-500 flex items-center justify-center text-slate-950 font-bold text-lg shadow-lg shadow-amber-500/20">
              C
            </div>
            <div>
              <h1 className="text-lg font-semibold tracking-tight">登录 CheeseDesk</h1>
              <p className="text-xs text-slate-400">模拟业务登录 → S2S 签发 IM Token → TCP 直连</p>
            </div>
          </div>

          {forceLogoutNotice && (
            <div className="rounded-xl border border-amber-500/30 bg-amber-500/10 px-3.5 py-2.5 text-xs text-amber-200 flex items-start gap-2">
              <AlertTriangle className="h-4 w-4 shrink-0 mt-0.5 text-amber-400" />
              <span>{forceLogoutNotice}</span>
            </div>
          )}

          {error && (
            <div className="rounded-xl border border-rose-500/30 bg-rose-500/10 px-3.5 py-2.5 text-xs text-rose-200">
              {error}
            </div>
          )}

          <div className="grid grid-cols-2 gap-1 p-1 rounded-xl bg-slate-950/70 border border-white/5">
            <button
              type="button"
              onClick={() => setMode("phone")}
              className={`py-1.5 text-xs font-medium rounded-lg transition ${
                mode === "phone"
                  ? "bg-amber-400/15 text-amber-300 border border-amber-400/30"
                  : "text-slate-400 hover:text-slate-200"
              }`}
            >
              手机号登录
            </button>
            <button
              type="button"
              onClick={() => setMode("token")}
              className={`py-1.5 text-xs font-medium rounded-lg transition ${
                mode === "token"
                  ? "bg-amber-400/15 text-amber-300 border border-amber-400/30"
                  : "text-slate-400 hover:text-slate-200"
              }`}
            >
              IM Token 直连
            </button>
          </div>

          <form onSubmit={handleSubmit} className="space-y-3.5">
            {mode === "phone" ? (
              <>
                <label className="block space-y-1">
                  <span className="text-xs text-slate-300 flex items-center gap-1.5">
                    <Smartphone className="h-3.5 w-3.5 text-amber-400" />
                    手机号
                  </span>
                  <input
                    value={phone}
                    onChange={(e) => handlePhoneChange(e.target.value)}
                    placeholder="例如 13800138001"
                    className="w-full rounded-xl bg-slate-950/80 border border-white/10 px-3 py-2 text-sm font-mono outline-none focus:border-amber-400/60"
                    required
                  />
                </label>

                <label className="block space-y-1">
                  <span className="text-xs text-slate-300 flex items-center gap-1.5">
                    <Lock className="h-3.5 w-3.5 text-emerald-400" />
                    密码
                  </span>
                  <input
                    type="password"
                    value={password}
                    onChange={(e) => setPassword(e.target.value)}
                    placeholder="默认密码为手机号后 6 位"
                    className="w-full rounded-xl bg-slate-950/80 border border-white/10 px-3 py-2 text-sm font-mono outline-none focus:border-amber-400/60"
                    required
                  />
                </label>

                <p className="text-[11px] text-slate-400 leading-relaxed">
                  Demo 规则：任意 6~20 位手机号均可登录，默认密码为手机号后 6 位；登录时自动同步 IM 用户资料并向 CheeseIM 申请 IM Token。
                </p>
              </>
            ) : (
              <label className="block space-y-1">
                <span className="text-xs text-slate-300 flex items-center gap-1.5">
                  <KeyRound className="h-3.5 w-3.5 text-amber-400" />
                  IM Token (JWT)
                </span>
                <textarea
                  rows={3}
                  value={imToken}
                  onChange={(e) => setImToken(e.target.value)}
                  placeholder="粘贴业务后端签发的 IM Token（无需 Bearer 前缀）"
                  className="w-full rounded-xl bg-slate-950/80 border border-white/10 px-3 py-2 text-xs font-mono outline-none focus:border-amber-400/60 resize-none"
                  required
                />
              </label>
            )}

            <div className="pt-1">
              <button
                type="button"
                onClick={() => setShowAdvanced((v) => !v)}
                className="flex items-center gap-1.5 text-xs text-slate-400 hover:text-slate-200"
              >
                <Server className="h-3.5 w-3.5" />
                服务地址与设备配置
                {showAdvanced ? <ChevronUp className="h-3.5 w-3.5" /> : <ChevronDown className="h-3.5 w-3.5" />}
              </button>

              {showAdvanced && (
                <div className="mt-2.5 space-y-2.5 rounded-xl bg-slate-950/60 border border-white/5 p-3">
                  <label className="block space-y-1">
                    <span className="text-[11px] text-slate-400">CheeseIM HTTP API Base URL</span>
                    <input
                      value={apiBaseUrl}
                      onChange={(e) => setApiBaseUrl(e.target.value)}
                      className="w-full rounded-lg bg-slate-900 border border-white/10 px-2.5 py-1.5 text-xs font-mono outline-none focus:border-amber-400/60"
                    />
                  </label>
                  <label className="block space-y-1">
                    <span className="text-[11px] text-slate-400">CheeseIM TCP Gateway Addr</span>
                    <input
                      value={tcpAddr}
                      onChange={(e) => setTcpAddr(e.target.value)}
                      className="w-full rounded-lg bg-slate-900 border border-white/10 px-2.5 py-1.5 text-xs font-mono outline-none focus:border-amber-400/60"
                    />
                  </label>
                  {deviceInfo && <div className="text-[11px] text-slate-500 font-mono">Device: {deviceInfo}</div>}
                </div>
              )}
            </div>

            <button
              type="submit"
              disabled={submitting}
              className="w-full rounded-xl bg-amber-400 hover:bg-amber-300 disabled:opacity-60 text-slate-950 font-semibold text-sm py-2.5 transition flex items-center justify-center gap-2 shadow-lg shadow-amber-500/15"
            >
              {submitting && <Loader2 className="h-4 w-4 animate-spin" />}
              {submitting ? "登录并建连中..." : "登录 CheeseDesk"}
            </button>
          </form>
        </div>
      </div>
    </div>
  );
};
