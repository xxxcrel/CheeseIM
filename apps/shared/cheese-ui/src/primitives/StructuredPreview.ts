const CARD_META_BOUNDARY_RE =
  /\s+(?:subtitle|badge|task|stage|ver|status|metric|field|action)=|\s+---(?:\s|$)/;

const AGENT_TITLE_STATUS_RE =
  /^(.+?)\s+(正在分析|分析完成|执行失败|执行超时|等待审批|任务已取消|已暂停|已恢复|正在执行)$/;

const CI_STATUS_ZH: Record<string, string> = {
  failed: "失败",
  recovered: "已恢复",
  succeeded: "通过",
  running: "运行中",
  cancelled: "已取消",
};

function cleanOneLine(text: string): string {
  return text.replace(/\s+/g, " ").trim();
}

function extractInlineField(
  raw: string,
  key: string,
  stopRe: RegExp,
): string | null {
  const re = new RegExp(`(?:^|\\n|\\s)${key}=([^\\n]+)`);
  const m = raw.match(re);
  if (!m) return null;
  let val = m[1];
  const stopIdx = val.search(stopRe);
  if (stopIdx >= 0) {
    val = val.slice(0, stopIdx);
  }
  val = val.replace(/\s*\[End CheeseIM [A-Za-z]+\].*$/, "").trim();
  return val || null;
}

function formatWithBracketedSender(
  summary: string,
  senderName?: string | null,
): string {
  const cleanSummary = cleanOneLine(summary);
  const sender = (senderName ?? "").trim();
  if (!sender) {
    const agentMatch = cleanSummary.match(AGENT_TITLE_STATUS_RE);
    if (agentMatch) {
      return `[${agentMatch[1].trim()}] ${agentMatch[2]}`;
    }
    return cleanSummary;
  }
  if (!cleanSummary) {
    return `[${sender}]`;
  }
  if (cleanSummary.toLowerCase().startsWith(sender.toLowerCase())) {
    const rest = cleanSummary
      .slice(sender.length)
      .replace(/^[\s:：·-]+/, "")
      .trim();
    return rest ? `[${sender}] ${rest}` : `[${sender}]`;
  }
  return `[${sender}] ${cleanSummary}`;
}

/**
 * 将 `[CheeseIM Card/CI/Code/Commit/Diff/Log v1]` 原始报文或服务端截断后的单行预览
 * 格式化为面向会话列表与引用条的简洁可读摘要；普通文本原样返回。
 * Card 与 CI 消息使用 `[Agent/Bot 名称]` 前缀展示。
 */
export function formatStructuredMessagePreview(
  raw?: string | null,
  senderName?: string | null,
): string {
  const text = (raw ?? "").trim();
  if (!text.startsWith("[CheeseIM ")) {
    return text;
  }

  if (text.startsWith("[CheeseIM Card v1]")) {
    const title = extractInlineField(text, "title", CARD_META_BOUNDARY_RE);
    if (title) {
      return formatWithBracketedSender(title, senderName);
    }
    const sender = (senderName ?? "").trim();
    return sender ? `[${sender}]` : "[卡片消息]";
  }

  if (text.startsWith("[CheeseIM CI v1]")) {
    const firstLine = text.split("\n", 1)[0];
    const header = firstLine
      .slice("[CheeseIM CI v1]".length)
      .split(/\s+(?:run|version|branch|rev|duration|url)=|\s+---/)[0]
      .trim();
    const parts = header.split(" · ").map((s) => s.trim()).filter(Boolean);
    const sender = (senderName ?? "").trim() || "CI";
    if (parts.length >= 4) {
      const pipeline = parts[2];
      const status = CI_STATUS_ZH[parts[3]] || parts[3];
      return formatWithBracketedSender(`${pipeline} ${status}`, sender);
    }
    if (parts.length >= 2) {
      return formatWithBracketedSender(parts[parts.length - 1], sender);
    }
    return formatWithBracketedSender("CI 通知", sender);
  }

  if (text.startsWith("[CheeseIM Diff v1]")) {
    const header = text
      .split("\n", 1)[0]
      .slice("[CheeseIM Diff v1]".length)
      .split(/\s+(?:base|head|@@)/)[0]
      .trim();
    const parts = header.split(" · ").map((s) => s.trim()).filter(Boolean);
    const filePath = parts[parts.length - 1];
    return filePath ? `[Diff] ${filePath}` : "[Diff 改动]";
  }

  if (text.startsWith("[CheeseIM Commit v1]")) {
    const lines = text.split("\n");
    const bodyLine = lines
      .slice(1)
      .map((l) => l.trim())
      .find(
        (l) =>
          l &&
          l !== "---" &&
          !l.startsWith("repo=") &&
          !l.startsWith("rev=") &&
          !l.startsWith("author=") &&
          !l.startsWith("[End CheeseIM"),
      );
    if (bodyLine) {
      return `[提交] ${cleanOneLine(bodyLine)}`;
    }
    const header = lines[0].slice("[CheeseIM Commit v1]".length).trim();
    return header ? `[提交] ${cleanOneLine(header)}` : "[提交]";
  }

  if (text.startsWith("[CheeseIM Code v1]")) {
    const header = text
      .split("\n", 1)[0]
      .slice("[CheeseIM Code v1]".length)
      .split(/\s+```/)[0]
      .trim();
    const parts = header.split(" · ").map((s) => s.trim()).filter(Boolean);
    const pathPart = parts.find((p) => p.includes("/") || p.includes("."));
    return pathPart ? `[代码] ${pathPart}` : "[代码片段]";
  }

  if (text.startsWith("[CheeseIM Log v1]")) {
    const lines = text
      .split("\n")
      .slice(1)
      .map((l) => l.trim())
      .filter((l) => l && l !== "---" && !l.startsWith("[End CheeseIM"));
    if (lines.length > 0) {
      return `[日志] ${cleanOneLine(lines[0])}`;
    }
    const inline = text
      .slice("[CheeseIM Log v1]".length)
      .replace(/^\s*---\s*/, "")
      .replace(/\s*\[End CheeseIM Log\].*$/, "")
      .trim();
    return inline ? `[日志] ${cleanOneLine(inline)}` : "[脱敏日志]";
  }

  return text;
}
