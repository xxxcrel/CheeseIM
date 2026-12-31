import { describe, expect, it } from "vitest";
import {
  detectSensitiveCodeContent,
  sanitizeLogInput,
  stripAnsiAndControl,
} from "../../src/shared/logSanitizer";

describe("logSanitizer", () => {
  it("strips ANSI CSI/OSC and control chars while preserving tabs and newlines", () => {
    const raw =
      "\x1b]0;Window Title\x07\x1b[31mERROR\x1b[0m\r\n\tTimeout\x00!\x07\n";
    expect(stripAnsiAndControl(raw)).toBe("ERROR\n\tTimeout!\n");
  });

  it("blocks private key blocks immediately", () => {
    const fakeKey = [
      "-----BEGIN RSA PRIVATE KEY-----",
      "MIIEpAIBAAKCAQEAFAKEKEYCONTENT",
      "-----END RSA PRIVATE KEY-----",
    ].join("\n");

    const res = sanitizeLogInput(fakeKey);
    expect(res.blocked).toBe(true);
    expect(res.sanitizedText).toBe("");
    expect(res.hasEffectiveContent).toBe(false);
    expect(res.hits).toEqual([{ category: "private_key", count: 1 }]);
    expect(JSON.stringify(res)).not.toContain("FAKEKEYCONTENT");
  });

  it("redacts headers, JWT, connection strings, personal paths, and custom patterns without leaking raw values", () => {
    const fakeJwt =
      "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1c2VyMTIzIn0.signaturepart123";
    const fakeCookie = "sid=supersecretcookie999; theme=dark";
    const fakeDbPass = "DbPassw0rd!";
    const fakeCustom = "CORP-99887766";

    const raw = [
      `Authorization: Bearer ${fakeJwt}`,
      `Cookie: ${fakeCookie}`,
      `Set-Cookie: ${fakeCookie}`,
      `Connecting to postgres://alice:${fakeDbPass}@db.internal:5432/order`,
      `Loaded config from /Users/alice/projects/order/app.yml`,
      `Home dir /home/bob/work/file.ts and C:\\Users\\bob\\src\\a.ts`,
      `Ticket=${fakeCustom}`,
      `TimeoutException: waiting for reply`,
      `    at team.order.Retry.run(Retry.java:42)`,
    ].join("\n");

    const res = sanitizeLogInput(raw, ["CORP-[0-9]{8}", "[invalid("]);
    expect(res.blocked).toBe(false);
    expect(res.hasEffectiveContent).toBe(true);

    // No raw secrets anywhere in sanitizedText or hits
    for (const secret of [fakeJwt, fakeCookie, fakeDbPass, fakeCustom, "/Users/alice/", "/home/bob/", "C:\\Users\\bob\\"]) {
      expect(res.sanitizedText).not.toContain(secret);
      expect(JSON.stringify(res.hits)).not.toContain(secret);
    }

    expect(res.sanitizedText).toContain("Authorization: [已隐藏]");
    expect(res.sanitizedText).toContain("Cookie: [已隐藏]");
    expect(res.sanitizedText).toContain("Set-Cookie: [已隐藏]");
    expect(res.sanitizedText).toContain("postgres://[已隐藏]@db.internal:5432/order");
    expect(res.sanitizedText).toContain("[路径已隐藏]/projects/order/app.yml");
    expect(res.sanitizedText).toContain("[路径已隐藏]/work/file.ts");
    expect(res.sanitizedText).toContain("[路径已隐藏]\\src\\a.ts");
    expect(res.sanitizedText).toContain("Ticket=[已隐藏]");

    expect(res.stackRefs).toEqual([
      { raw: "(Retry.java:42)", fileName: "Retry.java", line: 42 },
    ]);
  });

  it("reports hasEffectiveContent: false when only redacted headers remain", () => {
    const res = sanitizeLogInput("Authorization: Bearer fakeTokenValue123456");
    expect(res.blocked).toBe(false);
    expect(res.sanitizedText).toBe("Authorization: [已隐藏]");
    expect(res.hasEffectiveContent).toBe(false);
  });

  it("detects sensitive content in code snippets", () => {
    const code = [
      'const API_KEY = "sk-test1234567890abcdef1234567890";',
      "export PASSWORD=notarealpassword",
      "const path = '/Users/alice/secret.env';",
    ].join("\n");
    const hits = detectSensitiveCodeContent(code);
    const categories = hits.map((h) => h.category);
    expect(categories).toContain("api_key");
    expect(categories).toContain("env_secret");
    expect(categories).toContain("personal_path");
  });
});
