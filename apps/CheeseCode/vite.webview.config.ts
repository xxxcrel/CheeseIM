import path from "node:path";
import { fileURLToPath } from "node:url";
import { defineConfig, type Plugin } from "vite";
import react from "@vitejs/plugin-react";

const __dirname = path.dirname(fileURLToPath(import.meta.url));

const FORBIDDEN_WEBVIEW_SPECIFIERS = [
  "vscode",
  "node:fs",
  "node:path",
  "node:child_process",
  "fs",
  "path",
  "child_process",
  "@cheeseim/sdk/dist/engine",
  "@cheeseim/sdk/engine",
  "zustand",
  "@ui-sdk",
];

function isForbiddenModuleId(id: string): string | null {
  const normalized = id.replace(/\\/g, "/");
  for (const spec of FORBIDDEN_WEBVIEW_SPECIFIERS) {
    if (normalized === spec || normalized.startsWith(`${spec}/`)) {
      return spec;
    }
    if (spec.startsWith("@cheeseim/sdk/") && normalized.includes(spec)) {
      return spec;
    }
    if (spec === "zustand" && normalized.includes("/node_modules/zustand/")) {
      return spec;
    }
    if (spec === "@ui-sdk" && normalized.includes("/node_modules/@ui-sdk/")) {
      return spec;
    }
    if (
      (spec === "node:fs" || spec === "node:path" || spec === "node:child_process") &&
      normalized.includes(spec)
    ) {
      return spec;
    }
  }
  if (normalized.includes("/sdks/ts/dist/engine") || normalized.includes("/sdks/ts/src/engine")) {
    return "@cheeseim/sdk/dist/engine";
  }
  return null;
}

function forbiddenWebviewDepsPlugin(): Plugin {
  const seen = new Map<string, string>();
  return {
    name: "cheeseim-forbidden-webview-deps",
    resolveId(source, importer) {
      const hit = isForbiddenModuleId(source);
      if (hit) {
        const who = importer ? path.relative(__dirname, importer) : "<entry>";
        seen.set(`${who} -> ${source}`, hit);
      }
      return null;
    },
    moduleParsed(info) {
      const hit = isForbiddenModuleId(info.id);
      if (hit) {
        seen.set(info.id, hit);
      }
      for (const imp of info.importedIds ?? []) {
        const impHit = isForbiddenModuleId(imp);
        if (impHit) {
          seen.set(`${info.id} -> ${imp}`, impHit);
        }
      }
    },
    buildEnd() {
      if (seen.size > 0) {
        const lines = Array.from(seen.entries()).map(
          ([ref, pkg]) => `  - ${ref} (forbidden: ${pkg})`
        );
        this.error(
          `Webview bundle contains forbidden modules:\n${lines.join("\n")}`
        );
      }
    },
  };
}

export default defineConfig(({ mode }) => {
  const isDev = mode === "development";

  return {
    base: "./",
    plugins: [react(), forbiddenWebviewDepsPlugin()],
    define: {
      "process.env.NODE_ENV": JSON.stringify(isDev ? "development" : "production"),
    },
    build: {
      outDir: path.resolve(__dirname, "dist/webview"),
      emptyOutDir: true,
      sourcemap: isDev,
      minify: !isDev,
      cssCodeSplit: false,
      manifest: false,
      rollupOptions: {
        input: path.resolve(__dirname, "src/webview/main.tsx"),
        output: {
          format: "es",
          inlineDynamicImports: true,
          entryFileNames: "assets/webview.js",
          chunkFileNames: "assets/webview-[name].js",
          assetFileNames: (assetInfo) => {
            const names = assetInfo.names ?? (assetInfo.name ? [assetInfo.name] : []);
            if (names.some((name) => name.endsWith(".css"))) {
              return "assets/webview.css";
            }
            return "assets/[name][extname]";
          },
        },
      },
    },
  };
});
