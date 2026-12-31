import { beforeEach, describe, expect, it, vi } from "vitest";

const { mockWorkspace, mockWindow } = vi.hoisted(() => ({
  mockWorkspace: {
    isTrusted: true,
    workspaceFolders: [] as Array<{
      uri: { scheme: string; fsPath: string };
      name: string;
      index: number;
    }>,
  },
  mockWindow: {
    activeTextEditor: undefined as unknown,
    showErrorMessage: vi.fn(),
    showInformationMessage: vi.fn(),
    showQuickPick: vi.fn(),
  },
}));

vi.mock("vscode", () => {
  class EventEmitter<T> {
    private listeners: Array<(e: T) => unknown> = [];
    event = (listener: (e: T) => unknown) => {
      this.listeners.push(listener);
      return {
        dispose: () => {
          this.listeners = this.listeners.filter((l) => l !== listener);
        },
      };
    };
    fire(data: T) {
      for (const l of this.listeners) l(data);
    }
    dispose() {
      this.listeners = [];
    }
  }
  return {
    EventEmitter,
    workspace: mockWorkspace,
    window: mockWindow,
  };
});

import {
  BINDINGS_STORAGE_KEY,
  ProjectGroupStore,
  buildBindingStorageKey,
  canonicalizeGitRemoteUrl,
  normalizeBinding,
  removeGroupFromBinding,
} from "../../src/host/projects";
import type {
  GitReadOnlyAdapter,
  ProjectBinding,
  SessionService,
} from "../../src/host/contracts";

function createMockGlobalState() {
  const store = new Map<string, unknown>();
  return {
    keys: () => Array.from(store.keys()),
    get: <T>(key: string, defaultValue?: T) =>
      (store.has(key) ? (store.get(key) as T) : defaultValue) as T,
    update: vi.fn(async (key: string, value: unknown) => {
      store.set(key, value);
    }),
    setKeysForSync: vi.fn(),
    _store: store,
  };
}

function createMockSession(
  overrides: Partial<SessionService> = {},
): SessionService {
  return {
    getEpoch: () => 1,
    getSnapshot: () => ({
      epoch: 1,
      phase: "connected",
      userId: "u_100",
      endpoints: {
        apiBaseUrl: "https://im.example.com",
        wsUrl: "wss://im.example.com/ws",
      },
      endpointsConfigured: true,
    }),
    isConnected: () => true,
    getToken: () => "tok",
    getEngine: () => null,
    getConversations: () => [],
    getMessages: () => [],
    ensureStarted: async () => {},
    signInInteractive: async () => true,
    signOutInteractive: async () => {},
    openConversation: async () => [],
    loadOlderMessages: async () => ({
      added: 0,
      hasMore: false,
      reachedLocalLimit: false,
    }),
    sendText: async () => {
      throw new Error("not used");
    },
    retryFailedMessage: async () => {
      throw new Error("not used");
    },
    listJoinedGroups: async () => [
      { groupId: "g1", groupName: "Group 1" },
      { groupId: "g2", groupName: "Group 2" },
    ],
    ensureGroupConversation: () => null,
    setActiveReadConversation: () => {},
    markReadUpTo: async () => {},
    onStateChange: () => ({ dispose: () => {} }),
    onMessagesChange: () => ({ dispose: () => {} }),
    onGroupDismissed: () => ({ dispose: () => {} }),
    dispose: async () => {},
    ...overrides,
  };
}

function createMockGit(
  overrides: Partial<GitReadOnlyAdapter> = {},
): GitReadOnlyAdapter {
  return {
    isGitAvailable: () => false,
    getRepositoryForFile: async () => null,
    locateFromMessage: async () => {},
    listRecentCommits: async () => [],
    dispose: () => {},
    ...overrides,
  };
}

