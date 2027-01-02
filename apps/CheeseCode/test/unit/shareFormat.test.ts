import { describe, expect, it } from "vitest";
import {
  CODE_END_MARKER,
  DEFAULT_MAX_MESSAGE_BYTES,
  DIFF_END_MARKER,
  LOG_END_MARKER,
  computeDisplayLineRange,
  encodeCodeShare,
  encodeCommitShare,
  encodeDiffShare,
  encodeLogShare,
  formatDisplayLines,
  isValidFullCommitHex,
  parseShareMessage,
  utf8ByteLength,
  validateRelativeRepoPath,
} from "../../src/shared/shareFormat";

const SHA1 = "0123456789abcdef0123456789abcdef01234567";
const SHA256 =
  "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

describe("shareFormat P0 wire format", () => {
  describe("helpers", () => {
    it("computes display line range with half-open endCol === 1 adjustment", () => {
      expect(
        computeDisplayLineRange({
          startLine: 10,
          startCol: 1,
          endLine: 13,
          endCol: 1,
        }),
      ).toEqual({ startLine: 10, endLine: 12 });
      expect(
        formatDisplayLines({
          startLine: 10,
          startCol: 1,
          endLine: 13,
          endCol: 1,
        }),
      ).toBe("L10\u201312");
      expect(
        formatDisplayLines({
          startLine: 42,
          startCol: 1,
          endLine: 43,
          endCol: 1,
        }),
      ).toBe("L42");
    });

    it("validates relative repo paths strictly", () => {
      expect(validateRelativeRepoPath("src/Retry.java")).toBe(true);
      expect(validateRelativeRepoPath("a/b/c.ts")).toBe(true);

      expect(validateRelativeRepoPath("")).toBe(false);
      expect(validateRelativeRepoPath("/src/Retry.java")).toBe(false);
      expect(validateRelativeRepoPath("src/Retry.java/")).toBe(false);
      expect(validateRelativeRepoPath("src//Retry.java")).toBe(false);
      expect(validateRelativeRepoPath("src/../secret")).toBe(false);
      expect(validateRelativeRepoPath("./src/a.ts")).toBe(false);
      expect(validateRelativeRepoPath("src\\Retry.java")).toBe(false);
      expect(validateRelativeRepoPath("C:/Users/bob/a.ts")).toBe(false);
      expect(validateRelativeRepoPath("src/a\nb.ts")).toBe(false);
      expect(validateRelativeRepoPath("src/a\x00b.ts")).toBe(false);
    });

    it("validates full commit hashes only", () => {
      expect(isValidFullCommitHex(SHA1)).toBe(true);
      expect(isValidFullCommitHex(SHA1.toUpperCase())).toBe(true);
      expect(isValidFullCommitHex(SHA256)).toBe(true);

      expect(isValidFullCommitHex("01234567")).toBe(false);
      expect(isValidFullCommitHex("main")).toBe(false);
      expect(isValidFullCommitHex("HEAD~1")).toBe(false);
      expect(isValidFullCommitHex(`${SHA1}^`)).toBe(false);
      expect(isValidFullCommitHex(`${SHA1}..${SHA1}`)).toBe(false);
    });
  });

  describe("§7.1 mandatory round-trip vectors", () => {
    it("vector 1: leading blank line + trailing spaces + trailing LF survive SDK trim()", () => {
      const body = "\n    if (retryable) {   \n        scheduleRetry();\n    }  \n";
      const encoded = encodeCodeShare({
        variant: "commit",
        lang: "java",
        repo: "code.example/team/order",
        path: "src/Retry.java",
        rev: SHA1,
        range: { startLine: 42, startCol: 1, endLine: 46, endCol: 1 },
        body,
      });

      expect(encoded.ok).toBe(true);
      if (!encoded.ok) return;

      // Simulate TS SDK sendTextMessage trim()
      const afterSdkTrim = encoded.text.trim();
      expect(afterSdkTrim).toBe(encoded.text);

      const parsed = parseShareMessage(afterSdkTrim);
      expect(parsed).toEqual({
        kind: "code",
        variant: "commit",
        lang: "java",
        repo: "code.example/team/order",
        path: "src/Retry.java",
        displayLines: "L42\u201345",
        rev: SHA1,
        range: { startLine: 42, startCol: 1, endLine: 46, endCol: 1 },
        body,
      });
    });

    it("vector 2: CJK + emoji on same line keeps UTF-16 cols distinct from UTF-8 bytes", () => {
      const line = 'const msg = "你好😀世界";';
      // UTF-16 code units: emoji is 2 code units; UTF-8 bytes: emoji is 4, each CJK is 3
      const utf16ColEnd = line.length + 1;
      expect(utf8ByteLength(line)).toBeGreaterThan(line.length);

      const encoded = encodeCodeShare({
        variant: "snapshot",
        lang: "ts",
        repo: "code.example/team/order",
        path: "src/msg.ts",
        range: { startLine: 1, startCol: 1, endLine: 1, endCol: utf16ColEnd },
        body: line,
      });
      expect(encoded.ok).toBe(true);
      if (!encoded.ok) return;

      expect(encoded.byteLength).toBe(utf8ByteLength(encoded.text));
      const parsed = parseShareMessage(encoded.text);
      expect(parsed).toEqual({
        kind: "code",
        variant: "snapshot",
        lang: "ts",
        repo: "code.example/team/order",
        path: "src/msg.ts",
        displayLines: "L1",
        rev: "-",
        range: { startLine: 1, startCol: 1, endLine: 1, endCol: utf16ColEnd },
        body: line,
      });
    });

    it("vector 3: CRLF multiline ending at next line col 1 normalizes body & adjusts display lines", () => {
      const rawCrlf = "lineA\r\nlineB\r\n";
      const encoded = encodeCodeShare({
        variant: "commit",
        lang: "text",
        repo: "code.example/team/order",
        path: "docs/a.txt",
        rev: SHA1,
        range: { startLine: 5, startCol: 1, endLine: 7, endCol: 1 },
        body: rawCrlf,
      });
      expect(encoded.ok).toBe(true);
      if (!encoded.ok) return;

      const parsed = parseShareMessage(encoded.text);
      expect(parsed).toEqual({
        kind: "code",
        variant: "commit",
        lang: "text",
        repo: "code.example/team/order",
        path: "docs/a.txt",
        displayLines: "L5\u20136",
        rev: SHA1,
        range: { startLine: 5, startCol: 1, endLine: 7, endCol: 1 },
        body: "lineA\nlineB\n",
      });
    });
  });

  describe("byte limits, degradation, and ambiguity", () => {
    it("passes at exactly 16,384 bytes and fails at 16,385 bytes without truncating", () => {
      const overhead = encodeCodeShare({
        variant: "snippet",
        lang: "text",
        body: "",
      });
      expect(overhead.ok).toBe(true);
      if (!overhead.ok) return;

      const exactPad = DEFAULT_MAX_MESSAGE_BYTES - overhead.byteLength;
      const passRes = encodeCodeShare({
        variant: "snippet",
        lang: "text",
        body: "x".repeat(exactPad),
      });
      expect(passRes.ok).toBe(true);
      if (passRes.ok) {
        expect(passRes.byteLength).toBe(DEFAULT_MAX_MESSAGE_BYTES);
      }

      const failRes = encodeCodeShare({
        variant: "snippet",
        lang: "text",
        body: "x".repeat(exactPad + 1),
      });
      expect(failRes.ok).toBe(false);
      if (!failRes.ok) {
        expect(failRes.code).toBe("EXCEEDS_BYTE_LIMIT");
        expect(failRes.byteLength).toBe(DEFAULT_MAX_MESSAGE_BYTES + 1);
        expect(failRes.maxBytes).toBe(DEFAULT_MAX_MESSAGE_BYTES);
      }
    });

    it("degrades to snippet when header fields contain newline or separator", () => {
      const res = encodeCodeShare({
        variant: "commit",
        lang: "java",
        repo: "code.example/team · evil",
        path: "src/Retry.java",
        rev: SHA1,
        range: { startLine: 1, startCol: 1, endLine: 1, endCol: 5 },
        body: "int a;",
      });
      expect(res.ok).toBe(true);
      if (!res.ok) return;
      expect(res.degradedToSnippet).toBe(true);
      expect(parseShareMessage(res.text)).toEqual({
        kind: "code",
        variant: "snippet",
        lang: "java",
        body: "int a;",
      });
    });

    it("rejects standalone end markers in code and log bodies", () => {
      const codeRes = encodeCodeShare({
        variant: "snippet",
        lang: "text",
        body: `line1\n${CODE_END_MARKER}\nline2`,
      });
      expect(codeRes.ok).toBe(false);
      if (!codeRes.ok) expect(codeRes.code).toBe("AMBIGUOUS_END_MARKER");

      const logRes = encodeLogShare({
        sanitizedBody: `ok\n${LOG_END_MARKER}`,
      });
      expect(logRes.ok).toBe(false);
      if (!logRes.ok) expect(logRes.code).toBe("AMBIGUOUS_END_MARKER");
    });

    it("round-trips commit and log shares", () => {
      const commitRes = encodeCommitShare({
        repo: "code.example/team/order",
        rev: SHA256,
        subject: "fix: handle retry timeout",
      });
      expect(commitRes.ok).toBe(true);
      if (commitRes.ok) {
        expect(parseShareMessage(commitRes.text)).toEqual({
          kind: "commit",
          repo: "code.example/team/order",
          rev: SHA256,
          subject: "fix: handle retry timeout",
        });
      }

      const logRes = encodeLogShare({
        sanitizedBody: "Authorization: [已隐藏]\nTimeoutException: waiting",
      });
      expect(logRes.ok).toBe(true);
      if (logRes.ok) {
        expect(parseShareMessage(logRes.text)).toEqual({
          kind: "log",
          body: "Authorization: [已隐藏]\nTimeoutException: waiting",
        });
      }
    });
  });

  describe("strict parser fallback to null", () => {
    it("returns null on unknown version, duplicate fields, trailing text, or conflicting display range", () => {
      // Unknown version
      expect(
        parseShareMessage(
          `[CheeseIM Code v2] java · 仅片段\n---\ncode\n${CODE_END_MARKER}`,
        ),
      ).toBeNull();

      // Duplicate rev=
      expect(
        parseShareMessage(
          `[CheeseIM Code v1] java · code.example/team/order · src/A.java · L1 · 提交\nrev=${SHA1}\nrev=${SHA1}\nrange=1:1-1:5\n---\ncode\n${CODE_END_MARKER}`,
        ),
      ).toBeNull();

      // Trailing line after end marker
      expect(
        parseShareMessage(
          `[CheeseIM Code v1] java · 仅片段\n---\ncode\n${CODE_END_MARKER}\ntrailing`,
        ),
      ).toBeNull();

      // Missing end marker
      expect(
        parseShareMessage(`[CheeseIM Code v1] java · 仅片段\n---\ncode`),
      ).toBeNull();

      // Conflicting display line range (says L10 but range is 1:1-1:5)
      expect(
        parseShareMessage(
          `[CheeseIM Code v1] java · code.example/team/order · src/A.java · L10 · 提交\nrev=${SHA1}\nrange=1:1-1:5\n---\ncode\n${CODE_END_MARKER}`,
        ),
      ).toBeNull();

      // Invalid path traversal
      expect(
        parseShareMessage(
          `[CheeseIM Code v1] java · code.example/team/order · ../A.java · L1 · 提交\nrev=${SHA1}\nrange=1:1-1:5\n---\ncode\n${CODE_END_MARKER}`,
        ),
      ).toBeNull();
    });
  });

  describe("diff v1 share format", () => {
    it("round-trips commits diff share and working tree diff share without repo", () => {
      const commitDiff = encodeDiffShare({
        source: "commits",
        repo: "github.com/cheeseim/demo",
        oldPath: "src/old.ts",
        newPath: "src/new.ts",
        baseRev: SHA1,
        headRev: SHA256,
        oldStart: 10,
        oldLines: 3,
        newStart: 10,
        newLines: 4,
        body: " const a = 1;\n-const b = 2;\n+const b = 3;\n+const c = 4;",
      });
      expect(commitDiff.ok).toBe(true);
      if (commitDiff.ok) {
        expect(parseShareMessage(commitDiff.text)).toEqual({
          kind: "diff",
          source: "commits",
          repo: "github.com/cheeseim/demo",
          oldPath: "src/old.ts",
          newPath: "src/new.ts",
          baseRev: SHA1,
          headRev: SHA256,
          oldStart: 10,
          oldLines: 3,
          newStart: 10,
          newLines: 4,
          body: " const a = 1;\n-const b = 2;\n+const b = 3;\n+const c = 4;",
        });
      }

      const workingDiff = encodeDiffShare({
        source: "working",
        oldPath: "src/a.ts",
        newPath: "src/a.ts",
        oldStart: 1,
        oldLines: 2,
        newStart: 1,
        newLines: 2,
        body: "-export const x = 1;\n+export const x = 2;",
      });
      expect(workingDiff.ok).toBe(true);
      if (workingDiff.ok) {
        expect(parseShareMessage(workingDiff.text)).toEqual({
          kind: "diff",
          source: "working",
          oldPath: "src/a.ts",
          newPath: "src/a.ts",
          oldStart: 1,
          oldLines: 2,
          newStart: 1,
          newLines: 2,
          body: "-export const x = 1;\n+export const x = 2;",
        });
      }
    });

    it("rejects unsafe paths, missing commit hashes, invalid body prefix, end marker collision, and oversize diff", () => {
      expect(
        encodeDiffShare({
          source: "working",
          oldPath: "../secret.env",
          newPath: "../secret.env",
          oldStart: 1,
          oldLines: 1,
          newStart: 1,
          newLines: 1,
          body: "+x",
        }).ok,
      ).toBe(false);

      expect(
        encodeDiffShare({
          source: "commits",
          oldPath: "src/a.ts",
          newPath: "src/a.ts",
          baseRev: SHA1,
          oldStart: 1,
          oldLines: 1,
          newStart: 1,
          newLines: 1,
          body: "+x",
        }).ok,
      ).toBe(false);

      expect(
        encodeDiffShare({
          source: "working",
          oldPath: "src/a.ts",
          newPath: "src/a.ts",
          oldStart: 1,
          oldLines: 1,
          newStart: 1,
          newLines: 1,
          body: "invalid line without prefix",
        }).ok,
      ).toBe(false);

      const markerRes = encodeDiffShare({
        source: "working",
        oldPath: "src/a.ts",
        newPath: "src/a.ts",
        oldStart: 1,
        oldLines: 1,
        newStart: 1,
        newLines: 1,
        body: `+ok\n${DIFF_END_MARKER}`,
      });
      expect(markerRes.ok).toBe(false);
      if (!markerRes.ok) expect(markerRes.code).toBe("AMBIGUOUS_END_MARKER");

      const bigRes = encodeDiffShare({
        source: "working",
        oldPath: "src/a.ts",
        newPath: "src/a.ts",
        oldStart: 1,
        oldLines: 1,
        newStart: 1,
        newLines: 1,
        body: "+" + "a".repeat(DEFAULT_MAX_MESSAGE_BYTES),
      });
      expect(bigRes.ok).toBe(false);
      if (!bigRes.ok) expect(bigRes.code).toBe("EXCEEDS_BYTE_LIMIT");
    });
  });
});
