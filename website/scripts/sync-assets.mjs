import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const websiteRoot = path.resolve(__dirname, '..');
const repoRoot = path.resolve(websiteRoot, '..');

function copyIfExists(src, dest) {
  if (!fs.existsSync(src)) {
    return;
  }
  fs.mkdirSync(path.dirname(dest), { recursive: true });
  fs.copyFileSync(src, dest);
}

// 复用 CheeseDesk 官方应用图标，保持品牌一致且不重复入库大体积 PNG。
copyIfExists(
  path.join(repoRoot, 'apps', 'CheeseDesk', 'assets', 'icon', 'appicon.png'),
  path.join(websiteRoot, 'static', 'img', 'appicon.png'),
);

// 复用仓库 docs/assets 中的架构图与多端截图，保持单一事实源，不手工维护两份静态文件。
const diagramFiles = ['cheeseim-architecture.svg', 'cheeseim-architecture.en.svg'];
for (const file of diagramFiles) {
  copyIfExists(
    path.join(repoRoot, 'docs', 'assets', file),
    path.join(websiteRoot, 'static', 'diagrams', file),
  );
}

const demoSrcDir = path.join(repoRoot, 'docs', 'assets', 'demo');
const demoDestDir = path.join(websiteRoot, 'static', 'img', 'demo');
if (fs.existsSync(demoSrcDir)) {
  fs.mkdirSync(demoDestDir, { recursive: true });
  for (const entry of fs.readdirSync(demoSrcDir)) {
    const srcPath = path.join(demoSrcDir, entry);
    if (fs.statSync(srcPath).isFile()) {
      fs.copyFileSync(srcPath, path.join(demoDestDir, entry));
    }
  }
}
