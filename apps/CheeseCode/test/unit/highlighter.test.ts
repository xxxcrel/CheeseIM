import { describe, expect, it } from "vitest";
import {
  highlightCode,
  MAX_HIGHLIGHT_CHARS,
  MAX_HIGHLIGHT_LINES,
  type HighlightToken,
} from "../../src/webview/highlighter";

function flattenText(lines: HighlightToken[][]): string {
  return lines.map((line) => line.map((t) => t.text).join("")).join("\n");
}

function findTokens(lines: HighlightToken[][], type: HighlightToken["type"]): string[] {
  const out: string[] = [];
  for (const line of lines) {
    for (const tok of line) {
      if (tok.type === type) {
        out.push(tok.text);
      }
    }
  }
  return out;
}

describe("highlightCode", () => {
  it("tokenizes TypeScript keywords, types, strings, comments, and numbers", () => {
    const code = [
      "// greeting helper",
      'export const count: number = 42;',
      'const msg = "hello";',
    ].join("\n");

    const lines = highlightCode(code, "typescript");
    expect(flattenText(lines)).toBe(code);
    expect(findTokens(lines, "comment")).toContain("// greeting helper");
    expect(findTokens(lines, "keyword")).toEqual(
      expect.arrayContaining(["export", "const"]),
    );
    expect(findTokens(lines, "type")).toContain("number");
    expect(findTokens(lines, "number")).toContain("42");
    expect(findTokens(lines, "string")).toContain('"hello"');
  });

  it("tokenizes Java code", () => {
    const code = 'public class Demo {\n  private final String name = "cheese";\n}';
    const lines = highlightCode(code, "java");
    expect(flattenText(lines)).toBe(code);
    expect(findTokens(lines, "keyword")).toEqual(
      expect.arrayContaining(["public", "class", "private", "final"]),
    );
    expect(findTokens(lines, "type")).toEqual(
      expect.arrayContaining(["Demo", "String"]),
    );
    expect(findTokens(lines, "string")).toContain('"cheese"');
  });

  it("tokenizes Go code", () => {
    const code = 'package main\nfunc add(a int, b int) int {\n  return a + b // sum\n}';
    const lines = highlightCode(code, "go");
    expect(flattenText(lines)).toBe(code);
    expect(findTokens(lines, "keyword")).toEqual(
      expect.arrayContaining(["package", "func", "return"]),
    );
    expect(findTokens(lines, "type")).toContain("int");
    expect(findTokens(lines, "comment")).toContain("// sum");
  });

  it("tokenizes Python code", () => {
    const code = '# comment\ndef greet(name: str):\n    return "hi"';
    const lines = highlightCode(code, "py");
    expect(flattenText(lines)).toBe(code);
    expect(findTokens(lines, "comment")).toContain("# comment");
    expect(findTokens(lines, "keyword")).toEqual(
      expect.arrayContaining(["def", "return"]),
    );
    expect(findTokens(lines, "type")).toContain("str");
    expect(findTokens(lines, "string")).toContain('"hi"');
  });

  it("tokenizes JSON literals and strings", () => {
    const code = '{\n  "ok": true,\n  "count": 3,\n  "err": null\n}';
    const lines = highlightCode(code, "json");
    expect(flattenText(lines)).toBe(code);
    expect(findTokens(lines, "string")).toEqual(
      expect.arrayContaining(['"ok"', '"count"', '"err"']),
    );
    expect(findTokens(lines, "keyword")).toEqual(
      expect.arrayContaining(["true", "null"]),
    );
    expect(findTokens(lines, "number")).toContain("3");
  });

  it("keeps <script>alert(1)</script> strictly as literal text tokens", () => {
    const payload = '<script>alert(1)</script>';
    const htmlLines = highlightCode(payload, "html");
    expect(flattenText(htmlLines)).toBe(payload);

    const tsPayload = 'const x = "<script>alert(1)</script>";';
    const tsLines = highlightCode(tsPayload, "ts");
    expect(flattenText(tsLines)).toBe(tsPayload);
    expect(findTokens(tsLines, "string")).toContain('"<script>alert(1)</script>"');
  });

  it("falls back to plain text for unknown languages", () => {
    const code = "foo bar\nbaz 123";
    const lines = highlightCode(code, "brainfuck");
    expect(lines).toEqual([
      [{ type: "plain", text: "foo bar" }],
      [{ type: "plain", text: "baz 123" }],
    ]);
  });

  it("falls back to plain text for oversized character length", () => {
    const huge = "const a = 1;".repeat(Math.ceil(MAX_HIGHLIGHT_CHARS / 10));
    expect(huge.length).toBeGreaterThan(MAX_HIGHLIGHT_CHARS);
    const lines = highlightCode(huge, "ts");
    expect(lines.length).toBe(1);
    expect(lines[0]).toEqual([{ type: "plain", text: huge }]);
  });

  it("falls back to plain text when line count exceeds budget", () => {
    const manyLines = Array.from({ length: MAX_HIGHLIGHT_LINES + 5 }, (_, i) => `const v${i} = ${i};`).join("\n");
    const lines = highlightCode(manyLines, "ts");
    expect(lines.length).toBe(MAX_HIGHLIGHT_LINES + 5);
    for (const line of lines) {
      expect(line.every((t) => t.type === "plain")).toBe(true);
    }
  });
});
