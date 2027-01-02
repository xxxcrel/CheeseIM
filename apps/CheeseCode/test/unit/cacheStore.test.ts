import * as fs from "node:fs/promises";
import * as os from "node:os";
import * as path from "node:path";
import { afterEach, describe, expect, it } from "vitest";
import type { UserCacheSnapshot } from "@cheeseim/sdk";
import { FileUserCacheStore } from "../../src/host/cacheStore";

function makeSnapshot(userId: string, count = 2): UserCacheSnapshot {
  return {
    userId,
    conversations: [
      {
        conversationId: `s:${userId}:peer`,
        kind: "direct",
        targetId: "peer",
        title: "Peer",
        lastMessagePreview: "hi",
        lastMessageTime: 1000,
        unreadCount: 0,
        pinned: false,
        receiveOpt: 0,
        notification: false,
        readSeq: 1,
        maxSeq: count,
        peerReadSeq: 0,
        peerDeliveredSeq: 0,
        updatedAt: 1000,
      },
    ],
    messagesByConv: {
      [`s:${userId}:peer`]: Array.from({ length: count }, (_, idx) => ({
        localId: `l-${idx + 1}`,
        serverMsgId: `s-${idx + 1}`,
        clientMsgId: `c-${idx + 1}`,
        conversationId: `s:${userId}:peer`,
        seq: idx + 1,
        senderId: "peer",
        senderName: "Peer",
        receiverId: userId,
        chatType: 1,
        contentType: 101,
        text: `msg-${idx + 1}`,
        sendTime: 1000 + idx,
        deliveryState: "committed",
        revoked: false,
      })),
    },
    conversationCursor: { versionId: "v1", version: 1, idHash: 0 },
    updatedAt: 1000,
  };
}

const tempDirs: string[] = [];

afterEach(async () => {
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop()!;
    await fs.rm(dir, { recursive: true, force: true });
  }
});

async function makeTempDir(): Promise<string> {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), "cheeseim-cache-test-"));
  tempDirs.push(dir);
  return dir;
}

describe("FileUserCacheStore", () => {
  it("persists snapshots across instances and trims messages per conversation", async () => {
    const dir = await makeTempDir();
    const writer = new FileUserCacheStore({
      storageDir: dir,
      namespace: "http://127.0.0.1:18079|ws://127.0.0.1:5147/ws",
      maxMessagesPerConv: 3,
    });
    await writer.save(makeSnapshot("u1", 5));

    const reader = new FileUserCacheStore({
      storageDir: dir,
      namespace: "http://127.0.0.1:18079|ws://127.0.0.1:5147/ws",
    });
    const loaded = await reader.load("u1");
    expect(loaded).not.toBeNull();
    expect(loaded!.userId).toBe("u1");
    expect(loaded!.messagesByConv["s:u1:peer"].map((m) => m.seq)).toEqual([3, 4, 5]);
  });

  it("isolates cache files by endpoint namespace and userId and clears on logout", async () => {
    const dir = await makeTempDir();
    const storeA = new FileUserCacheStore({ storageDir: dir, namespace: "srv-a" });
    const storeB = new FileUserCacheStore({ storageDir: dir, namespace: "srv-b" });

    await storeA.save(makeSnapshot("u1", 2));
    await storeA.save(makeSnapshot("u2", 1));
    await storeB.save(makeSnapshot("u1", 4));

    expect((await storeA.load("u1"))?.messagesByConv["s:u1:peer"]).toHaveLength(2);
    expect((await storeA.load("u2"))?.messagesByConv["s:u2:peer"]).toHaveLength(1);
    expect((await storeB.load("u1"))?.messagesByConv["s:u1:peer"]).toHaveLength(4);

    await storeA.clear("u1");
    expect(await storeA.load("u1")).toBeNull();
    expect((await storeA.load("u2"))?.messagesByConv["s:u2:peer"]).toHaveLength(1);
    expect((await storeB.load("u1"))?.messagesByConv["s:u1:peer"]).toHaveLength(4);
  });

  it("returns null safely when cache file is corrupted and serializes concurrent saves", async () => {
    const dir = await makeTempDir();
    const store = new FileUserCacheStore({ storageDir: dir, namespace: "srv-a" });

    await Promise.all([
      store.save(makeSnapshot("u1", 1)),
      store.save(makeSnapshot("u1", 2)),
      store.save(makeSnapshot("u1", 3)),
    ]);
    expect((await store.load("u1"))?.messagesByConv["s:u1:peer"]).toHaveLength(3);

    const files = await fs.readdir(dir);
    expect(files).toHaveLength(1);
    await fs.writeFile(path.join(dir, files[0]), "{corrupt json", "utf8");
    expect(await store.load("u1")).toBeNull();
  });
});
