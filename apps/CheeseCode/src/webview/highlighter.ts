/**
 * Bundled pure-TS lightweight syntax highlighter.
 *
 * Linear O(n) character scanner with strict length/line/token budgets.
 * Produces structured tokens ONLY — callers render via React text nodes
 * (never HTML string concatenation or dangerouslySetInnerHTML).
 */

export type TokenType =
  | "plain"
  | "keyword"
  | "string"
  | "comment"
  | "number"
  | "type"
  | "operator";

export interface HighlightToken {
  type: TokenType;
  text: string;
}

export const MAX_HIGHLIGHT_CHARS = 16384;
export const MAX_HIGHLIGHT_LINES = 400;
export const MAX_HIGHLIGHT_TOKENS = 12000;

type NormalizedLang =
  | "ts"
  | "js"
  | "java"
  | "go"
  | "py"
  | "rs"
  | "json"
  | "sh"
  | "sql"
  | "yaml"
  | "css"
  | "markup";

const LANG_ALIASES: Record<string, NormalizedLang> = {
  typescript: "ts",
  ts: "ts",
  tsx: "ts",
  javascript: "js",
  js: "js",
  jsx: "js",
  java: "java",
  go: "go",
  golang: "go",
  python: "py",
  py: "py",
  rust: "rs",
  rs: "rs",
  json: "json",
  bash: "sh",
  sh: "sh",
  shell: "sh",
  zsh: "sh",
  sql: "sql",
  yaml: "yaml",
  yml: "yaml",
  css: "css",
  html: "markup",
  xml: "markup",
};

interface LangSpec {
  keywords: ReadonlySet<string>;
  types?: ReadonlySet<string>;
  lineComments: readonly string[];
  blockComment?: readonly [string, string];
  strings: readonly string[];
  backtickString?: boolean;
  caseInsensitiveKeywords?: boolean;
}

const JS_TS_KEYWORDS = new Set([
  "as", "async", "await", "break", "case", "catch", "class", "const", "continue",
  "debugger", "default", "delete", "do", "else", "enum", "export", "extends",
  "false", "finally", "for", "from", "function", "get", "if", "implements",
  "import", "in", "instanceof", "interface", "let", "new", "null", "of",
  "package", "private", "protected", "public", "readonly", "return", "set",
  "static", "super", "switch", "this", "throw", "true", "try", "type", "typeof",
  "undefined", "var", "void", "while", "with", "yield",
]);

const JS_TS_TYPES = new Set([
  "any", "bigint", "boolean", "never", "number", "object", "string", "symbol",
  "unknown", "Array", "Promise", "Record", "Map", "Set", "Error", "Date", "RegExp",
  "Partial", "Required", "Readonly", "Pick", "Omit",
]);