describe("canonicalizeGitRemoteUrl", () => {
  it("normalizes SCP-like SSH remotes", () => {
    expect(canonicalizeGitRemoteUrl("git@Code.Example:team/order.git")).toBe(
      "code.example/team/order",
    );
  });

  it("normalizes ssh:// URLs and omits default port 22 while keeping custom port", () => {
    expect(
      canonicalizeGitRemoteUrl("ssh://git@Code.Example:22/team/order.git"),
    ).toBe("code.example/team/order");
    expect(
      canonicalizeGitRemoteUrl("ssh://git@Code.Example:2222/team/order.git"),
    ).toBe("code.example:2222/team/order");
  });

  it("strips userinfo, query, fragment, trailing slash and .git from HTTPS", () => {
    expect(
      canonicalizeGitRemoteUrl(
        "https://user:pass@Code.Example:443/team/order.git?foo=1#bar",
      ),
    ).toBe("code.example/team/order");
    expect(
      canonicalizeGitRemoteUrl("http://Code.Example:80/team/order/"),
    ).toBe("code.example/team/order");
    expect(
      canonicalizeGitRemoteUrl("https://Code.Example:8443/team/order.git"),
    ).toBe("code.example:8443/team/order");
  });

  it("preserves path case and distinguishes forks", () => {
    const upper = canonicalizeGitRemoteUrl("https://code.example/team/Order.git");
    const lower = canonicalizeGitRemoteUrl("https://code.example/team/order.git");
    const fork = canonicalizeGitRemoteUrl("https://code.example/alice/order.git");
    expect(upper).toBe("code.example/team/Order");
    expect(lower).toBe("code.example/team/order");
    expect(upper).not.toBe(lower);
    expect(fork).not.toBe(lower);
  });

  it("rejects local filesystem paths and unparseable URLs", () => {
    expect(canonicalizeGitRemoteUrl("/tmp/my-repo")).toBeNull();
    expect(canonicalizeGitRemoteUrl("./my-repo")).toBeNull();
    expect(canonicalizeGitRemoteUrl("../my-repo")).toBeNull();
    expect(canonicalizeGitRemoteUrl("~/my-repo")).toBeNull();
    expect(canonicalizeGitRemoteUrl("C:\\repos\\order")).toBeNull();
    expect(canonicalizeGitRemoteUrl("file:///tmp/my-repo")).toBeNull();
    expect(canonicalizeGitRemoteUrl("")).toBeNull();
    expect(canonicalizeGitRemoteUrl("not-a-url")).toBeNull();
    expect(canonicalizeGitRemoteUrl("https://code.example/")).toBeNull();
    expect(canonicalizeGitRemoteUrl("https://code.example/a/../b.git")).toBeNull();
  });
});

describe("buildBindingStorageKey", () => {
  it("scopes by normalized endpoint, userId, and repoKey without collisions", () => {
    const k1 = buildBindingStorageKey(
      "https://im.example.com/",
      "wss://im.example.com/ws/",
      "u1",
      "code.example/team/order",
    );
    const k2 = buildBindingStorageKey(
      "https://im.example.com",
      "wss://im.example.com/ws",
      "u1",
      "code.example/team/order",
    );
    const k3 = buildBindingStorageKey(
      "https://im.example.com",
      "wss://im.example.com/ws",
      "u2",
      "code.example/team/order",
    );
    const k4 = buildBindingStorageKey(
      "https://other.example.com",
      "wss://im.example.com/ws",
      "u1",
      "code.example/team/order",
    );
    expect(k1).toBe(k2);
    expect(k1).not.toBe(k3);
    expect(k1).not.toBe(k4);
  });
});

describe("default group invariant (A5)", () => {
  it("sets defaultGroupId to null when removing default group (no auto-promote)", () => {
    const binding: ProjectBinding = {
      repoKey: "code.example/team/order",
      displayLabel: "code.example/team/order",
      isLocalOnly: false,
      groupIds: ["g1", "g2", "g3"],
      defaultGroupId: "g1",
    };
    const next = removeGroupFromBinding(binding, "g1");
    expect(next.groupIds).toEqual(["g2", "g3"]);
    expect(next.defaultGroupId).toBeNull();
  });

  it("preserves defaultGroupId when removing a non-default group", () => {
    const binding: ProjectBinding = {
      repoKey: "code.example/team/order",
      displayLabel: "code.example/team/order",
      isLocalOnly: false,
      groupIds: ["g1", "g2"],
      defaultGroupId: "g1",
    };
    const next = removeGroupFromBinding(binding, "g2");
    expect(next.groupIds).toEqual(["g1"]);
    expect(next.defaultGroupId).toBe("g1");
  });

  it("normalizes invalid defaultGroupId to null", () => {
    const normalized = normalizeBinding({
      repoKey: "r",
      displayLabel: "r",
      isLocalOnly: false,
      groupIds: ["g1"],
      defaultGroupId: "g_missing",
    });
    expect(normalized.defaultGroupId).toBeNull();
  });
});

