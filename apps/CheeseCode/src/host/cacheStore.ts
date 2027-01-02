import { createHash } from "node:crypto";
import * as fs from "node:fs/promises";
import * as path from "node:path";
import type {
  UserCacheSnapshot,
  UserCacheStoreLike,
} from "@cheeseim/sdk";

const DEFAULT_MAX_CACHED_MESSAGES_PER_CONV = 200;
const DEFAULT_MAX_CACHED_TOMBSTONES = 2000;

export interface FileUserCacheStoreOptions {
  /** 扩展持久化根目录（来自 context.globalStorageUri.fsPath） */
  storageDir: string;
  /** 服务端点隔离命名空间（例如 apiBaseUrl|wsUrl） */
  namespace: string;
  maxMessagesPerConv?: number;
  maxTombstones?: number;
}

function trimSnapshot(
  snapshot: UserCacheSnapshot,
  maxMessagesPerConv: number,
  maxTombstones: number,
): UserCacheSnapshot {
  const trimmedMessages: UserCacheSnapshot["messagesByConv"] = {};
  for (const [convId, list] of Object.entries(snapshot.messagesByConv ?? {})) {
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
 * 基于 VS Code globalStorageUri 的按账号/端点隔离文件缓存。
 * 写操作按 userId 串行并采用临时文件 + rename 原子替换，登出时通过 clear 删除对应缓存文件。
 */
export class FileUserCacheStore implements UserCacheStoreLike {
  private readonly storageDir: string;
  private readonly namespace: string;
  private readonly maxMessagesPerConv: number;
  private readonly maxTombstones: number;
  private readonly writeChains = new Map<string, Promise<void>>();
  private tmpSeq = 0;

  constructor(options: FileUserCacheStoreOptions) {
    this.storageDir = options.storageDir;
    this.namespace = options.namespace;
    this.maxMessagesPerConv =
      options.maxMessagesPerConv ?? DEFAULT_MAX_CACHED_MESSAGES_PER_CONV;
    this.maxTombstones =
      options.maxTombstones ?? DEFAULT_MAX_CACHED_TOMBSTONES;
  }

  private filePathFor(userId: string): string {
    const key = createHash("sha256")
      .update(`${this.namespace}\0${userId}`)
      .digest("hex")
      .slice(0, 32);
    return path.join(this.storageDir, `${key}.json`);
  }

  private enqueue(userId: string, op: () => Promise<void>): Promise<void> {
    const prev = this.writeChains.get(userId) ?? Promise.resolve();
    const next = prev
      .catch(() => {})
      .then(op)
      .finally(() => {
        if (this.writeChains.get(userId) === next) {
          this.writeChains.delete(userId);
        }
      });
    this.writeChains.set(userId, next);
    return next;
  }

  async load(userId: string): Promise<UserCacheSnapshot | null> {
    const cleanId = userId.trim();
    if (!cleanId) return null;
    const pending = this.writeChains.get(cleanId);
    if (pending) {
      await pending.catch(() => {});
    }
    const filePath = this.filePathFor(cleanId);
    try {
      const raw = await fs.readFile(filePath, "utf8");
      const parsed = JSON.parse(raw) as unknown;
      if (
        typeof parsed !== "object" ||
        parsed === null ||
        (parsed as UserCacheSnapshot).userId !== cleanId ||
        !Array.isArray((parsed as UserCacheSnapshot).conversations) ||
        typeof (parsed as UserCacheSnapshot).messagesByConv !== "object" ||
        (parsed as UserCacheSnapshot).messagesByConv === null
      ) {
        return null;
      }
      return parsed as UserCacheSnapshot;
    } catch {
      return null;
    }
  }

  async save(snapshot: UserCacheSnapshot): Promise<void> {
    const cleanId = snapshot.userId.trim();
    if (!cleanId) return;
    const bounded = trimSnapshot(
      snapshot,
      this.maxMessagesPerConv,
      this.maxTombstones,
    );
    const filePath = this.filePathFor(cleanId);
    await this.enqueue(cleanId, async () => {
      await fs.mkdir(this.storageDir, { recursive: true, mode: 0o700 });
      this.tmpSeq += 1;
      const tmpPath = `${filePath}.${process.pid}.${this.tmpSeq}.tmp`;
      const payload = JSON.stringify(bounded);
      try {
        await fs.writeFile(tmpPath, payload, { encoding: "utf8", mode: 0o600 });
        await fs.rename(tmpPath, filePath);
      } catch (err) {
        await fs.rm(tmpPath, { force: true }).catch(() => {});
        throw err;
      }
    });
  }

  async clear(userId: string): Promise<void> {
    const cleanId = userId.trim();
    if (!cleanId) return;
    const filePath = this.filePathFor(cleanId);
    await this.enqueue(cleanId, async () => {
      await fs.rm(filePath, { force: true });
    });
  }
}