const LANG_SPECS: Record<NormalizedLang, LangSpec> = {
  ts: {
    keywords: JS_TS_KEYWORDS,
    types: JS_TS_TYPES,
    lineComments: ["//"],
    blockComment: ["/*", "*/"],
    strings: ['"', "'"],
    backtickString: true,
  },
  js: {
    keywords: JS_TS_KEYWORDS,
    types: JS_TS_TYPES,
    lineComments: ["//"],
    blockComment: ["/*", "*/"],
    strings: ['"', "'"],
    backtickString: true,
  },
  java: {
    keywords: new Set([
      "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char",
      "class", "const", "continue", "default", "do", "double", "else", "enum",
      "extends", "false", "final", "finally", "float", "for", "goto", "if",
      "implements", "import", "instanceof", "int", "interface", "long", "native",
      "new", "null", "package", "private", "protected", "public", "record",
      "return", "sealed", "short", "static", "strictfp", "super", "switch",
      "synchronized", "this", "throw", "throws", "transient", "true", "try",
      "var", "void", "volatile", "while",
    ]),
    types: new Set([
      "String", "Object", "Integer", "Long", "Double", "Boolean", "List", "Map",
      "Set", "Optional", "Stream", "Exception", "RuntimeException", "Void",
    ]),
    lineComments: ["//"],
    blockComment: ["/*", "*/"],
    strings: ['"', "'"],
  },
  go: {
    keywords: new Set([
      "break", "case", "chan", "const", "continue", "default", "defer", "else",
      "fallthrough", "false", "for", "func", "go", "goto", "if", "import",
      "interface", "map", "nil", "package", "range", "return", "select",
      "struct", "switch", "true", "type", "var",
    ]),
    types: new Set([
      "any", "bool", "byte", "comparable", "complex64", "complex128", "error",
      "float32", "float64", "int", "int8", "int16", "int32", "int64", "rune",
      "string", "uint", "uint8", "uint16", "uint32", "uint64", "uintptr",
    ]),
    lineComments: ["//"],
    blockComment: ["/*", "*/"],
    strings: ['"', "'"],
    backtickString: true,
  },
  py: {
    keywords: new Set([
      "False", "None", "True", "and", "as", "assert", "async", "await", "break",
      "class", "continue", "def", "del", "elif", "else", "except", "finally",
      "for", "from", "global", "if", "import", "in", "is", "lambda", "match",
      "nonlocal", "not", "or", "pass", "raise", "return", "try", "while", "with",
      "yield",
    ]),
    types: new Set([
      "bool", "bytes", "dict", "float", "frozenset", "int", "list", "object",
      "set", "str", "tuple", "Any", "Dict", "List", "Optional", "Set", "Tuple",
    ]),
    lineComments: ["#"],
    strings: ['"', "'"],
  },
  rs: {
    keywords: new Set([
      "as", "async", "await", "break", "const", "continue", "crate", "dyn", "else",
      "enum", "extern", "false", "fn", "for", "if", "impl", "in", "let", "loop",
      "match", "mod", "move", "mut", "pub", "ref", "return", "self", "Self",
      "static", "struct", "super", "trait", "true", "type", "unsafe", "use",
      "where", "while",
    ]),
    types: new Set([
      "bool", "char", "f32", "f64", "i8", "i16", "i32", "i64", "i128", "isize",
      "str", "String", "u8", "u16", "u32", "u64", "u128", "usize", "Option",
      "Result", "Vec", "Box", "Rc", "Arc", "Some", "None", "Ok", "Err",
    ]),
    lineComments: ["//"],
    blockComment: ["/*", "*/"],
    strings: ['"', "'"],
  },
  json: {
    keywords: new Set(["true", "false", "null"]),
    lineComments: [],
    strings: ['"'],
  },
  sh: {
    keywords: new Set([
      "case", "do", "done", "elif", "else", "esac", "export", "fi", "for",
      "function", "if", "in", "local", "readonly", "return", "set", "then",
      "unset", "until", "while", "true", "false", "echo", "exit", "cd",
    ]),
    lineComments: ["#"],
    strings: ['"', "'"],
    backtickString: true,
  },
  sql: {
    keywords: new Set([
      "select", "from", "where", "insert", "into", "values", "update", "set",
      "delete", "create", "table", "alter", "drop", "index", "primary", "key",
      "foreign", "references", "join", "inner", "left", "right", "outer", "on",
      "group", "by", "order", "asc", "desc", "limit", "offset", "having", "as",
      "and", "or", "not", "null", "is", "in", "like", "between", "union", "all",
      "distinct", "count", "sum", "avg", "min", "max", "begin", "commit",
      "rollback", "true", "false", "default", "unique", "exists",
    ]),
    lineComments: ["--"],
    blockComment: ["/*", "*/"],
    strings: ["'"],
    caseInsensitiveKeywords: true,
  },
  yaml: {
    keywords: new Set(["true", "false", "null", "yes", "no", "on", "off"]),
    lineComments: ["#"],
    strings: ['"', "'"],
  },
  css: {
    keywords: new Set([
      "important", "inherit", "initial", "unset", "none", "auto", "block", "inline",
      "flex", "grid", "relative", "absolute", "fixed", "sticky", "solid", "dashed",
      "hidden", "scroll", "center", "left", "right", "nowrap", "wrap", "var",
    ]),
    lineComments: [],
    blockComment: ["/*", "*/"],
    strings: ['"', "'"],
  },
  markup: {
    keywords: new Set(),
    lineComments: [],
    blockComment: ["<!--", "-->"],
    strings: ['"', "'"],
  },
};

function plainLines(code: string): HighlightToken[][] {
  return code.split("\n").map((line) => [{ type: "plain", text: line }]);
}

function isIdentStart(ch: string): boolean {
  const c = ch.charCodeAt(0);
  return (
    (c >= 65 && c <= 90) ||
    (c >= 97 && c <= 122) ||
    c === 95 || // _
    c === 36    // $
  );
}

function isIdentPart(ch: string): boolean {
  const c = ch.charCodeAt(0);
  return isIdentStart(ch) || (c >= 48 && c <= 57);
}

function isDigit(ch: string): boolean {
  const c = ch.charCodeAt(0);
  return c >= 48 && c <= 57;
}

