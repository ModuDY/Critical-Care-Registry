/**
 * 聚合入口：跑 tools/ 下所有 `*-render-check.js`。
 *
 * 【为什么需要这一层】
 * 这些脚本是「给定服务器数据，页面上到底写出了什么」的断言，靠真跑页面脚本
 * 验证渲染结果——比静态检查更接近用户看到的东西。但它们此前谁也没跑：
 * 每加一个就要有人记住它的文件名、在正确的目录下执行。实际后果是加了等于没加，
 * 页面回归照样漏出去。
 *
 * 所以不把三个脚本硬编码进 check-all 的清单（那样每加一个页面仍要改两处），
 * 而是按约定收集：文件名匹配 `*-render-check.js` 就是渲染断言，自动纳入。
 * 新增断言只要照命名放进来，不需要再登记。
 *
 * 退出码：0 = 全部通过；1 = 至少一个脚本失败或一个都没找到。
 * 一个都没找到按失败处理：那意味着约定被改坏了，而「没有断言」不该显示成通过。
 */
const fs = require('fs');
const path = require('path');
const { spawnSync } = require('child_process');

const ROOT = path.resolve(__dirname, '..');
const TOOLS = path.join(ROOT, 'tools');

const scripts = fs.readdirSync(TOOLS)
    .filter(f => /-render-check\.js$/.test(f) && f !== 'check-render.js')
    .sort();

if (!scripts.length) {
    console.log('页面渲染断言：一个都没找到（约定：tools/*-render-check.js）');
    console.log('  这不是通过 —— 断言文件被改名或删掉了，页面回归将无人拦截。');
    process.exit(1);
}

let failed = 0;
let totalPass = 0;

for (const f of scripts) {
    const started = Date.now();
    const r = spawnSync(process.execPath, [path.join(TOOLS, f)], {
        cwd: ROOT,
        encoding: 'utf8',
        maxBuffer: 8 * 1024 * 1024,
    });
    const ms = Date.now() - started;
    const out = (r.stdout || '') + (r.stderr || '');
    // 各脚本的断言都用 PASS/FAIL 起头，直接数，省得每个脚本各自再报一遍汇总
    const pass = (out.match(/^\s*PASS\s/gm) || []).length;
    const failLines = out.split(/\r?\n/).filter(ln => /^\s*FAIL\s/.test(ln));
    totalPass += pass;

    if (r.status !== 0 || failLines.length) {
        failed++;
        console.log('[阻断] ' + f + '（' + pass + ' 通过 / ' + failLines.length
            + ' 失败，' + ms + ' ms）');
        // 失败时给全量输出：此刻明细就是修复线索
        out.trim().split(/\r?\n/).forEach(ln => console.log('  ' + ln.replace(/\r/g, '')));
    } else {
        console.log('[通过] ' + f + '（' + pass + ' 项，' + ms + ' ms）');
    }
}

if (failed) {
    console.log('页面渲染断言：' + failed + ' / ' + scripts.length + ' 个脚本失败');
    process.exit(1);
}
console.log('页面渲染断言：通过（' + scripts.length + ' 个脚本、' + totalPass + ' 项断言）');
