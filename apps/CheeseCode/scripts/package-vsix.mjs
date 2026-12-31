import fs from "node:fs";
import path from "node:path";
import zlib from "node:zlib";
import { fileURLToPath } from "node:url";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const DEFAULT_PKG_DIR = path.resolve(__dirname, "..");

export const ALLOWLIST_REGEX =
  /^(\[Content_Types\]\.xml|extension\.vsixmanifest|extension\/(package\.json|README\.md|LICENSE|media\/activity-bar\.svg|media\/icon\.png|dist\/host\/extension\.cjs|dist\/webview\/assets\/(webview\.(js|css)|[^/]+\.png)))$/;

const FORBIDDEN_PATTERNS = [
  /\.map$/i,
  /^extension\/src\//,
  /^extension\/test\//,
  /^extension\/scripts\//,
  /^extension\/node_modules\//,
  /(^|\/)\.env($|\.)/i,
  /(^|\/)\.vscode(\/|$)/,
  /\.vsix$/i,
];

const SECRET_SCAN_PATTERNS = [
  { name: "private_key", re: /-----BEGIN (?:[A-Z0-9 ]+ )?PRIVATE KEY-----/ },
  { name: "jwt", re: /\beyJ[A-Za-z0-9_-]{8,}\.eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{6,}\b/ },
  { name: "aws_access_key", re: /\b(?:AKIA|ASIA)[0-9A-Z]{16}\b/ },
  { name: "github_token", re: /\b(?:gh[pousr]_[A-Za-z0-9_]{20,}|github_pat_[A-Za-z0-9_]{20,})\b/ },
  { name: "gitlab_token", re: /\bglpat-[A-Za-z0-9_-]{20,}\b/ },
  { name: "slack_token", re: /\bxox[baprs]-[A-Za-z0-9-]{10,}\b/ },
  { name: "api_key", re: /\b(?:sk-[A-Za-z0-9_-]{20,}|AIza[0-9A-Za-z_-]{35})\b/ },
];

const CRC32_TABLE = new Uint32Array(256);
for (let i = 0; i < 256; i++) {
  let c = i;
  for (let j = 0; j < 8; j++) {
    c = (c & 1) !== 0 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
  }
  CRC32_TABLE[i] = c >>> 0;
}

function crc32(buf) {
  let crc = 0xffffffff;
  for (let i = 0; i < buf.length; i++) {
    crc = CRC32_TABLE[(crc ^ buf[i]) & 0xff] ^ (crc >>> 8);
  }
  return (crc ^ 0xffffffff) >>> 0;
}

function dosDateTime(date = new Date()) {
  const year = Math.max(1980, date.getFullYear());
  const dosDate =
    ((year - 1980) << 9) | ((date.getMonth() + 1) << 5) | date.getDate();
  const dosTime =
    (date.getHours() << 11) |
    (date.getMinutes() << 5) |
    Math.floor(date.getSeconds() / 2);
  return { dosDate, dosTime };
}

function createZipBuffer(entries) {
  const localParts = [];
  const centralParts = [];
  let offset = 0;
  const { dosDate, dosTime } = dosDateTime();

  for (const entry of entries) {
    const nameBuf = Buffer.from(entry.name, "utf8");
    const rawData = Buffer.isBuffer(entry.data)
      ? entry.data
      : Buffer.from(entry.data, "utf8");
    const crc = crc32(rawData);
    const compressed = zlib.deflateRawSync(rawData, { level: 9 });
    const useDeflate = compressed.length < rawData.length;
    const method = useDeflate ? 8 : 0;
    const payload = useDeflate ? compressed : rawData;

    // Local file header (30 bytes + name)
    const localHeader = Buffer.alloc(30);
    localHeader.writeUInt32LE(0x04034b50, 0);
    localHeader.writeUInt16LE(20, 4); // version needed
    localHeader.writeUInt16LE(0x0800, 6); // UTF-8 flag
    localHeader.writeUInt16LE(method, 8);
    localHeader.writeUInt16LE(dosTime, 10);
    localHeader.writeUInt16LE(dosDate, 12);
    localHeader.writeUInt32LE(crc, 14);
    localHeader.writeUInt32LE(payload.length, 18);
    localHeader.writeUInt32LE(rawData.length, 22);
    localHeader.writeUInt16LE(nameBuf.length, 26);
    localHeader.writeUInt16LE(0, 28); // extra len

    localParts.push(localHeader, nameBuf, payload);

    // Central directory header (46 bytes + name)
    const centralHeader = Buffer.alloc(46);
    centralHeader.writeUInt32LE(0x02014b50, 0);
    centralHeader.writeUInt16LE(20, 4); // version made by
    centralHeader.writeUInt16LE(20, 6); // version needed
    centralHeader.writeUInt16LE(0x0800, 8); // UTF-8 flag
    centralHeader.writeUInt16LE(method, 10);
    centralHeader.writeUInt16LE(dosTime, 12);
    centralHeader.writeUInt16LE(dosDate, 14);
    centralHeader.writeUInt32LE(crc, 16);
    centralHeader.writeUInt32LE(payload.length, 20);
    centralHeader.writeUInt32LE(rawData.length, 24);
    centralHeader.writeUInt16LE(nameBuf.length, 28);
    centralHeader.writeUInt16LE(0, 30); // extra len
    centralHeader.writeUInt16LE(0, 32); // comment len
    centralHeader.writeUInt16LE(0, 34); // disk start
    centralHeader.writeUInt16LE(0, 36); // internal attrs
    centralHeader.writeUInt32LE(0, 38); // external attrs
    centralHeader.writeUInt32LE(offset, 42);

    centralParts.push(centralHeader, nameBuf);
    offset += localHeader.length + nameBuf.length + payload.length;
  }

  const centralDirBuf = Buffer.concat(centralParts);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  eocd.writeUInt16LE(0, 4); // disk number
  eocd.writeUInt16LE(0, 6); // central dir disk
  eocd.writeUInt16LE(entries.length, 8);
  eocd.writeUInt16LE(entries.length, 10);
  eocd.writeUInt32LE(centralDirBuf.length, 12);
  eocd.writeUInt32LE(offset, 16);
  eocd.writeUInt16LE(0, 20); // comment length

  return Buffer.concat([...localParts, centralDirBuf, eocd]);
}

