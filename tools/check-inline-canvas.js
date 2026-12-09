/**
 * 首帧底色一致性检查
 *
 * 【为什么需要这一条】
 * 白闪的兜底靠每个 HTML 各自 <head> 里的内联块：
 *     <style>html{background-color:#0B1118;color-scheme:dark}</style>
 * 这份底色必须与 app.css 的 `--canvas` 保持同一个值。两处一旦分叉，
 * 症状是「每次进页面先闪一下另一种深色再变正常」——比白闪温和，因而
 * 更容易被当成"就这样吧"放过，然后长期留在现场。
 *
 * 这个失效方式还有一个特点：它只影响**第一帧**，稳定后完全看不出问题。
 * 所以它不可能靠截图回归发现，只能靠静态比对拦住。
 *
 * 【三态阻断】
 *   ① 有页面缺内联块或值不对
 *   ② 各页面之间值不一致
 *   ③ 页面值与 app.css 的 --canvas 不一致
 *
 * 用法：
 *   node tools/check-inline-canvas.js          # 检查
 *   node tools/check-inline-canvas.js --show   # 附带打印每页取到的值
 * 退出码：0 通过 / 1 阻断
 */
const fs = require('fs');
const path = require('path');

const ROOT = path.resolve(__dirname, '..');
const STATIC = path.join(ROOT, 'src/main/resources/static');
const APP_CSS = path.join(STATIC, 'css/app.css');

const show = process.argv.includes('--show');

/** 收集所有带 <head> 的页面 */
function pages() {
    const appDir = path.join(STATIC, 'app');
    const out = [];
    if (fs.existsSync(appDir)) {
        fs.readdirSync(appDir).filter((f) => f.endsWith('.html')).sort()
            .forEach((f) => out.push(path.join('app', f)));
    }
    const login = path.join(STATIC, 'login.html');
    if (fs.existsSync(login)) out.push('login.html');
    // error 等根级页面若存在也纳入
    fs.readdirSync(STATIC).filter((f) => f.endsWith('.html')).sort().forEach((f) => {
        if (!out.includes(f)) out.push(f);
    });
    return out;
}

/** 从 app.css 取 --canvas 的字面量 */
function readCanvasToken() {
    const css = fs.readFileSync(APP_CSS, 'utf8');
    const m = css.match(/--canvas\s*:\s*(#[0-9A-Fa-f]{3,8})\s*;/);
    if (!m) return null;
    return m[1].toUpperCase();
}

/** 从一个页面取内联兜底色 */
function readInline(file) {
    const raw = fs.readFileSync(path.join(STATIC, file), 'utf8');
    const headRaw = (raw.match(/<head>[\s\S]*?<\/head>/i) || [''])[0];
    if (!headRaw) return { value: null, why: '没有 <head>' };
    // 必须先剥注释：注释里会写「位置必须在 <link rel=stylesheet> 之前」这类说明文字，
    // 不剥的话位置比较会拿注释里的字样当真，把正确的写法误判成排错了（已踩过）。
    const head = headRaw.replace(/<!--[\s\S]*?-->/g, '');

    const blocks = [...head.matchAll(/<style[^>]*>([\s\S]*?)<\/style>/gi)]
        .map((m) => m[1]).join('\n');
    const m = blocks.match(/html\s*\{[^}]*background-color\s*:\s*(#[0-9A-Fa-f]{3,8})/i);
    if (!m) return { value: null, why: 'head 内联样式里没有 html{background-color:#...}' };

    // 位置：必须在任何 <link rel=stylesheet> 之前
    const styleAt = head.search(/<style[^>]*>\s*html\s*\{/i);
    const linkAt = head.search(/<link[^>]+rel=["']?stylesheet/i);
    if (linkAt !== -1 && styleAt > linkAt) {
        return { value: m[1].toUpperCase(), why: '内联块排在 <link rel=stylesheet> 之后，来不及兜底' };
    }
    // 不允许写 var()：那时变量还没定义
    if (/background-color\s*:\s*var\(/i.test(blocks)) {
        return { value: m[1].toUpperCase(), why: '用了 var()，app.css 未到达时变量不存在' };
    }
    return { value: m[1].toUpperCase(), why: null };
}

function main() {
    const token = readCanvasToken();
    if (!token) {
        console.log('阻断：app.css 里找不到 --canvas 的字面量定义');
        process.exit(1);
    }

    const list = pages();
    const errors = [];
    const table = [];

    list.forEach((f) => {
        const r = readInline(f);
        table.push({ file: f, value: r.value, why: r.why });
        if (r.why && r.value) errors.push(f + '：' + r.why);
        else if (!r.value) errors.push(f + '：' + (r.why || '缺少内联兜底色'));
        else if (r.value !== token) {
            errors.push(f + '：内联色 ' + r.value + ' 与 app.css 的 --canvas ' + token + ' 不一致');
        }
    });

    if (show) {
        console.log('页面内联兜底色：');
        table.forEach((t) => console.log('  ' + (t.value || '（无）').padEnd(9) + t.file +
            (t.why ? '   ← ' + t.why : '')));
        console.log('');
    }

    console.log('首帧底色一致性：' + list.length + ' 个页面，--canvas = ' + token);
    if (errors.length === 0) {
        console.log('结果：通过（全部页面内联兜底色与 --canvas 一致，且都在样式表之前）');
        return;
    }
    console.log('');
    errors.forEach((e) => console.log('  ✗ ' + e));
    console.log('');
    console.log('结果：' + errors.length + ' 处阻断。内联块必须写在 <head> 里、');
    console.log('      <link rel=stylesheet> 之前，值用字面量并等于 app.css 的 --canvas。');
    process.exit(1);
}

main();
