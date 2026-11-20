/**
 * 真实浏览器验证：登录 → 逐个导航 8 个页面 → 检查渲染与无 JS 报错。
 * 通过 CDP 直连，复用已登录的会话。
 * 用法：node tests/e2e/browser-verify.js [baseUrl]，默认 http://127.0.0.1:2010
 */

const { spawn } = require('child_process');
const fs = require('fs');

const AB = 'C:\\Users\\11515\\AppData\\Roaming\\npm\\agent-browser.cmd';
const BASE = process.argv[2] || 'http://127.0.0.1:2010';
// 与 e2e-test.js 同一口径：部署时用 CCR_ADMIN_PASS 改过口令后，
// 用 CCR_TEST_PASS 指向同一个值（默认值来自 013_sys_user.sql 的初始 INSERT）。
const TEST_USER = process.env.CCR_TEST_USER || 'admin';
const TEST_PASS = process.env.CCR_TEST_PASS || 'zing@123';

function run(args, timeoutMs = 25000) {
    return new Promise((resolve) => {
        const p = spawn(AB, args, { shell: true, windowsHide: true });
        let out = '', err = '';
        p.stdout.on('data', d => out += d.toString());
        p.stderr.on('data', d => err += d.toString());
        const t = setTimeout(() => { try { p.kill(); } catch (e) { } resolve({ out, err, timeout: true }); }, timeoutMs);
        p.on('close', () => { clearTimeout(t); resolve({ out, err, timeout: false }); });
    });
}

