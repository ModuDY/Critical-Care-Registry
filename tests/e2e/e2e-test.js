/**
 * 端到端流程测试：登录 → 各页面 → 鉴权拦截 → 退出。
 *
 * 用 Node 原生 fetch + 手工维护 cookie，不引第三方依赖。
 * 断言方式：HTTP 状态码 + 响应结构，不只看「端口通」。
 *
 * 用法：node tests/e2e/e2e-test.js [baseUrl]，默认 http://127.0.0.1:2003
 *
 * ────────────────────────────────────────────────────────────
 * 【本文件的断言原则：只断结构，不断数量】
 *
 * 上一版把「KPI 4 项」「趋势 7 个点」「队列 6 条」「课题 4 条」
 * 当断言写死，它对应的是早期「演示模式」的硬编码数据。
 * 后来数据源改成真实库（9 项度量、24 个月趋势、真实行数），
 * 这份测试整体失效 —— 跑起来 22 通过 / 39 失败，而代码是好的。
 *
 * 教训：数据量会随装载进度变化，把它写进断言，等于每次 ETL 都要改测试。
 * 因此这里改为断言「字段存在 / 类型正确 / 内部自洽」，例如：
 *   ✓ KPI 每项都带 label、value 与 unit（不断言几项）
 *   ✓ 趋势的 labels 与 values 等长（不断言几个月）
 *   ✓ 队列的 total ≥ returned，且 rows.length ≤ limit（不断言几条）
 *   ✓ 漏斗末步剩余 == 队列 total（这是代码里承诺的自洽关系）
 * 这些关系在任何数据量下都必须成立，数据变了测试不该红。
 *
 * 【前置条件】必须连上真实库（主机与端口见 config/application.yml 的
 * datasources.research.url，需 VPN）。
 * 跳过连库的「演示模式」下，本文件会大面积失败 —— 那不是缺陷，
 * 是环境不满足。若只想验证页面与样式，跑 e2e-dom-test.js。
 * ────────────────────────────────────────────────────────────
 */

const BASE = process.argv[2] || 'http://127.0.0.1:2003';

// 初始管理员，见 deploy/sql/mysql/013_sys_user.sql（admin / zing@123）
const USER = process.env.CCR_TEST_USER || 'admin';
const PASS = process.env.CCR_TEST_PASS || 'zing@123';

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