function isOperatorChar(ch: string): boolean {
  return "+-*/%=<>!&|^~?:;,.(){}[]".includes(ch);
}

function isUpperAscii(ch: string): boolean {
  const c = ch.charCodeAt(0);
  return c >= 65 && c <= 90;
}

function pushToken(line: HighlightToken[], type: TokenType, text: string): number {
  if (text.length === 0) {
    return 0;
  }
  const prev = line[line.length - 1];
  if (prev && prev.type === type) {
    prev.text += text;
    return 0;
  }
  line.push({ type, text });
  return 1;
}

function normalizeLanguage(lang: string): NormalizedLang | null {
  if (typeof lang !== "string") {
    return null;
  }
  const key = lang.trim().toLowerCase();
  return LANG_ALIASES[key] ?? null;
}

function scanMarkup(code: string): HighlightToken[][] {
  const lines: HighlightToken[][] = [[]];
  let tokenCount = 0;
  let i = 0;
  const n = code.length;

  while (i < n) {
    const line = lines[lines.length - 1];
    if (tokenCount > MAX_HIGHLIGHT_TOKENS) {
      return plainLines(code);
    }

    const ch = code[i];
    if (ch === "\n") {
      lines.push([]);
      i += 1;
      continue;
    }

    // HTML/XML comment <!-- ... -->
    if (code.startsWith("<!--", i)) {
      const end = code.indexOf("-->", i + 4);
      const stop = end === -1 ? n : end + 3;
      const chunk = code.slice(i, stop);
      const parts = chunk.split("\n");
      for (let p = 0; p < parts.length; p++) {
        if (p > 0) lines.push([]);
        tokenCount += pushToken(lines[lines.length - 1], "comment", parts[p]);
      }
      i = stop;
      continue;
    }

    // Quoted attribute string
    if (ch === '"' || ch === "'") {
      let j = i + 1;
      while (j < n && code[j] !== ch && code[j] !== "\n") {
        if (code[j] === "\\" && j + 1 < n) {
          j += 2;
        } else {
          j += 1;
        }
      }
      if (j < n && code[j] === ch) {
        j += 1;
      }
      tokenCount += pushToken(line, "string", code.slice(i, j));
      i = j;
      continue;
    }

    // Tag delimiters & tag name
    if (ch === "<") {
      tokenCount += pushToken(line, "operator", "<");
      i += 1;
      if (i < n && (code[i] === "/" || code[i] === "!" || code[i] === "?")) {
        tokenCount += pushToken(line, "operator", code[i]);
        i += 1;
      }
      let j = i;
      while (j < n && /[A-Za-z0-9:_-]/.test(code[j])) {
        j += 1;
      }
      if (j > i) {
        tokenCount += pushToken(line, "keyword", code.slice(i, j));
        i = j;
      }
      continue;
    }

    if (ch === ">" || (ch === "/" && i + 1 < n && code[i + 1] === ">")) {
      const op = ch === "/" ? "/>" : ">";
      tokenCount += pushToken(line, "operator", op);
      i += op.length;
      continue;
    }

    tokenCount += pushToken(line, "plain", ch);
    i += 1;
  }

  return lines.map((l) => (l.length > 0 ? l : [{ type: "plain", text: "" }]));
}

