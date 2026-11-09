#!/usr/bin/env node
/**
 * 简易 Markdown → 单文件 HTML（供项目内文档分发用）
 *
 * 为什么不用现成库：本项目没有 node_modules，也不该为一个文档转换引入依赖树。
 * 这里只实现本项目文档实际用到的语法子集：标题、段落、表格、有序/无序列表（两级）、
 * 代码块、行内代码、粗体、引用、分隔线。
 *
 * 用法：
 *   node tools/md2html.js docs/研究平台使用教程_医生版.md
 *   node tools/md2html.js <输入.md> [输出.html]
 */
'use strict';

const fs = require('fs');
const path = require('path');

const src = process.argv[2];
if (!src) {
    console.error('用法: node tools/md2html.js <输入.md> [输出.html]');
    process.exit(2);
}
const out = process.argv[3] || src.replace(/\.md$/i, '.html');

const lines = fs.readFileSync(src, 'utf8').replace(/\r\n/g, '\n').split('\n');

/** 行内：先转义，再处理 `code` 与 **bold**。顺序不能反，否则 code 里的 * 会被当粗体 */
function inline(s) {
    let t = s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
    t = t.replace(/`([^`]+)`/g, '<code>$1</code>');
    t = t.replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>');
    return t;
}

const html = [];
let i = 0;

while (i < lines.length) {
    const line = lines[i];

    // 空行
    if (/^\s*$/.test(line)) { i++; continue; }

    // 分隔线
    if (/^---+\s*$/.test(line)) { html.push('<hr>'); i++; continue; }

    // 代码块
    if (/^```/.test(line)) {
        const lang = line.slice(3).trim();
        const buf = [];
        i++;
        while (i < lines.length && !/^```/.test(lines[i])) buf.push(lines[i++]);
        i++; // 跳过结束 ```，文件末尾缺这一行时不至于死循环
        html.push(`<pre><code${lang ? ` class="lang-${lang}"` : ''}>`
            + buf.join('\n').replace(/&/g, '&amp;').replace(/</g, '&lt;') + '</code></pre>');
        continue;
    }

    // 标题
    const h = line.match(/^(#{1,6})\s+(.*)$/);
    if (h) {
        const lv = h[1].length;
        html.push(`<h${lv}>${inline(h[2])}</h${lv}>`);
        i++;
        continue;
    }

    // 引用：连续 > 行合并为一个 blockquote
    if (/^>\s?/.test(line)) {
        const buf = [];
        while (i < lines.length && /^>\s?/.test(lines[i])) {
            buf.push(lines[i].replace(/^>\s?/, ''));
            i++;
        }
        html.push('<blockquote>' + buf.map((l) => (/^\s*$/.test(l) ? '' : `<p>${inline(l)}</p>`)).join('') + '</blockquote>');
        continue;
    }

    // 表格：首行含 |，第二行是 |---|
    if (/^\|/.test(line) && /^\|[\s:|-]+\|\s*$/.test(lines[i + 1] || '')) {
        const parseRow = (r) => r.replace(/^\|/, '').replace(/\|$/, '').split('|').map((c) => c.trim());
        const head = parseRow(line);
        i += 2;
        const body = [];
        while (i < lines.length && /^\|/.test(lines[i])) body.push(parseRow(lines[i++]));
        html.push('<table><thead><tr>' + head.map((c) => `<th>${inline(c)}</th>`).join('')
            + '</tr></thead><tbody>'
            + body.map((r) => '<tr>' + r.map((c) => `<td>${inline(c)}</td>`).join('') + '</tr>').join('')
            + '</tbody></table>');
        continue;
    }

    // 列表：支持两级（缩进 2+ 空格为二级）
    if (/^\s*([-*]|\d+\.)\s+/.test(line)) {
        const ordered = /^\s*\d+\.\s+/.test(line);
        const tag = ordered ? 'ol' : 'ul';
        const items = [];
        while (i < lines.length && /^\s*([-*]|\d+\.)\s+/.test(lines[i])) {
            const m = lines[i].match(/^(\s*)([-*]|\d+\.)\s+(.*)$/);
            const indent = m[1].length;
            let text = m[3];
            i++;
            // 续行（缩进且不是新列表项）
            while (i < lines.length && /^\s+\S/.test(lines[i]) && !/^\s*([-*]|\d+\.)\s+/.test(lines[i])) {
                text += ' ' + lines[i].trim();
                i++;
            }
            items.push({ indent, text });
        }
        // 逐项构造，用缩进栈保证「内层列表嵌在上一个 <li> 内部」。
        // 早期写法把内层 <ol> 直接拼在 </li> 之后，浏览器虽能显示，
        // 但语义上内层列表成了兄弟节点，打印分页与大纲都会错位。
        let out2 = '';
        const stack = [];
        items.forEach((it) => {
            // 缩进变浅：逐层收尾（关最后一项 + 关该层）
            while (stack.length && it.indent < stack[stack.length - 1].indent) {
                const s = stack.pop();
                out2 += `</li></${s.tag}>`;
            }
            if (stack.length && it.indent === stack[stack.length - 1].indent) {
                out2 += '</li>';
            } else {
                // 开新层。此时上一个 <li> 故意不闭合，内层嵌在它里面
                out2 += `<${tag}>`;
                stack.push({ indent: it.indent, tag });
            }
            out2 += `<li>${inline(it.text)}`;
        });
        while (stack.length) {
            const s = stack.pop();
            out2 += `</li></${s.tag}>`;
        }
        html.push(out2);
        continue;
    }

    // 段落：合并连续非空行，直到遇到块级元素
    const buf = [line];
    i++;
    while (i < lines.length && /\S/.test(lines[i])
        && !/^(#{1,6}\s|>\s?|\||```|---+\s*$|\s*([-*]|\d+\.)\s+)/.test(lines[i])) {
        buf.push(lines[i]);
        i++;
    }
    html.push(`<p>${inline(buf.join(' '))}</p>`);
}

const title = (lines.find((l) => /^#\s+/.test(l)) || '# 文档').replace(/^#\s+/, '');

const css = `
:root{--ink:#1a1d21;--sub:#5a6270;--line:#d9dee5;--soft:#f5f7f9;--accent:#1f3a5f}
*{box-sizing:border-box}
body{margin:0;background:#eef1f4;color:var(--ink);
 font-family:"Source Han Serif SC","Noto Serif CJK SC","Songti SC",Georgia,"Microsoft YaHei",serif;
 font-size:15px;line-height:1.85;-webkit-font-smoothing:antialiased}
.page{max-width:820px;margin:28px auto;background:#fff;padding:56px 64px 72px;
 box-shadow:0 1px 3px rgba(20,30,50,.08)}
h1{font-size:27px;line-height:1.35;margin:0 0 6px;letter-spacing:-.2px;font-weight:700}
h1::after{content:"";display:block;width:52px;height:3px;background:var(--accent);margin:18px 0 30px}
h2{font-size:20px;margin:44px 0 14px;padding-top:14px;border-top:1px solid var(--line);font-weight:700}
h3{font-size:16.5px;margin:28px 0 10px;font-weight:700}
h4{font-size:15px;margin:20px 0 8px}
p{margin:12px 0}
ul,ol{margin:12px 0;padding-left:26px}
li{margin:6px 0}
li>ul,li>ol{margin:6px 0}
strong{font-weight:700}
code{font-family:"JetBrains Mono",Consolas,"Courier New",monospace;font-size:.88em;
 background:var(--soft);border:1px solid var(--line);border-radius:3px;padding:1px 5px;color:#243b53}
pre{background:#f7f9fb;border:1px solid var(--line);border-radius:5px;padding:14px 16px;
 overflow:auto;margin:14px 0}
pre code{background:none;border:0;padding:0;font-size:13px;line-height:1.65;color:#22303f}
blockquote{margin:16px 0;padding:12px 18px;background:var(--soft);border-left:3px solid var(--accent);
 color:#33404f;font-size:14.5px}
blockquote p{margin:6px 0}
table{border-collapse:collapse;width:100%;margin:16px 0;font-size:13.5px;
 font-family:"Microsoft YaHei","PingFang SC",sans-serif}
th,td{border:1px solid var(--line);padding:8px 11px;text-align:left;vertical-align:top}
th{background:var(--soft);font-weight:600;white-space:nowrap}
tbody tr:nth-child(even){background:#fbfcfd}
hr{border:0;border-top:1px solid var(--line);margin:34px 0}
blockquote,table,pre{page-break-inside:avoid}
h2,h3{page-break-after:avoid}
@media print{
 body{background:#fff;font-size:11.5pt}
 .page{box-shadow:none;margin:0;padding:0;max-width:none}
 h1{font-size:20pt} h2{font-size:14pt} h3{font-size:12pt}
 a{color:inherit;text-decoration:none}
 @page{margin:18mm 16mm}
}
`;

const doc = `<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>${title.replace(/&/g, '&amp;').replace(/</g, '&lt;')}</title>
<style>${css}</style>
</head>
<body>
<div class="page">
${html.join('\n')}
</div>
</body>
</html>
`;

fs.writeFileSync(out, doc, 'utf8');
console.log(`已生成: ${out}（${(Buffer.byteLength(doc) / 1024).toFixed(1)} KB，正文 ${html.length} 个块）`);
