import React, { useEffect, useState } from "react";
import { AlertTriangle, ChevronDown, ChevronUp, KeyRound, Loader2, Server, ShieldCheck } from "lucide-react";
import { AuthService } from "../../bindings/github.com/cheeseim/cheesedesk/internal/service";
import { useDeskStore } from "../stores/deskStore";

export const LoginView: React.FC = () => {
  const [mode, setMode] = useState<"assertion" | "token">("assertion");
  const [userId, setUserId] = useState("user-1");
  const [identityAssertion, setIdentityAssertion] = useState("");
  const [devSecret, setDevSecret] = useState("");
  const [accessToken, setAccessToken] = useState("");
  const [apiBaseUrl, setApiBaseUrl] = useState("http://127.0.0.1:18079");
  const [tcpAddr, setTcpAddr] = useState("127.0.0.1:5148");
  const [deviceInfo, setDeviceInfo] = useState("");
  const [hasEnvDevSecret, setHasEnvDevSecret] = useState(false);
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
        setHasEnvDevSecret(defaults.hasDevSecret);
      })
      .catch(() => {});
  }, []);

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setError("");
    clearForceLogoutNotice();
    setSubmitting(true);
    try {
      if (mode === "assertion") {
        await AuthService.Login({
          userId,
          identityAssertion,
          devSecret,
          apiBaseUrl,
          tcpAddr,
        });
      } else {
        await AuthService.LoginWithToken({
          accessToken,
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
              <p className="text-xs text-slate-400">Wails v3 原生壳 · Go SDK TCP Binary Protobuf</p>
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
              onClick={() => setMode("assertion")}
              className={`py-1.5 text-xs font-medium rounded-lg transition ${
                mode === "assertion"
                  ? "bg-amber-400/15 text-amber-300 border border-amber-400/30"
                  : "text-slate-400 hover:text-slate-200"
              }`}
            >
              身份断言登录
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
              Access Token 登录
            </button>
          </div>

          <form onSubmit={handleSubmit} className="space-y-3.5">
            {mode === "assertion" ? (
              <>
                <label className="block space-y-1">
                  <span className="text-xs text-slate-300">User ID</span>
                  <input
                    value={userId}
                    onChange={(e) => setUserId(e.target.value)}
                    placeholder="例如 user-1"
                    className="w-full rounded-xl bg-slate-950/80 border border-white/10 px-3 py-2 text-sm outline-none focus:border-amber-400/60"
                    required
                  />
                </label>

                <label className="block space-y-1">
                  <span className="text-xs text-slate-300 flex items-center gap-1.5">
                    <ShieldCheck className="h-3.5 w-3.5 text-emerald-400" />
                    Identity Assertion (JWT)
                  </span>
                  <textarea
                    rows={2}
                    value={identityAssertion}
                    onChange={(e) => setIdentityAssertion(e.target.value)}
                    placeholder={
                      hasEnvDevSecret
                        ? "留空将使用环境变量 CHEESEDESK_DEV_ASSERTION_SECRET 本地签发联调断言"
                        : "粘贴外部账户域签发的断言，或在下方填入本地联调密钥"
                    }
                    className="w-full rounded-xl bg-slate-950/80 border border-white/10 px-3 py-2 text-xs font-mono outline-none focus:border-amber-400/60 resize-none"
                  />
                </label>

                {!identityAssertion.trim() && (
                  <label className="block space-y-1">
                    <span className="text-xs text-slate-400 flex items-center gap-1.5">
                      <KeyRound className="h-3.5 w-3.5 text-amber-400" />
                      本地联调密钥（可选，≥32 字节，仅开发联调）
                    </span>
                    <input
                      type="password"
                      value={devSecret}
                      onChange={(e) => setDevSecret(e.target.value)}
                      placeholder={hasEnvDevSecret ? "已从环境变量读取" : "留空表示直接提交上方断言"}
                      className="w-full rounded-xl bg-slate-950/80 border border-white/10 px-3 py-2 text-xs font-mono outline-none focus:border-amber-400/60"
                    />
                  </label>
                )}
              </>
            ) : (
              <label className="block space-y-1">
                <span className="text-xs text-slate-300">Access Token</span>
                <textarea
                  rows={3}
                  value={accessToken}
                  onChange={(e) => setAccessToken(e.target.value)}
                  placeholder="Bearer Token（无需加 Bearer 前缀）"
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
                    <span className="text-[11px] text-slate-400">HTTP API Base URL</span>
                    <input
                      value={apiBaseUrl}
                      onChange={(e) => setApiBaseUrl(e.target.value)}
                      className="w-full rounded-lg bg-slate-900 border border-white/10 px-2.5 py-1.5 text-xs font-mono outline-none focus:border-amber-400/60"
                    />
                  </label>
                  <label className="block space-y-1">
                    <span className="text-[11px] text-slate-400">TCP Gateway Addr</span>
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
              {submitting ? "建连并同步中..." : "连接 CheeseIM"}
            </button>
          </form>
        </div>
      </div>
    </div>
  );
};
