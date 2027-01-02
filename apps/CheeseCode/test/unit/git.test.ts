import { beforeEach, describe, expect, it, vi } from "vitest";

const { mockWorkspace, mockWindow, mockExtensions, mockEnv } = vi.hoisted(
  () => ({
    mockWorkspace: {
      isTrusted: true,
      workspaceFolders: [] as Array<{
        uri: { scheme: string; fsPath: string };
        name: string;
        index: number;
      }>,
      registerTextDocumentContentProvider: vi.fn(() => ({ dispose: () => {} })),
      openTextDocument: vi.fn(),
    },
    mockWindow: {
      createTextEditorDecorationType: vi.fn(() => ({
        key: "dec",
        dispose: () => {},
      })),
      showErrorMessage: vi.fn(),
      showWarningMessage: vi.fn(),
      showInformationMessage: vi.fn(),
      showQuickPick: vi.fn(),
      showTextDocument: vi.fn(),
    },
    mockExtensions: {
      getExtension: vi.fn(),
    },
    mockEnv: {
      clipboard: {
        writeText: vi.fn(async () => {}),
        readText: vi.fn(async () => ""),
      },
    },
  }),
);

vi.mock("vscode", () => {
  class Position {
    constructor(
      public readonly line: number,
      public readonly character: number,
    ) {}
  }
  class Range {
    public readonly start: Position;
    public readonly end: Position;
    constructor(
      startLine: number,
      startCharacter: number,
      endLine: number,
      endCharacter: number,
    ) {
      this.start = new Position(startLine, startCharacter);
      this.end = new Position(endLine, endCharacter);
    }
  }
  const Uri = {
    file: (fsPath: string) => ({
      scheme: "file",
      fsPath,
      path: fsPath,
      query: "",
      toString: () => `file://${fsPath}`,
    }),
    from: (c: { scheme: string; path?: string; query?: string }) => ({
      scheme: c.scheme,
      fsPath: c.path ?? "",
      path: c.path ?? "",
      query: c.query ?? "",
      toString: () => `${c.scheme}:${c.path ?? ""}?${c.query ?? ""}`,
    }),
  };
  return {
    Position,
    Range,
    Uri,
    TextEditorRevealType: { InCenter: 1 },
    workspace: mockWorkspace,
    window: mockWindow,
    extensions: mockExtensions,
    env: mockEnv,
  };
});

import * as fs from "node:fs";
import * as os from "node:os";
import * as path from "node:path";
import type { MessageRecord } from "@cheeseim/sdk";
import {
  GitReadOnlyService,
  extractHalfOpenRange,
  findAllExactOccurrences,
  parseDiffTreeNameStatus,
  parseUnifiedDiffHunks,
  resolveSafeWorkspaceFile,
} from "../../src/host/git";
import { isSensitiveFilePath } from "../../src/host/share";
import { encodeCodeShare } from "../../src/shared/shareFormat";

const FULL_HASH = "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2";

function makeMsg(text: string, revoked = false): MessageRecord {
  return {
    localId: "l1",
    conversationId: "c1",
    seq: 1,
    clientMsgId: "cm1",
    serverMsgId: "sm1",
    senderId: "u1",
    senderName: "Alice",
    receiverId: "",
    groupId: "g1",
    contentType: 101,
    chatType: 2,
    text,
    sendTime: Date.now(),
    createTime: Date.now(),
    status: 2,
    deliveryState: "sent",
    revoked,
  };
}

describe("isSensitiveFilePath", () => {
  it("blocks sensitive config and key files", () => {
    expect(isSensitiveFilePath(".env")).toBe(true);
    expect(isSensitiveFilePath("config/.env.production")).toBe(true);
    expect(isSensitiveFilePath("certs/server.pem")).toBe(true);
    expect(isSensitiveFilePath("keys/private.key")).toBe(true);
    expect(isSensitiveFilePath("cert.p12")).toBe(true);
    expect(isSensitiveFilePath("cert.pfx")).toBe(true);
    expect(isSensitiveFilePath("ssh/id_rsa")).toBe(true);
    expect(isSensitiveFilePath("ssh/id_ed25519")).toBe(true);
    expect(isSensitiveFilePath("credentials.json")).toBe(true);
    expect(isSensitiveFilePath("secrets.yaml")).toBe(true);
    expect(isSensitiveFilePath(".npmrc")).toBe(true);
    expect(isSensitiveFilePath(".netrc")).toBe(true);
  });

  it("allows normal source files", () => {
    expect(isSensitiveFilePath("src/index.ts")).toBe(false);
    expect(isSensitiveFilePath("src/envHelper.ts")).toBe(false);
    expect(isSensitiveFilePath("README.md")).toBe(false);
  });
});

