import { describe, expect, it } from "vitest";
import {
  CI_END_MARKER,
  aggregateCiPipelines,
  isTrustedCiSender,
  parseCiMessage,
} from "../../src/shared/ciFormat";
import { parseTrustedHostingLink } from "../../src/shared/linkParser";

const SHA1 = "0123456789abcdef0123456789abcdef01234567";

function makeCiText(opts: {
  source?: string;
  project?: string;
  pipeline?: string;
  status: string;
  run: string;
  version?: number;
  branch?: string;
  rev?: string;
  duration?: string;
  url?: string;
  body?: string;
}) {
  const header = `[CheeseIM CI v1] ${opts.source ?? "github-actions"} · ${opts.project ?? "github.com/team/order"} · ${opts.pipeline ?? "build-81"} · ${opts.status}`;
  const meta = [`run=${opts.run}`];
  if (opts.version !== undefined) meta.push(`version=${opts.version}`);
  if (opts.branch) meta.push(`branch=${opts.branch}`);
  if (opts.rev) meta.push(`rev=${opts.rev}`);
  if (opts.duration) meta.push(`duration=${opts.duration}`);
  if (opts.url) meta.push(`url=${opts.url}`);
  const lines = [header, ...meta, "---"];
  if (opts.body) lines.push(opts.body);
  lines.push(CI_END_MARKER);
  return lines.join("\n");
}

describe("ciFormat [CheeseIM CI v1]", () => {
  it("parses valid CI messages and rejects malformed/unknown versions", () => {
    const valid = makeCiText({
      status: "failed",
      run: "run-81",
      version: 4,
      branch: "main",
      rev: SHA1,
      duration: "2m14s",
      url: "https://github.com/team/order/actions/runs/81",
      body: "Unit tests failed in RetryHandlerTest",
    });
    expect(parseCiMessage(valid)).toEqual({
      kind: "ci",
      source: "github-actions",
      project: "github.com/team/order",
      pipeline: "build-81",
      status: "failed",
      run: "run-81",
      version: 4,
      branch: "main",
      rev: SHA1,
      duration: "2m14s",
      url: "https://github.com/team/order/actions/runs/81",
      body: "Unit tests failed in RetryHandlerTest",
    });

    // Malformed: unknown version, duplicate run, missing run, version=0
    expect(
      parseCiMessage(valid.replace("[CheeseIM CI v1]", "[CheeseIM CI v2]")),
    ).toBeNull();
    expect(parseCiMessage(valid.replace("run=run-81", "run=run-81\nrun=x"))).toBeNull();
    expect(parseCiMessage(valid.replace("run=run-81\n", ""))).toBeNull();
    expect(parseCiMessage(valid.replace("version=4", "version=0"))).toBeNull();
  });

  it("enforces §8.1 version ordering, no regression on late lower version, versionless omission, and bot trust allowlist", () => {
    const v4Failed = makeCiText({
      status: "failed",
      run: "run-81",
      version: 4,
      body: "RetryHandlerTest failed",
    });
    const v5Recovered = makeCiText({
      status: "recovered",
      run: "run-82",
      version: 5,
      body: "All checks green",
    });
    const v3Running = makeCiText({
      status: "running",
      run: "run-80",
      version: 3,
    });
    const versionless = makeCiText({
      status: "failed",
      run: "run-legacy",
    });

    // 1) v4 failed redelivered -> 1 aggregated failed (v4)
    expect(
      aggregateCiPipelines(
        [
          { localId: "m1", senderId: "bot-ci", seq: 1, sendTime: 1000, text: v4Failed, revoked: false },
          { localId: "m2", senderId: "bot-ci", seq: 2, sendTime: 1100, text: v4Failed, revoked: false },
        ],
        ["bot-ci"],
      ),
    ).toMatchObject([{ pipeline: "build-81", currentStatus: "failed", version: 4 }]);

    // 2) v5 recovered then late v3 running -> stays recovered (v5)
    expect(
      aggregateCiPipelines(
        [
          { localId: "m1", senderId: "bot-ci", seq: 1, sendTime: 1000, text: v4Failed, revoked: false },
          { localId: "m3", senderId: "bot-ci", seq: 3, sendTime: 2000, text: v5Recovered, revoked: false },
          { localId: "m4", senderId: "bot-ci", seq: 4, sendTime: 3000, text: v3Running, revoked: false },
        ],
        ["bot-ci"],
      ),
    ).toMatchObject([{ pipeline: "build-81", currentStatus: "recovered", version: 5 }]);

    // 3) versionless message does not infer current status
    expect(
      aggregateCiPipelines(
        [{ localId: "mv", senderId: "bot-ci", seq: 5, sendTime: 4000, text: versionless, revoked: false }],
        ["bot-ci"],
      ),
    ).toHaveLength(0);

    // 4) spoofed sender rejected when trustedBotUserIds is configured
    expect(isTrustedCiSender("evil-user", ["bot-ci"])).toBe(false);
    expect(isTrustedCiSender("bot-ci", ["bot-ci"])).toBe(true);
    expect(
      aggregateCiPipelines(
        [{ localId: "ms", senderId: "evil-user", seq: 6, sendTime: 5000, text: v5Recovered, revoked: false }],
        ["bot-ci"],
      ),
    ).toHaveLength(0);
  });

  it("validates trusted CI run/pipeline URLs and rejects untrusted/unsafe URLs", () => {
    expect(
      parseTrustedHostingLink("https://github.com/team/order/actions/runs/81"),
    ).toEqual({
      url: "https://github.com/team/order/actions/runs/81",
      host: "github.com",
      repoKey: "github.com/team/order",
      kind: "ci",
      number: "81",
      label: "CI #81",
    });

    expect(
      parseTrustedHostingLink("https://gitlab.com/org/team/order/-/pipelines/99"),
    ).toEqual({
      url: "https://gitlab.com/org/team/order/-/pipelines/99",
      host: "gitlab.com",
      repoKey: "gitlab.com/org/team/order",
      kind: "ci",
      number: "99",
      label: "Pipeline #99",
    });

    expect(parseTrustedHostingLink("http://github.com/team/order/actions/runs/81")).toBeNull();
    expect(parseTrustedHostingLink("https://user:pass@github.com/team/order/actions/runs/81")).toBeNull();
    expect(parseTrustedHostingLink("https://evil.example/team/order/actions/runs/81")).toBeNull();
  });
});
