/**
 * 视觉验收工具：无头浏览器 + CDP，登录后截图并测量布局。
 *
 * 为什么不用浏览器插件的截图：返回的图常超过 10MB 上限，clip / quality 都压不下来。
 * 这里直接落盘，再用图片工具看。
 *
 * 用法：
 *   node tools/ui-shot.js <url> <ccr_token> <out.jpg> [宽] [高]
 *
 * ccr_token 从登录接口的 Set-Cookie 里取：
 *   curl -s -i -X POST http://127.0.0.1:2003/api/auth/login \
 *        -H 'Content-Type: application/json' \
 *        -d '{"username":"admin","password":"…"}' | grep -i set-cookie
 *
 * 环境变量（都可选）：
 *   SHOT_HOVER=1        先把鼠标移到侧栏上（检查悬停态用）
 *   SHOT_SCROLL=<y>     先滚到 y 再拍（看首屏以下；不要用 clip + captureBeyondViewport，
 *                       那会把 canvas 里的图表拍成空白）
 *   SHOT_CLIP=x,y,w,h,s 只拍该区域，s 为放大倍数
 *   SHOT_WAIT=<expr>    轮询该表达式直到为 true 或超时 25s（慢接口下必用，
 *                       否则拍出来是"还没画出来"，看起来像功能坏了）
 *   SHOT_EVAL=<js>      在页面里再跑一段脚本，结果放进输出的 extra
 *   SHOT_NOSHOT=1       只量不拍
 *
 * 输出一行 JSON：main / side / navItems / hScroll / docH + extra + 页面错误。
 * 每页都会有一条 favicon 404，那是历史遗留，与本工具无关。
 */
const { spawn } = require('child_process');
const fs = require('fs');
const path = require('path');
const http = require('http');

const EDGE = process.env.SHOT_BROWSER
    || 'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe';
const url = process.argv[2];
const cookie = process.argv[3];
const out = process.argv[4];
const W = Number(process.argv[5] || 1440);
const H = Number(process.argv[6] || 900);
const PORT = 9333 + Math.floor(Math.random() * 200);

function get(p) {
    return new Promise((res, rej) => {
        http.get({ host: '127.0.0.1', port: PORT, path: p }, r => {
            let s = '';
            r.on('data', d => s += d);
            r.on('end', () => res(s));
        }).on('error', rej);
    });
}

const sleep = ms => new Promise(r => setTimeout(r, ms));

