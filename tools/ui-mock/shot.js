/**
 * 页面首屏截图（1440×900 视口，不整页）。
 *
 * 用法：
 *   node tools/ui-mock/shot.js <token> <输出目录> <url路径> [更多路径...]
 *   例：node tools/ui-mock/shot.js abc123 /tmp/shots /app/settings.html /app/variables.html
 *
 * 【为什么自己写而不是装 puppeteer】
 * 只需要"导航 + 截图"两件事，puppeteer 要额外拉一个 Chromium（约 150MB），
 * 而本机已经有 Edge。Node 22 自带全局 WebSocket，直接用 CDP 协议就能驱动，
 * 零依赖。deviceScaleFactor 固定 1，是因为要看的判据是「1440×900 下不滚动
 * 能看到表头和前几行」——按设备像素缩放截出来的图不能直接对应到 CSS 像素。
 *
 * 【为什么用视口截图而不是 full_page】
 * 判据本身是"一屏能看到多少"，整页截图会把"需要滚动才看到"这件事隐藏掉。
 */

const { spawn } = require('child_process');
const fs = require('fs');
const path = require('path');
const os = require('os');

const EDGE = 'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe';
const PORT = 9333;
const VIEWPORT = { width: 1440, height: 900 };
// 队列检索这种真库大表查询要十几秒，上限留余量，否则会截到半截
const WAIT_MAX = Number(process.env.WAIT_MAX || 9000);
// 服务地址可换：本地开发常用 18080（预览桩）或 2003（application.yml 的正式端口）。
// 写成环境变量而不是常量，是因为换端口就要改代码、改完还容易忘了改回去。
// 注意：直接用 http:// 开头的完整 URL 也支持，但生成的文件名会把 URL 拼进去，
// Windows 上冒号不能做文件名，写盘会 ENOENT —— 换端口请改这里，别改调用方式。
const BASE = process.env.BASE || 'http://127.0.0.1:18080';

const [token, outDir, ...pages] = process.argv.slice(2);
if (!token || !outDir || pages.length === 0) {
    console.error('用法：node tools/ui-mock/shot.js <token> <输出目录> <url路径>...');
    process.exit(2);
}
fs.mkdirSync(outDir, { recursive: true });

const profile = fs.mkdtempSync(path.join(os.tmpdir(), 'ccr-shot-'));

const child = spawn(EDGE, [
    '--headless=new',
    '--remote-debugging-port=' + PORT,
    '--user-data-dir=' + profile,
    '--no-first-run',
    '--no-default-browser-check',
    '--disable-gpu',
    '--hide-scrollbars',
    '--window-size=' + VIEWPORT.width + ',' + VIEWPORT.height,
    'about:blank',
], { stdio: 'ignore' });

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function waitVersion() {
    for (let i = 0; i < 60; i++) {
        try {
            const r = await fetch('http://127.0.0.1:' + PORT + '/json/version');
            if (r.ok) return (await r.json()).webSocketDebuggerUrl;
        } catch { /* 还没起来 */ }
        await sleep(150);
    }
    throw new Error('浏览器调试端口 60 次探测未就绪');
}

function makeClient(ws) {
    let id = 0;
    const pending = new Map();
    const events = [];
    ws.addEventListener('message', (ev) => {
        const m = JSON.parse(ev.data);
        if (m.id && pending.has(m.id)) {
            const { resolve, reject } = pending.get(m.id);
            pending.delete(m.id);
            if (m.error) reject(new Error(m.method + ': ' + JSON.stringify(m.error)));
            else resolve(m.result);
        } else if (m.method) {
            events.push(m);
        }
    });
    return {
        send(method, params, sessionId) {
            const mid = ++id;
            const payload = { id: mid, method, params: params || {} };
            if (sessionId) payload.sessionId = sessionId;
            ws.send(JSON.stringify(payload));
            return new Promise((resolve, reject) => pending.set(mid, { resolve, reject }));
        },
        events,
    };
}

