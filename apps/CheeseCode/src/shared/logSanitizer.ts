/**
 * P0 log redaction, ANSI stripping, secret detection, and stack reference
 * extraction (docs/VSCODE_EXTENSION.md §4.2, §6.3).
 *
 * Pure ECMAScript/TypeScript only. Raw secret values are NEVER included in
 * hit summaries or returned alongside blocked results.
 */

const MASK_TEXT = "[已隐藏]";
const MASK_PATH = "[路径已隐藏]";

export interface SensitiveCodeHit {
  category: string;
  label: string;
}

export interface RedactionHit {
  category: string;
  count: number;
}

export interface StackRef {
  raw: string;
  fileName: string;
  line: number;
  col?: number;
}

export interface SanitizeLogResult {
  blocked: boolean;
  blockReason?: string;
  sanitizedText: string;
  hits: RedactionHit[];
  hasEffectiveContent: boolean;
  stackRefs: StackRef[];
}

const PRIVATE_KEY_RE =
  /-----BEGIN (?:[A-Z0-9 ]+ )?PRIVATE KEY-----/g;

const JWT_RE =
  /\beyJ[A-Za-z0-9_-]{8,}\.eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{6,}\b/g;

const BEARER_RE =
  /\b(Bearer\s+)(?!\[已隐藏\])[A-Za-z0-9._~+/=-]{8,}/gi;

const AWS_ACCESS_KEY_RE = /\b(?:AKIA|ASIA)[0-9A-Z]{16}\b/g;

const GITHUB_TOKEN_RE =
  /\b(?:gh[pousr]_[A-Za-z0-9_]{20,}|github_pat_[A-Za-z0-9_]{20,})\b/g;

const GITLAB_TOKEN_RE = /\bglpat-[A-Za-z0-9_-]{20,}\b/g;

const SLACK_TOKEN_RE = /\bxox[baprs]-[A-Za-z0-9-]{10,}\b/g;

const GENERIC_API_KEY_RE =
  /\b(?:sk-[A-Za-z0-9_-]{20,}|AIza[0-9A-Za-z_-]{35})\b/g;

const CONNECTION_STRING_RE =
  /\b([a-z][a-z0-9+.-]*:\/\/)(?!\[已隐藏\]@)[^\s:@/]+:[^\s@/]+@([^\s/]+)/gi;

const AUTH_HEADER_LINE_RE =
  /^([ \t]*(?:Proxy-)?Authorization[ \t]*:[ \t]*)(?!\[已隐藏\]$).*$/gim;

const COOKIE_HEADER_LINE_RE =
  /^([ \t]*(?:Set-)?Cookie[ \t]*:[ \t]*)(?!\[已隐藏\]$).*$/gim;