export function inspectVsixArchive(vsixPath) {
  const buf = fs.readFileSync(vsixPath);

  // Locate End of Central Directory (EOCD) record scanning from end.
  let eocdOffset = -1;
  const minOffset = Math.max(0, buf.length - 65557);
  for (let i = buf.length - 22; i >= minOffset; i--) {
    if (buf.readUInt32LE(i) === 0x06054b50) {
      eocdOffset = i;
      break;
    }
  }
  if (eocdOffset < 0) {
    throw new Error(`Invalid VSIX/ZIP archive (EOCD not found): ${vsixPath}`);
  }

  const totalEntries = buf.readUInt16LE(eocdOffset + 10);
  const cdOffset = buf.readUInt32LE(eocdOffset + 16);

  const entries = [];
  let cursor = cdOffset;

  for (let i = 0; i < totalEntries; i++) {
    if (buf.readUInt32LE(cursor) !== 0x02014b50) {
      throw new Error(`Corrupt central directory entry at offset ${cursor}`);
    }
    const method = buf.readUInt16LE(cursor + 10);
    const expectedCrc = buf.readUInt32LE(cursor + 16);
    const compressedSize = buf.readUInt32LE(cursor + 20);
    const uncompressedSize = buf.readUInt32LE(cursor + 24);
    const nameLen = buf.readUInt16LE(cursor + 28);
    const extraLen = buf.readUInt16LE(cursor + 30);
    const commentLen = buf.readUInt16LE(cursor + 32);
    const localHeaderOffset = buf.readUInt32LE(cursor + 42);
    const name = buf.subarray(cursor + 46, cursor + 46 + nameLen).toString("utf8");

    if (buf.readUInt32LE(localHeaderOffset) !== 0x04034b50) {
      throw new Error(`Corrupt local file header for entry "${name}"`);
    }
    const localNameLen = buf.readUInt16LE(localHeaderOffset + 26);
    const localExtraLen = buf.readUInt16LE(localHeaderOffset + 28);
    const dataStart = localHeaderOffset + 30 + localNameLen + localExtraLen;
    const rawSlice = buf.subarray(dataStart, dataStart + compressedSize);

    let data;
    if (method === 0) {
      data = Buffer.from(rawSlice);
    } else if (method === 8) {
      data = zlib.inflateRawSync(rawSlice);
    } else {
      throw new Error(`Unsupported ZIP compression method ${method} for "${name}"`);
    }

    if (data.length !== uncompressedSize) {
      throw new Error(
        `Size mismatch for "${name}": got ${data.length}, expected ${uncompressedSize}`,
      );
    }
    if (crc32(data) !== expectedCrc) {
      throw new Error(`CRC32 mismatch for "${name}"`);
    }

    entries.push({
      name,
      size: uncompressedSize,
      compressedSize,
      method,
      crc32: expectedCrc,
      data,
    });

    cursor += 46 + nameLen + extraLen + commentLen;
  }

  return {
    vsixPath,
    totalSize: buf.length,
    entries,
  };
}

function escapeXml(value) {
  return String(value)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&apos;");
}

