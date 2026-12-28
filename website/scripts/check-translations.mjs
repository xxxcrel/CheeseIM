import { readFileSync, readdirSync, existsSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('../', import.meta.url));
const english = 'i18n/en/docusaurus-plugin-content-docs';
const failures = [];
const read = (file) => readFileSync(join(root, file), 'utf8');
const files = (dir) => readdirSync(join(root, dir), { recursive: true });

function bodyOf(text) {
  return text
    .replace(/^---\r?\n[\s\S]*?\r?\n---(?:\r?\n|$)/, '')
    .replace(/<!--[\s\S]*?-->/g, '')
    .trim();
}

const docs = files('docs').filter((name) => /\.mdx?$/i.test(name));
for (const name of docs) {
  const target = join(english, 'current', name);
  if (!existsSync(join(root, target))) {
    failures.push(`Missing translation: ${target}`);
    continue;
  }

  const body = bodyOf(read(target));
  if (!body || body === bodyOf(read(join('docs', name)))) {
    failures.push(`Empty or untranslated document: ${target}`);
  }
}

function checkMessages(file, ids) {
  const catalog = JSON.parse(read(file));
  for (const id of ids) {
    if (!catalog[id]?.message?.trim()) failures.push(`Missing translation in ${file}: ${id}`);
  }
}

// 站点侧栏使用中文分类名作为 Docusaurus 翻译键。
const labels = read('sidebars.ts').matchAll(/\blabel:\s*['"]([^'"]+)['"]/g);
checkMessages(`${english}/current.json`,
  Array.from(labels, ([, label]) => `sidebar.docsSidebar.category.${label}`));

const ids = new Set();
for (const file of files('src').filter((name) => /\.tsx?$/.test(name))) {
  const source = read(join('src', file));
  // 首页卡片先在数据项声明文案键，再由组件批量渲染。
  for (const [, id] of source.matchAll(/\b(?:desc|title|label|link|step)Id:\s*['"]([^'"]+)['"]/g)) {
    ids.add(id);
  }
  for (const [, id] of source.matchAll(/(?:translate\(\s*\{\s*id:\s*|<Translate\s+id=)['"]([^'"]+)['"]/g)) {
    ids.add(id);
  }
}
checkMessages('i18n/en/code.json', ids);

if (failures.length) {
  console.error(failures.join('\n'));
  process.exitCode = 1;
} else {
  console.log(`Checked ${docs.length} English documents, sidebar categories and ${ids.size} UI messages.`);
}
