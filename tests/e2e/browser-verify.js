/**
 * 真实浏览器验证：登录 → 逐个导航 7 个页面 → 检查渲染与无 JS 报错。
 * 通过 CDP 直连，复用已登录的会话。
 * 用法：node tests/e2e/browser-verify.js [baseUrl]，默认 http://127.0.0.1:2010
 */

const { spawn } = require('child_process');
const fs = require('fs');

const AB = 'C:\\Users\\11515\\AppData\\Roaming\\npm\\agent-browser.cmd';
const BASE = process.argv[2] || 'http://127.0.0.1:2010';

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

    await run(['fill', refs.user, 'admin']);
    await run(['fill', refs.pwd, 'zing@123']);
    await run(['click', refs.btn]);
    await new Promise(res => setTimeout(res, 2500));

    // 2. 登录后落在首页
    console.log('\n[2] 登录后首页');
    r = await run(['read']);
    ok('登录后进入数据概览', r.out.includes('数据概览'), r.out.slice(0, 80));
    ok('显示用户身份', r.out.includes('系统管理员'));
    ok('显示演示数据标识', r.out.includes('演示数据'));
    ok('KPI 出现「在研课题」', r.out.includes('在研课题'));
    ok('KPI 出现「ICU 停留数」', r.out.includes('ICU 停留数'));

    // 3. 逐个页面导航
    console.log('\n[3] 逐页导航');
    const pages = [
        ['cohort', ['队列检索', '患者号', '主要诊断']],
        ['datasets', ['数据集', '落地层', '研究层']],
        ['variables', ['变量字典', '人口学', '生命体征']],
        ['projects', ['科研课题', '脓毒症', '已结题']],
        ['quality', ['数据质量', '主键唯一性', '重复记录检测']],
        ['settings', ['系统设置', '部署形态', '数据库方言']],
    ];

    for (const [key, expects] of pages) {
        r = await run(['open', BASE + '/app/' + key], 20000);
        const txt = await run(['read'], 20000);
        const body = txt.out;

        ok('/app/' + key + ' 打开成功', /✓|http/.test(r.out), r.out.slice(0, 50));
        for (const e of expects) {
            ok('/app/' + key + ' 含「' + e + '」', body.includes(e));
        }
        // 页面不应落回登录页（说明鉴权状态保持）
        ok('/app/' + key + ' 未掉回登录页', !body.includes('Critical Care Research Platform'));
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
    ok('显示方言跳过标识', /skipped|已跳过/.test(r.out), r.out.slice(0, 120));
    ok('显示运行时长', /已运行/.test(r.out));

    console.log('\n' + '='.repeat(56));
    console.log('通过 ' + pass + ' 项，失败 ' + fail + ' 项');
    if (fail) { console.log('\n失败项:'); failures.forEach(f => console.log('  - ' + f)); }
    console.log('='.repeat(56));

    await run(['close']);
    process.exit(fail > 0 ? 1 : 0);
})();