function buildContentTypesXml() {
  return [
    '<?xml version="1.0" encoding="utf-8"?>',
    '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">',
    '  <Default Extension=".json" ContentType="application/json"/>',
    '  <Default Extension=".cjs" ContentType="application/javascript"/>',
    '  <Default Extension=".js" ContentType="application/javascript"/>',
    '  <Default Extension=".css" ContentType="text/css"/>',
    '  <Default Extension=".svg" ContentType="image/svg+xml"/>',
    '  <Default Extension=".png" ContentType="image/png"/>',
    '  <Default Extension=".md" ContentType="text/markdown"/>',
    '  <Default Extension=".vsixmanifest" ContentType="text/xml"/>',
    '  <Override PartName="/extension/LICENSE" ContentType="text/plain"/>',
    "</Types>",
    "",
  ].join("\n");
}

function buildVsixManifest(pkg) {
  const publisher = pkg.publisher || "cheeseim";
  const name = pkg.name || "cheeseim-vscode";
  const version = pkg.version || "0.1.0";
  const displayName = pkg.displayName || name;
  const description = pkg.description || "";
  const vscodeEngine = pkg.engines?.vscode || "^1.90.0";
  const categories = Array.isArray(pkg.categories)
    ? pkg.categories.join(",")
    : "Other";
  const extensionKind = Array.isArray(pkg.extensionKind)
    ? pkg.extensionKind.join(",")
    : "ui";

  return [
    '<?xml version="1.0" encoding="utf-8"?>',
    '<PackageManifest Version="2.0.0" xmlns="http://schemas.microsoft.com/developer/vsx-schema/2011" xmlns:d="http://schemas.microsoft.com/developer/vsx-schema-design/2011">',
    "  <Metadata>",
    `    <Identity Language="en-US" Id="${escapeXml(name)}" Version="${escapeXml(version)}" Publisher="${escapeXml(publisher)}" />`,
    `    <DisplayName>${escapeXml(displayName)}</DisplayName>`,
    `    <Description xml:space="preserve">${escapeXml(description)}</Description>`,
    `    <Categories>${escapeXml(categories)}</Categories>`,
    "    <Properties>",
    `      <Property Id="Microsoft.VisualStudio.Code.Engine" Value="${escapeXml(vscodeEngine)}" />`,
    `      <Property Id="Microsoft.VisualStudio.Code.ExtensionKind" Value="${escapeXml(extensionKind)}" />`,
    '      <Property Id="Microsoft.VisualStudio.Services.Links.Source" Value="" />',
    "    </Properties>",
    `    <License>extension/LICENSE</License>`,
    `    <Icon>extension/media/icon.png</Icon>`,
    "  </Metadata>",
    "  <Installation>",
    '    <InstallationTarget Id="Microsoft.VisualStudio.Code"/>',
    "  </Installation>",
    "  <Dependencies/>",
    "  <Assets>",
    '    <Asset Type="Microsoft.VisualStudio.Code.Manifest" Path="extension/package.json" Addressable="true" />',
    '    <Asset Type="Microsoft.VisualStudio.Services.Content.Details" Path="extension/README.md" Addressable="true" />',
    '    <Asset Type="Microsoft.VisualStudio.Services.Content.License" Path="extension/LICENSE" Addressable="true" />',
    '    <Asset Type="Microsoft.VisualStudio.Services.Icons.Default" Path="extension/media/icon.png" Addressable="true" />',
    "  </Assets>",
    "</PackageManifest>",
    "",
  ].join("\n");
}

function assertExists(filePath, label) {
  if (!fs.existsSync(filePath) || !fs.statSync(filePath).isFile()) {
    throw new Error(`Missing required file (${label}): ${filePath}`);
  }
}

export function verifyVsixArchive(vsixPath) {
  const inspection = inspectVsixArchive(vsixPath);
  const violations = [];
  const secretHits = [];

  for (const entry of inspection.entries) {
    if (!ALLOWLIST_REGEX.test(entry.name)) {
      violations.push(`Disallowed entry not in strict allowlist: ${entry.name}`);
    }
    for (const pat of FORBIDDEN_PATTERNS) {
      if (pat.test(entry.name)) {
        violations.push(`Forbidden entry pattern (${pat}): ${entry.name}`);
      }
    }
    if (
      /\.(json|cjs|js|css|svg|md|xml|vsixmanifest)$/i.test(entry.name) ||
      entry.name === "extension/LICENSE"
    ) {
      const text = entry.data.toString("utf8");
      for (const secret of SECRET_SCAN_PATTERNS) {
        if (secret.re.test(text)) {
          secretHits.push(`${entry.name} matched ${secret.name}`);
        }
      }
    }
  }

  if (violations.length > 0) {
    throw new Error(`VSIX allowlist verification failed:\n  - ${violations.join("\n  - ")}`);
  }
  if (secretHits.length > 0) {
    throw new Error(`VSIX secret scan failed:\n  - ${secretHits.join("\n  - ")}`);
  }

  const requiredNames = [
    "[Content_Types].xml",
    "extension.vsixmanifest",
    "extension/package.json",
    "extension/README.md",
    "extension/LICENSE",
    "extension/media/activity-bar.svg",
    "extension/media/icon.png",
    "extension/dist/host/extension.cjs",
    "extension/dist/webview/assets/webview.js",
    "extension/dist/webview/assets/webview.css",
  ];
  const presentNames = new Set(inspection.entries.map((e) => e.name));
  for (const req of requiredNames) {
    if (!presentNames.has(req)) {
      throw new Error(`VSIX missing required entry: ${req}`);
    }
  }

  return inspection;
}