(async () => {
    const profile = path.join(require('os').tmpdir(), 'edge-shot-' + PORT);
    const proc = spawn(EDGE, [
        '--headless=new', '--disable-gpu', '--no-first-run', '--no-default-browser-check',
        '--hide-scrollbars', '--force-device-scale-factor=1',
        '--remote-debugging-port=' + PORT,
        '--user-data-dir=' + profile,
        '--window-size=' + W + ',' + H,
        'about:blank'
    ], { stdio: 'ignore' });

    try {
        let ok = false;
        for (let i = 0; i < 60; i++) {
            try { await get('/json/version'); ok = true; break; } catch (e) { await sleep(250); }
        }
        if (!ok) throw new Error('Edge 调试端口没起来');

        const list = JSON.parse(await get('/json/list'));
        const target = list.find(t => t.type === 'page');
        if (!target) throw new Error('没有页面目标');

        const ws = new WebSocket(target.webSocketDebuggerUrl);
        let id = 0;
        const pending = new Map();
        const send = (method, params = {}) => new Promise((res, rej) => {
            const mid = ++id;
            pending.set(mid, { res, rej });
            ws.send(JSON.stringify({ id: mid, method, params }));
        });

        let loaded = false;
        const errors = [];
        ws.onmessage = ev => {
            const m = JSON.parse(ev.data);
            if (m.id && pending.has(m.id)) {
                const p = pending.get(m.id); pending.delete(m.id);
                m.error ? p.rej(new Error(JSON.stringify(m.error))) : p.res(m.result);
            }
            if (m.method === 'Page.loadEventFired') loaded = true;
            if (m.method === 'Runtime.exceptionThrown') {
                const d = m.params.exceptionDetails || {};
                errors.push((d.exception && d.exception.description) || d.text || 'unknown');
            }
            if (m.method === 'Log.entryAdded' && m.params.entry.level === 'error') {
                errors.push(m.params.entry.text + ' @ ' + (m.params.entry.url || ''));
            }
        };

        await new Promise((res, rej) => { ws.onopen = res; ws.onerror = rej; });

        await send('Page.enable');
        await send('Runtime.enable');
        await send('Log.enable');
        await send('Network.enable');
        await send('Network.setCookie', {
            name: 'ccr_token', value: cookie, domain: '127.0.0.1', path: '/'
        });
        // 页面脚本里抛的错、以及没人接的 promise rejection，
        // 不会都进 Runtime.exceptionThrown（rejection 尤其容易被漏掉）。
        // 在导航前注入一个收集器，探针兜底读回来。
        await send('Page.addScriptToEvaluateOnNewDocument', {
            source: `
                window.__errs = [];
                window.__fetches = [];
                window.__fetchState = {};
                var _f = window.fetch;
                window.fetch = function (u) {
                    var key = String(u).replace(location.origin, '');
                    window.__fetches.push(key);
                    window.__fetchState[key] = 'pending';
                    return _f.apply(this, arguments).then(function (r) {
                        window.__fetchState[key] = 'HTTP ' + r.status;
                        return r;
                    }, function (e) {
                        window.__fetchState[key] = 'FAIL ' + (e && e.message);
                        throw e;
                    });
                };
                window.addEventListener('error', e => window.__errs.push(
                    'error: ' + (e.message || '') + ' @' + (e.filename || '') + ':' + (e.lineno || '')));
                window.addEventListener('unhandledrejection', e => window.__errs.push(
                    'reject: ' + ((e.reason && (e.reason.stack || e.reason.message)) || e.reason)));
            `
        });

        await send('Page.navigate', { url });

        for (let i = 0; i < 80 && !loaded; i++) await sleep(100);

        // 等骨架退场：接口在真实库上要 1–3 秒，固定 sleep 会拍到半截。
        for (let i = 0; i < 60; i++) {
            const n = await send('Runtime.evaluate', {
                returnByValue: true,
                expression: "document.querySelectorAll('.sk').length"
            });
            if (n.result.value === 0) break;
            await sleep(250);
        }
        await sleep(700);   // 图表绘制

        // 等某个条件成立（如"所有请求都落地了"）再拍。
        // 慢接口下固定 sleep 会拍成"还没画出来"，看起来像功能坏了。
        if (process.env.SHOT_WAIT) {
            for (let i = 0; i < 100; i++) {
                const r = await send('Runtime.evaluate', {
                    returnByValue: true, expression: '!!(' + process.env.SHOT_WAIT + ')'
                });
                if (r.result.value === true) break;
                await sleep(250);
            }
        }

        // 需要看首屏以下的内容时先滚过去再拍。
        // 不要用 clip + captureBeyondViewport：那会把 canvas 里的图表拍成空白
        // （截图时页面被重排，画布内容不保留）。
        if (process.env.SHOT_SCROLL) {
            await send('Runtime.evaluate', { expression: 'window.scrollTo(0, ' + Number(process.env.SHOT_SCROLL) + ')' });
            await sleep(600);
        }

        // 需要检查悬停态时，把鼠标移到侧栏中部再拍。
        if (process.env.SHOT_HOVER === '1') {
            await send('Input.dispatchMouseEvent', {
                type: 'mouseMoved', x: 36, y: 300, button: 'none'
            });
            await sleep(500);
        }

        const probe = await send('Runtime.evaluate', {
            returnByValue: true,
            expression: `(() => {
                const r = s => { const e = document.querySelector(s); if (!e) return null;
                    const b = e.getBoundingClientRect();
                    return { x: Math.round(b.left), y: Math.round(b.top),
                             w: Math.round(b.width), h: Math.round(b.height) }; };
                const side = document.querySelector('.side');
                return {
                    main: r('.main'),
                    side: r('.side'),
                    sideW: side ? Math.round(side.getBoundingClientRect().width) : null,
                    cards: document.querySelectorAll('.card').length,
                    kpis: document.querySelectorAll('.kpi').length,
                    navItems: document.querySelectorAll('.side-nav a').length,
                    navLabelVisible: (() => {
                        const t = document.querySelector('.side-nav a .t');
                        return t ? getComputedStyle(t).opacity : null;
                    })(),
                    hScroll: document.documentElement.scrollWidth > document.documentElement.clientWidth,
                    docH: Math.round(document.body.scrollHeight),
                    title: document.title
                };
            })()`
        });
        const v = probe.result.value;
        // 临时问一句页面自己：调某页某个元素时不必改这个文件。
        if (process.env.SHOT_EVAL) {
            const extra = await send('Runtime.evaluate', {
                returnByValue: true,
                expression: `(() => { ${process.env.SHOT_EVAL} })()`
            });
            v.extra = extra.result.value !== undefined
                ? extra.result.value
                : (extra.exceptionDetails ? 'EVAL_FAIL' : null);
        }
        v.errors = errors.slice(0, 4);
        const pageErrs = await send('Runtime.evaluate', {
            returnByValue: true, expression: '(window.__errs || []).slice(0, 4)'
        });
        if (pageErrs.result.value && pageErrs.result.value.length) {
            v.pageErrors = pageErrs.result.value;
        }
        console.log(JSON.stringify(v));

        const shotParams = { format: 'jpeg', quality: 82 };
        if (process.env.SHOT_CLIP === 'rail') {
            // 侧栏整条：232px 宽 × 900px 高（1440×900 视口下 100vh）
            shotParams.clip = { x: 0, y: 0, width: 232, height: 900, scale: 2 };
        } else if (process.env.SHOT_CLIP) {
            // x,y,w,h,scale —— 放大看局部时用，JPEG 全页缩放会糊。
            // captureBeyondViewport 必须开：否则视口之外的区域只回一张底色，
            // 看上去像"这一屏是空的"。
            const c = process.env.SHOT_CLIP.split(',').map(Number);
            shotParams.clip = { x: c[0], y: c[1], width: c[2], height: c[3], scale: c[4] || 2 };
            shotParams.captureBeyondViewport = true;
        }
        if (process.env.SHOT_NOSHOT === '1') { ws.close(); return; }
        const shot = await send('Page.captureScreenshot', shotParams);
        fs.writeFileSync(out, Buffer.from(shot.data, 'base64'));
        console.log('saved', out, fs.statSync(out).size, 'bytes');
        ws.close();
    } finally {
        try { proc.kill(); } catch (e) {}
        await sleep(300);
    }
})().catch(e => { console.error('ERR', e.message); process.exit(1); });