/** 解析 JSON，失败时返回 null（断言里要的是「能不能解析」，不该让脚本崩） */
function json(text) {
    try { return JSON.parse(text); } catch (e) { return null; }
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
    ok('页面未登录 302 到登录页', r.status === 302 && (r.location || '').includes('login'),
        'status=' + r.status + ' loc=' + r.location);

    r = await req('/api/dashboard/kpis');
    ok('KPI 接口未登录 401', r.status === 401, 'status=' + r.status);

    r = await req('/api/cohort');
    ok('队列接口未登录 401', r.status === 401, 'status=' + r.status);

    // 逐个接口确认拦截，而不是只抽查两个 —— 漏掉的接口往往就是最容易忘的那个
    for (const api of ['/api/dashboard/trend', '/api/variables', '/api/projects',
                       '/api/quality', '/api/datasets', '/api/etl/tasks', '/api/settings/runtime']) {
        r = await req(api);
        ok(api + ' 未登录 401', r.status === 401, 'status=' + r.status);
    }

    r = await req('/login.html');
    ok('登录页可匿名访问', r.status === 200, 'status=' + r.status);
    ok('登录页含产品名', r.text.includes('重症医学科研数据平台'),
        '登录页封面主标题应为产品名');

    r = await req('/api/auth/status');
    ok('未登录 status 返回 401', r.status === 401, 'status=' + r.status);

    // ============ 2. 登录失败路径 ============
    section('[2] 登录失败路径');

    r = await req('/api/auth/login', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ username: USER, password: 'wrong' }),
    });
    ok('错误密码 401', r.status === 401, 'status=' + r.status);
    // 不区分「用户不存在」与「密码错误」，否则可枚举账号
    ok('错误提示不泄露账号是否存在', !r.text.includes('用户不存在'), r.text.slice(0, 60));

    r = await req('/api/auth/login', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ username: 'nobody_' + Date.now(), password: 'x' }),
    });
    ok('不存在账号同样 401', r.status === 401, 'status=' + r.status);

    // ============ 3. 登录成功 ============
    section('[3] 登录成功');

    r = await req('/api/auth/login', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ username: USER, password: PASS }),
    });
    ok('正确凭据登录 200', r.status === 200, 'status=' + r.status);
    if (r.status !== 200) {
        // 登录不通后面全是噪声，直接给出可行动的原因
        console.log('  提示: 登录失败。确认库已初始化（013_sys_user.sql）且账号口令为 '
            + USER + ' / ' + PASS + '（可用 CCR_TEST_USER / CCR_TEST_PASS 覆盖）');
    }
    const loginBody = json(r.text);
    ok('登录返回用户名', loginBody && typeof loginBody.username === 'string');
    ok('登录返回显示名', loginBody && typeof loginBody.displayName === 'string');
    ok('下发会话 cookie', cookie !== '', 'cookie 为空');

    r = await req('/api/auth/status');
    ok('登录后 status 200', r.status === 200, 'status=' + r.status);
    const st = json(r.text);
    ok('status 标记已认证', st && st.authenticated === true);

    // ============ 4. 八个页面全部可访问 ============
    section('[4] 页面路由');

    const pages = [
        ['dashboard', '数据概览'],
        ['cohort', '队列检索'],
        ['datasets', '数据集'],
        ['variables', '变量字典'],
        ['projects', '科研课题'],
        ['etl', 'ETL 任务'],
        ['quality', '数据质量'],
        ['settings', '系统设置'],
    ];

    for (const [key, title] of pages) {
        r = await req('/app/' + key);
        ok('/app/' + key + ' 返回 200', r.status === 200, 'status=' + r.status);
        ok('/app/' + key + ' 含标题「' + title + '」', r.text.includes(title));
    }

    r = await req('/');
    ok('根路径跳转到首页', r.status === 302 && (r.location || '').includes('dashboard'),
        'status=' + r.status + ' loc=' + r.location);

    // ============ 5. 各页面 API：结构 + 自洽，不断数量 ============
    section('[5] 页面数据接口');

    // ---- KPI：每项都必须带单位 ----
    // 单位字段曾名 icon，前端据此丢弃，导致九个数字全无单位。
    // 这条断言守住「unit 必须在」这一契约。
    r = await req('/api/dashboard/kpis');
    ok('KPI 接口 200', r.status === 200, 'status=' + r.status);
    const k = json(r.text);
    ok('KPI 返回 items 数组', k && Array.isArray(k.items));
    ok('KPI 标注 placeholder=false', k && k.placeholder === false,
        '真实库不应标为占位数据');
    if (k && Array.isArray(k.items) && k.items.length) {
        const noUnit = k.items.filter(it => typeof it.unit !== 'string' || !it.unit);
        ok('KPI 每项都带单位 unit', noUnit.length === 0,
            '缺单位的项: ' + noUnit.map(it => it.label).join(' / '));
        const noLabel = k.items.filter(it => typeof it.label !== 'string' || !it.label);
        ok('KPI 每项都带 label', noLabel.length === 0);
        const noValue = k.items.filter(it => it.value == null || it.value === '');
        ok('KPI 每项都有 value', noValue.length === 0,
            '空值项: ' + noValue.map(it => it.label).join(' / '));
        ok('KPI 不再返回已废弃的 iconClass',
            !k.items.some(it => it.iconClass !== undefined));
    } else {
        ok('KPI 至少返回一项', false, 'items 为空或不可解析：' + r.text.slice(0, 80));
    }

    // ---- 趋势：labels 与 values 必须等长 ----
    r = await req('/api/dashboard/trend');
    ok('趋势接口 200', r.status === 200, 'status=' + r.status);
    const tr = json(r.text);
    ok('趋势返回 labels 与 values',
        tr && Array.isArray(tr.labels) && Array.isArray(tr.values));
    ok('趋势 labels 与 values 等长',
        tr && Array.isArray(tr.labels) && tr.labels.length === tr.values.length,
        tr ? ('labels=' + tr.labels.length + ' values=' + tr.values.length) : '');
    // 跨月聚合的月份必须是 YYYY-MM，否则前端按字符串排序会乱
    ok('趋势月份形如 YYYY-MM',
        tr && Array.isArray(tr.labels) && tr.labels.every(y => /^\d{4}-\d{2}$/.test(y)),
        tr && tr.labels ? ('异常标签: ' + tr.labels.filter(y => !/^\d{4}-\d{2}$/.test(y)).join(',')) : '');

    // ---- 队列：total ≥ returned，且 rows 不超 limit ----
    r = await req('/api/cohort');
    ok('队列接口 200', r.status === 200, 'status=' + r.status);
    const cq = json(r.text);
    ok('队列返回 rows / total / returned / limit',
        cq && Array.isArray(cq.rows) && typeof cq.total === 'number'
            && typeof cq.returned === 'number' && typeof cq.limit === 'number');
    ok('队列 total ≥ returned（分页时必然不等）', cq && cq.total >= cq.returned,
        cq ? ('total=' + cq.total + ' returned=' + cq.returned) : '');
    ok('队列 returned 等于 rows 实际长度', cq && cq.returned === cq.rows.length,
        cq ? ('returned=' + cq.returned + ' rows=' + cq.rows.length) : '');
    ok('队列返回行数不超 limit', cq && cq.rows.length <= cq.limit,
        cq ? ('rows=' + cq.rows.length + ' limit=' + cq.limit) : '');

    // 无匹配关键词必须干净返回 0，而不是 500
    r = await req('/api/cohort?q=__no_such_patient_' + Date.now());
    const cq0 = json(r.text);
    ok('无匹配关键词返回 0 条', r.status === 200 && cq0 && cq0.total === 0,
        'status=' + r.status + ' ' + r.text.slice(0, 60));

    // 非法筛选条件必须 400，不能静默忽略
    // （静默忽略会让用户看到「筛了但好像没生效」，而结果页上完全看不出来）
    r = await req('/api/cohort?filter=' + encodeURIComponent('{"ageMin":"abc"}'));
    ok('非法筛选条件返回 400', r.status === 400, 'status=' + r.status);

    // ---- 漏斗：finalCount 必须等于队列 total ----
    // 这是代码里明确承诺的关系（两者共用 CohortFilterSql.compileSteps）。
    // 若两处各写一遍条件，这个等式会在某个条件上悄悄失效。
    r = await req('/api/cohort/funnel');
    ok('漏斗接口 200', r.status === 200, 'status=' + r.status);
    const fn = json(r.text);
    ok('漏斗返回 steps 与 finalCount',
        fn && Array.isArray(fn.steps) && typeof fn.finalCount === 'number',
        fn ? ('keys=' + Object.keys(fn).join(',')) : '不可解析');
    if (fn && Array.isArray(fn.steps) && fn.steps.length) {
        ok('漏斗每步都有 label / remaining / excluded', fn.steps.every(s =>
            typeof s.label === 'string' && typeof s.remaining === 'number'
                && typeof s.excluded === 'number'));
        // 逐级递减：remaining 必须单调不增，否则「排除」算反了
        const notMono = fn.steps.filter((s, i) =>
            i > 0 && s.remaining > fn.steps[i - 1].remaining);
        ok('漏斗 remaining 逐级不增', notMono.length === 0,
            '异常步: ' + notMono.map(s => s.label).join(' / '));
        // 末步 remaining 必然等于 finalCount
        ok('漏斗末步 remaining == finalCount',
            fn.steps[fn.steps.length - 1].remaining === fn.finalCount,
            'last=' + fn.steps[fn.steps.length - 1].remaining + ' finalCount=' + fn.finalCount);
    }
    // 后端自己算的一致性标志，比外部猜更可信
    ok('漏斗标记 consistent（总数−各步排除=剩余）', fn && fn.consistent === true,
        fn ? ('inconsistencies=' + JSON.stringify(fn.inconsistencies || [])) : '');

    r = await req('/api/cohort');
    const cqSame = json(r.text);
    ok('漏斗 finalCount == 队列 total',
        fn && cqSame && fn.finalCount === cqSame.total,
        fn && cqSame ? ('funnel=' + fn.finalCount + ' cohort=' + cqSame.total) : '不可解析');

    // ---- 变量字典：groups 数组 + 每组有模块名 ----
    r = await req('/api/variables');
    ok('变量字典 200', r.status === 200, 'status=' + r.status);
    const vr = json(r.text);
    ok('变量字典返回 groups 数组', vr && Array.isArray(vr.groups));
    if (vr && Array.isArray(vr.groups) && vr.groups.length) {
        ok('每个变量组都有模块名', vr.groups.every(g => typeof g.module === 'string' && g.module),
            '缺模块名: ' + JSON.stringify(vr.groups.filter(g => !g.module).slice(0, 2)));
        ok('变量组非空（每组至少一个变量）', vr.groups.every(g =>
            Array.isArray(g.items) && g.items.length > 0),
            '空组: ' + vr.groups.filter(g => !Array.isArray(g.items) || !g.items.length)
                .map(g => g.module).join(' / '));
    }

    // ---- 课题：total 与 rows 自洽（不分页时必须相等） ----
    r = await req('/api/projects');
    ok('课题接口 200', r.status === 200, 'status=' + r.status);
    const pr = json(r.text);
    ok('课题返回 rows / total / byStatus',
        pr && Array.isArray(pr.rows) && typeof pr.total === 'number' && pr.byStatus);
    ok('课题 total 等于 rows 长度（本接口不分页）',
        pr && pr.total === pr.rows.length,
        pr ? ('total=' + pr.total + ' rows=' + pr.rows.length) : '');
    // byStatus 的键由实际状态值动态构造（active/closed/paused 取决于数据），
    // 因此不断言固定键名，只断言「分项之和 == total」这个自洽关系 ——
    // 度量带上的三个数加起来必须等于总数，否则页面上就是三个互相矛盾的数。
    ok('课题 byStatus 各分项之和 == total',
        pr && pr.byStatus
            && Object.values(pr.byStatus).reduce((a, b) => a + b, 0) === pr.total,
        pr && pr.byStatus
            ? (JSON.stringify(pr.byStatus) + ' vs total=' + pr.total) : '');

    // ---- 质量：每条规则 passed/failed 为正数或零 ----
    r = await req('/api/quality');
    ok('质量接口 200', r.status === 200, 'status=' + r.status);
    const qr = json(r.text);
    ok('质量返回 rules 数组', qr && Array.isArray(qr.rules));
    if (qr && Array.isArray(qr.rules) && qr.rules.length) {
        ok('每条规则都有名称与通过/失败数', qr.rules.every(x =>
            typeof x.name === 'string' && typeof x.passed === 'number'
                && typeof x.failed === 'number'));
        ok('质量规则数不为零', qr.rules.length > 0, 'rules=' + qr.rules.length);
    }

    // ---- 数据集：分层结构完整 ----
    r = await req('/api/datasets');
    ok('数据集接口 200', r.status === 200, 'status=' + r.status);
    const dr = json(r.text);
    ok('数据集返回 layers', dr && Array.isArray(dr.layers));
    if (dr && Array.isArray(dr.layers) && dr.layers.length) {
        ok('每层都有前缀与表数', dr.layers.every(l =>
            typeof l.prefix === 'string' && typeof l.tableCount === 'number'),
            '异常层: ' + JSON.stringify(dr.layers.filter(l =>
                typeof l.prefix !== 'string' || typeof l.tableCount !== 'number').slice(0, 2)));
    }

    // ---- ETL：任务状态分布自洽 ----
    r = await req('/api/etl/tasks');
    ok('ETL 接口 200', r.status === 200, 'status=' + r.status);
    const er = json(r.text);
    ok('ETL 返回 rows 与 byStatus',
        er && Array.isArray(er.rows) && er.byStatus);
    ok('ETL 返回调度线程状态', er && typeof er.schedulerAlive === 'boolean');

    // ============ 6. 运行态 ============
    section('[6] 运行态接口');

    r = await req('/api/settings/runtime');
    ok('运行态接口 200', r.status === 200, 'status=' + r.status);
    const rt = json(r.text);
    ok('运行态标注 placeholder=false', rt && rt.placeholder === false);
    ok('运行态含部署形态 mode', rt && typeof rt.mode === 'string' && rt.mode.length > 0);
    ok('运行态含方言 dialect', rt && typeof rt.dialect === 'string' && rt.dialect.length > 0,
        rt ? ('dialect=' + rt.dialect) : '');
    ok('运行态 uptimeSeconds 为非负数',
        rt && typeof rt.uptimeSeconds === 'number' && rt.uptimeSeconds >= 0);
    ok('运行态 activeSessions ≥ 1（含本测试会话）',
        rt && rt.activeSessions >= 1, rt ? ('sessions=' + rt.activeSessions) : '');

    r = await req('/api/ping');
    ok('ping 可用', r.status === 200 && r.text.includes('"ok":true'), 'status=' + r.status);

    // ============ 7. 静态资源 ============
    section('[7] 静态资源');

    r = await req('/css/app.css');
    ok('样式表可访问', r.status === 200, 'status=' + r.status);
    // 断言要排除注释，否则「规范里写着禁用」也会被判为使用了
    const cssCode = r.text.replace(/\/\*[\s\S]*?\*\//g, '');
    ok('样式表含主色墨蓝 #1B3A5C', cssCode.includes('#1B3A5C'),
        '主色应为 v4.0 的墨蓝');
    ok('样式表已弃用 v3.1 亮蓝 #1668DC', !cssCode.toUpperCase().includes('1668DC'));
    ok('字体族用系统内置', cssCode.includes('Microsoft YaHei'));
    ok('数字用 Consolas 等宽', cssCode.includes('Consolas'));
    // 内网硬约束：不许加载外部字体/CDN
    ok('无外链字体或 CDN', !/@import\s+url|https?:\/\//.test(cssCode),
        '内网部署不允许任何外部资源');

    r = await req('/js/app.js');
    ok('共享脚本可访问', r.status === 200, 'status=' + r.status);
    ok('共享脚本含统一度量带入口', r.text.includes('renderKpiBand'));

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

    r = await req('/api/dashboard/kpis');
    ok('退出后接口重新拦截', r.status === 401, 'status=' + r.status);

    // ============ 结果 ============
    console.log('\n' + '='.repeat(56));
    console.log('通过 ' + pass + ' 项，失败 ' + fail + ' 项');
    if (fail > 0) {
        console.log('\n失败项:');
        failures.forEach(f => console.log('  - ' + f));
        console.log('\n若大面积失败，先确认两件事：');
        console.log('  1) 是否连上真实库（地址见 config/application.yml 的 datasources.research.url，需 VPN）');
        console.log('  2) 账号口令是否为 ' + USER + ' / ' + PASS
            + '（可用 CCR_TEST_USER / CCR_TEST_PASS 覆盖）');
    }
    console.log('='.repeat(56));

    process.exit(fail > 0 ? 1 : 0);
})().catch(e => {
    console.error('测试执行异常: ' + e.message);
    process.exit(2);
});
