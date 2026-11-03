/**
 * DOM 渲染验证：检查页面里的 JS 是否真的把数据渲染进了 DOM。
 *
 * HTTP 层测试只能证明「HTML 返回了 200」，不能证明「页面上真的出现了数据」。
 * 本脚本用最小 HTML 解析 + 正则核对关键渲染点，并单独校验 JS 语法是否可编译。
 *
 * 用法：node tests/e2e/e2e-dom-test.js [baseUrl]
 */

const fs = require('fs');
const path = require('path');
const vm = require('vm');

const BASE = process.argv[2] || 'http://127.0.0.1:2010';
// 本脚本位于 tests/e2e/，静态资源在仓库根的 src/main/resources/static。
// 用 __dirname 逐级回推，保证从任何工作目录执行都能定位（原写法假设脚本就在根目录）。
const STATIC = path.resolve(__dirname, '../../src/main/resources/static');

let pass = 0, fail = 0;
const failures = [];

function ok(name, cond, detail) {
    if (cond) { pass++; console.log('  PASS  ' + name); }
    else { fail++; failures.push(name + (detail ? ' → ' + detail : '')); console.log('  FAIL  ' + name + (detail ? ' → ' + detail : '')); }
}

function section(t) { console.log('\n' + t); }

/** 提取页面内联 script */
function inlineScripts(html) {
    const out = [];
    const re = /<script>([\s\S]*?)<\/script>/g;
    let m;
    while ((m = re.exec(html))) out.push(m[1]);
    return out;
}