describe("resolveSafeWorkspaceFile", () => {
  const folders = [
    {
      uri: { scheme: "file", fsPath: "/ws/project" } as never,
      name: "project",
      index: 0,
    },
  ];

  it("rejects non-file schemes", () => {
    const res = resolveSafeWorkspaceFile(
      { scheme: "untitled", fsPath: "Untitled-1" } as never,
      folders,
      "/ws/project",
      (p) => p,
    );
    expect(res.ok).toBe(false);
  });

  it("rejects files outside workspace", () => {
    const res = resolveSafeWorkspaceFile(
      { scheme: "file", fsPath: "/other/secret.ts" } as never,
      folders,
      "/ws/project",
      (p) => p,
    );
    expect(res.ok).toBe(false);
  });

  it("rejects symlink escape outside trusted workspace or repo root", () => {
    const fakeRealpath = (p: string) => {
      if (p === "/ws/project/link.ts") return "/etc/passwd";
      return p;
    };
    const res = resolveSafeWorkspaceFile(
      { scheme: "file", fsPath: "/ws/project/link.ts" } as never,
      folders,
      "/ws/project",
      fakeRealpath,
    );
    expect(res.ok).toBe(false);
  });

  it("returns normalized relative path for safe file inside repo & workspace", () => {
    const res = resolveSafeWorkspaceFile(
      { scheme: "file", fsPath: "/ws/project/src/app.ts" } as never,
      folders,
      "/ws/project",
      (p) => p,
    );
    expect(res.ok).toBe(true);
    if (res.ok) {
      expect(res.relativePath).toBe("src/app.ts");
    }
  });
});

describe("extractHalfOpenRange and findAllExactOccurrences", () => {
  it("extracts exact half-open range and returns null when out of bounds", () => {
    const text = "line1\nconst x = 42;\nline3";
    expect(
      extractHalfOpenRange(text, {
        startLine: 2,
        startCol: 1,
        endLine: 2,
        endCol: 14,
      }),
    ).toBe("const x = 42;");
    expect(
      extractHalfOpenRange(text, {
        startLine: 10,
        startCol: 1,
        endLine: 10,
        endCol: 5,
      }),
    ).toBeNull();
  });

  it("finds 0, 1, and multiple exact occurrences", () => {
    const content = "alpha\nreturn 1;\nbeta\nreturn 1;\ngamma";
    expect(findAllExactOccurrences(content, "missing")).toHaveLength(0);
    expect(findAllExactOccurrences(content, "beta")).toEqual([
      { startLine: 3, startCol: 1, endLine: 3, endCol: 5 },
    ]);
    expect(findAllExactOccurrences(content, "return 1;")).toHaveLength(2);
  });
});

describe("parseUnifiedDiffHunks", () => {
  it("parses multiple unified diff hunks and captures first change summary", () => {
    const raw = [
      "diff --git a/src/a.ts b/src/a.ts",
      "index 1111111..2222222 100644",
      "--- a/src/a.ts",
      "+++ b/src/a.ts",
      "@@ -1,3 +1,4 @@",
      " const a = 1;",
      "-const b = 2;",
      "+const b = 20;",
      "+const c = 3;",
      " export { a, b };",
      "@@ -20 +21,2 @@ export function helper()",
      "-return 0;",
      "+return 1;",
      "+// done",
      "\\ No newline at end of file",
    ].join("\n");

    const hunks = parseUnifiedDiffHunks(raw);
    expect(hunks).toHaveLength(2);
    expect(hunks[0]).toMatchObject({
      oldStart: 1,
      oldLines: 3,
      newStart: 1,
      newLines: 4,
      header: "@@ -1,3 +1,4 @@",
      summary: "-const b = 2;",
    });
    expect(hunks[1]).toMatchObject({
      oldStart: 20,
      oldLines: 1,
      newStart: 21,
      newLines: 2,
      header: "@@ -20,1 +21,2 @@",
      summary: "-return 0;",
    });
  });
});

