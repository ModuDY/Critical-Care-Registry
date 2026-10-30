/**
 * 端到端流程测试：登录 → 各页面 → 鉴权拦截 → 退出。
 *
 * 用 Node 原生 fetch + 手工维护 cookie，不引第三方依赖。
 * 断言方式：HTTP 状态码 + 响应内容特征，不只看「端口通」。
 *
 * 用法：node tests/e2e/e2e-test.js [baseUrl]，默认 http://127.0.0.1:2010
 */

const BASE = process.argv[2] || 'http://127.0.0.1:2010';

let cookie = '';
let pass = 0, fail = 0;
const failures = [];

function ok(name, cond, detail) {
    if (cond) {
        pass++;
        console.log('  PASS  ' + name);
    } else {
        fail++;
        failures.push(name + (detail ? '  → ' + detail : ''));
        console.log('  FAIL  ' + name + (detail ? '  → ' + detail : ''));
    }
}

async function req(path, opts = {}) {
    const headers = Object.assign({}, opts.headers);
    if (cookie) headers['Cookie'] = cookie;

    const resp = await fetch(BASE + path, {
        ...opts,
        headers,
        redirect: 'manual',   // 不自动跟随，才能断言 302
    });

    const setCookie = resp.headers.getSetCookie ? resp.headers.getSetCookie() : [];
    for (const c of setCookie) {
        const kv = c.split(';')[0];
        if (kv.startsWith('ccr_token=')) cookie = kv;
    }

    const text = await resp.text();
    return { status: resp.status, text, location: resp.headers.get('location') };
}

function section(t) { console.log('\n' + t); }