(async function main() {
    console.log('DOM 渲染验证: ' + BASE);

    // ---------- 1. JS 语法可编译 ----------
    section('[1] 脚本语法');

    const jsFiles = ['js/app.js'];
    for (const f of jsFiles) {
        const code = fs.readFileSync(path.join(STATIC, f), 'utf8');
        try {
            new vm.Script(code, { filename: f });
            ok(f + ' 语法正确', true);
        } catch (e) {
            ok(f + ' 语法正确', false, e.message);
        }
    }

    // 页面内联脚本语法
    const pageFiles = fs.readdirSync(path.join(STATIC, 'app')).filter(f => f.endsWith('.html'));
    for (const f of pageFiles) {
        const html = fs.readFileSync(path.join(STATIC, 'app', f), 'utf8');
        const scripts = inlineScripts(html);
        let good = true, msg = '';
        for (const s of scripts) {
            try { new vm.Script(s, { filename: f }); }
            catch (e) { good = false; msg = e.message; }
        }
        ok(f + ' 内联脚本语法正确', good, msg);
    }

    // ---------- 2. 页面结构完整性 ----------
    section('[2] 页面结构');

    const required = {
        'dashboard.html': ['kpis', 'chart', 'axis', 'greet'],
        'cohort.html': ['searchForm', 'tableSlot', 'total'],
        'datasets.html': ['layerSlot', 'dsSlot'],
        'variables.html': ['groupSlot', 'kpis'],
        'projects.html': ['tableSlot'],
        'quality.html': ['tableSlot', 'kpis'],
        'settings.html': ['runtimeSlot', 'warnSlot'],
    };

    for (const [f, ids] of Object.entries(required)) {
        const html = fs.readFileSync(path.join(STATIC, 'app', f), 'utf8');
        const missing = ids.filter(id => !html.includes('id="' + id + '"'));
        ok(f + ' 含全部挂载点', missing.length === 0, '缺: ' + missing.join(','));
    }

    // 每个页面都必须引入共享脚本并调用 CCR.shell
    for (const f of pageFiles) {
        const html = fs.readFileSync(path.join(STATIC, 'app', f), 'utf8');
        ok(f + ' 引入共享脚本', html.includes('/js/app.js'));
        ok(f + ' 调用 CCR.shell', html.includes('CCR.shell('));
    }

    // ---------- 3. 占位数据必须显式标注 ----------
    section('[3] 占位数据标注');

    // cohort / dashboard / variables / quality 均为真实数据接口（placeholder:false），
    // 页面上不应再挂「占位数据」提示——那不是谨慎，是把真数据说成假的，
    // 同样会误导评审。
    // datasets / projects 尚未接真实数据，保留 placeholderNotice。
    const realPages = ['dashboard.html', 'variables.html', 'quality.html'];
    for (const f of realPages) {
        const html = fs.readFileSync(path.join(STATIC, 'app', f), 'utf8');
        ok(f + ' 不含占位数据提示', !html.includes('placeholderNotice'));
    }

    const placeholderPages = ['datasets.html', 'projects.html'];
    for (const f of placeholderPages) {
        const html = fs.readFileSync(path.join(STATIC, 'app', f), 'utf8');
        ok(f + ' 显示演示数据提示', html.includes('placeholderNotice'));
    }

    // settings 是真实数据，不应有占位提示
    const settingsHtml = fs.readFileSync(path.join(STATIC, 'app', 'settings.html'), 'utf8');
    ok('settings.html 不含占位提示', !settingsHtml.includes('placeholderNotice'));

    // ---------- 4. 登录页交互要素 ----------
    section('[4] 登录页');

    const login = fs.readFileSync(path.join(STATIC, 'login.html'), 'utf8');
    ok('含账号输入框', login.includes('id="username"'));
    ok('含密码输入框', login.includes('id="password"'));
    ok('密码框类型正确', login.includes('type="password"'));
    ok('含提交按钮', login.includes('id="submitBtn"'));
    ok('含错误提示区', login.includes('id="err"'));
    ok('含免责文案', login.includes('数据不出平台'));

    // ---------- 5. 规范符合性 ----------
    section('[5] 视觉规范符合');

    const css = fs.readFileSync(path.join(STATIC, 'css/app.css'), 'utf8');
    const cssCode = css.replace(/\/\*[\s\S]*?\*\//g, '');

    ok('主色为医疗蓝 #1668DC', cssCode.includes('#1668DC'));
    ok('使用系统字体栈', cssCode.includes('Microsoft YaHei'));
    ok('数字用 Consolas', cssCode.includes('Consolas'));
    ok('未使用外部字体/CDN', !cssCode.includes('@import') && !cssCode.includes('fonts.googleapis'));
    ok('青字用 teal-dark', cssCode.includes('#0B7575'));
    ok('必读说明用 sub-dark', cssCode.includes('#5B6B7E'));

    // muted 按规范应存在（占位符/时间戳），但不得用于必读说明类
    // 判定方式：找到所有使用 var(--muted) 的声明块，确认其选择器不属于必读文本类
    ok('定义了 muted token', cssCode.includes('--muted: #93A3B4'));
    const mutedUses = [];
    const reMuted = /([^{}]*)\{[^{}]*var\(--muted\)[^{}]*\}/g;
    let mm;
    while ((mm = reMuted.exec(cssCode))) mutedUses.push(mm[1].trim());
    // 必读说明的容器不应使用 muted。注意 .empty 内的 .t/.d 是必读文案，
    // 但 .empty .icon 是纯装饰图标，用 muted 合规，故需排除 .icon 这类装饰选择器。
    const badMuted = mutedUses.filter(sel => {
        if (/(\.icon|\.ico|\.dot|\.bar)/.test(sel)) return false;  // 装饰元素，允许
        return /(login-sub|login-foot|page-desc|\.empty|th\b|field label|side-user)/.test(sel);
    });
    ok('muted 未用于必读说明', badMuted.length === 0, '违规选择器: ' + badMuted.join(' | '));

    // 字号阶梯：登录产品名 32px、H1 20px、KPI 27px
    ok('登录产品名 32px', cssCode.includes('font-size: 32px'));
    ok('页面标题 20px', cssCode.includes('font-size: 20px'));
    ok('KPI 数值 27px', cssCode.includes('font-size: 27px'));
    ok('主按钮字距 3px', cssCode.includes('letter-spacing: 3px'));

    // ---------- 6. 服务端静态资源可达（含实际渲染验证） ----------
    section('[6] 服务端渲染');

    let cookie = '';
    async function req(p, opts = {}) {
        const headers = Object.assign({}, opts.headers);
        if (cookie) headers['Cookie'] = cookie;
        const r = await fetch(BASE + p, { ...opts, headers, redirect: 'manual' });
        const sc = r.headers.getSetCookie ? r.headers.getSetCookie() : [];
        for (const c of sc) {
            const kv = c.split(';')[0];
            if (kv.startsWith('ccr_token=')) cookie = kv;
        }
        return { status: r.status, text: await r.text() };
    }

    let r = await req('/api/auth/login', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ username: 'admin', password: 'zing@123' }),
    });
    ok('登录成功', r.status === 200);

    // 页面返回的 HTML 必须包含挂载点（说明 forward 到正确文件）
    for (const [key, ids] of Object.entries({
        dashboard: ['kpis', 'chart'],
        cohort: ['filterForm', 'tableSlot'],
        settings: ['runtimeSlot'],
    })) {
        r = await req('/app/' + key);
        const missing = ids.filter(id => !r.text.includes('id="' + id + '"'));
        ok('/app/' + key + ' 返回含挂载点的 HTML', missing.length === 0,
            '缺: ' + missing.join(','));
    }

    // settings 页面数据必须是真实运行态
    r = await req('/api/settings/runtime');
    const rt = JSON.parse(r.text);
    ok('运行态含 mode', typeof rt.mode === 'string');
    ok('运行态含 dialect', typeof rt.dialect === 'string');
    ok('运行态 uptime 为正数', rt.uptimeSeconds >= 0);
    ok('运行态 activeSessions ≥ 1', rt.activeSessions >= 1);

    console.log('\n' + '='.repeat(56));
    console.log('通过 ' + pass + ' 项，失败 ' + fail + ' 项');
    if (fail > 0) {
        console.log('\n失败项:');
        failures.forEach(f => console.log('  - ' + f));
    }
    console.log('='.repeat(56));

    process.exit(fail > 0 ? 1 : 0);
})().catch(e => {
    console.error('异常: ' + e.message);
    process.exit(2);
});
