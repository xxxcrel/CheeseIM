import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import * as esbuild from "esbuild";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const isDev = process.argv.includes("--dev");

const FORBIDDEN_HOST_PACKAGES = [
  "react",
  "react-dom",
  "zustand",
  "@ui-sdk",
];

const ALLOWED_SDK_ENTRYPOINTS = new Set([
  "@cheeseim/sdk",
  "@cheeseim/sdk/types",
  "@cheeseim/sdk/protocol",
  "@cheeseim/sdk/engine",
]);

function checkHostSourceSdkImports(rootDir) {
  const violations = [];
  const srcDir = path.join(rootDir, "src");
  if (!fs.existsSync(srcDir)) {
    return violations;
  }

  const importPattern = /(?:from\s+|import\s*\(\s*|require\s*\(\s*)["'](@cheeseim\/sdk[^"']*)["']/g;

  const walk = (dir) => {
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      const fullPath = path.join(dir, entry.name);
      if (entry.isDirectory()) {
        if (entry.name === "webview") continue;
        walk(fullPath);
      } else if (/\.(ts|tsx|mts|cts|js|mjs|cjs)$/.test(entry.name)) {
        const content = fs.readFileSync(fullPath, "utf8");
        let match;
        while ((match = importPattern.exec(content)) !== null) {
          const specifier = match[1];
          if (!ALLOWED_SDK_ENTRYPOINTS.has(specifier)) {
            violations.push(`${path.relative(rootDir, fullPath)} -> ${specifier}`);
          }
        }
      }
    }
  };

  walk(srcDir);
  return violations;
}

function checkMetafile(metafile) {
  const forbiddenHits = [];
  const inputs = Object.keys(metafile.inputs ?? {});

  for (const input of inputs) {
    const normalized = input.replace(/\\/g, "/");
    for (const pkg of FORBIDDEN_HOST_PACKAGES) {
      const needle = pkg.startsWith("@")
        ? `node_modules/${pkg}/`
        : `node_modules/${pkg}/`;
      if (normalized.includes(needle) || normalized === pkg) {
        forbiddenHits.push(`${input} (forbidden package: ${pkg})`);
      }
    }
    const importList = metafile.inputs[input]?.imports ?? [];
    for (const imp of importList) {
      for (const pkg of FORBIDDEN_HOST_PACKAGES) {
        if (imp.path === pkg || imp.path.startsWith(`${pkg}/`)) {
          forbiddenHits.push(`${input} imports ${imp.path} (forbidden package: ${pkg})`);
        }
      }
    }
  }

  if (forbiddenHits.length > 0) {
    throw new Error(
      `Host bundle contains forbidden dependencies:\n  - ${forbiddenHits.join("\n  - ")}`
    );
  }
}

async function main() {
  const sdkViolations = checkHostSourceSdkImports(__dirname);
  if (sdkViolations.length > 0) {
    throw new Error(
      `Host source imports non-public @cheeseim/sdk paths:\n  - ${sdkViolations.join("\n  - ")}`
    );
  }

  const outdir = path.join(__dirname, "dist", "host");
  fs.mkdirSync(outdir, { recursive: true });

  const result = await esbuild.build({
    entryPoints: [path.join(__dirname, "src", "extension.ts")],
    outfile: path.join(outdir, "extension.cjs"),
    bundle: true,
    platform: "node",
    format: "cjs",
    target: "node20",
    external: ["vscode"],
    sourcemap: isDev,
    minify: !isDev,
    metafile: true,
    logLevel: "info",
    define: {
      "process.env.NODE_ENV": JSON.stringify(isDev ? "development" : "production"),
    },
  });

  if (result.metafile) {
    checkMetafile(result.metafile);
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