describe("GitReadOnlyService locateFromMessage", () => {
  beforeEach(() => {
    mockWorkspace.isTrusted = true;
    mockWorkspace.workspaceFolders = [
      { uri: { scheme: "file", fsPath: "/ws/order" }, name: "order", index: 0 },
    ];
    vi.clearAllMocks();
  });

  it("does NOT fuzzy-fallback when commit file content mismatches", async () => {
    const fakeRepo = {
      rootUri: { scheme: "file", fsPath: "/ws/order" },
      state: {
        remotes: [
          {
            name: "origin",
            fetchUrl: "https://code.example/team/order.git",
            isReadOnly: false,
          },
        ],
        indexChanges: [],
        workingTreeChanges: [],
        mergeChanges: [],
      },
      show: vi.fn(async () => "line1\nDIFFERENT CONTENT\nline3"),
      getCommit: vi.fn(),
      log: vi.fn(async () => []),
    };
    mockExtensions.getExtension.mockReturnValue({
      isActive: true,
      exports: {
        enabled: true,
        getAPI: () => ({
          repositories: [fakeRepo],
          getRepository: () => fakeRepo,
        }),
      },
    });

    const encoded = encodeCodeShare({
      variant: "commit",
      lang: "ts",
      repo: "code.example/team/order",
      path: "src/order.ts",
      rev: FULL_HASH,
      range: { startLine: 2, startCol: 1, endLine: 2, endCol: 10 },
      body: "ORIGINAL!",
    });
    expect(encoded.ok).toBe(true);
    if (!encoded.ok) return;

    const service = new GitReadOnlyService();
    await service.locateFromMessage(makeMsg(encoded.text));

    expect(mockWindow.showWarningMessage).toHaveBeenCalled();
    expect(mockWindow.showTextDocument).not.toHaveBeenCalled();
    service.dispose();
  });

  it("snapshot locate cancels jump on 0 or 2+ matches and jumps on unique match", async () => {
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "cheeseim-git-test-"));
    const srcDir = path.join(tmpDir, "src");
    fs.mkdirSync(srcDir, { recursive: true });
    const filePath = path.join(srcDir, "a.ts");
    fs.writeFileSync(filePath, "dup()\nUNIQUE_FN()\ndup()\n", "utf8");

    const fakeRepo = {
      rootUri: { scheme: "file", fsPath: tmpDir },
      state: {
        remotes: [
          {
            name: "origin",
            fetchUrl: "https://code.example/team/order.git",
            isReadOnly: false,
          },
        ],
        indexChanges: [],
        workingTreeChanges: [],
        mergeChanges: [],
      },
      show: vi.fn(),
      getCommit: vi.fn(),
      log: vi.fn(async () => []),
    };
    mockExtensions.getExtension.mockReturnValue({
      isActive: true,
      exports: {
        enabled: true,
        getAPI: () => ({
          repositories: [fakeRepo],
          getRepository: () => fakeRepo,
        }),
      },
    });
    mockWorkspace.workspaceFolders = [
      { uri: { scheme: "file", fsPath: tmpDir }, name: "order", index: 0 },
    ];

    const fakeDoc = {
      getText: () => "dup()\nUNIQUE_FN()\ndup()\n",
    };
    mockWorkspace.openTextDocument.mockResolvedValue(fakeDoc);
    const editor = {
      revealRange: vi.fn(),
      setDecorations: vi.fn(),
    };
    mockWindow.showTextDocument.mockResolvedValue(editor);

    const service = new GitReadOnlyService();

    // 0 matches
    const zero = encodeCodeShare({
      variant: "snapshot",
      lang: "ts",
      repo: "code.example/team/order",
      path: "src/a.ts",
      range: { startLine: 1, startCol: 1, endLine: 1, endCol: 10 },
      body: "NOT_FOUND",
    });
    if (zero.ok) await service.locateFromMessage(makeMsg(zero.text));
    expect(mockWindow.showTextDocument).not.toHaveBeenCalled();

    // 2 matches
    const two = encodeCodeShare({
      variant: "snapshot",
      lang: "ts",
      repo: "code.example/team/order",
      path: "src/a.ts",
      range: { startLine: 1, startCol: 1, endLine: 1, endCol: 6 },
      body: "dup()",
    });
    if (two.ok) await service.locateFromMessage(makeMsg(two.text));
    expect(mockWindow.showTextDocument).not.toHaveBeenCalled();

    // 1 unique match
    const one = encodeCodeShare({
      variant: "snapshot",
      lang: "ts",
      repo: "code.example/team/order",
      path: "src/a.ts",
      range: { startLine: 2, startCol: 1, endLine: 2, endCol: 12 },
      body: "UNIQUE_FN()",
    });
    if (one.ok) await service.locateFromMessage(makeMsg(one.text));
    expect(mockWindow.showTextDocument).toHaveBeenCalledTimes(1);
    expect(editor.revealRange).toHaveBeenCalledTimes(1);

    fs.rmSync(tmpDir, { recursive: true, force: true });
    service.dispose();
  });
});

describe("parseDiffTreeNameStatus", () => {
  it("parses added, modified, deleted, renamed, and copied entries", () => {
    const sample = [
      "A\tsrc/newFile.ts",
      "M\tsrc/app.ts",
      "D\tsrc/old.ts",
      "R100\tsrc/from.ts\tsrc/to.ts",
      "C090\tsrc/base.ts\tsrc/copy.ts",
    ].join("\n");
    expect(parseDiffTreeNameStatus(sample)).toEqual([
      { status: "A", newPath: "src/newFile.ts" },
      { status: "M", oldPath: "src/app.ts", newPath: "src/app.ts" },
      { status: "D", oldPath: "src/old.ts" },
      { status: "R", oldPath: "src/from.ts", newPath: "src/to.ts" },
      { status: "C", oldPath: "src/base.ts", newPath: "src/copy.ts" },
    ]);
  });
});
