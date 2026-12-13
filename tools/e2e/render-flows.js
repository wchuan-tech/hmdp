/**
 * 把 docs/flows.md 里的 Mermaid 图渲染成可直接打开的 docs/flows.html。
 *
 * 依赖：@mermaid-js/mermaid-cli（已在本目录 package.json 里）+ 本机 Edge。
 * 用法：node tools/e2e/render-flows.js
 *
 * 说明：mmdc 默认会把字体以 base64 嵌进每个 SVG，9 张图接近 2 MB；
 * 这里统一剔除 @font-face，改用系统字体，产物约 500 KB。
 */
const fs = require('fs');
const path = require('path');
const { execSync } = require('child_process');

const root = path.resolve(__dirname, '..', '..');
const mdPath = path.join(root, 'docs', 'flows.md');
const tmpDir = path.join(root, 'temp', 'mermaid');
const outPath = path.join(root, 'docs', 'flows.html');

const md = fs.readFileSync(mdPath, 'utf8');

// 按「## 标题 + ```mermaid 块」成对抽取
const diagrams = [];
let currentTitle = null;
const lines = md.split(/\r?\n/);
for (let i = 0; i < lines.length; i++) {
  const line = lines[i];
  if (line.startsWith('## ')) {
    currentTitle = line.slice(3).trim();
  }
  if (line.trim() === '```mermaid') {
    const body = [];
    for (i = i + 1; i < lines.length && lines[i].trim() !== '```'; i++) {
      body.push(lines[i]);
    }
    diagrams.push({ title: currentTitle || '未命名', body: body.join('\n') });
  }
}

if (diagrams.length === 0) {
  console.error('没有在 docs/flows.md 里找到 mermaid 块');
  process.exit(1);
}

fs.mkdirSync(tmpDir, { recursive: true });
const puppeteerConfig = path.join(__dirname, 'pptr.json');

diagrams.forEach((d, i) => {
  const mmd = path.join(tmpDir, `block-${i + 1}.mmd`);
  const svg = path.join(tmpDir, `block-${i + 1}.svg`);
  fs.writeFileSync(mmd, d.body, 'utf8');
  execSync(`npx mmdc -i "${mmd}" -o "${svg}" -p "${puppeteerConfig}"`, {
    cwd: __dirname,
    stdio: 'inherit'
  });
});

const sections = diagrams.map((d, i) => {
  let svg = fs.readFileSync(path.join(tmpDir, `block-${i + 1}.svg`), 'utf8');
  svg = svg.replace(/@font-face\s*\{[^}]*\}/g, '');
  svg = svg.replace(/font-family:\s*"Recursive Variable"/g,
    "font-family: 'Segoe UI', 'Microsoft YaHei', sans-serif");
  svg = svg.replace(/font-family:\s*'Recursive Variable'/g,
    "font-family: 'Segoe UI', 'Microsoft YaHei', sans-serif");
  return `<section><h2>${d.title}</h2><div class="diagram">${svg}</div></section>`;
}).join('\n');

const html = `<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>巷里 · 项目流程图</title>
<style>
  :root { color-scheme: light dark; }
  body { margin: 0; padding: 32px 20px 64px; font: 14px/1.6 -apple-system, "Segoe UI", "Microsoft YaHei", sans-serif;
         background: #f6f7f9; color: #1f2329; }
  h1 { max-width: 1100px; margin: 0 auto 4px; font-size: 22px; }
  .hint { max-width: 1100px; margin: 0 auto 28px; color: #6b7280; font-size: 13px; }
  section { max-width: 1100px; margin: 0 auto 28px; background: #fff; border: 1px solid #e5e7eb;
            border-radius: 12px; padding: 18px 20px 22px; box-shadow: 0 1px 2px rgba(0,0,0,.04); }
  h2 { margin: 0 0 12px; font-size: 16px; color: #111827; }
  .diagram { overflow-x: auto; }
  .diagram svg { max-width: 100%; height: auto; display: block; margin: 0 auto; }
  footer { max-width: 1100px; margin: 0 auto; color: #9ca3af; font-size: 12px; }
  @media (prefers-color-scheme: dark) {
    body { background: #0f1115; color: #e5e7eb; }
    section { background: #161a20; border-color: #262b33; }
    h2 { color: #f3f4f6; }
    .hint, footer { color: #8b93a1; }
  }
</style>
</head>
<body>
<h1>巷里 · 项目流程图</h1>
<p class="hint">本页由 <code>docs/flows.md</code> 生成；节点编号对应源文件里的「代码位置」表。
源文件用 Mermaid 编写，GitHub 与 IDE 预览可直接渲染。</p>
${sections}
<footer>生成时间：2026-12-13 · 与 docs/flows.md 同源 · SVG 已剔除内嵌字体，显示用系统字体</footer>
</body>
</html>
`;

fs.writeFileSync(outPath, html, 'utf8');
console.log(`已生成 ${outPath}（${Math.round(Buffer.byteLength(html) / 1024)} KB，${diagrams.length} 张图）`);