describe("ProjectGroupStore membership verification & trust", () => {
  beforeEach(() => {
    mockWorkspace.isTrusted = true;
    mockWorkspace.workspaceFolders = [
      { uri: { scheme: "file", fsPath: "/tmp/repo" }, name: "repo", index: 0 },
    ];
    mockWindow.activeTextEditor = undefined;
    vi.clearAllMocks();
  });

  it("returns null from getActiveContext when workspace is untrusted", async () => {
    mockWorkspace.isTrusted = false;
    const globalState = createMockGlobalState();
    const store = new ProjectGroupStore(
      { globalState } as unknown as ConstructorParameters<typeof ProjectGroupStore>[0],
      createMockSession(),
      createMockGit(),
    );
    expect(await store.getActiveContext()).toBeNull();
    expect(globalState.setKeysForSync).not.toHaveBeenCalled();
    store.dispose();
  });

  it("preserves binding when listJoinedGroups throws (timeout/offline)", async () => {
    const globalState = createMockGlobalState();
    const storageKey = buildBindingStorageKey(
      "https://im.example.com",
      "wss://im.example.com/ws",
      "u_100",
      "code.example/team/order",
    );
    await globalState.update(BINDINGS_STORAGE_KEY, {
      [storageKey]: {
        repoKey: "code.example/team/order",
        displayLabel: "code.example/team/order",
        isLocalOnly: false,
        groupIds: ["g1", "g2"],
        defaultGroupId: "g1",
      },
    });
    globalState.update.mockClear();

    const session = createMockSession({
      listJoinedGroups: async () => {
        throw new Error("timeout");
      },
    });

    const store = new ProjectGroupStore(
      { globalState } as unknown as ConstructorParameters<typeof ProjectGroupStore>[0],
      session,
      createMockGit(),
    );

    const res = await store.verifyGroupMembership("g1");
    expect(res.ok).toBe(false);
    if (!res.ok) {
      expect(res.reason).toBe("unavailable");
    }
    expect(globalState.update).not.toHaveBeenCalled();
    store.dispose();
  });

  it("removes missing group and clears defaultGroupId without auto-promoting", async () => {
    const globalState = createMockGlobalState();
    const storageKey = buildBindingStorageKey(
      "https://im.example.com",
      "wss://im.example.com/ws",
      "u_100",
      "code.example/team/order",
    );
    await globalState.update(BINDINGS_STORAGE_KEY, {
      [storageKey]: {
        repoKey: "code.example/team/order",
        displayLabel: "code.example/team/order",
        isLocalOnly: false,
        groupIds: ["g1", "g2"],
        defaultGroupId: "g1",
      },
    });

    const session = createMockSession({
      listJoinedGroups: async () => [{ groupId: "g2", groupName: "Group 2" }],
    });

    const store = new ProjectGroupStore(
      { globalState } as unknown as ConstructorParameters<typeof ProjectGroupStore>[0],
      session,
      createMockGit(),
    );

    const res = await store.verifyGroupMembership("g1");
    expect(res.ok).toBe(false);
    if (!res.ok) {
      expect(res.reason).toBe("not_member");
    }
    const saved = globalState.get<Record<string, ProjectBinding>>(
      BINDINGS_STORAGE_KEY,
    );
    expect(saved[storageKey].groupIds).toEqual(["g2"]);
    expect(saved[storageKey].defaultGroupId).toBeNull();
    expect(globalState.setKeysForSync).not.toHaveBeenCalled();
    store.dispose();
  });
});