export function packageVsix(options = {}) {
  const pkgDir = path.resolve(options.pkgDir || DEFAULT_PKG_DIR);
  const distDir = path.resolve(options.distDir || path.join(pkgDir, "dist"));

  const pkgJsonPath = path.join(pkgDir, "package.json");
  assertExists(pkgJsonPath, "package.json");
  const pkg = JSON.parse(fs.readFileSync(pkgJsonPath, "utf8"));

  const outPath = path.resolve(
    options.out || path.join(distDir, `${pkg.name}-${pkg.version}.vsix`),
  );

  const staticFiles = [
    { src: path.join(pkgDir, "package.json"), arc: "extension/package.json" },
    { src: path.join(pkgDir, "README.md"), arc: "extension/README.md" },
    { src: path.join(pkgDir, "LICENSE"), arc: "extension/LICENSE" },
    {
      src: path.join(pkgDir, "media", "activity-bar.svg"),
      arc: "extension/media/activity-bar.svg",
    },
    {
      src: path.join(pkgDir, "media", "icon.png"),
      arc: "extension/media/icon.png",
    },
  ];

  const builtFiles = [
    {
      src: path.join(distDir, "host", "extension.cjs"),
      arc: "extension/dist/host/extension.cjs",
    },
    {
      src: path.join(distDir, "webview", "assets", "webview.js"),
      arc: "extension/dist/webview/assets/webview.js",
    },
    {
      src: path.join(distDir, "webview", "assets", "webview.css"),
      arc: "extension/dist/webview/assets/webview.css",
    },
  ];

  for (const file of [...staticFiles, ...builtFiles]) {
    assertExists(file.src, file.arc);
  }

  const webviewAssetsDir = path.join(distDir, "webview", "assets");
  const extraWebviewPngs = fs.existsSync(webviewAssetsDir)
    ? fs
        .readdirSync(webviewAssetsDir)
        .filter((name) => name.endsWith(".png"))
        .sort()
        .map((name) => ({
          src: path.join(webviewAssetsDir, name),
          arc: `extension/dist/webview/assets/${name}`,
        }))
    : [];

  const entries = [
    { name: "[Content_Types].xml", data: buildContentTypesXml() },
    { name: "extension.vsixmanifest", data: buildVsixManifest(pkg) },
    ...staticFiles.map((f) => ({ name: f.arc, data: fs.readFileSync(f.src) })),
    ...builtFiles.map((f) => ({ name: f.arc, data: fs.readFileSync(f.src) })),
    ...extraWebviewPngs.map((f) => ({ name: f.arc, data: fs.readFileSync(f.src) })),
  ];

  const zipBuf = createZipBuffer(entries);
  fs.mkdirSync(path.dirname(outPath), { recursive: true });
  fs.writeFileSync(outPath, zipBuf);

  const inspection = verifyVsixArchive(outPath);

  if (!options.silent) {
    console.log(`Packaged VSIX: ${inspection.vsixPath} (${inspection.totalSize} bytes)`);
    for (const entry of inspection.entries) {
      console.log(
        `  - ${entry.name} (${entry.size} bytes, compressed ${entry.compressedSize} bytes)`,
      );
    }
  }

  return inspection;
}

function parseCliArgs(argv) {
  const opts = {};
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === "--distDir" && i + 1 < argv.length) {
      opts.distDir = argv[++i];
    } else if (arg === "--out" && i + 1 < argv.length) {
      opts.out = argv[++i];
    } else if (arg === "--pkgDir" && i + 1 < argv.length) {
      opts.pkgDir = argv[++i];
    }
  }
  return opts;
}

if (process.argv[1] && path.resolve(process.argv[1]) === __filename) {
  try {
    packageVsix(parseCliArgs(process.argv.slice(2)));
  } catch (err) {
    console.error(err instanceof Error ? err.message : String(err));
    process.exit(1);
  }
}
