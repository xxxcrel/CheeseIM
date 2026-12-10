import type {
  ConversationRecord,
  ConversationSyncCursor,
  EndpointConfig,
  MessageRecord,
  Preferences,
  SessionState,
} from "../types/im";
import { normalizeWallpaperMode } from "../utils/wallpapers";

const KEY_SESSION = "cheeseweb:session:v1";
const KEY_PREFS = "cheeseweb:prefs:v1";
const KEY_ENDPOINTS = "cheeseweb:endpoints:v1";
const KEY_DEVICE_ID = "cheeseweb:device-id:v1";

const IDB_NAME = "cheeseweb-cache-v1";
const IDB_VERSION = 1;
const STORE_USER_CACHE = "user_cache";
const MAX_CACHED_MESSAGES_PER_CONV = 200;

export const DEFAULT_SERVER_API_SECRET = "cheeseim-dev-server-secret-change-in-production-32bytes";

export const defaultEndpoints: EndpointConfig = {
  apiBaseUrl: "",
  wsUrl: "",
  serverApiSecret: DEFAULT_SERVER_API_SECRET,
};

export const defaultPreferences: Preferences = {
  theme: "light",
  density: "comfortable",
  sendKey: "enter",
  soundEnabled: true,
  wallpaper: "mist",
  liquidGlass: false,
};

export interface UserCacheSnapshot {
  userId: string;
  conversations: ConversationRecord[];
  messagesByConv: Record<string, MessageRecord[]>;
  conversationCursor: ConversationSyncCursor;
  controlEventCursor: number;
  updatedAt: number;
}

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

/**
 * 轻量有界 IndexedDB 用户缓存（不可用时自动降级为内存 Map，便于测试与隐私模式）。
 */
export class UserCacheStore {
  private readonly memoryFallback = new Map<string, UserCacheSnapshot>();

  async load(userId: string): Promise<UserCacheSnapshot | null> {
    if (!userId) return null;
    const db = await this.openDb();
    if (!db) {
      return this.memoryFallback.get(userId) ?? null;
    }
    return new Promise((resolve) => {
      try {
        const tx = db.transaction(STORE_USER_CACHE, "readonly");
        const store = tx.objectStore(STORE_USER_CACHE);
        const req = store.get(userId);
        req.onsuccess = () => resolve((req.result as UserCacheSnapshot | undefined) ?? null);
        req.onerror = () => resolve(null);
      } catch {
        resolve(null);
      }
    });
  }

  async save(snapshot: UserCacheSnapshot): Promise<void> {
    if (!snapshot.userId) return;
    const boundedMessages: Record<string, MessageRecord[]> = {};
    for (const [convId, msgs] of Object.entries(snapshot.messagesByConv)) {
      boundedMessages[convId] = msgs.slice(-MAX_CACHED_MESSAGES_PER_CONV);
    }
    const payload: UserCacheSnapshot = {
      ...snapshot,
      messagesByConv: boundedMessages,
      updatedAt: Date.now(),
    };
    this.memoryFallback.set(snapshot.userId, payload);

    const db = await this.openDb();
    if (!db) return;
    return new Promise((resolve) => {
      try {
        const tx = db.transaction(STORE_USER_CACHE, "readwrite");
        tx.objectStore(STORE_USER_CACHE).put(payload, payload.userId);
        tx.oncomplete = () => resolve();
        tx.onerror = () => resolve();
      } catch {
        resolve();
      }
    });
  }

  async clear(userId: string): Promise<void> {
    this.memoryFallback.delete(userId);
    const db = await this.openDb();
    if (!db) return;
    return new Promise((resolve) => {
      try {
        const tx = db.transaction(STORE_USER_CACHE, "readwrite");
        tx.objectStore(STORE_USER_CACHE).delete(userId);
        tx.oncomplete = () => resolve();
        tx.onerror = () => resolve();
      } catch {
        resolve();
      }
    });
  }

  private openDb(): Promise<IDBDatabase | null> {
    if (typeof indexedDB === "undefined") {
      return Promise.resolve(null);
    }
    return new Promise((resolve) => {
      try {
        const req = indexedDB.open(IDB_NAME, IDB_VERSION);
        req.onupgradeneeded = () => {
          const db = req.result;
          if (!db.objectStoreNames.contains(STORE_USER_CACHE)) {
            db.createObjectStore(STORE_USER_CACHE);
          }
        };
        req.onsuccess = () => resolve(req.result);
        req.onerror = () => resolve(null);
      } catch {
        resolve(null);
      }
    });
  }
}
