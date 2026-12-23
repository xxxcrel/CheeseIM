#!/usr/bin/env node
import fs from 'node:fs';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const repoRoot = path.resolve(__dirname, '..');

const errors = [];

// 1. 校验 SDK 与 CheeseBox 生成物与 contracts/errors/error-codes.json 一致
try {
  execFileSync(process.execPath, [path.join(__dirname, 'generate-error-catalog.mjs'), '--verify'], {
    cwd: repoRoot,
    stdio: 'inherit',
  });
} catch (err) {
  errors.push('SDK / CheeseBox error catalog drift detected.');
}

// 2. 校验国际化语言包完整性（en-US / zh-CN）
const catalog = JSON.parse(fs.readFileSync(path.join(repoRoot, 'contracts/errors/error-codes.json'), 'utf8'));
const requiredFallbackKeys = ['UNKNOWN', 'NETWORK_ERROR', 'PROXY_ERROR', 'GENERIC_ERROR', 'FAILED_MESSAGE_GENERIC'];
const localeFiles = ['apps/shared/i18n/errors/en-US.json', 'apps/shared/i18n/errors/zh-CN.json'];

for (const relPath of localeFiles) {
  const fullPath = path.join(repoRoot, relPath);
  if (!fs.existsSync(fullPath)) {
    errors.push(`Missing locale file: ${relPath}`);
    continue;
  }
  const dict = JSON.parse(fs.readFileSync(fullPath, 'utf8'));
  for (const item of catalog) {
    const val = dict[item.name];
    if (typeof val !== 'string' || val.trim().length === 0) {
      errors.push(`Missing or empty i18n key "${item.name}" in ${relPath}`);
    }
  }
  for (const key of requiredFallbackKeys) {
    const val = dict[key];
    if (typeof val !== 'string' || val.trim().length === 0) {
      errors.push(`Missing or empty fallback key "${key}" in ${relPath}`);
    }
  }
}

// 3. 静态检查：SDK 生产代码禁止根据中文错误消息做条件判断或正则匹配
function walkFiles(dir, filterFn) {
  const results = [];
  if (!fs.existsSync(dir)) return results;
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      if (entry.name === 'node_modules' || entry.name === 'dist') continue;
      results.push(...walkFiles(full, filterFn));
    } else if (filterFn(full)) {
      results.push(full);
    }
  }
  return results;
}

const cjkBranchPatterns = [
  /\/[^/\r\n]*[\u4e00-\u9fff][^/\r\n]*\//, // 正则字面量含中文
  /\.(?:includes|indexOf|startsWith|endsWith|match|search|test)\s*\([^)\r\n]*[\u4e00-\u9fff]/, // 字符串/正则匹配含中文
  /strings\.(?:Contains|HasPrefix|HasSuffix|Index)\s*\([^)\r\n]*[\u4e00-\u9fff]/, // Go strings 判断含中文
  /regexp\.(?:MustCompile|Compile|MatchString)\s*\([^)\r\n]*[\u4e00-\u9fff]/, // Go regexp 含中文
  /(?:err(?:or)?|message|msg)\s*(?:\.\w+\s*\(\s*\)\s*)?(?:===|==|!==|!=)\s*["'`][^"'`\r\n]*[\u4e00-\u9fff]/, // 错误字段判等含中文
];

const goSdkFiles = walkFiles(path.join(repoRoot, 'sdks/go'), (f) =>
  f.endsWith('.go') && !f.endsWith('_test.go') && !f.endsWith('_gen.go')
);
for (const file of goSdkFiles) {
  const lines = fs.readFileSync(file, 'utf8').split(/\r?\n/);
  lines.forEach((line, idx) => {
    const trimmed = line.trim();
    if (trimmed.startsWith('//')) return;
    const codeOnly = line.replace(/\/\/.*$/, '');
    if (cjkBranchPatterns.some((re) => re.test(codeOnly))) {
      errors.push(`Go SDK matches CJK error text in condition/regex: ${path.relative(repoRoot, file)}:${idx + 1}`);
    }
  });
}

const tsSdkFiles = walkFiles(path.join(repoRoot, 'sdks/ts/src'), (f) =>
  f.endsWith('.ts') && !f.endsWith('.test.ts') && !f.endsWith('.generated.ts')
);
for (const file of tsSdkFiles) {
  const lines = fs.readFileSync(file, 'utf8').split(/\r?\n/);
  lines.forEach((line, idx) => {
    const trimmed = line.trim();
    if (trimmed.startsWith('//') || trimmed.startsWith('/*') || trimmed.startsWith('*')) return;
    const codeOnly = line.replace(/\/\/.*$/, '');
    if (cjkBranchPatterns.some((re) => re.test(codeOnly))) {
      errors.push(`TS SDK matches CJK error text in condition/regex: ${path.relative(repoRoot, file)}:${idx + 1}`);
    }
  });
}

if (errors.length > 0) {
  console.error('Error handling gates failed:');
  for (const err of errors) {
    console.error(` - ${err}`);
  }
  process.exit(1);
}

console.log(
  `Verified error gates: catalog sync ok, ${localeFiles.length} locale packs (${catalog.length} codes + ${requiredFallbackKeys.length} fallbacks), Go/TS SDK CJK-free (${goSdkFiles.length + tsSdkFiles.length} files).`
);