const ENV_SECRET_CODE_RE =
  /^\s*(?:export\s+)?[A-Za-z0-9_]*(?:PASSWORD|PASSWD|SECRET|API_KEY|APIKEY|ACCESS_TOKEN|AUTH_TOKEN|PRIVATE_KEY|CLIENT_SECRET|TOKEN)\s*=\s*(?!\s*$)(?!["']?\s*\[已隐藏\]).+/im;

const GENERIC_SECRET_KV_RE =
  /((?:["']?(?:password|passwd|secret|api[_-]?key|access[_-]?token|auth[_-]?token|client[_-]?secret|private[_-]?key|token)["']?)[ \t]*[:=][ \t]*)(?:"(?!\[已隐藏\]")[^"\n]+"|'(?!\[已隐藏\]')[^'\n]+'|(?!\[已隐藏\])[^\s,;"'\n\}]+)/gi;

const POSIX_HOME_PATH_RE =
  /(?<![A-Za-z0-9])\/(?:Users|home)\/[A-Za-z0-9._-]+\//g;

const WINDOWS_HOME_PATH_RE =
  /\b[A-Za-z]:\\Users\\[A-Za-z0-9._-]+\\/g;

const PERSONAL_PATH_TEST_RE =
  /(?:(?<![A-Za-z0-9])\/(?:Users|home)\/[A-Za-z0-9._-]+\/|\b[A-Za-z]:\\Users\\[A-Za-z0-9._-]+\\)/;

export function stripAnsiAndControl(raw: string): string {
  const normalized = raw.replace(/\r\n/g, "\n").replace(/\r/g, "\n");
  // Strip ANSI OSC sequences (e.g. window titles, hyperlinks)
  // eslint-disable-next-line no-control-regex
  let cleaned = normalized.replace(/\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)/g, "");
  // Strip ANSI CSI sequences (colors, cursor movement, etc.)
  // eslint-disable-next-line no-control-regex
  cleaned = cleaned.replace(/\x1b\[[0-?]*[ -/]*[@-~]/g, "");
  // Strip remaining 2-char ESC sequences
  // eslint-disable-next-line no-control-regex
  cleaned = cleaned.replace(/\x1b[@-Z\\-_]/g, "");
  // Strip C0/C1 control characters except tab (\x09) and LF (\x0a)
  // eslint-disable-next-line no-control-regex
  cleaned = cleaned.replace(/[\x00-\x08\x0b\x0c\x0e-\x1f\x7f-\x9f]/g, "");
  return cleaned;
}

function testFresh(re: RegExp, text: string): boolean {
  const copy = new RegExp(re.source, re.flags.replace("g", ""));
  return copy.test(text);
}

export function detectSensitiveCodeContent(code: string): SensitiveCodeHit[] {
  const hits: SensitiveCodeHit[] = [];

  if (testFresh(PRIVATE_KEY_RE, code)) {
    hits.push({ category: "private_key", label: "私钥块" });
  }
  if (testFresh(JWT_RE, code)) {
    hits.push({ category: "jwt", label: "JWT 令牌" });
  }
  if (testFresh(BEARER_RE, code)) {
    hits.push({ category: "bearer_token", label: "Bearer 令牌" });
  }
  if (testFresh(AWS_ACCESS_KEY_RE, code)) {
    hits.push({ category: "aws_access_key", label: "AWS 访问密钥" });
  }
  if (testFresh(GITHUB_TOKEN_RE, code)) {
    hits.push({ category: "github_token", label: "GitHub 令牌" });
  }
  if (testFresh(GITLAB_TOKEN_RE, code)) {
    hits.push({ category: "gitlab_token", label: "GitLab 令牌" });
  }
  if (testFresh(SLACK_TOKEN_RE, code)) {
    hits.push({ category: "slack_token", label: "Slack 令牌" });
  }
  if (testFresh(GENERIC_API_KEY_RE, code)) {
    hits.push({ category: "api_key", label: "API 密钥" });
  }
  if (testFresh(ENV_SECRET_CODE_RE, code)) {
    hits.push({ category: "env_secret", label: "敏感环境变量赋值" });
  }
  if (testFresh(CONNECTION_STRING_RE, code)) {
    hits.push({ category: "connection_string", label: "包含凭据的连接串" });
  }
  if (PERSONAL_PATH_TEST_RE.test(code)) {
    hits.push({ category: "personal_path", label: "个人绝对路径" });
  }

  return hits;
}

function addHit(counts: Map<string, number>, category: string, inc: number): void {
  if (inc <= 0) return;
  counts.set(category, (counts.get(category) ?? 0) + inc);
}

function replaceAndCount(
  text: string,
  re: RegExp,
  replacer: (...args: string[]) => string,
  counts: Map<string, number>,
  category: string,
): string {
  const globalRe = new RegExp(
    re.source,
    re.flags.includes("g") ? re.flags : `${re.flags}g`,
  );
  let count = 0;
  const result = text.replace(globalRe, (...args: unknown[]) => {
    count += 1;
    return replacer(...(args as string[]));
  });
  addHit(counts, category, count);
  return result;
}

function extractStackRefs(text: string): StackRef[] {
  const refs: StackRef[] = [];
  const seen = new Set<string>();

  const pushRef = (raw: string, fileName: string, lineStr: string, colStr?: string) => {
    const line = Number(lineStr);
    if (!Number.isSafeInteger(line) || line <= 0) return;
    const col = colStr !== undefined ? Number(colStr) : undefined;
    if (col !== undefined && (!Number.isSafeInteger(col) || col <= 0)) return;
    const key = `${fileName}:${line}:${col ?? ""}`;
    if (seen.has(key)) return;
    seen.add(key);
    if (col !== undefined) {
      refs.push({ raw, fileName, line, col });
    } else {
      refs.push({ raw, fileName, line });
    }
  };

  // Java/Kotlin/JS/TS parenthesized frame: (Retry.java:42) or (foo.ts:12:5)
  const parenRe = /\(([A-Za-z0-9_./\\-]+\.[A-Za-z0-9]+):(\d+)(?::(\d+))?\)/g;
  let m: RegExpExecArray | null;
  while ((m = parenRe.exec(text)) !== null) {
    pushRef(m[0], m[1], m[2], m[3]);
  }

  // JS/TS bare `at file.ts:12:5`
  const atBareRe = /\bat\s+([A-Za-z0-9_./\\-]+\.[A-Za-z0-9]+):(\d+):(\d+)/g;
  while ((m = atBareRe.exec(text)) !== null) {
    pushRef(m[0], m[1], m[2], m[3]);
  }

  // Python traceback: File "app/main.py", line 42
  const pyRe = /File "([^"]+)", line (\d+)/g;
  while ((m = pyRe.exec(text)) !== null) {
    pushRef(m[0], m[1], m[2]);
  }

  return refs;
}

