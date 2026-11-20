/**
 * UI 减法规范验收（docs/UI-减法规范.md §五，可证伪判据）。
 *
 * 用法：
 *   node tools/check-ui-subtract.js
 *
 * 为什么单独成脚本、不并进 check-all.js：
 *   check-all 是「仓库整体是否健康」的门禁，本脚本是「本轮减法改造是否达标」的
 *   一次性判据。改造期把它挂进聚合门禁，会让别人中途改到一半的文件被判失败，
 *   反而掩盖真问题。改造全部提交、截图验收通过后，再决定是否长期纳入门禁。
 *
 * 退出码：0 全部达标；1 至少一项未达标。
 */

const fs = require('fs');
const path = require('path');

const ROOT = path.resolve(__dirname, '..');
const APP = path.join(ROOT, 'src', 'main', 'resources', 'static', 'app');

const PAGES = [
    'admin', 'baseline', 'charts', 'cohort', 'dashboard', 'datasets', 'etl',
    'notify', 'pack', 'projects', 'quality', 'settings', 'topics', 'variables', 'workspace',
];

/** 规范 §2.1 列出、本轮必须删掉的设计说明 / 自我辩护原句。 */
const BANNED = [
    ['每个数字下面注明口径', 'dashboard 页头'],
    ['分成三页而不是挤在一张表单里', 'notify 页头'],
    ['三件事的变更频率完全不同', 'notify 页头'],
    ['比没有包更难收场', 'pack 页头自我辩护'],
    ['一份数字之间对不上的包', 'pack 页头自我辩护'],
    ['因为它要扫事实表', 'variables 页头设计理由'],
    ['不是按全院基数', 'quality 页头口径说明'],
    ['只显示发给当前账号的通知', 'notify 收件箱复述显而易见'],
    ['两者性质不同，不能混读', 'settings 页头'],
    ['只存摘要', 'admin 实现细节'],
    ['决定包内基线表按哪个变量分组', 'pack 设计理由'],
    ['未定义的占位符会原样保留', 'notify 理由从句'],
    ['不作为精确审计依据', 'datasets 免责声明'],
    ['进度条只表示当前自评完成度', 'projects 设计说明'],
    ['每个数字标注本行的分母与缺失率', 'baseline 设计说明'],
];

const problems = [];
const notes = [];

/** 去 HTML 标签后的可见文本长度（中文按字计）。 */
function visibleLen(raw) {
    return raw.replace(/<[^>]*>/g, '').replace(/&[a-z]+;/g, '').trim().length;
}

/**
 * 取静态 HTML 正文里第一个 page-desc（JS 拼出来的不算，靠 banned 词兜底）。
 * 关键：先截断到 <script 之前，否则 workspace/charts 的 JS 模板字符串
 * 会被误当成静态页头，量出 133 字这种假超长。
 */
function firstDesc(text) {
    const body = text.slice(0, text.search(/<script\b/i) === -1 ? text.length : text.search(/<script\b/i));
    const m = body.match(/<p\s+class="page-desc"[^>]*>([\s\S]*?)<\/p>/);
    return m ? m[1] : null;
}

for (const name of PAGES) {
    const file = path.join(APP, name + '.html');
    if (!fs.existsSync(file)) {
        problems.push(`${name}.html 文件不存在`);
        continue;
    }
    const raw = fs.readFileSync(file, 'utf8');
    // 禁用词只查用户可见文本：设计说明常以 developer 注释形式残留在源码里，
    // 那种注释本来就该删但不属于「界面文案」，分开判免得把两类问题混报。
    const text = raw.replace(/<!--[\s\S]*?-->/g, '').replace(/(^|\s)\/\/[^\r\n]*/g, '$1');

    // 1) 页头副标题 ≤ 20 字
    const desc = firstDesc(text);
    if (desc === null) {
        notes.push(`${name}.html 无静态 page-desc（若由 JS 渲染，需人工核对字数）`);
    } else {
        const len = visibleLen(desc);
        if (len > 20) problems.push(`${name}.html 页头描述 ${len} 字（>20）: ${desc.trim().slice(0, 60)}`);
        if (/[—–]/.test(desc)) problems.push(`${name}.html 页头含破折号从句`);
        if (/[（(]/.test(desc)) problems.push(`${name}.html 页头含括号补充`);
    }

    // 2) 每页只有一个静态 btn-primary（JS 模板里的是选择态，用数量提醒复核）
    const primaries = (text.match(/btn-primary/g) || []).length;
    if (primaries > 1) {
        notes.push(`${name}.html 含 ${primaries} 处 btn-primary（含 JS 模板/隐藏态，需人工确认同屏只有 1 个）`);
    }

    // 3) 禁用文案
    for (const [phrase, why] of BANNED) {
        if (text.includes(phrase)) problems.push(`${name}.html 残留「${phrase}」（${why}）`);
    }
}

// 4) 侧栏 01/02/03 编号已去掉
const appJs = fs.readFileSync(path.join(ROOT, 'src', 'main', 'resources', 'static', 'js', 'app.js'), 'utf8');
if (appJs.includes('grp-no')) problems.push('js/app.js 仍输出 grp-no 编号');

console.log('UI 减法规范验收');
console.log(`  根目录: ${ROOT}`);
console.log(`  页面: ${PAGES.length} 页\n`);

notes.forEach(n => console.log('  [提示] ' + n));
if (notes.length) console.log('');

if (problems.length === 0) {
    console.log(`结果：达标（${PAGES.length} 页，无禁用文案、无超长页头、无导航编号）`);
    process.exit(0);
}

console.log(`结果：${problems.length} 项未达标`);
problems.forEach(p => console.log('  [未达标] ' + p));
process.exit(1);