(async function main() {
    let pass = 0, fail = 0;
    const failures = [];
    function ok(name, cond, detail) {
        if (cond) { pass++; console.log('  PASS  ' + name); }
        else { fail++; failures.push(name + (detail ? ' → ' + detail : '')); console.log('  FAIL  ' + name + (detail ? ' → ' + detail : '')); }
    }

    console.log('浏览器验证: ' + BASE);

    // 1. 登录
    console.log('\n[1] 登录流程');
    let r = await run(['open', BASE + '/login.html']);
    ok('打开登录页', /登录|重症/.test(r.out), r.out.slice(0, 60));

    r = await run(['snapshot', '-i']);
    const refs = {};
    r.out.split(/\r?\n/).forEach(line => {
        if (line.includes('textbox') && line.includes('账号')) refs.user = (line.match(/ref=(e\d+)/) || [])[1];
        if (line.includes('textbox') && line.includes('密码')) refs.pwd = (line.match(/ref=(e\d+)/) || [])[1];
        if (line.includes('button') && line.includes('登')) refs.btn = (line.match(/ref=(e\d+)/) || [])[1];
    });
    ok('找到账号输入框', !!refs.user, JSON.stringify(refs));
    ok('找到密码输入框', !!refs.pwd);
    ok('找到登录按钮', !!refs.btn);

    if (!refs.user || !refs.pwd || !refs.btn) {
        console.log('关键元素缺失，终止');
        process.exit(1);
    }

    await run(['fill', refs.user, TEST_USER]);
    await run(['fill', refs.pwd, TEST_PASS]);
    await run(['click', refs.btn]);
    await new Promise(res => setTimeout(res, 2500));

    // 2. 登录后落在首页
    console.log('\n[2] 登录后首页');

    // 首页的度量带由 fetch('/api/dashboard/kpis') 异步填充，而真实库那几条
    // 聚合查询要跑一两秒。固定等 2.5s 后再读，等于把断言押在"查询一定够快"上：
    // 慢一点就读到空容器，报「实测 0 项」，而页面其实完全正常。
    // 故改为轮询等数据出现，最多 15s。
    r = null;
    for (let i = 0; i < 15; i++) {
        r = await run(['read']);
        if (/\d[\d,]*(例|条)/.test(r.out) || r.out.includes('演示数据')) break;
        await new Promise(res => setTimeout(res, 1000));
    }
    ok('登录后进入数据概览', r.out.includes('数据概览'), r.out.slice(0, 80));
    ok('显示用户身份', r.out.includes('系统管理员'));
    // 「演示数据」提示条只在后端 placeholder=true 时渲染。真实库接通后它本就不该出现，
    // 写死 in­cludes('演示数据') 会让「接上真库」这件事反过来被记成失败。
    // 改为检查两种状态之一：要么有演示标识，要么 KPI 带量词单位（真数据才有 unit）。
    ok('首页数据状态可识别（演示标识或真实量词）',
        r.out.includes('演示数据') || /例|条/.test(r.out));
    // 度量项名称由后端给出，写死「在研课题 / ICU 停留数」等于把断言绑在某一版数据上。
    // 改为验证度量带的骨架：至少有 4 个度量项，且每项后面跟一个量词。
    //
    // 正则不能锚在行首：agent-browser 的 read 会把相邻节点压成同一行
    // （"ICU 停留 | 6,623例 | 去重患者…"），锚 \n 时一条都匹配不到，
    // 明明页面正常却报「实测 0 项」。改为只认 "数字紧接量词" 这个形状，
    // 不管它落在行首还是行中。
    const kpiCells = (r.out.match(/\d[\d,.]*[万亿]?例|\d[\d,.]*[万亿]?条/g) || []).length;
    ok('KPI 至少 4 项', kpiCells >= 4, '实测 ' + kpiCells + ' 项');
    ok('KPI 数值带量词单位', kpiCells >= 4);

    // 3. 逐个页面导航
    // 期望文本只取「页面骨架里的固定文案」，不取后端返回的数据内容。
    // 上一版用「人口学 / 落地层 / 主键唯一性 / 重复记录检测」当期望值，
    // 这些都由 API 返回、页面里只留空容器 —— 一旦数据变了或接口未就绪，
    // 导航就会误报失败，而页面本身是好的。
    console.log('\n[3] 逐页导航');
    const pages = [
        ['dashboard', ['数据概览', '入 ICU 人次']],
        ['cohort', ['队列检索', '纳排']],
        ['datasets', ['数据集', '分层']],
        ['variables', ['变量字典', '变量清单']],
        ['projects', ['科研课题', '课题清单']],
        ['baseline', ['基线表', '整体']],
        ['charts', ['科研图表', '停留时长']],
        ['visualize', ['自助绘图', '图型与字段']],
        ['etl', ['ETL 任务']],
        ['quality', ['数据质量', '规则明细']],
        ['pack', ['研究包', '出包']],
        ['settings', ['系统设置', '部署约束']],
    ];

    for (const [key, expects] of pages) {
        r = await run(['open', BASE + '/app/' + key], 20000);
        const txt = await run(['read'], 20000);
        const body = txt.out;

        ok('/app/' + key + ' 打开成功', /✓|http/.test(r.out), r.out.slice(0, 50));
        for (const e of expects) {
            ok('/app/' + key + ' 含「' + e + '」', body.includes(e));
        }
        // 页面不应落回登录页（说明鉴权状态保持）。
        // 用登录页独有元素判断，不要用英文副标题 —— 后者曾叫
        // "Critical Care Research Platform"，实际是 "CCR Platform"，
        // 拿它当指纹会在改文案时误报。
        ok('/app/' + key + ' 未掉回登录页', !body.includes('数据不出平台'));
    }

    // 4. 浏览器控制台错误
    console.log('\n[4] 控制台错误');
    r = await run(['console'], 15000);
    const hasError = /error|Error|Uncaught/.test(r.out) && !/0 errors?/i.test(r.out);
    ok('无 JS 运行时错误', !hasError, r.out.slice(0, 200));

    // 5. 设置页必须显示真实运行态
    console.log('\n[5] 设置页真实数据');
    r = await run(['read'], 20000);
    ok('显示部署形态值', /COLOCATED|同机部署/.test(r.out), r.out.slice(0, 120));
    // 方言有三种可能：连库时是 mysql/dm，演示模式下是 skipped，
    // 连不上库时是 unknown。断言「出现任一真实值」而不是钉死 skipped ——
    // 钉死会让「连库成功」这一更好状态反而被判失败。
    ok('显示数据库方言（mysql/dm/skipped 任一）',
        /mysql|dm|达梦|skipped|已跳过/i.test(r.out), r.out.slice(0, 120));
    ok('显示运行时长', /已运行/.test(r.out));

    console.log('\n' + '='.repeat(56));
    console.log('通过 ' + pass + ' 项，失败 ' + fail + ' 项');
    if (fail) { console.log('\n失败项:'); failures.forEach(f => console.log('  - ' + f)); }
    console.log('='.repeat(56));

    await run(['close']);
    process.exit(fail > 0 ? 1 : 0);
})();
