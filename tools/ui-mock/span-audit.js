/**
 * 栅格跨列自检：每个 .fgrid 容器里，同一行字段的 span 之和必须等于 12。
 *
 * 为什么需要它：.fgrid 是 12 列网格。span 之和 <12 时行末空出若干格，
 * 页面上看到的是"右边莫名其妙缺一块"；>12 时浏览器把超出的字段挤到下一行，
 * 看起来"没报错"，实际行数变了。这两种错都不会让任何断言失败，只能靠数 span。
 *
 * 【整行元素的行终止语义】span 12 的元素（`.acts` 动作条、`w12` 整行字段）
 * 在 CSS Grid 自动放置里不可能与前一项同行：它一定从下一行起、独占整行。
 * 所以本脚本遇到 span 12 时，先把前面未填满的一项收成"短行"再单独计这一行，
 * 而不是把两者相加报"溢出"——后者会让人去查宽度，而真正的原因是上一行没填满。
 *
 * 用法：node tools/ui-mock/span-audit.js
 * 退出码：0 全部合规，1 有视图不合规。
 */
'use strict';

const fs = require('fs');
const path = require('path');

const APP_DIR = process.env.SPAN_AUDIT_DIR ||
    path.join(__dirname, '..', '..', 'src', 'main', 'resources', 'static', 'app');

/**
 * 类名 → { span, kind }。
 * 判据顺序很重要：先看显式跨列档 w2/w3/w4/w6/w8/w12（`.acts w6` 走这一支，取 6），
 * 再看 `.acts`（默认整行 12）、`.field`（app.css 默认 span 3）。
 */
function measure(cls) {
  const m = /\bw(\d{1,2})\b/.exec(cls);
  if (m) {
    return { span: Number(m[1]), kind: 'w' };
  }
  if (/\bacts\b/.test(cls)) {
    return { span: 12, kind: 'acts' };
  }
  if (/\bfield\b/.test(cls)) {
    return { span: 3, kind: 'field' };
  }
  return { span: 0, kind: 'other' };
}

/**
 * 取出所有 .fgrid 容器的直接子项，按容器分组返回。
 * 必须按容器分组：两个相邻的 .fgrid 各有各的 12 列，
 * 跨容器累加会把"容器末尾 6 列 + 下一容器开头 6 列"算成合规的一行。
 */
function collectGroups(html) {
  const groups = [];
  const openRe = /<(form|div)[^>]*class="[^"]*\bfgrid\b[^"]*"[^>]*>/g;
  let open;
  while ((open = openRe.exec(html)) !== null) {
    const lineStart = html.lastIndexOf('\n', open.index) + 1;
    const containerIndent = /^[ \t]*/.exec(html.slice(lineStart))[0].length;
    const childIndent = containerIndent + 4;
    const bodyStart = open.index + open[0].length;
    const body = html.slice(bodyStart);
    const lineRe = /^([ \t]*)(<div class="([^"]*)">|<\/(div|form)>)/gm;
    const items = [];
    let line;
    while ((line = lineRe.exec(body)) !== null) {
      const indent = line[1].length;
      if (indent < childIndent) {
        break; // 容器的闭合标签出现了，容器结束
      }
      if (line[3] === undefined || indent > childIndent) {
        continue; // 闭合标签 / 嵌套在字段里面的 div
      }
      const cls = line[3];
      const size = measure(cls);
      if (size.span > 0) {
        items.push({
          cls: cls,
          span: size.span,
          kind: size.kind,
          line: html.slice(0, bodyStart + line.index).split('\n').length
        });
      }
    }
    if (items.length) {
      groups.push(items);
    }
  }
  return groups;
}

/** 按 12 列换行累加。span 12 的元素强制断行（见文件头说明）。 */
function packRows(items) {
  const rows = [];
  let acc = 0;
  let cells = [];
  let lines = [];

  function flush(nextIsFullWidth) {
    if (acc > 0) {
      rows.push({ sum: acc, cells: cells, lines: lines, kind: 'short', blocked: !!nextIsFullWidth });
      acc = 0;
      cells = [];
      lines = [];
    }
  }

  items.forEach(function (it) {
    if (it.span === 12) {
      flush(true); // 上一项没填满 12：它就是一行短行，与这项无关
      rows.push({ sum: 12, cells: [it.cls], lines: [it.line], kind: 'full' });
      return;
    }
    if (acc + it.span > 12) {
      rows.push({
        sum: acc + it.span, cells: cells.concat([it.cls]),
        lines: lines.concat([it.line]), kind: 'overflow'
      });
      acc = it.span;
      cells = [it.cls];
      lines = [it.line];
      return;
    }
    acc += it.span;
    cells.push(it.cls);
    lines.push(it.line);
    if (acc === 12) {
      rows.push({ sum: 12, cells: cells, lines: lines, kind: 'full' });
      acc = 0;
      cells = [];
      lines = [];
    }
  });
  flush(false);
  return rows;
}

function describe(r) {
  const where = r.cells.map(function (c, i) { return c + '@' + r.lines[i]; }).join(' · ');
  if (r.kind === 'overflow') {
    return '行和 ' + r.sum + '（超出 ' + (r.sum - 12) + ' 格，最后一项会被挤到下一行） ← ' + where;
  }
  if (r.kind === 'short') {
    const tail = r.blocked
      ? '行末空 ' + (12 - r.sum) + ' 格；下一项是整行元素、不能与本行同行'
      : '行末空 ' + (12 - r.sum) + ' 格；本容器最后一行';
    return '行和 ' + r.sum + '（' + tail + '） ← ' + where;
  }
  return '行和 ' + r.sum + ' ← ' + where;
}

const files = fs.readdirSync(APP_DIR).filter(function (f) { return /\.html$/.test(f); }).sort();
let badViews = 0;
let badRows = 0;
let views = 0;
let rows = 0;

files.forEach(function (f) {
  const html = fs.readFileSync(path.join(APP_DIR, f), 'utf8');
  let reported = false;
  collectGroups(html).forEach(function (items) {
    views += 1;
    packRows(items).forEach(function (r) {
      rows += 1;
      if (r.sum === 12) {
        return;
      }
      if (!reported) {
        console.log('[不合规] ' + f);
        reported = true;
        badViews += 1;
      }
      badRows += 1;
      console.log('    ' + describe(r));
    });
  });
});

if (badViews === 0) {
  console.log('栅格跨列自检：通过（' + views + ' 个 .fgrid 视图、' + rows + ' 行，每行 span 之和均为 12）');
  process.exit(0);
}
console.log('栅格跨列自检：' + badViews + ' 个视图不合规（共 ' + badRows + ' 行 ≠ 12，已扫 ' + views + ' 个视图 / ' + rows + ' 行）');
process.exit(1);