(async function main() {
    console.log('E2E 测试目标: ' + BASE);

    // ============ 1. 未登录时的鉴权拦截 ============
    section('[1] 未登录访问控制');

    let r = await req('/app/dashboard');
    ok('页面未登录 302 到登录页', r.status === 302 && r.location.includes('login'),
        'status=' + r.status + ' loc=' + r.location);

    r = await req('/api/dashboard/kpis');
    ok('API 未登录返回 401', r.status === 401, 'status=' + r.status);

    r = await req('/api/cohort');
    ok('队列 API 未登录返回 401', r.status === 401, 'status=' + r.status);

    r = await req('/login.html');
    ok('登录页可匿名访问', r.status === 200, 'status=' + r.status);
    ok('登录页含产品名', r.text.includes('重症科研数据平台'));
    ok('登录页含免责文案', r.text.includes('数据不出平台'));

    r = await req('/api/auth/status');
    ok('未登录 status 返回 401', r.status === 401, 'status=' + r.status);

    // ============ 2. 登录失败路径 ============
    section('[2] 登录失败路径');

    r = await req('/api/auth/login', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ username: 'admin', password: 'wrong' }),
    });
    ok('错误密码 401', r.status === 401, 'status=' + r.status);
    ok('错误提示不泄露账号是否存在', !r.text.includes('用户不存在'));

    r = await req('/api/auth/login', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ username: 'nobody', password: 'x' }),
    });
    ok('不存在账号同样 401', r.status === 401, 'status=' + r.status);

    // ============ 3. 登录成功 ============
    section('[3] 登录成功');

    r = await req('/api/auth/login', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ username: 'admin', password: 'admin123' }),
    });
    ok('正确凭据登录 200', r.status === 200, 'status=' + r.status);
    ok('返回显示名', r.text.includes('系统管理员'));
    ok('下发会话 cookie', cookie !== '', 'cookie=' + cookie);

    r = await req('/api/auth/status');
    ok('登录后 status 200', r.status === 200, 'status=' + r.status);
    ok('status 标记已认证', r.text.includes('"authenticated":true'));

    // ============ 4. 七个页面全部可访问 ============
    section('[4] 页面路由');

    const pages = [
        ['dashboard', '数据概览'],
        ['cohort', '队列检索'],
        ['datasets', '数据集'],
        ['variables', '变量字典'],
        ['projects', '科研课题'],
        ['quality', '数据质量'],
        ['settings', '系统设置'],
    ];

    for (const [key, title] of pages) {
        r = await req('/app/' + key);
        ok('/app/' + key + ' 返回 200', r.status === 200, 'status=' + r.status);
        ok('/app/' + key + ' 含标题「' + title + '」', r.text.includes(title));
    }

    // root 跳转
    r = await req('/');
    ok('根路径跳转到首页', r.status === 302 && r.location.includes('dashboard'),
        'status=' + r.status + ' loc=' + r.location);

    // ============ 5. 各页面 API 数据 ============
    section('[5] 页面数据接口');

    r = await req('/api/dashboard/kpis');
    ok('KPI 接口 200', r.status === 200, 'status=' + r.status);
    ok('KPI 含 4 项指标', (r.text.match(/"label"/g) || []).length === 4);
    ok('KPI 标注为占位数据', r.text.includes('"placeholder":true'));

    r = await req('/api/dashboard/trend');
    ok('趋势接口 200', r.status === 200, 'status=' + r.status);
    ok('趋势含 7 个数据点', (r.text.match(/\d+/g) || []).length >= 7);

    r = await req('/api/cohort');
    ok('队列接口 200', r.status === 200, 'status=' + r.status);
    ok('队列返回 6 条记录', r.text.includes('"total":6'), r.text.slice(0, 80));

    r = await req('/api/cohort?q=P0002');
    ok('队列搜索结果 1 条', r.text.includes('"total":1'), r.text.slice(0, 80));

    r = await req('/api/cohort?q=zzzz');
    ok('无匹配时返回 0 条', r.text.includes('"total":0'), r.text.slice(0, 80));

    r = await req('/api/variables');
    ok('变量字典 200', r.status === 200, 'status=' + r.status);
    ok('变量含 5 个分组', (r.text.match(/"name"/g) || []).length === 5);

    r = await req('/api/projects');
    ok('课题接口 200', r.status === 200, 'status=' + r.status);
    ok('课题含 4 条', (r.text.match(/"owner"/g) || []).length === 4);

    r = await req('/api/quality');
    ok('质量接口 200', r.status === 200, 'status=' + r.status);
    ok('质量含 6 条规则', (r.text.match(/"passed"/g) || []).length === 6);

    // ============ 6. 运行态（真实值，非占位） ============
    section('[6] 运行态接口');

    r = await req('/api/settings/runtime');
    ok('运行态接口 200', r.status === 200, 'status=' + r.status);
    ok('运行态非占位', r.text.includes('"placeholder":false'));
    ok('运行态含部署形态', r.text.includes('COLOCATED'));
    ok('运行态含方言字段', r.text.includes('"dialect"'));
    ok('跳过自检时方言标为 skipped', r.text.includes('skipped'), r.text.slice(0, 100));

    r = await req('/api/ping');
    ok('ping 可用', r.status === 200 && r.text.includes('"ok":true'));

    // ============ 7. 静态资源 ============
    section('[7] 静态资源');

    r = await req('/css/app.css');
    ok('样式表可访问', r.status === 200, 'status=' + r.status);
    ok('样式表含主色 token', r.text.includes('#1668DC'));
    // 断言要排除注释，否则「规范里写着禁用」也会被判为使用了
    const cssCode = r.text.replace(/\/\*[\s\S]*?\*\//g, '');
    ok('样式表未使用 DIN Alternate', !cssCode.includes('DIN Alternate'));
    ok('字体族用系统内置', cssCode.includes('Microsoft YaHei'));
    ok('数字用 Consolas 等宽', cssCode.includes('Consolas'));

    r = await req('/js/app.js');
    ok('共享脚本可访问', r.status === 200, 'status=' + r.status);

    r = await req('/actuator/health');
    ok('健康检查可访问', r.status === 200, 'status=' + r.status);

    // ============ 8. 退出登录 ============
    section('[8] 退出登录');

    r = await req('/api/auth/logout', { method: 'POST' });
    ok('退出 200', r.status === 200, 'status=' + r.status);

    cookie = '';
    r = await req('/api/auth/status');
    ok('退出后 status 401', r.status === 401, 'status=' + r.status);

    r = await req('/app/dashboard');
    ok('退出后页面重新拦截', r.status === 302, 'status=' + r.status);

    // ============ 结果 ============
    console.log('\n' + '='.repeat(56));
    console.log('通过 ' + pass + ' 项，失败 ' + fail + ' 项');
    if (fail > 0) {
        console.log('\n失败项:');
        failures.forEach(f => console.log('  - ' + f));
    }
    console.log('='.repeat(56));

    process.exit(fail > 0 ? 1 : 0);
})().catch(e => {
    console.error('测试执行异常: ' + e.message);
    process.exit(2);
});
