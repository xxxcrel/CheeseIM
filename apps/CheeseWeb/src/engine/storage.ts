import { normalizeAppLocale } from "@cheeseim/ui";
import type {
  EndpointConfig,
  Preferences,
  SessionState,
} from "../types/im";
import { normalizeWallpaperMode } from "../utils/wallpapers";
export { IndexedDBUserCacheStore as UserCacheStore, type UserCacheSnapshot } from "@cheeseim/sdk";

const KEY_SESSION = "cheeseweb:session:v1";
const KEY_PREFS = "cheeseweb:prefs:v1";
const KEY_ENDPOINTS = "cheeseweb:endpoints:v1";
const KEY_DEVICE_ID = "cheeseweb:device-id:v1";

export const DEFAULT_SERVER_API_SECRET = "cheeseim-dev-server-secret-change-in-production-32bytes";

export const defaultEndpoints: EndpointConfig = {
  apiBaseUrl: "",
  wsUrl: "",
  serverApiSecret: DEFAULT_SERVER_API_SECRET,
};

export const defaultPreferences: Preferences = {
  theme: "dark",
  locale: "zh-CN",
  density: "comfortable",
  sendKey: "enter",
  soundEnabled: true,
  wallpaper: "mist",
  liquidGlass: false,
};

export function getOrCreateWebDeviceId(): string {
  try {
    const existing = localStorage.getItem(KEY_DEVICE_ID);
    if (existing) return existing;
    const rand =
      typeof crypto !== "undefined" && typeof crypto.randomUUID === "function"
        ? crypto.randomUUID().slice(0, 8)
        : Math.random().toString(36).slice(2, 10);
    const created = `web-${rand}`;
    localStorage.setItem(KEY_DEVICE_ID, created);
    return created;
  } catch {
    return "web-ephemeral";
  }
}

export function loadEndpoints(): EndpointConfig {
  try {
    const raw = localStorage.getItem(KEY_ENDPOINTS);
    if (!raw) return { ...defaultEndpoints };
    const parsed = JSON.parse(raw) as Partial<EndpointConfig>;
    return {
      apiBaseUrl: parsed.apiBaseUrl ?? defaultEndpoints.apiBaseUrl,
      wsUrl: parsed.wsUrl ?? defaultEndpoints.wsUrl,
      serverApiSecret: parsed.serverApiSecret ?? defaultEndpoints.serverApiSecret,
    };
  } catch {
    return { ...defaultEndpoints };
  }
}

export function saveEndpoints(cfg: EndpointConfig): void {
  try {
    localStorage.setItem(KEY_ENDPOINTS, JSON.stringify(cfg));
  } catch {
    // 忽略受限环境写入失败
  }
}

export function loadPreferences(): Preferences {
  try {
    const raw = localStorage.getItem(KEY_PREFS);
    if (!raw) return { ...defaultPreferences };
    const parsed = JSON.parse(raw) as Partial<Preferences>;
    return {
      theme: parsed.theme ?? defaultPreferences.theme,
      locale: normalizeAppLocale(parsed.locale),
      density: parsed.density ?? defaultPreferences.density,
      sendKey: parsed.sendKey ?? defaultPreferences.sendKey,
      soundEnabled: parsed.soundEnabled ?? defaultPreferences.soundEnabled,
      wallpaper: normalizeWallpaperMode(parsed.wallpaper ?? defaultPreferences.wallpaper),
      liquidGlass: Boolean(parsed.liquidGlass ?? defaultPreferences.liquidGlass),
    };
  } catch {
    return { ...defaultPreferences };
  }
}

export function savePreferences(prefs: Preferences): void {
  try {
    localStorage.setItem(KEY_PREFS, JSON.stringify(prefs));
  } catch {
    // 忽略受限环境写入失败
  }
}

export function loadSession(): SessionState | null {
  try {
    const raw = localStorage.getItem(KEY_SESSION);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as Partial<SessionState>;
    if (!parsed.token || !parsed.userId) return null;
    return {
      token: parsed.token,
      userId: parsed.userId,
      deviceId: parsed.deviceId || getOrCreateWebDeviceId(),
      platformId: parsed.platformId ?? 5,
      nickname: parsed.nickname || parsed.userId,
      sessionId: parsed.sessionId,
      expireAt: parsed.expireAt,
      loginMode: parsed.loginMode === "token" ? "token" : "phone",
    };
  } catch {
    return null;
  }
}

export function saveSession(session: SessionState | null): void {
  try {
    if (!session) {
      localStorage.removeItem(KEY_SESSION);
    } else {
      localStorage.setItem(KEY_SESSION, JSON.stringify(session));
    }
  } catch {
    // 忽略受限环境写入失败
  }
}
