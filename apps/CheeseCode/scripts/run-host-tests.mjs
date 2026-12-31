import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const pkgDir = path.resolve(__dirname, "..");
const repoRoot = path.resolve(pkgDir, "..", "..");

function resolveVitestEntry() {
  const candidates = [
    path.join(pkgDir, "node_modules", "vitest", "vitest.mjs"),
    path.join(repoRoot, "sdks", "ts", "node_modules", "vitest", "vitest.mjs"),
  ];
  for (const candidate of candidates) {
    if (fs.existsSync(candidate)) {
      return candidate;
    }
  }
  return null;
}

function main() {
  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), "cheeseim-host-tests-"));
  const userDataDir = path.join(tmpRoot, "user-data");
  const workspaceDir = path.join(tmpRoot, "workspace");
  const hostConfigPath = path.join(tmpRoot, "vitest.host.config.mjs");

  fs.mkdirSync(userDataDir, { recursive: true });
  fs.mkdirSync(workspaceDir, { recursive: true });

  const vitestConfigSource = [
    'export default {',
    '  test: {',
    '    environment: "node",',
    `    root: ${JSON.stringify(pkgDir)},`,
    '    include: ["test/host/**/*.test.ts"],',
    '  },',
    '};',
    "",
  ].join("\n");
  fs.writeFileSync(hostConfigPath, vitestConfigSource, "utf8");

  let exitCode = 1;
  try {
    const vitestEntry = resolveVitestEntry();
    const env = {
      ...process.env,
      CHEESEIM_TEST_USER_DATA_DIR: userDataDir,
      CHEESEIM_TEST_WORKSPACE_DIR: workspaceDir,
    };

    const extraArgs = process.argv.slice(2);
    const args = [
      "run",
      "--configLoader",
      "runner",
      "--config",
      hostConfigPath,
      ...extraArgs,
    ];

    let result;
    if (vitestEntry) {
      result = spawnSync(process.execPath, [vitestEntry, ...args], {
        cwd: pkgDir,
        env,
        stdio: "inherit",
      });
    } else {
      result = spawnSync("vitest", args, {
        cwd: pkgDir,
        env,
        stdio: "inherit",
      });
    }

    if (result.error) {
      console.error(`Failed to launch vitest: ${result.error.message}`);
      exitCode = 1;
    } else {
      exitCode = result.status ?? 1;
    }

    if (exitCode === 0) {
      console.log("[run-host-tests] All host integration tests passed.");
    } else {
      console.error(`[run-host-tests] Host integration tests failed (exit ${exitCode}).`);
    }
  } finally {
    fs.rmSync(tmpRoot, { recursive: true, force: true });
  }

  process.exit(exitCode);
}

main();