function checkHasEffectiveContent(sanitizedText: string): boolean {
  const withoutMasks = sanitizedText
    .replace(/^(?:[ \t]*(?:Proxy-)?Authorization|[ \t]*(?:Set-)?Cookie)[ \t]*:[ \t]*\[已隐藏\][ \t]*$/gim, "")
    .replace(/\[已隐藏\]/g, "")
    .replace(/\[路径已隐藏\]/g, "")
    .replace(/[ \t\n\r,;:()[\]{}"'`=/\\-]+/g, "");
  return withoutMasks.length > 0;
}

export function sanitizeLogInput(
  raw: string,
  customPatterns?: string[],
): SanitizeLogResult {
  const cleaned = stripAnsiAndControl(raw);

  // Immediately block private key blocks.
  const pkMatches = cleaned.match(PRIVATE_KEY_RE);
  if (pkMatches && pkMatches.length > 0) {
    return {
      blocked: true,
      blockReason: "检测到私钥块内容，已禁止发送",
      sanitizedText: "",
      hits: [{ category: "private_key", count: pkMatches.length }],
      hasEffectiveContent: false,
      stackRefs: [],
    };
  }

  const counts = new Map<string, number>();
  let text = cleaned;

  // 1. Full-line Authorization and Cookie headers
  text = replaceAndCount(
    text,
    AUTH_HEADER_LINE_RE,
    (_m, prefix) => `${prefix}${MASK_TEXT}`,
    counts,
    "authorization_header",
  );
  text = replaceAndCount(
    text,
    COOKIE_HEADER_LINE_RE,
    (_m, prefix) => `${prefix}${MASK_TEXT}`,
    counts,
    "cookie_header",
  );

  // 2. Connection strings with credentials
  text = replaceAndCount(
    text,
    CONNECTION_STRING_RE,
    (_m, scheme, host) => `${scheme}${MASK_TEXT}@${host}`,
    counts,
    "connection_string",
  );

  // 3. Bearer tokens & JWTs
  text = replaceAndCount(
    text,
    BEARER_RE,
    (_m, prefix) => `${prefix}${MASK_TEXT}`,
    counts,
    "bearer_token",
  );
  text = replaceAndCount(text, JWT_RE, () => MASK_TEXT, counts, "jwt");

  // 4. Known cloud / VCS / SaaS tokens & API keys
  text = replaceAndCount(
    text,
    GITHUB_TOKEN_RE,
    () => MASK_TEXT,
    counts,
    "github_token",
  );
  text = replaceAndCount(
    text,
    GITLAB_TOKEN_RE,
    () => MASK_TEXT,
    counts,
    "gitlab_token",
  );
  text = replaceAndCount(
    text,
    AWS_ACCESS_KEY_RE,
    () => MASK_TEXT,
    counts,
    "aws_access_key",
  );
  text = replaceAndCount(
    text,
    SLACK_TOKEN_RE,
    () => MASK_TEXT,
    counts,
    "slack_token",
  );
  text = replaceAndCount(
    text,
    GENERIC_API_KEY_RE,
    () => MASK_TEXT,
    counts,
    "api_key",
  );

  // 5. Generic secret/password/token key-value assignments
  text = replaceAndCount(
    text,
    GENERIC_SECRET_KV_RE,
    (_m, prefix) => `${prefix}${MASK_TEXT}`,
    counts,
    "secret_value",
  );

  // 6. Personal home directories (POSIX and Windows)
  text = replaceAndCount(
    text,
    POSIX_HOME_PATH_RE,
    () => `${MASK_PATH}/`,
    counts,
    "personal_path",
  );
  text = replaceAndCount(
    text,
    WINDOWS_HOME_PATH_RE,
    () => `${MASK_PATH}\\`,
    counts,
    "personal_path",
  );

  // 7. User-configured custom regex patterns (safely ignore invalid patterns)
  if (Array.isArray(customPatterns)) {
    for (const pattern of customPatterns) {
      if (typeof pattern !== "string" || pattern.length === 0) {
        continue;
      }
      let compiled: RegExp;
      try {
        compiled = new RegExp(pattern, "g");
      } catch {
        continue;
      }
      // Guard against zero-length matches causing excessive replacement.
      if (compiled.test("")) {
        continue;
      }
      compiled.lastIndex = 0;
      text = replaceAndCount(
        text,
        compiled,
        () => MASK_TEXT,
        counts,
        "custom_pattern",
      );
    }
  }

  const hits: RedactionHit[] = [];
  for (const [category, count] of counts.entries()) {
    hits.push({ category, count });
  }

  const stackRefs = extractStackRefs(text);
  const hasEffectiveContent = checkHasEffectiveContent(text);

  return {
    blocked: false,
    sanitizedText: text,
    hits,
    hasEffectiveContent,
    stackRefs,
  };
}
