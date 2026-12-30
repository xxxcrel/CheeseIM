import type {
  ConversationRecord,
  ConversationSyncCursor,
  MessageMutationSyncCursor,
  MessageRecord,
  RevokeTombstone,
} from "../types/im.js";

const DEFAULT_IDB_NAME = "cheeseim-sdk-cache-v1";
const IDB_VERSION = 1;
const STORE_USER_CACHE = "user_cache";
const DEFAULT_MAX_CACHED_MESSAGES_PER_CONV = 200;
const DEFAULT_MAX_CACHED_TOMBSTONES = 2000;

export interface UserCacheSnapshot {
  userId: string;
  conversations: ConversationRecord[];
  messagesByConv: Record<string, MessageRecord[]>;
  conversationCursor: ConversationSyncCursor;
  controlEventCursor: number;
  mutationCursors?: Record<string, MessageMutationSyncCursor>;
  revokeTombstones?: Record<string, RevokeTombstone>;
  updatedAt: number;
}

/**
 * 同步引擎本地缓存抽象，便于浏览器（IndexedDB）与 Node.js（内存/SQLite/文件）按需替换。
 */
export interface UserCacheStoreLike {
  load(userId: string): Promise<UserCacheSnapshot | null>;
  save(snapshot: UserCacheSnapshot): Promise<void>;
  clear(userId: string): Promise<void>;
}

function trimSnapshot(
  snapshot: UserCacheSnapshot,
  maxMessagesPerConv: number,
  maxTombstones = DEFAULT_MAX_CACHED_TOMBSTONES,
): UserCacheSnapshot {
  const trimmedMessages: Record<string, MessageRecord[]> = {};
  for (const [convId, list] of Object.entries(snapshot.messagesByConv)) {
    trimmedMessages[convId] =
      list.length > maxMessagesPerConv ? list.slice(-maxMessagesPerConv) : list;
  }
  let trimmedTombstones = snapshot.revokeTombstones;
  if (trimmedTombstones) {
    const entries = Object.entries(trimmedTombstones);
    if (entries.length > maxTombstones) {
      entries.sort((a, b) => (b[1].revokedAt || 0) - (a[1].revokedAt || 0));
      trimmedTombstones = Object.fromEntries(entries.slice(0, maxTombstones));
    }
  }
  return {
    ...snapshot,
    messagesByConv: trimmedMessages,
    revokeTombstones: trimmedTombstones,
    updatedAt: Date.now(),
  };
}

/**
 * 纯内存缓存实现，适用于 Node.js 服务端/脚本、单测与无持久化场景。
 */
export class MemoryUserCacheStore implements UserCacheStoreLike {
  private readonly store = new Map<string, UserCacheSnapshot>();
  private readonly maxMessagesPerConv: number;

  constructor(maxMessagesPerConv = DEFAULT_MAX_CACHED_MESSAGES_PER_CONV) {
    this.maxMessagesPerConv = maxMessagesPerConv;
  }

  async load(userId: string): Promise<UserCacheSnapshot | null> {
    return this.store.get(userId) ?? null;
  }

  async save(snapshot: UserCacheSnapshot): Promise<void> {
    this.store.set(snapshot.userId, trimSnapshot(snapshot, this.maxMessagesPerConv));
  }

  async clear(userId: string): Promise<void> {
    this.store.delete(userId);
  }
}

/**
 * 浏览器 IndexedDB 分区缓存，在无 indexedDB 的环境（如 Node.js）自动降级为内存缓存。
 */
export class IndexedDBUserCacheStore implements UserCacheStoreLike {
  private readonly memoryFallback = new Map<string, UserCacheSnapshot>();
  private readonly dbName: string;
  private readonly maxMessagesPerConv: number;
  private dbPromise: Promise<IDBDatabase | null> | null = null;

  constructor(options: { dbName?: string; maxMessagesPerConv?: number } = {}) {
    this.dbName = options.dbName ?? DEFAULT_IDB_NAME;
    this.maxMessagesPerConv = options.maxMessagesPerConv ?? DEFAULT_MAX_CACHED_MESSAGES_PER_CONV;
  }

  async load(userId: string): Promise<UserCacheSnapshot | null> {
    const db = await this.openDb();
    if (!db) {
      return this.memoryFallback.get(userId) ?? null;
    }
    return new Promise((resolve) => {
      try {
        const tx = db.transaction(STORE_USER_CACHE, "readonly");
        const req = tx.objectStore(STORE_USER_CACHE).get(userId);
        req.onsuccess = () => resolve((req.result as UserCacheSnapshot | undefined) ?? null);
        req.onerror = () => resolve(this.memoryFallback.get(userId) ?? null);
      } catch {
        resolve(this.memoryFallback.get(userId) ?? null);
      }
    });
  }

  async save(snapshot: UserCacheSnapshot): Promise<void> {
    const bounded = trimSnapshot(snapshot, this.maxMessagesPerConv);
    this.memoryFallback.set(snapshot.userId, bounded);
    const db = await this.openDb();
    if (!db) return;
    await new Promise<void>((resolve) => {
      try {
        const tx = db.transaction(STORE_USER_CACHE, "readwrite");
        tx.objectStore(STORE_USER_CACHE).put(bounded);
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
    await new Promise<void>((resolve) => {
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
    if (this.dbPromise) return this.dbPromise;
    if (typeof indexedDB === "undefined") {
      this.dbPromise = Promise.resolve(null);
      return this.dbPromise;
    }
    this.dbPromise = new Promise((resolve) => {
      try {
        const req = indexedDB.open(this.dbName, IDB_VERSION);
        req.onupgradeneeded = () => {
          const db = req.result;
          if (!db.objectStoreNames.contains(STORE_USER_CACHE)) {
            db.createObjectStore(STORE_USER_CACHE, { keyPath: "userId" });
          }
        };
        req.onsuccess = () => resolve(req.result);
        req.onerror = () => resolve(null);
      } catch {
        resolve(null);
      }
    });
    return this.dbPromise;
  }
}
