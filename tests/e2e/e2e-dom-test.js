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
// 仓库根。断言需要读 Java 源码（校验前后端字段契约）时用。
const ROOT = path.resolve(__dirname, '../..');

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
        // dashboard 的图表容器是 canvas#trendChart，挂载点按实际 DOM 断言；
        // 旧断言里的 'chart'/'axis' 是 v3.1 模板的残留（那两条 id 从未存在过）
        'dashboard.html': ['kpis', 'trendChart', 'greet'],
        // cohort 的筛选表单 id 是 filterForm（旧断言写的是 searchForm）
        'cohort.html': ['filterForm', 'tableSlot', 'total', 'funnelSlot'],
        'datasets.html': ['layerSlot', 'dsSlot'],
        'variables.html': ['groupSlot', 'kpis'],
        'projects.html': ['tableSlot', 'kpis'],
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

    // ---------- 5. 视觉规范符合（v4.0「墨蓝学术」） ----------
    section('[5] 视觉规范符合');

    const css = fs.readFileSync(path.join(STATIC, 'css/app.css'), 'utf8');
    const cssCode = css.replace(/\/\*[\s\S]*?\*\//g, '');

    // 主题令牌。v4.0 的主色是墨蓝 #1B3A5C，不再是 v3.1 的亮蓝 #1668DC：
    // 亮蓝铺满全站会让所有交互同等显眼，反而没有重点。
    ok('主色为墨蓝 #1B3A5C', cssCode.includes('#1B3A5C'));
    ok('强调色为古铜 #9A7B3F', cssCode.includes('#9A7B3F'));
    ok('使用系统字体栈', cssCode.includes('Microsoft YaHei'));
    ok('标题用衬线族', cssCode.includes('--serif:'));
    ok('数字用 Consolas', cssCode.includes('Consolas'));
    ok('未使用外部字体/CDN', !cssCode.includes('@import') && !cssCode.includes('fonts.googleapis') && !cssCode.includes('cdn.'));
    ok('青字用 teal-deep', cssCode.includes('#0E4A47'));
    ok('必读说明用 sub', /--sub:\s*#59697B/.test(cssCode));

    // 旧主题的亮蓝不得回流：它曾同时用于导航/按钮/链接/图标/图表，
    // 是全站"AI 味"的主要来源之一。
    ok('不再使用 v3.1 亮蓝 #1668DC', !cssCode.toUpperCase().includes('1668DC'));

    // muted 按规范应存在（占位符/时间戳），但不得用于必读说明类
    // 判定方式：找到所有使用 var(--muted) 的声明块，确认其选择器不属于必读文本类
    ok('定义了 muted token', /--muted:\s*#93A0AE/.test(cssCode));
    const mutedUses = [];
    const reMuted = /([^{}]*)\{[^{}]*var\(--muted\)[^{}]*\}/g;
    let mm;
    while ((mm = reMuted.exec(cssCode))) mutedUses.push(mm[1].trim());
    // 必读说明的容器不应使用 muted。注意 .empty 内的 .t/.d 是必读文案，
    // 但 .empty .icon 是纯装饰图标，用 muted 合规，故需排除 .icon 这类装饰选择器。
    const badMuted = mutedUses.filter(sel => {
        if (/(\.icon|\.ico|\.dot|\.bar|\.dash)/.test(sel)) return false;  // 装饰/占位，允许
        return /(login-sub|login-foot|page-desc|\.empty\s\.d|th\b|field label|side-user)/.test(sel);
    });
    ok('muted 未用于必读说明', badMuted.length === 0, '违规选择器: ' + badMuted.join(' | '));

    // 字号阶梯：登录封面 42px、页面标题 28px、KPI 数值 30px
    ok('登录封面 42px', cssCode.includes('font-size: 42px'));
    ok('页面标题 28px', cssCode.includes('font-size: 28px'));
    ok('KPI 数值 30px', cssCode.includes('font-size: 30px'));

    // 中文界面不得使用"大写 + 宽字距"的英文标签体例：
    // 中文没有大写形态，加宽字距只会把词拆散。
    // 唯一的例外是侧栏的品牌西文副标题（CCR PLATFORM），那是拉丁缩写，
    // 大写是正确的写法；因此只允许 .side-brand .name span 这一处。
    ok('无大写化标签', !cssCode.includes('text-transform: uppercase') ||
        (cssCode.match(/text-transform:\s*uppercase/g) || []).length === 1);

    // 内容区不用阴影（阴影只留给弹层），也不铺灰底
    ok('主区底色为白纸', /--paper:\s*#FFFFFF/.test(cssCode));

    // ---------- v4.0 的三条结构性硬约束 ----------
    // 这三条是"墨蓝学术"与 v3.1「临床白」的分界线。任何一条被改回去，
    // 八个页面会立刻退化成同一套卡片模板（规范 §1 / §6.3 / §6.5 / §12）。

    // 1) 分节不再包盒子：.card 必须是透明底 + 1px 顶线 + 无圆角
    const cardBlock = (cssCode.match(/\.card\s*\{[^}]*\}/g) || []).join('\n');
    ok('.card 不画盒子（透明底）', /background:\s*transparent/.test(cardBlock),
        '分节被加回白底，即退回 v3.1 卡片语言');
    ok('.card 无圆角', /border-radius:\s*0/.test(cardBlock));
    ok('.card 用顶线分节', /border-top:\s*1px\s+solid/.test(cardBlock));

    // 2) 度量带不用彩色图标块：.kpi .ico 必须被隐藏
    ok('度量带隐藏图标块', /\.kpi\s\.ico\s*\{\s*display:\s*none/.test(cssCode.replace(/\s+/g, ' '))
        || /\.kpi\s+\.ico\s*\{\s*display:\s*none/.test(cssCode),
        'v3.1 的 40×40 彩色单字方块不得回归');
    const kpiBlock = (cssCode.match(/\.kpi\s*\{[^}]*\}/g) || []).join('\n');
    // 允许显式写 box-shadow: none（用于把继承/旧值清零），禁止任何实值阴影
    ok('度量带无实值阴影', !/box-shadow:\s*(?!none)[^;]+/.test(kpiBlock.replace(/box-shadow:\s*none/g, '')),
        '内容区不得出现阴影，白卡观感的阴影是 v3.1 特征');

    // 3) 状态标记为「点 + 深色字」，不是彩底药丸：.tag 必须无背景色
    const tagBlock = (cssCode.match(/\.tag\s*\{[^}]*\}/g) || []).join('\n');
    ok('状态标记无彩底', /background:\s*none/.test(tagBlock), '彩底药丸不得回归');
    ok('状态标记用圆点', /\.tag::before/.test(cssCode) && /border-radius:\s*50%/.test(cssCode));

    // ---------- v4.0 补充：铜色文字与图形分档 ----------
    // --brass #9A7B3F 在白纸只有 3.98:1，不足以承载 11px 文字。
    ok('铜色文字另设达标档', /--brass-text:\s*#8F7238/.test(cssCode));
    const brassTextUses = [];
    const reBrass = /([^{}]*)\{[^{}]*color:\s*var\(--brass\)[^{}]*\}/g;
    let bm;
    while ((bm = reBrass.exec(cssCode))) brassTextUses.push(bm[1].trim());
    ok('--brass 未用作文字色', brassTextUses.length === 0,
        '应改用 --brass-text，违规选择器: ' + brassTextUses.join(' | '));

    // ---------- 字号阶梯：规范 §3.2 与代码必须逐值一致 ----------
    // 规范写了"只允许 N 个取值"，就必须能被机器核对。过去 v3.1 文档声称
    // 八级、代码实际有十七个值，规范因此失去约束力。
    const SPEC_SIZES = [9, 11, 11.5, 12, 12.5, 13, 13.5, 14, 15, 16, 17,
                        19, 23, 24, 26, 28, 30, 42];
    const used = new Set();
    cssCode.replace(/font-size:\s*([0-9.]+)px/g, (_, v) => used.add(Number(v)));
    for (const f of ['cohort', 'datasets', 'variables', 'projects', 'etl', 'quality', 'settings', 'dashboard']) {
        const h = fs.readFileSync(path.join(STATIC, 'app/' + f + '.html'), 'utf8');
        h.replace(/font-size:\s*([0-9.]+)px/g, (_, v) => used.add(Number(v)));
    }
    const stray = Array.from(used).filter(v => !SPEC_SIZES.includes(v)).sort((a, b) => a - b);
    ok('字号全部落在规范阶梯内', stray.length === 0, '越界字号: ' + stray.join(' / '));
    ok('规范阶梯无未使用值', SPEC_SIZES.every(v => used.has(v)),
        '规范列出了但代码未用: ' + SPEC_SIZES.filter(v => !used.has(v)).join(' / '));

    // ---------- 度量带单位：后端给了就必须显示 ----------
    // 后端 item() 的第 4 个参数一直传 "例 / 条 / 个"，但字段名曾叫 icon，
    // 前端据此把整个字段丢掉，八个数字全无单位。"1,130,878" 到底是
    // 行数、次数还是人数，读者无法判断 —— 这是桩数据掩盖不了的语义缺陷。
    // 双向锁定：后端仍须产出 unit；前端仍须消费它。
    const querySrc = fs.readFileSync(
        path.join(ROOT, 'src/main/java/com/ccr/web/ResearchQueryService.java'), 'utf8');
    ok('后端度量项产出 unit 字段', /m\.put\("unit",\s*unit\)/.test(querySrc));
    ok('后端不再产出废弃的 iconClass', !/iconClass/.test(querySrc));
    const dashSrc = fs.readFileSync(path.join(STATIC, 'app/dashboard.html'), 'utf8');
    ok('概览页渲染度量单位', /it\.unit/.test(dashSrc) && /<small>/.test(dashSrc));

    // ---------- 度量带列数：不许留孤格 ----------
    // 真实后端给 9 项。单行放 9 项每列只剩 139px，放不下 "1,130,878"；
    // 四列放 9 项会剩一个孤零零的末格。故 9 项必须走 3×3。
    // 入口是 renderKpiBand（内容 + 列数一体），不再分两步调 —— 分两步就会有人漏掉设类。
    const appJs = fs.readFileSync(path.join(STATIC, 'js/app.js'), 'utf8');
    ok('概览页用统一度量带入口', /CCR\.renderKpiBand/.test(dashSrc),
        '概览页必须调用 CCR.renderKpiBand');
    ok('度量带列数按项数决定', /count === 9/.test(appJs) && /kpis\.k3/.test(cssCode),
        'fitKpiBand 应支持 9 项三列，且 .kpis.k3 有样式');
    // 六页都不许再各写 innerHTML，否则列数类会漏
    const oldStyle = [];
    for (const f of ['cohort', 'datasets', 'variables', 'projects', 'etl', 'quality', 'settings', 'dashboard']) {
        const h = fs.readFileSync(path.join(STATIC, 'app/' + f + '.html'), 'utf8');
        if (/innerHTML\s*=\s*CCR\.kpiBand/.test(h)) oldStyle.push(f);
    }
    ok('全站无绕过入口的度量带写法', oldStyle.length === 0,
        '应改用 CCR.renderKpiBand: ' + oldStyle.join(' / '));

    // ---------- 时间戳：任一后端格式都必须能被 CCR.time 正确截断 ----------
    // LocalDateTime.toString() 在秒为 0 时会省略秒（"2026-11-06T10:30"），
    // 带毫秒时又会长到 23 字符。CCR.time 靠 substring 截断，必须对两种都正确。
    const timeBody = appJs.match(
        /CCR\.time\s*=\s*function\s*\([^)]*\)\s*\{([\s\S]*?)\n\s*\};/)[1];
    const timeFn = new Function('t', 'withSeconds', timeBody);
    ok('时间戳截断：省略秒的形态', timeFn('2026-11-06T10:30') === '2026-11-06 10:30',
        '实际: ' + timeFn('2026-11-06T10:30'));
    ok('时间戳截断：带毫秒的形态', timeFn('2026-11-06T10:30:15.123') === '2026-11-06 10:30',
        '实际: ' + timeFn('2026-11-06T10:30:15.123'));
    ok('时间戳截断：空值显示占位', timeFn(null) === '—');

    // ---------- 侧栏：图标与骨架（v4.2） ----------
    // 侧栏在 v4.0 只有文字，十个入口全靠顺序记忆。本轮补了内联 SVG 图标。
    // 这些断言放在服务端渲染之前：它们只读本地文件，不依赖服务，
    // 服务没起时也能跑完 —— 放在 [6] 之后会随 fetch 失败一起被跳过。
    const sideCss = (cssCode.match(/\.side\s*\{[^}]*\}/g) || []).join('\n');
    ok('侧栏固定在视口内', /position:\s*sticky/.test(sideCss) && /height:\s*100vh/.test(sideCss),
        '侧栏若随整页拉伸，用户区会被推到长页面底部，永远看不见');
    ok('.shell 子项不拉伸', /align-items:\s*flex-start/.test(
        (cssCode.match(/\.shell\s*\{[^}]*\}/g) || []).join('\n')),
        '缺 align-items:flex-start 时 .side 仍被拉伸成整页高');
    ok('导航项含图标容器', /\.side-nav a \.ico/.test(cssCode));
    ok('图标用 currentColor 描边', /stroke:\s*currentColor/.test(cssCode),
        '图标写死颜色就无法随激活态变化');

    // 图标必须是内联 SVG 字面量：不得引外链 svg / iconfont
    ok('图标为内联 SVG', /CCR\.ICONS/.test(appJs) && /<svg viewBox="0 0 24 24"/.test(appJs));
    ok('未引入外部图标源', !/<img[^>]+\/icon|iconfont|fontawesome/i.test(appJs + cssCode));

    // 每个导航项都必须配到图标。缺一个就会让那一行文字左移 27px，
    // 十个入口里出现一条参差的缝，肉眼极难定位是哪一项。
    const navKeys = [];
    const navBlock = appJs.match(/CCR\.NAV = \[[\s\S]*?\n    \];/)[0];
    navBlock.replace(/\[['"](\w+)['"]/g, (_, k) => navKeys.push(k));
    const iconBlock = appJs.match(/CCR\.ICONS = \{[\s\S]*?\n    \};/)[0];
    const iconKeys = [];
    iconBlock.replace(/\n        (\w+):/g, (_, k) => iconKeys.push(k));
    const missingIcon = navKeys.filter(k => !iconKeys.includes(k));
    ok('每个导航项都有图标', missingIcon.length === 0, '缺图标: ' + missingIcon.join(','));
    ok('导航项数为 10', navKeys.length === 10, '实测 ' + navKeys.length + ' 项');

    // 品牌下沿不得用渐变：1px 高度上的渐变读作"线断了"，不是"渐隐"
    const brandAfter = (cssCode.match(/\.side-brand::after\s*\{[^}]*\}/g) || []).join('\n');
    ok('品牌下沿铜线不用渐变', !/gradient/.test(brandAfter),
        '1px 渐变在视觉上是断线，规范明确不用渐变');

    // 头像不得跨行：跨行会让后续单元格落点不可预期，实测把退出按钮甩到中间列
    ok('用户区头像不跨行', !/grid-row:\s*1\s*\/\s*span\s*2/.test(
        (cssCode.match(/\.side-user .avatar\s*\{[^}]*\}/g) || []).join('\n')));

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
        dashboard: ['kpis', 'trendChart'],
        cohort: ['filterForm', 'tableSlot'],
        settings: ['runtimeSlot'],
    })) {
        r = await req('/app/' + key);
        const missing = ids.filter(id => !r.text.includes('id="' + id + '"'));
        ok('/app/' + key + ' 返回含挂载点的 HTML', missing.length === 0,
            '缺: ' + missing.join(','));
    }

    // settings 页面数据必须是真实运行态
    // 注意：断言失败必须报 FAIL 而不是抛异常——一旦抛出去，后面的汇总与
    // 失败清单都打不出来，读者只看到一行「异常」却不知道还错了几项。
    r = await req('/api/settings/runtime');
    let rt = null;
    try {
        rt = JSON.parse(r.text);
    } catch (e) {
        ok('运行态返回 JSON', false,
            'HTTP ' + r.status + '，响应非 JSON：' + r.text.slice(0, 60).replace(/\s+/g, ' '));
    }
    if (rt) {
        ok('运行态返回 JSON', true);
        ok('运行态含 mode', typeof rt.mode === 'string');
        ok('运行态含 dialect', typeof rt.dialect === 'string');
        ok('运行态 uptime 为正数', rt.uptimeSeconds >= 0);
        ok('运行态 activeSessions ≥ 1', rt.activeSessions >= 1);
    }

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