export function highlightCode(code: string, language: string): HighlightToken[][] {
  if (typeof code !== "string" || code.length === 0) {
    return [[{ type: "plain", text: "" }]];
  }

  // Strict length budget guard (§6.2).
  if (code.length > MAX_HIGHLIGHT_CHARS) {
    return plainLines(code);
  }

  const normalized = normalizeLanguage(language);
  if (!normalized) {
    return plainLines(code);
  }

  // Quick line count guard.
  let lineCount = 1;
  for (let k = 0; k < code.length; k++) {
    if (code.charCodeAt(k) === 10) {
      lineCount += 1;
      if (lineCount > MAX_HIGHLIGHT_LINES) {
        return plainLines(code);
      }
    }
  }

  if (normalized === "markup") {
    return scanMarkup(code);
  }

  const spec = LANG_SPECS[normalized];
  const lines: HighlightToken[][] = [[]];
  let tokenCount = 0;
  let i = 0;
  const n = code.length;

  while (i < n) {
    if (tokenCount > MAX_HIGHLIGHT_TOKENS) {
      return plainLines(code);
    }
    const ch = code[i];
    const currentLine = lines[lines.length - 1];

    if (ch === "\n") {
      lines.push([]);
      i += 1;
      continue;
    }

    // Block comment
    if (spec.blockComment && code.startsWith(spec.blockComment[0], i)) {
      const [start, end] = spec.blockComment;
      const closeIdx = code.indexOf(end, i + start.length);
      const stop = closeIdx === -1 ? n : closeIdx + end.length;
      const parts = code.slice(i, stop).split("\n");
      for (let p = 0; p < parts.length; p++) {
        if (p > 0) lines.push([]);
        tokenCount += pushToken(lines[lines.length - 1], "comment", parts[p]);
      }
      i = stop;
      continue;
    }

    // Line comment
    let matchedLineComment = false;
    for (const prefix of spec.lineComments) {
      if (code.startsWith(prefix, i)) {
        const nl = code.indexOf("\n", i);
        const stop = nl === -1 ? n : nl;
        tokenCount += pushToken(currentLine, "comment", code.slice(i, stop));
        i = stop;
        matchedLineComment = true;
        break;
      }
    }
    if (matchedLineComment) {
      continue;
    }

    // Backtick template/raw string
    if (spec.backtickString && ch === "`") {
      let j = i + 1;
      while (j < n && code[j] !== "`") {
        if (code[j] === "\\" && j + 1 < n) {
          j += 2;
        } else {
          j += 1;
        }
      }
      if (j < n && code[j] === "`") {
        j += 1;
      }
      const parts = code.slice(i, j).split("\n");
      for (let p = 0; p < parts.length; p++) {
        if (p > 0) lines.push([]);
        tokenCount += pushToken(lines[lines.length - 1], "string", parts[p]);
      }
      i = j;
      continue;
    }

    // Quoted string
    if (spec.strings.includes(ch)) {
      let j = i + 1;
      while (j < n && code[j] !== ch && code[j] !== "\n") {
        if (code[j] === "\\" && j + 1 < n && code[j + 1] !== "\n") {
          j += 2;
        } else {
          j += 1;
        }
      }
      if (j < n && code[j] === ch) {
        j += 1;
      }
      tokenCount += pushToken(currentLine, "string", code.slice(i, j));
      i = j;
      continue;
    }

    // Number literal
    if (isDigit(ch)) {
      let j = i + 1;
      while (
        j < n &&
        (isDigit(code[j]) ||
          code[j] === "." ||
          code[j] === "_" ||
          code[j] === "x" ||
          code[j] === "X" ||
          code[j] === "b" ||
          code[j] === "B" ||
          (code[j] >= "a" && code[j] <= "f") ||
          (code[j] >= "A" && code[j] <= "F"))
      ) {
        j += 1;
      }
      tokenCount += pushToken(currentLine, "number", code.slice(i, j));
      i = j;
      continue;
    }

    // Identifier / keyword / type
    if (isIdentStart(ch)) {
      let j = i + 1;
      while (j < n && isIdentPart(code[j])) {
        j += 1;
      }
      const word = code.slice(i, j);
      const lookup = spec.caseInsensitiveKeywords ? word.toLowerCase() : word;
      let tokenType: TokenType = "plain";
      if (spec.keywords.has(lookup)) {
        tokenType = "keyword";
      } else if (spec.types?.has(word)) {
        tokenType = "type";
      } else if (
        (normalized === "ts" ||
          normalized === "js" ||
          normalized === "java" ||
          normalized === "rs") &&
        word.length > 1 &&
        isUpperAscii(word[0]) &&
        word !== word.toUpperCase()
      ) {
        tokenType = "type";
      }
      tokenCount += pushToken(currentLine, tokenType, word);
      i = j;
      continue;
    }

    // Operator / punctuation
    if (isOperatorChar(ch)) {
      let j = i + 1;
      while (j < n && isOperatorChar(code[j]) && j - i < 3) {
        j += 1;
      }
      tokenCount += pushToken(currentLine, "operator", code.slice(i, j));
      i = j;
      continue;
    }

    // Whitespace / other characters
    let j = i + 1;
    while (
      j < n &&
      code[j] !== "\n" &&
      !isIdentStart(code[j]) &&
      !isDigit(code[j]) &&
      !isOperatorChar(code[j]) &&
      !spec.strings.includes(code[j]) &&
      code[j] !== "`" &&
      code[j] !== "/" &&
      code[j] !== "#" &&
      code[j] !== "-"
    ) {
      j += 1;
    }
    tokenCount += pushToken(currentLine, "plain", code.slice(i, j));
    i = j;
  }

  return lines.map((l) => (l.length > 0 ? l : [{ type: "plain", text: "" }]));
}