(async () => {
    const wsUrl = await waitVersion();
    const ws = new WebSocket(wsUrl);
    await new Promise((res, rej) => { ws.addEventListener('open', res); ws.addEventListener('error', rej); });
    const cdp = makeClient(ws);

    const { targetId } = await cdp.send('Target.createTarget', { url: 'about:blank' });
    const { sessionId } = await cdp.send('Target.attachToTarget', { targetId, flatten: true });
    const S = (m, p) => cdp.send(m, p, sessionId);

    await S('Page.enable');
    await S('Network.enable');
    await S('Runtime.enable');
    await S('Log.enable');
    await S('Emulation.setDeviceMetricsOverride', {
        width: VIEWPORT.width, height: VIEWPORT.height, deviceScaleFactor: 1, mobile: false,
    });
    await S('Network.setCookie', {
        name: 'ccr_token', value: token, domain: '127.0.0.1', path: '/',
    });

    for (const p of pages) {
        const url = p.startsWith('http') ? p : BASE + p;
        console.log('[导航] ' + url);
        const before = cdp.events.length;
        const nav = await S('Page.navigate', { url });
        if (nav.errorText) {
            console.log('[失败] ' + p + ' → ' + nav.errorText);
            continue;
        }
        // 等"真正画完"，不能只等骨架屏消失：
        // 有的页有 .sk 骨架（变量字典要等 4.8 秒），有的页压根没有骨架，
        // 用 .sk 数量当判据时后者一进循环就为 0，会在第一个接口回来之前就截图，
        // 截出来是空白页，还容易被误读成"设计缺了内容"。
        // 判据改为：load 之后，无在途请求 + 无骨架 + 已过 900ms 稳定期。
        const loadAt = Date.now();
        let waited = 0;
        for (; waited < WAIT_MAX; waited += 200) {
            const inflight = cdp.events.slice(before).filter(
                (e) => e.method === 'Network.requestWillBeSent').length -
                cdp.events.slice(before).filter(
                    (e) => e.method === 'Network.loadingFinished' ||
                           e.method === 'Network.loadingFailed').length;
            const r = await S('Runtime.evaluate', {
                expression: "document.querySelectorAll('.sk').length",
                returnByValue: true,
            });
            const sk = r && r.result ? r.result.value : 0;
            if (inflight <= 0 && sk === 0 && Date.now() - loadAt > 900) break;
            await sleep(200);
        }
        console.log('  画面稳定耗时 ' + waited + ' ms');
        await sleep(250);

        if (process.env.PRE_JS) {
            // 截图前先跑一段页面脚本，用来把「默认收起」的区块打开再截。
            // 不开这个口子就只能截到首屏默认态，展开态永远没被看过。
            const r = await S('Runtime.evaluate', {
                expression: process.env.PRE_JS, awaitPromise: true, returnByValue: true,
            });
            if (r && r.exceptionDetails) {
                console.log('  [PRE_JS 出错] ' + (r.exceptionDetails.text || ''));
            }
            await sleep(600);
        }

        // 可选：量元素尺寸。截图能看出"窄"，看不出窄到多少 CSS 像素，
        // 而判据（比如"下拉至少要容下最长的选项"）是按 CSS 像素定的。
        // 用法：MEASURE=".tp-tag-form select|.tp-tag-form input" node tools/ui-mock/shot.js …
        if (process.env.MEASURE) {
            const list = process.env.MEASURE.split('|');
            const expr = 'JSON.stringify(' + JSON.stringify(list) + '.map(function(s){' +
                'var e=document.querySelector(s);if(!e)return {s:s,w:null};' +
                'var r=e.getBoundingClientRect();' +
                'return {s:s,w:Math.round(r.width),h:Math.round(r.height),x:Math.round(r.left),y:Math.round(r.top)};}))';
            const m = await S('Runtime.evaluate', { expression: expr, returnByValue: true });
            const arr = JSON.parse((m.result && m.result.value) || '[]');
            arr.forEach((o) => console.log('  [尺寸] ' + o.s + ' → ' +
                (o.w === null ? '未找到' : o.w + '×' + o.h + ' @ ' + o.x + ',' + o.y)));
        }

        // 截图前先报异常：左栏全白这种"看着像没数据"的现象，
        // 多数不是没数据，是页面脚本抛错停在中途，界面停在初始 HTML。
        // 只截图不看报错，就会把它当成设计问题去改样式。
        const errs = cdp.events.slice(before).filter((e) =>
            e.method === 'Runtime.exceptionThrown' ||
            (e.method === 'Runtime.consoleAPICalled' && e.params.type === 'error') ||
            e.method === 'Log.entryAdded');
        // 同时列出 4xx/5xx 请求：控制台只说"404"却不说是哪个地址，等于没说。
        const bad = cdp.events.slice(before)
            .filter((e) => e.method === 'Network.responseReceived' &&
                e.params.response.status >= 400)
            .map((e) => e.params.response.status + ' ' + e.params.response.url);
        for (const b of [...new Set(bad)].slice(0, 8)) console.log('  [请求失败] ' + b);
        if (errs.length > 0) {
            console.log('  [控制台] ' + errs.length + ' 条：');
            errs.slice(0, 5).forEach((e) => {
                const d = e.params.exceptionDetails;
                const txt = d
                    ? (d.exception && d.exception.description) || d.text
                    : (e.params.args || []).map((a) => a.value || a.description).join(' ') ||
                      (e.params.entry && e.params.entry.text) || e.method;
                console.log('    - ' + String(txt).split('\n').slice(0, 3).join(' ⏎ '));
            });
        }

        const { data } = await S('Page.captureScreenshot', { format: 'png', captureBeyondViewport: false });
        const name = (p.replace(/^\//, '').replace(/[\/?&=]/g, '_') || 'root') + '.png';
        const file = path.join(outDir, name);
        fs.writeFileSync(file, Buffer.from(data, 'base64'));
        console.log('[截图] ' + p + ' → ' + file + '（' + Math.round(fs.statSync(file).size / 1024) + ' KB）');
    }

    ws.close();
    child.kill();
    // Edge 退出后 profile 可能仍被占用，删不掉就算了，放临时目录不碍事
    try { fs.rmSync(profile, { recursive: true, force: true }); } catch { /* ignore */ }
})().catch((e) => {
    console.error('截图失败：' + e.message);
    try { child.kill(); } catch { /* ignore */ }
    process.exit(1);
});
