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
// 与 e2e-test.js 同一口径：部署时用 CCR_ADMIN_PASS 改过口令后，
// 用 CCR_TEST_PASS 指向同一个值（默认值来自 013_sys_user.sql 的初始 INSERT）。
const TEST_USER = process.env.CCR_TEST_USER || 'admin';
const TEST_PASS = process.env.CCR_TEST_PASS || 'zing@123';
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
        // 旧断言里的 'chart'/'axis' 是 v3.1 模板的残留（那两条 id 从未存在过）。
        // 度量带已按「停留侧 / 事实侧」拆成两条（kpisStay / kpisFact），
        // 旧断言仍在找合并时代的 id="kpis"。
        // v6.3 首页改造新增：hero 问候（greet）、全局搜索（homeSearch/hsSuggest）、
        // 搜索历史（hsHistory/hsHistoryTags）、进展时间线（feedCard/feedList）、
        // 热门主题（topicCard/topicFlow）、可折叠数据速览（overviewFold）。
        // KPI 与趋势容器仍在，只是整组搬进了折叠块。
        'dashboard.html': ['kpisStay', 'kpisFact', 'trendChart', 'greet',
            'homeSearch', 'hsSuggest', 'hsHistory', 'hsHistoryTags',
            'homeDuo', 'feedCard', 'feedList', 'topicCard', 'topicFlow', 'overviewFold'],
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
        // datasets 把「来自当前库」与「行数是估算」两条 40px 横条并成了一条，
        // 容器随之由 placeholderNotice 换成 warnNotice——要求仍是「页面自己说清楚这是什么数据」。
        ok(f + ' 显示演示数据提示',
            html.includes('placeholderNotice') || html.includes('warnNotice'));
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

    // 主题令牌。v6.4 是「深色临床工作台」，唯一强调色是临床青绿 #64E4CB；
    // v5.1 的医疗蓝 #1A5C97、v5.0 的深青 #0E6E63、v4 的墨蓝 #1B3A5C
    // 与 v3.1 的亮蓝 #1668DC 都已退役。
    // 强调色只允许一套——v4 曾在主色之外另挂一套古铜，
    // 两套并列时"哪个是重点"没有答案。
    ok('强调色为临床青绿 #64E4CB', /--accent:\s*#64E4CB/.test(cssCode));

    ok('旧古铜配色已退场', !cssCode.includes('#9A7B3F') && !cssCode.includes('#8F7238'));
    ok('使用系统字体栈', cssCode.includes('Microsoft YaHei'));
    ok('标题改用无衬线族', /--serif:\s*var\(--sans\)/.test(cssCode));
    ok('数字用 Consolas', cssCode.includes('Consolas'));
    ok('未使用外部字体/CDN', !cssCode.includes('@import') && !cssCode.includes('fonts.googleapis') && !cssCode.includes('cdn.'));
    // 悬停档是更亮一档的青绿（不是更暗）：暗底上"加深"读成失效。
    ok('强调色悬停档更亮而非更深', /--accent-hover:\s*#8BF0DC/.test(cssCode));
    // 青绿实底上的文字必须取墨绿 #082723：白字在青绿上只有 1.56:1
    // （v6.4 重算过，v5.x 注释里写的 1.1:1 是估的）。
    ok('实底文字用墨绿 accent-ink', /--accent-ink:\s*#082723/.test(cssCode));
    ok('必读说明用 sub', /--sub:\s*#8C9FB0/.test(cssCode));

    // 控件边框是"非文字"元素里唯一有硬门槛的一类：WCAG 2.1 要求
    // 边界对比度 ≥3:1。v6.4 第一版用了 #4E687C，在面板上只有 2.98:1 ——
    // 差这一点点，一排筛选框在暗底上就"只有标签没有框"，
    // 读者不知道该往哪个位置里打字。#637E91 实测 4.08:1。
    // 这里同时钉住值与下限，避免以后"顺手调暗一档"又跌破门槛。
    const outlineM = cssCode.match(/--control-outline:\s*#([0-9A-Fa-f]{6})/);
    ok('控件边框取 --control-outline #637E91', !!outlineM && outlineM[1].toUpperCase() === '637E91');
    if (outlineM) {
        const lum = (hex) => {
            const ch = [0, 2, 4].map(i => parseInt(hex.slice(i, i + 2), 16) / 255)
                .map(v => v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4));
            return 0.2126 * ch[0] + 0.7152 * ch[1] + 0.0722 * ch[2];
        };
        const surfaceM = cssCode.match(/--surface:\s*#([0-9A-Fa-f]{6})/);
        if (surfaceM) {
            const a = lum(outlineM[1]), b = lum(surfaceM[1]);
            const ratio = (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05);
            ok('控件边框在面板上达 3:1（非文字控件门槛）', ratio >= 3,
                '实测 ' + ratio.toFixed(2) + ':1');
        }
    }

    // 旧主题的亮蓝不得回流：它曾同时用于导航/按钮/链接/图标/图表，
    // 是全站"AI 味"的主要来源之一。
    ok('不再使用 v3.1 亮蓝 #1668DC', !cssCode.toUpperCase().includes('1668DC'));

    // v5.0 的深青也不得回流——本轮换到蓝色系，青色与蓝并置时会读成
    // "另一种强调色"，破坏"只有一个强调色"这条。
    ok('v5.0 深青已退役', !cssCode.toUpperCase().includes('0E6E63'));

    // muted 按规范应存在（占位符/时间戳），但不得用于必读说明类
    // 判定方式：找到所有使用 var(--muted) 的声明块，确认其选择器不属于必读文本类
    ok('定义了 muted token', /--muted:\s*#7F92A3/.test(cssCode));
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

    // 字号阶梯：v6.4 的三块基准字号。
    // v5.0 起按块断言，不再用全文件 includes —— 同一份 CSS 里 28px
    // 可能来自别处，全局匹配会让断言恒真（v4.x 的「KPI 数值 30px」就是这样）。
    // 38 是设计规范给的常规页标题（36–42）落在档位上的值；
    // 26 是 KPI 数值，与 app.css「--fs-*」注释一致。
    const titleBlk = (cssCode.match(/\n\.page-title\s*\{[^}]*\}/) || [''])[0];
    ok('页面标题 38px', /font-size:\s*38px/.test(titleBlk));
    const kpiValBlk = (cssCode.match(/\.kpi \.v\s*\{[^}]*\}/) || [''])[0];
    ok('KPI 数值 26px', /font-size:\s*26px/.test(kpiValBlk));
    const loginH1Blk = (cssCode.match(/\.login-aside h1\s*\{[^}]*\}/) || [''])[0];
    ok('登录封面 38px', /font-size:\s*38px/.test(loginH1Blk));
    // 首页问候是规范里唯一的 48–50px 档：它比页标题大一档，
    // 是靠字号本身在说「这是开始，不是某一页」。
    const greetBlk = (cssCode.match(/\n\.hero-greet\s*\{[^}]*\}/) || [''])[0]
        || (cssCode.match(/\n\.greet\s*\{[^}]*\}/) || [''])[0];
    ok('首页问候 48px', /font-size:\s*48px/.test(greetBlk));

    // 中文界面不得使用"大写 + 宽字距"的英文标签体例：
    // 中文没有大写形态，加宽字距只会把词拆散。
    // 唯一的例外是侧栏的品牌西文副标题（CCR PLATFORM），那是拉丁缩写，
    // 大写是正确的写法；因此只允许 .side-brand .name span 这一处。
    ok('无大写化标签', !cssCode.includes('text-transform: uppercase') ||
        (cssCode.match(/text-transform:\s*uppercase/g) || []).length === 1);

    // ---------- v5.0 的结构：浅色仪表盘 ----------
    // v4.x「墨蓝学术」是"内容直接落在纸面上，靠细线分节"；
    // v5.0 反过来：浅灰画布 + 白面板 + 一档轻阴影。这四条是两种语言的分界，
    // 任何一条被改回去，十五页会一起退回旧观感。

    // v6.4：底色分四级而不止两级——画布 < 导航面 < 面板 < 抬起层。
    // 深色界面的层级不能靠阴影（暗底上看不见影子），只能靠底色明度；
    // 四级之间各差 3–4 点明度，再小分不出层，再大就像三块拼图。
    ok('画布与面板分四级', /--canvas:\s*#0B1118/.test(cssCode) &&
        /--nav:\s*#0E161F/.test(cssCode) &&
        /--surface:\s*#111B25/.test(cssCode) &&
        /--surface-raised:\s*#14212D/.test(cssCode));

    const mainBlk = (cssCode.match(/\n\.main\s*\{[^}]*\}/) || [''])[0];
    ok('主区落在画布上而非自带白底', /background:\s*transparent/.test(mainBlk));

    const cardBlk = (cssCode.match(/\n\.card\s*\{[^}]*\}/) || [''])[0];
    ok('分节是一块面板', /background:\s*var\(--surface\)/.test(cardBlk) &&
        /border-radius:\s*var\(--r-lg\)/.test(cardBlk) &&
        /border:\s*1px solid var\(--line\)/.test(cardBlk));

    // 阴影只分三档：面板（shadow-1）、次级面板（shadow-2）、浮层（shadow-pop）。
    // 判据盯的是「档位数量与层级关系」，不是某个具体像素值 ——
    // 原来把它钉成 `0 1px 2px`，导致调深半档（v6.4 让白面板在带底纹的画布上
    // 真正浮起来）就误报，而那次调整并没有新增档位。
    // 这里改为：恰好定义 3 个 --shadow-*，且模糊半径递增（面板 < 浮层）。
    const shadowDecls = [...cssCode.matchAll(/--shadow-[a-z0-9]+:\s*([^;]+);/g)].map(m => m[1]);
    const blurOf = (v) => {
        const nums = (v.match(/(\d+(?:\.\d+)?)px/g) || []).map(x => parseFloat(x));
        return nums.length >= 2 ? nums[1] : (nums[0] || 0); // 第 2 个长度值是模糊半径
    };
    const s1 = (cssCode.match(/--shadow-1:\s*([^;]+);/) || [])[1] || '';
    const sPop = (cssCode.match(/--shadow-pop:\s*([^;]+);/) || [])[1] || '';
    ok('阴影阶梯只有三档', shadowDecls.length === 3 &&
        blurOf(s1) > 0 && blurOf(sPop) > blurOf(s1) * 2);

    // 度量磁贴不再挂彩色图标块（v3.1 的 40×40 单字方块）
    ok('度量带无彩色图标块', !/\.kpi\s+\.ico/.test(cssCode));

    // 状态：软胶囊 + 圆点。点负责"一眼扫"，文字负责"读"。
    const tagBlk = (cssCode.match(/\n\.tag\s*\{[^}]*\}/) || [''])[0];
    ok('状态是软胶囊', /border-radius:\s*999px/.test(tagBlk));
    ok('状态带圆点', /\.tag::before/.test(cssCode) && /border-radius:\s*50%/.test(cssCode));

    // 强调色只允许一套。换色改一处令牌，页面里不得再写死第二套主色。
    ok('强调色为临床青绿 #64E4CB', /--accent:\s*#64E4CB/.test(cssCode));
    ok('旧铜色不再作为文字色', !/color:\s*var\(--brass\)/.test(cssCode));

    // ---------- 字号阶梯：规范 §3.2 与代码必须逐值一致 ----------
    // 规范写了"只允许 N 个取值"，就必须能被机器核对。过去 v3.1 文档声称
    // 八级、代码实际有十七个值，规范因此失去约束力。
    // v5.0 的阶梯：面板内标题 15、页面标题 26、度量值 28、登录封面 38。
    // 其余档位来自页面级局部样式（表格里的 10.5、图表侧的 19 等）——
    // 取值集合必须由「实际扫描」而不是「凭记忆写死」得出，
    // 否则改一次页面样式就会红一条没有信息量的断言。
    // 字号阶梯：只收整像素，相邻两档至少差 1px。
    // 原来允许 9.5 / 10.5 / 11.5 / 12.5 / 13.5 / 16 / 17 这些半像素与碎档，
    // 实测 11 / 11.5 / 12 / 12.5 / 13 / 13.5 六档挤在 2.5px 里：
    // 1 倍屏上要么栅格化成一个字重，要么差半像素导致 baseline 对不齐，
    // 肉眼分辨不出，只觉得"整页有点松散"。
    //
    // v6.4 的 12 档（与 app.css 令牌注释一一对应）：
    //   10 / 11  只给全大写拉丁与扫一眼的注，不承担中文阅读
    //   12 / 13  12 是表注与图表刻度，13 是正文
    //   14 / 15  14 是表格数据与长文，15 是面板内小标题
    //   16       面板标题（设计规范：16–18）
    //   19 / 22  卡片内的大字与次级度量
    //   26       KPI 数值
    //   38       常规页标题（设计规范：36–42）
    //   48       首页问候（设计规范：48–50）
    // 26 与 38 同时存在不是冗余：26 是「面板里的一组数」，38 是「页面叫什么」。
    const SPEC_SIZES = [10, 11, 12, 13, 14, 15, 16, 19, 22, 26, 38, 48];
    const used = new Set();
    cssCode.replace(/font-size:\s*([0-9.]+)px/g, (_, v) => used.add(Number(v)));
    // 扫全部页面，而不是挑八页：漏扫的页面一旦引入越界字号，
    // 这条断言会替它放行。
    const sizeFiles = fs.readdirSync(path.join(STATIC, 'app'))
        .filter(f => f.endsWith('.html'))
        .map(f => 'app/' + f)
        .concat(['login.html']);
    for (const f of sizeFiles) {
        const p = path.join(STATIC, f);
        if (!fs.existsSync(p)) continue;
        fs.readFileSync(p, 'utf8').replace(/font-size:\s*([0-9.]+)px/g, (_, v) => used.add(Number(v)));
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
    // 不写死项数。页数会随开发增加，写死 10 的结果是「加了页面测试就红」，
    // 而真正要守的是两条结构关系：
    //   ① 导航不重复（同一个 key 出现两次会让高亮同时落在两处）；
    //   ② 每个导航项都指向一个真实存在的页面文件（否则点了 404）。
    ok('导航项无重复', new Set(navKeys).size === navKeys.length,
        '重复: ' + navKeys.filter((k, i) => navKeys.indexOf(k) !== i).join(','));
    const appDir = path.join(STATIC, 'app');
    const pageSlugs = fs.existsSync(appDir)
        ? fs.readdirSync(appDir).filter(f => f.endsWith('.html')).map(f => f.replace(/\.html$/, ''))
        : [];
    const noPage = navKeys.filter(k => !pageSlugs.includes(k));
    ok('每个导航项都有对应页面文件', noPage.length === 0, '无页面: ' + noPage.join(','));
    // 反向也要守：有页面却没进导航，入口就成了隐藏页。
    // 但「详情页」是例外：workspace.html 必须带 ?code= 才有意义，
    // 放进导航会得到一个没有课题的空页面。这类页面替换断言为
    // 「至少被别的页面链接到」——否则确实是隐藏页。
    // 这条与 PageRouteConsistencyTest.DETAIL_PAGES 同义，两处须一起改。
    const DETAIL_PAGES = ['workspace'];
    const orphan = pageSlugs.filter(f => !navKeys.includes(f) && !DETAIL_PAGES.includes(f));
    ok('每个页面都在导航中可达', orphan.length === 0, '未入导航: ' + orphan.join(','));
    const detailPages = pageSlugs.filter(f => DETAIL_PAGES.includes(f));
    const allPageHtml = pageSlugs.map(f => fs.readFileSync(path.join(appDir, f + '.html'), 'utf8')).join('\n');
    const unreachableDetail = detailPages.filter(p => allPageHtml.indexOf('/app/' + p) < 0);
    ok('详情页至少有一个页面链接到它', unreachableDetail.length === 0,
        '无任何入口: ' + unreachableDetail.join(','));

    // 步骤页与工作台之间要闭得上环。
    //
    // 只要求「有个链接指向工作台」是不够的——队列/变量/基线/出包四页的页头
    // 本来就有返回链接（面包屑），那条解决的是「怎么回去」，不解决「回去然后呢」。
    // 真正的缺口在动作完成之后：用户在基线页出完 Table 1、记下这一步，
    // 第 5 步「出包」的入口在工作台那张卡上，而页面没告诉他。
    // 这与最初「新建课题后下一步没有操作」是同型缺陷，只是发生在更靠后的位置。
    //
    // 所以前三个步骤页要求出现「回工作台，继续第 N 步」这种前进引导；
    // 出包是最后一步，后面没有下一步，只要求能回去看五步是否已齐。
    const backTrack = { cohort: '第 3 步', variables: '第 4 步', baseline: '第 5 步' };
    const noForward = Object.keys(backTrack).filter((p) => {
        const s = fs.readFileSync(path.join(appDir, p + '.html'), 'utf8');
        return s.indexOf('回工作台，继续' + backTrack[p]) < 0;
    });
    ok('步骤页记下之后给了继续下一步的入口', noForward.length === 0,
        '缺前进引导: ' + noForward.join(','));
    ok('出包页能回到工作台', fs.readFileSync(path.join(appDir, 'pack.html'), 'utf8')
        .indexOf('/app/workspace?code=') >= 0);

    // v5.1 的侧栏常显，品牌区不再有"收起/展开"两态：
    // 方章与全称同时在场，这是固定侧栏最基本的可读性。
    const brandName = (cssCode.match(/\.side-brand \.name\s*\{[^}]*\}/) || [''])[0];
    ok('品牌全称常显（无收起态）', brandName.length > 0 && !/opacity:\s*0\b/.test(brandName));
    ok('不再有轨展开的品牌规则', !/\.side:hover \.side-brand/.test(cssCode));

    // 头像不得跨行：跨行会让后续单元格落点不可预期，实测把退出按钮甩到中间列
    ok('用户区头像不跨行', !/grid-row:\s*1\s*\/\s*span\s*2/.test(
        (cssCode.match(/\.side-user .avatar\s*\{[^}]*\}/g) || []).join('\n')));

    // ---------- 5A. v4.3 评审后新增能力 ----------
    // 这一节是为「评审发现的问题不再回流」而写，不是为了凑数。
    // 每条都对应一个曾经真实存在的缺陷，注释里写明它长什么样。
    section('[5A] v4.3 新增（骨架 / 字号档 / 编号注 / 表宽）');

    // 骨架：规范 v4.2 登记过 .skel 但代码里没有这个类，于是异步页首屏是纯白。
    // 正则必须锚住 `{`：只写 /@keyframes\s+sk-sweep/ 时，把 keyframes 改名成
    // `sk-sweep-renamed`（动画实际失效）仍然能匹配上——变异测试当场漏报。
    ok('定义了骨架扫光动画', /@keyframes\s+sk-sweep\s*\{/.test(cssCode));
    // 骨架底必须是"比面板深一档的填充"，不是线色：
    // v4 用 --line-2 在白纸上几乎与底色同色，第一版骨架等于没画。
    ok('骨架底色比面板深一档', /\.sk\s*\{[^}]*background:\s*var\(--surface-3\)/.test(cssCode));
    ok('骨架在减弱动效下降级', /prefers-reduced-motion/.test(cssCode));

    const v43AppJs = fs.readFileSync(path.join(STATIC, 'js/app.js'), 'utf8');
    ok('共享脚本提供骨架入口', /CCR\.skeleton\s*=/.test(v43AppJs));
    ['band', 'table', 'lines'].forEach(fn => {
        ok('骨架提供 ' + fn + ' 方法', new RegExp(fn + ':\\s*function').test(v43AppJs));
    });
    // 异步页必须在发请求前铺骨架；漏一页等于那页仍然白屏
    const asyncPages = ['dashboard', 'cohort', 'datasets', 'variables', 'baseline', 'charts',
        'projects', 'etl', 'quality'];
    const noSkeleton = asyncPages.filter(f => {
        const h = fs.readFileSync(path.join(STATIC, 'app', f + '.html'), 'utf8');
        return !/CCR\.skeleton\./.test(h);
    });
    ok('所有异步页都铺了骨架', noSkeleton.length === 0, '缺骨架: ' + noSkeleton.join(','));

    // 字号：11.5px 曾同时承担表注与表格编码，读者无法由字号判断"要不要读"
    // v5.8 收编：两档小字改为 13 / 12，与整像素阶梯一致
    ok('定义 --fs-note 令牌', /--fs-note:\s*13px/.test(cssCode));
    ok('定义 --fs-micro 令牌', /--fs-micro:\s*12px/.test(cssCode));
    ok('表注取 --fs-note', /\.caption\s*\{[^}]*font-size:\s*var\(--fs-note\)/.test(cssCode));

    // 基线表：表注 9 行散文 → 三条编号注；缺「缺失率」列时读者要回头算分母
    const v43Baseline = fs.readFileSync(path.join(STATIC, 'app/baseline.html'), 'utf8');
    ok('基线表渲染编号注', /t1-notes/.test(v43Baseline));
    ok('编号注有计数序号', /counter-increment:\s*t1n/.test(v43Baseline));
    ok('基线表含缺失率列', /t1-miss/.test(v43Baseline));
    ok('基线表不拉满主区', /\.t1-table\s*\{[^}]*width:\s*auto/.test(v43Baseline));
    // 表注必须在表格之后：先看到数字，"分母是什么"才有对象
    ok('表注位置在表格之后',
        v43Baseline.indexOf('id="tableSlot"') < v43Baseline.indexOf('id="tableNote"'));

    // 后端给结构化 notes，前端不切字符串
    const v43T1 = fs.readFileSync(
        path.join(ROOT, 'src/main/java/com/ccr/web/stats/Table1Service.java'), 'utf8');
    ok('后端返回结构化 notes', /out\.put\("notes"/.test(v43T1));
    ok('整段 note 仍保留给导出', /out\.put\("note"/.test(v43T1));

    // 概览：九项挤一条时「6,623 例」与「571,473 条」只靠单位小字区分
    const v43Dash = fs.readFileSync(path.join(STATIC, 'app/dashboard.html'), 'utf8');
    ok('概览数带拆成两条', /id="kpisStay"/.test(v43Dash) && /id="kpisFact"/.test(v43Dash));
    ok('概览不再用单一 kpis 容器', !/id="kpis"/.test(v43Dash));
    ok('五列数带样式存在', /\.kpis\.k5\s*\{[^}]*repeat\(5/.test(cssCode));

    // 图目录：原来 .cat-row/.cat-label/.cat-note 三个类名一个样式都没有
    const v43Charts = fs.readFileSync(path.join(STATIC, 'app/charts.html'), 'utf8');
    ok('图目录为三列表', /cat-table/.test(v43Charts));
    ok('图目录样式已定义', /\.cat-table\s*\{/.test(v43Charts));

    // ETL 通道列：186px 装不下 31 字符任务码，溢出直接压住「状态」列
    const v43Etl = fs.readFileSync(path.join(STATIC, 'app/etl.html'), 'utf8');
    ok('ETL 通道列宽 ≥236px', /width:2[3-9]\dpx/.test(v43Etl));
    ok('ETL 通道名可省略', /\.etl-code\s*\{[^}]*text-overflow:\s*ellipsis/.test(v43Etl));

    // 队列结果表：八列 auto 时「年龄」只剩 26px，表头两个汉字顶到下一列
    const v43Cohort = fs.readFileSync(path.join(STATIC, 'app/cohort.html'), 'utf8');
    ok('队列结果表固定列宽', /\.cohort-table\s*\{[^}]*table-layout:\s*fixed/.test(v43Cohort));

    // 资源版本串：没有它，浏览器用启发式缓存把改动藏住（升级后"只看见登录页变了"）
    const v43Htmls = pageSlugs.map(f => 'app/' + f + '.html').concat('login.html');
    const v43NoVer = v43Htmls.filter(f => {
        const h = fs.readFileSync(path.join(STATIC, f), 'utf8');
        return !/app\.css\?v=/.test(h) || !/app\.js\?v=/.test(h);
    }).filter(f => f !== 'login.html');   // 登录页不引 app.js
    ok('静态资源引用带版本串', v43NoVer.length === 0, '缺版本串: ' + v43NoVer.join(','));


    // ---------- v4.4：侧栏占位，消除换页时的整宽闪动 ----------
    section('[5B] v4.4 新增（侧栏占位，主内容不随侧栏出现而位移）');

    // 现象：点菜单换页时右侧内容先铺满整宽（x=0），侧栏注入后又缩回（x=256）。
    // 根因是 .shell 用 flex，而侧栏由 JS 在 await /api/auth/status 之后才插入，
    // 空窗期 .main 的 flex:1 独占整宽。改为固定两列 grid，并把两侧列号钉死：
    // 光写 grid-template-columns 不够，侧栏缺席时 .main 会被自动放进第 1 列
    // （实测被压到 256px），所以 grid-column 必须显式指定。
    const v44Shell = (cssCode.match(/\.shell\s*\{[^}]*\}/) || [''])[0];
    ok('.shell 改为两列 grid', /display:\s*grid/.test(v44Shell) &&
        /grid-template-columns:\s*var\(--side-w\)\s+minmax\(0,\s*1fr\)/.test(v44Shell));
    ok('.shell 第一列铺侧栏底色', /background:\s*linear-gradient/.test(v44Shell) &&
        /var\(--side-bg\)/.test(v44Shell));
    // 设计规范 V1.0：侧栏 222px。栅格列宽与视觉宽度是同一个值。
    ok('定义侧栏宽度令牌', /--side-w:\s*222px/.test(cssCode));

    // v5.1：侧栏改回固定常显，栅格列宽与视觉宽度是同一个值。
    // v5.0 那套 72px 轨 + 悬停展开（--rail-open 覆盖层）已撤掉：
    // 入口名要靠"摸一下"才出现，导航就不再是可扫读的地图。
    ok('侧栏不再有悬停展开', !/\.side:hover[^{]*\{[^}]*width:/.test(cssCode) &&
        !/--rail-open/.test(cssCode));
    const v51Side = (cssCode.match(/\n\.side\s*\{[^}]*\}/) || [''])[0];
    ok('.side 宽度取固定令牌', /width:\s*var\(--side-w\)/.test(v51Side) &&
        /min-width:\s*var\(--side-w\)/.test(v51Side));
    ok('.side 不再有宽度过渡', !/transition:[^;]*width/.test(v51Side));

    const v44Main = (cssCode.match(/\n\.main\s*\{[^}]*\}/) || [''])[0];
    ok('.main 钉在第 2 列', /grid-column:\s*2/.test(v44Main));
    ok('.main 不再靠 flex 撑开', !/flex:\s*1\s+1\s+0%/.test(v44Main));

    const v44Side = (cssCode.match(/\n\.side\s*\{[^}]*\}/) || [''])[0];
    ok('.side 钉在第 1 列', /grid-column:\s*1/.test(v44Side));

    // 980px 单列降级必须把 .main 的列号重置，否则会凭空多一条隐式列。
    // 正则不再要求 .main 块里只有这一条声明：窄屏同时还要收紧内边距，
    // 写死 `；}\s*}` 会让正常的样式拆分触发失败。
    const v44Narrow = cssCode.slice(cssCode.indexOf('@media (max-width: 980px)'));
    // 正则不再要求 .main 块里只有这一条声明：窄屏同时还要收紧内边距，
    // 写死 `;}\s*}` 会让正常的样式拆分触发失败。
    ok('窄屏单列重置主内容列号', /\.main\s*\{[^}]*grid-column:\s*1\b/.test(v44Narrow));

    // 侧栏结构必须在 await 之前挂载：否则菜单出现时刻被绑在一次网络往返上
    const v44ShellSrc = v43AppJs.slice(v43AppJs.indexOf('CCR.shell = async'));
    const v44Fn = v44ShellSrc.slice(0, v44ShellSrc.indexOf('CCR.roleName'));
    ok('侧栏先挂载再取会话',
        v44Fn.indexOf('insertBefore(side') > -1 &&
        v44Fn.indexOf('insertBefore(side') < v44Fn.indexOf("CCR.api('/api/auth/status')"));

    // 版本串断言。原来写死 `?v=4.4`，结果并行线统一升到 4.5 后这条立刻变红——
    // 而页面其实是对的。写死版本号等于让「升级」这个正常动作触发失败，
    // 久了只会训练出「这条红了不用管」的习惯。真正要守的是三件事：
    //   ① 每页都带版本串（缺了浏览器用启发式缓存，升级后看不到变化）；
    //   ② 全站版本串一致（不一致会让某些页拿到旧 CSS 配新 HTML）；
    //   ③ 不低于本轮基线 5.2（防止有人把版本倒退回去）。
    const VERSION_BASELINE = 5.2;
    const v44Pages = pageSlugs.map(f => 'app/' + f + '.html').concat('login.html');
    const pageVers = {};
    const v44NoVer = [];
    for (const f of v44Pages) {
        const h = fs.readFileSync(path.join(STATIC, f), 'utf8');
        const m = h.match(/app\.(?:css|js)\?v=([0-9.]+)/);
        if (!m) { v44NoVer.push(f); continue; }
        pageVers[f] = m[1];
        // 同页 CSS 与 JS 的版本串必须一致：只升其中一个时，旧脚本配新样式
        // 会出现「布局按新规则、交互按旧逻辑」这种最难查的组合。
        const all = (h.match(/app\.(?:css|js)\?v=([0-9.]+)/g) || []).map(s => s.split('=')[1]);
        if (new Set(all).size > 1) v44NoVer.push(f + '(同页版本不一致:' + all.join('/') + ')');
    }
    ok('资源版本串已统一', v44NoVer.length === 0, '仍是旧版本串: ' + v44NoVer.join(','));
    const v44Set = Array.from(new Set(Object.values(pageVers)));
    ok('全站资源版本串一致', v44Set.length === 1, '发现多套版本: ' + v44Set.join(','));
    ok('资源版本串不低于 5.2', v44Set.every(v => parseFloat(v) >= VERSION_BASELINE),
        '版本回退到 ' + v44Set.join(',') + '（基线 ' + VERSION_BASELINE + '）');


    // ---------- [5C] 用户视角体验改造 ----------
    // 这一批不是新功能，而是把「页面看着正常、实际会误导」的入口收紧：
    // 空队列仍可出表、窄屏课题列逐字竖排、必须手写 JSON、搜索结果被药名淹没。
    section('[5C] 用户视角体验改造');

    const uxCohort = fs.readFileSync(path.join(STATIC, 'app/cohort.html'), 'utf8');
    ok('空队列禁用下游入口', /lastTotal !== null && lastTotal > 0/.test(uxCohort)
        && /0 例，无法存为课题队列/.test(uxCohort));
    ok('空队列在结果区说明恢复动作', /当前队列为 0 例，已停用/.test(uxCohort));

    // ---------- [5D] 队列页入口 ?filter=：从下游页回本页复核，条件必须接回来 ----------
    //
    // 【这次事故长什么样】出口 exportHref() 一直会把 lastFilter 拼进 URL，
    // 而入口只读 ?code=。于是「构建数据集后回队列复核」这一跳回来时表单是空的、
    // 页面按无条件下发 /api/cohort?limit=200 —— 出来的是全库口径。科研场景里
    // 这张表会被当成「我筛过的那批人」写进论文，而它只是分母从 523 换成了 6,623。
    //
    // 【为什么在静态层也要钉】真正的行为断言在 tools/cohort-render-check.js
    // （真跑页面脚本）。这里守的是「入口那一行读参数的代码别再被删掉」——
    // 它是整个修复的地基，删掉之后渲染层的断言会因为桩里没有 filter 而全绿，
    // 只有真浏览器才会现形。所以这里只钉源码结构，不重复行为判据。
    section('[5D] 队列页入口 filter 参数回填');

    const entryCohort = fs.readFileSync(path.join(STATIC, 'app/cohort.html'), 'utf8');

    // 入口必须读 filter 参数（而不只是 code）
    ok('队列页入口读 ?filter= 参数',
        /entryParams\.get\('filter'\)/.test(entryCohort),
        '未找到 entryParams.get(\'filter\')');
    // JSON.parse 必须包在 try 里：URL 可能被手改，抛出去就是整页白屏
    ok('filter 参数解析有 try/catch（解析失败不白屏）',
        /try\s*\{\s*f\s*=\s*JSON\.parse\(raw\)/.test(entryCohort)
        && /catch \(e\) \{\s*return bad\(/.test(entryCohort),
        'JSON.parse 未被 try/catch 保护');
    // 解析成功后必须写回表单：只存变量不写控件，用户看不到自己筛了什么
    ok('回填条件写回表单控件', /applyFilterToForm\(entryFilterPending\)/.test(entryCohort)
        && /function applyFilterToForm\(f\)/.test(entryCohort));
    // 回填后必须触发查询：否则页面还是首屏那份无条件结果
    // 【判据不能只看「回填分支里有没有 render()」】那只证明得了「调了」，
    // 证明不了「调的时候条件已经在表单里」。真要守的是顺序：
    // applyFilterToForm → render，且 render 落在 else 之前。
    const entryBranch = (entryCohort.match(
        /if \(entryFilterPending\) \{([\s\S]*?)\n            \} else \{/) || [])[1] || '';
    const iApply = entryBranch.indexOf('applyFilterToForm(');
    const iRender = entryBranch.indexOf('await render()');
    ok('回填后触发一次查询（复核语义）',
        iApply > -1 && iRender > iApply,
        '回填分支里 applyFilterToForm(' + iApply + ') 必须排在 await render()('
        + iRender + ') 之前；分支长度 ' + entryBranch.length);
    // 降级必须给提示，且必须是 warn 语义（口径说明，不是「加载失败」）
    ok('filter 不可用时给页首提示', /showEntryFilterNotice\(parsed\.reason\)/.test(entryCohort));
    ok('降级提示用 warnNotice（不是 errorNotice）',
        /CCR\.warnNotice\('链接里带来的筛选条件无法还原/.test(entryCohort)
        && !/CCR\.errorNotice\('链接里带来的筛选条件无法还原/.test(entryCohort),
        '提示语义错：接口是通的、数据是真数据，只是口径需要说明');
    // 两条文案都必须出现在**降级提示那一条**里，不能在页面别处蹭到
    // （比如上面那段解释这次事故的注释）。正则里用 [^']* 而不是 [\s\S]*?：
    // 文案是拼在单引号串里的，用非贪婪的任意字符会在第一个单引号处截断。
    const noticeFn = (entryCohort.match(
        /function showEntryFilterNotice\([\s\S]*?\n        \}/) || [''])[0];
    // 该文案是跨多行拼起来的几个单引号串（'…' + '…' + reason + '…'），
    // 故取整个 warnNotice( … ); 调用而不是单个字符串字面量。
    const degradeText = (noticeFn.match(
        /CCR\.warnNotice\('链接里带来的筛选条件无法还原[\s\S]*?\);/) || [''])[0];
    ok('降级提示写明「全库口径」与「不是筛过的队列」',
        /下面是全库口径的停留记录/.test(degradeText)
        && /不是筛过的队列/.test(degradeText),
        '降级文案: ' + (degradeText.slice(0, 90) || '(未取到)'));
    // 未知字段必须整条判不可用：跳过一个不认识字段 = 悄悄放宽条件
    ok('未知字段整条判不可用（不得悄悄放宽）',
        /function filterKeyKnown\(k\)/.test(entryCohort)
        && /含本页不认识的字段/.test(entryCohort));
    // 未知条件键白名单必须含全部筛人字段，漏一个就是「带回来的条件被悄悄放宽」
    const entryRequiredKeys = ['keyword', 'drugKeyword', 'diagnosisKeywords', 'diagnosisMode',
        'genders', 'onlyDeceased', 'observations', 'observationMatch', 'labs', 'labMatch',
        'ageMin', 'ageMax', 'sofaMin', 'sofaMax', 'apache2Min', 'apache2Max',
        'kdigoMin', 'kdigoMax', 'losDaysMin', 'losDaysMax', 'hospitalDaysMin', 'hospitalDaysMax',
        'inDepartFrom', 'inDepartTo'];
    // 数值/日期键在白名单函数里是通过 FILTER_NUM_IDS / FILTER_DATE_IDS 两张表
    // 间接覆盖的，所以要把这两张表的定义一起读进来判，
    // 只截 filterKeyKnown 那个函数体会把它们全判成「漏了」。
    const keyScope = (entryCohort.match(
        /var FILTER_NUM_IDS = \[[\s\S]{0,400}?var FILTER_DATE_IDS = \[[^\]]*\];/) || [''])[0]
        + (entryCohort.match(/function filterKeyKnown\(k\)[\s\S]*?\n        \}/) || [''])[0];
    const missingKeys = entryRequiredKeys.filter(k => !new RegExp("'" + k + "'").test(keyScope));
    ok('条件键白名单覆盖全部筛人字段', missingKeys.length === 0,
        '白名单漏了: ' + missingKeys.join(',') + ' / 扫描范围长度 ' + keyScope.length);
    // 项目编码不在字典里必须判不可用，而不是少筛一项照出表
    // 只验函数存在不够（一个空函数照样存在），必须验它在回填分支里真被调用
    // 且返回值真的决定走降级路径。
    ok('项目编码不在字典时判不可用',
        /function filterUnrepresentable\(f\)/.test(entryCohort)
        && /var why = filterUnrepresentable\(entryFilterPending\)/.test(entryCohort)
        && /if \(why\) \{[\s\S]{0,200}?showEntryFilterNotice\(why\)/.test(entryCohort),
        'filterUnrepresentable 未被调用或其返回值未用于降级判断');
    // 回填后必须往返核对：date/select 控件会静默清值
    ok('回填后往返核对（控件静默清值要拦住）',
        /function filterRoundTripped\(src, got\)/.test(entryCohort)
        && /filterRoundTripped\(entryFilterPending, collect\(\)\)/.test(entryCohort));
    // 不得改写 history：那会把可分享链接变味
    ok('回填不改写 history（URL 保持原样）',
        !/history\.(replaceState|pushState)/.test(entryCohort),
        '页面里出现了 history.replaceState/pushState');
    // 不得把 filter 写进 sessionStorage：那是「表单该不该展开」的偏好语义
    // 判据要排除 'ccr.cohort.filterOpen' —— 那是「表单该不该展开」的用户偏好，
    // 名字里带 filter 但与本次的 filter 参数无关，写它是对的。
    const ssWrites = entryCohort.match(/sessionStorage\.setItem\([^;]*\)/g) || [];
    const badSs = ssWrites.filter(w => /'filter'|"filter"|filter=/.test(w));
    ok('filter 不写进 sessionStorage（不混进偏好语义）', badSs.length === 0,
        '出现了把 filter 写进 sessionStorage 的调用: ' + badSs.join(' ; '));
    // 带条件进来时不得先发一次无条件查询：那张全库表会真的出现在页面上
    ok('带条件进来时不先发无条件查询',
        !/if \(entryFilterPending\) \{\s*\n\s*await render\(\);/.test(entryCohort),
        '回填分支里先调了 render()，会先拉一次全库口径');
    // 无 filter 参数时必须走原路径：这一页仍要支持「先看看数据长什么样」
    // 两条路径必须并列存在：有 filter 时先等字典再回填再查（一次都不白跑），
    // 无 filter 时保持原顺序（首屏结果与字典并行，互不等待）。
    const elseBranch = (entryCohort.match(
        /if \(entryFilterPending\) \{[\s\S]*?\n            \} else \{\n([\s\S]*?)\n            \}/) || [])[1] || '';
    ok('无 filter 参数时走原路径（行为不变）',
        /await render\(\);/.test(elseBranch) && /await itemsReady;/.test(elseBranch),
        '未找到「有 filter / 无 filter」两条并列路径，else 分支: ' + elseBranch.slice(0, 120));

    // 两张白名单必须逐项一致：SORT_BY_KEYS（入口白名单）与 <select id="sortBy">
    // 的 option 列表。
    //
    // 【为什么这条断言必须真的存在】入口代码的注释原本写着「e2e 有断言钉住」，
    // 但 grep SORT_BY_KEYS 在任何测试文件里 0 命中 —— 注释给了虚假的安全感。
    // 两张表今天恰好一致所以没出事，但不一致时两个方向都很糟：
    //   白名单多一项 → 链接里的值被接受、<select> 静默清成空串，而排序不参与
    //                  往返比对，故不会被拦，用户看到的是「条件丢了」；
    //   白名单少一项 → 链接整条降级为全库（有提示，偏保守）。
    // 将来给 <select> 加 option 时，这条断言会红 —— 那正是它该红的时候。
    const sortByOptions = (entryCohort.match(/<select id="sortBy">([\s\S]*?)<\/select>/) || [])[1] || '';
    const optionValues = (sortByOptions.match(/<option value="([^"]+)"/g) || [])
        .map(t => t.replace(/<option value="/, '').replace(/"/, ''));
    const sortByWhitelist = (entryCohort.match(/var SORT_BY_KEYS = \[([^\]]*)\];/) || [])[1] || '';
    const whitelistValues = (sortByWhitelist.match(/'([^']+)'/g) || []).map(t => t.replace(/'/g, ''));
    ok('SORT_BY_KEYS 与 sortBy 下拉的 option 逐项一致',
        optionValues.length > 0 && whitelistValues.length > 0
        && optionValues.slice().sort().join('|') === whitelistValues.slice().sort().join('|'),
        'select: [' + optionValues.join(',') + '] vs 白名单: [' + whitelistValues.join(',') + ']');
    // 顺序也必须一致：白名单虽不依赖顺序，但顺序漂移通常意味着有人只改了一处
    ok('SORT_BY_KEYS 与 sortBy 下拉的 option 顺序一致',
        optionValues.join('|') === whitelistValues.join('|'),
        'select: [' + optionValues.join(',') + '] vs 白名单: [' + whitelistValues.join(',') + ']');
    // 白名单里的每一项都必须在页面里真有对应控件，否则回填会静默清值
    const missingOpts = whitelistValues.filter(v => optionValues.indexOf(v) < 0);
    ok('SORT_BY_KEYS 每一项在 sortBy 下拉里都存在', missingOpts.length === 0,
        '下拉里没有: ' + missingOpts.join(','));

    // hasScreeningValue 的判据必须与 collect() 的产出规则同源：
    // 空容器与只带排序一样等于全库，必须走 sortOnly 提示而不是静默。
    ok('入口用 hasScreeningValue 判「有没有筛人条件」',
        /function hasScreeningValue\(f\)/.test(entryCohort)
        && /else if \(!hasScreeningValue\(parsed\.filter\)\)/.test(entryCohort),
        '入口仍用 hasRealFilter（空容器会被判成有条件而静默出全库）');
    // 空容器必须被列进该函数的判据里：逐个字段名钉住，漏一个就是一类静默
    const hsBody = (entryCohort.match(/function hasScreeningValue\(f\)[\s\S]*?\n        \}/) || [''])[0];
    const hsRequired = ['diagnosisKeywords', 'genders', 'observations', 'labs', 'onlyDeceased'];
    const hsMissing = hsRequired.filter(k => !new RegExp('f\\.' + k).test(hsBody));
    ok('hasScreeningValue 覆盖全部数组型与布尔型字段', hsMissing.length === 0,
        '判据漏了: ' + hsMissing.join(',') + ' / 函数体长度 ' + hsBody.length);
    // 空数组判据必须真的在比较 length：只判 Array.isArray 会把 [] 判成有条件
    ok('空数组按 length 判空（不是只看 Array.isArray）',
        /Array\.isArray\(f\.diagnosisKeywords\) && f\.diagnosisKeywords\.length/.test(hsBody)
        && /Array\.isArray\(f\.genders\) && f\.genders\.length/.test(hsBody)
        && /Array\.isArray\(f\.observations\) && f\.observations\.length/.test(hsBody)
        && /Array\.isArray\(f\.labs\) && f\.labs\.length/.test(hsBody),
        '存在「只判类型不判长度」的数组判据');
    // 文本型必须 trim 后判空：纯空白串 collect() 一样不产出字段
    ok('文本型条件按 trim 后判空',
        /tv\.trim\(\) !== ''/.test(hsBody), '未按 trim 判空');
    // onlyDeceased 只有 true 会进 collect()
    ok('onlyDeceased 只认 true（false 不算筛人条件）',
        /f\.onlyDeceased === true/.test(hsBody));

    const uxProjects = fs.readFileSync(path.join(STATIC, 'app/projects.html'), 'utf8');
    ok('课题表有横向滚动容器', /table-wrap.*project-table/.test(uxProjects));
    ok('课题表窄屏收起次要列', /@media \(max-width: 1100px\)/.test(uxProjects)
        && /nth-child\(7\)/.test(uxProjects));

    const uxDatasets = fs.readFileSync(path.join(STATIC, 'app/datasets.html'), 'utf8');
    const uxPack = fs.readFileSync(path.join(STATIC, 'app/pack.html'), 'utf8');
    ok('数据集提供常用条件表单', /id="bFilterBuilder"/.test(uxDatasets)
        && /data-filter-key="ageMin"/.test(uxDatasets));
    ok('研究包提供常用条件表单', /id="pkFilterBuilder"/.test(uxPack)
        && /data-filter-key="ageMin"/.test(uxPack));
    ok('数据集不再强制手写 JSON', !/筛选条件（JSON）/.test(uxDatasets)
        && /高级：其他条件（JSON）/.test(uxDatasets));
    ok('研究包不再强制手写 JSON', !/筛选条件（JSON）/.test(uxPack)
        && /高级：其他条件（JSON）/.test(uxPack));
    ok('条件表单读写集中在共享脚本', /CCR\.filterForm =/.test(appJs)
        && /data-filter-key/.test(appJs));

    const uxVariables = fs.readFileSync(path.join(STATIC, 'app/variables.html'), 'utf8');
    ok('变量搜索按相关度排序', /function matchScore/.test(uxVariables)
        && /groups\.sort/.test(uxVariables));

    const uxQuality = fs.readFileSync(path.join(STATIC, 'app/quality.html'), 'utf8');
    ok('数据质量先暴露最高单条失败率', /最高单条失败率/.test(uxQuality)
        && /severe/.test(uxQuality) && /高风险/.test(uxQuality));

    // ---------- [5D] v6.3 首页改造与菜单重构 ----------
    // dashboard 从「全院数据看板」重定位为「科研工作者首页」：
    // hero 问候带 + 全局搜索 + 进展时间线 + 热门主题 + 可折叠数据速览。
    // 这组断言守的是新结构的骨架契约，不是样式细节。
    section('[5D] v6.3 首页（hero / 搜索 / 时间线 / 标签流 / 菜单六组）');

    const homeSrc = fs.readFileSync(path.join(STATIC, 'app/dashboard.html'), 'utf8');

    // 【为什么要按函数体切片】首页的多个接口在页面里有多处调用点：
    // /api/topics 既服务「搜索建议」也服务「热门主题标签流」，/api/projects 既服务
    // 「我的在研课题」也服务「搜索建议」。用文件级 includes 判「搜索并发三路来源」，
    // 把搜索里查主题的那一段删掉照样能过——那不是断言，是免责声明。
    // 这里先切出 runSuggest / loadHotTopics / initSearch 三个函数体，再在函数体内找调用点。
    const funcBlock = (name) => {
        let i = homeSrc.indexOf('async function ' + name);
        if (i < 0) i = homeSrc.indexOf('function ' + name + '(');
        if (i < 0) return '';
        const j = homeSrc.indexOf('\n        }', i);
        return homeSrc.slice(i, j < 0 ? homeSrc.length : j);
    };
    const runSuggestBlk = funcBlock('runSuggest');
    const hotTopicsBlk = funcBlock('loadHotTopics');
    const initSearchBlk = funcBlock('initSearch');

    ok('首页含 hero 问候带', /class="hero"/.test(homeSrc) && /id="greet"/.test(homeSrc));
    ok('问候语由会话与角色渲染', /displayName/.test(homeSrc) && /CCR\.roleName/.test(homeSrc));
    ok('首页含全局搜索框', /id="homeSearch"/.test(homeSrc));
    ok('搜索并发三路来源', runSuggestBlk.includes("CCR.api('/api/projects')")
        && runSuggestBlk.includes("CCR.api('/api/topics')")
        && runSuggestBlk.includes('/api/literature?'));
    ok('搜索建议带 300ms 防抖', /setTimeout\([\s\S]*?,\s*300\)/.test(homeSrc));
    // 慢响应防呆：每次请求递增序号，回来时对不上就丢弃——否则打字快的人
    // 会看到上一个词的结果盖住当前词的。
    ok('慢响应不覆盖新结果（序号防呆）', /var seq = \+\+searchSeq;/.test(runSuggestBlk)
        && /if \(seq !== searchSeq\) return;/.test(runSuggestBlk));
    // 清空输入必须让在途请求作废：序号只在「发请求」与「清空」两处递增。
    // 少了清空这一处，清空之前发出的慢请求返回后仍能通过 seq 比对，
    // 把「回车：到文献检索查 xx」重新弹出来——框已经空了，下拉却自己打开。
    // 判据落在 if (!kw) { … } 这一段代码块内部：递增挪到块外、或整段删掉都得失败。
    const emptyBranch = (initSearchBlk.match(/if \(!kw\) \{[\s\S]*?\n                \}/) || [''])[0];
    ok('清空输入即作废在途请求', /(\+\+searchSeq|searchSeq\+\+)/.test(emptyBranch)
        && /suggestBox\.hidden = true;/.test(emptyBranch));
    // /api/home/searches 此前是前端零调用的死接口，本轮复活：
    // GET 拉历史、POST 保存，两处缺一就是"接了半根线"。
    ok('复活搜索历史接口（GET）', homeSrc.includes("/api/home/searches?type=projects"));
    ok('复活搜索历史接口（POST）', /CCR\.api\('\/api\/home\/searches',\s*\{[\s\S]*?method:\s*'POST'/.test(homeSrc));
    ok('进展时间线读站内消息', homeSrc.includes("'/api/notify/messages'")
        && /<div class="tl" id="feedList">/.test(homeSrc));
    // 排序在这里是「热度」的定义：字号由 projectCount 映射，若不同时排序，
    // 最大的那团可能落在第二屏。取 14 条而不是 20 条，是因为标签流在
    // 「最新进展」右列的一块卡里，20 条会把它撑成整屏高、把运营位挤下去。
    ok('热门主题按课题数排序',
        hotTopicsBlk.includes("CCR.api('/api/topics')")
        && /sort\(function \(a, b\) \{\s*return \(b\.projectCount \|\| 0\) - \(a\.projectCount \|\| 0\);/.test(hotTopicsBlk)
        && /slice\(0, 14\)/.test(hotTopicsBlk));
    // 标签字号只允许取规范阶梯内的档位（词云效果的合规实现）：
    // 常量存在还不够，必须真的被算进 font-size——固定写死 14px 也该判失败。
    // 5 档而不是 6 档：最大档 22px 在 222px 侧栏 + 双列右栏的宽度里
    // 会把「脓毒症相关急性肾损伤」挤成两行，热度差反而不易读。
    ok('标签字号取自规范阶梯', /TAGFLOW_SIZES\s*=\s*\[12, 13, 14, 15, 19\]/.test(homeSrc)
        && /TAGFLOW_SIZES\[Math\.min\(/.test(hotTopicsBlk)
        && /font-size:' \+ sz \+ 'px/.test(hotTopicsBlk));
    ok('推荐已从文字行改卡片流', /class="rec-cards" id="recList"/.test(homeSrc));
    ok('全院数据速览可折叠', /<details class="ov-fold" id="overviewFold"/.test(homeSrc));
    ok('速览折叠尊重 hiddenCards 偏好', /isHidden\(prefs, 'KPI'\)/.test(homeSrc)
        && /isHidden\(prefs, 'TREND'\)/.test(homeSrc));
    ok('页标题与「首页」定位一致', homeSrc.includes('<title>首页')
        && !homeSrc.includes('全院数据总览'));

    // NAV：3 组 → 6 组（首页/选题/取数/分析/产出/平台），改名仅限 dashboard 一处
    const navGroups = (navBlock.match(/group:\s*'/g) || []).length;
    ok('导航分六组', navGroups === 6, '实测 ' + navGroups + ' 组');
    ok('dashboard 条目已改名「首页」', /\['dashboard',\s*'首页'/.test(navBlock));
    ok('旧导航名已退场', !navBlock.includes('全院数据总览'));
    const iPlat = navBlock.indexOf("group: '平台'");
    const iNotify = navBlock.indexOf("['notify'");
    const iEtl = navBlock.indexOf("['etl'");
    ok('通知与提醒上提至平台组首位', iPlat > -1 && iNotify > iPlat && iNotify < iEtl);

    // hero 渐变与组件样式沉淀在 app.css。
    // v6.4 的首次图层不是「主色阶」，是「暗面 + 一团青绿辉光」：
    // 暗色渐变给底，radial-gradient 的 accent 辉光只落在右上角，
    // 与右侧的变量空间示意线对齐。整块不得出现第二个强调色。
    ok('hero 用暗面渐变 + 青绿辉光',
        /\.hero\s*\{[^}]*radial-gradient\([^)]*100,\s*228,\s*203/.test(cssCode)
        && /\.hero\s*\{[^}]*linear-gradient\(1[0-9]{2}deg,\s*#0[0-9A-F]{5}/.test(cssCode));
    ok('时间线组件已沉淀到 app.css', /\.tl-rail/.test(cssCode) && /\.tl-dot/.test(cssCode));
    ok('标签流组件已沉淀到 app.css', /\.tagflow/.test(cssCode) && /\.tf-tag/.test(cssCode));
    ok('搜索建议下拉为浮层', /\.hs-suggest\s*\{[^}]*box-shadow:\s*var\(--shadow-pop\)/.test(cssCode));

    // ---------- [5E] v6.4 角色化首页编排（P1-1） ----------
    // 六种角色此前共用同一张脸：ADMIN 与 VIEWER 的首屏几乎无差别。
    // 这一组守的是「角色差异真的落到了 DOM 上」，以及两条容易写错、
    // 又不容易靠点几下发现的分支——
    //   ① 非 ADMIN 绝不能请求 /api/etl/control（requireAdmin，会吃 403，
    //      控制台一片红而页面上什么都没有，看起来像页面坏了）；
    //   ② 空态 CTA 必须由 capabilities 驱动，不能写死角色或永远给
    //      「去新建课题」——VIEWER 点了只会得到 403。
    section('[5E] v6.4 角色化首页编排');

    const roleBlk = (homeSrc.match(/var ROLE_PROFILE = \{[\s\S]*?\n        \};/) || [''])[0];
    // 六档必须齐。逐个断言而不是数个数：漏掉 ENTERER 与漏掉 VIEWER
    // 在「6 个键」这种计数下表现相同，但后果不同（前者少了录入员的默认页）。
    ['ADMIN', 'PI', 'RA', 'ANALYST', 'VIEWER', 'ENTERER'].forEach(function (role) {
        ok('角色档位覆盖 ' + role, new RegExp('\\n            ' + role + ': \\{').test(roleBlk));
    });
    ok('未知角色回落 VIEWER 档位',
        /function profileOf\(role\)\s*\{[\s\S]*?ROLE_PROFILE\[role\] \|\| ROLE_PROFILE\.VIEWER/.test(homeSrc));
    ok('每档都带 quick / pinMilestone / platform 三字段',
        (roleBlk.match(/quick:\s*\[/g) || []).length === 6
        && (roleBlk.match(/pinMilestone:\s*(true|false)/g) || []).length === 6
        && (roleBlk.match(/platform:\s*(true|false)/g) || []).length === 6);
    // 只有 ADMIN 的 platform 为 true，且只有 PI/RA 的 pinMilestone 为 true。
    // 这两条是「角色差异」的全部内容，写反了页面照样渲染，只是编排变错。
    ok('仅 ADMIN 开启平台运行态档位',
        (roleBlk.match(/platform:\s*true/g) || []).length === 1
        && /ADMIN: \{[\s\S]*?platform: true/.test(roleBlk));
    ok('仅 PI/RA 开启里程碑置顶档位',
        (roleBlk.match(/pinMilestone:\s*true/g) || []).length === 2
        && /PI: \{[\s\S]*?pinMilestone: true/.test(roleBlk)
        && /RA: \{[\s\S]*?pinMilestone: true/.test(roleBlk));

    ok('快捷入口行挂载点存在', /<div class="quick-row" id="quickRow" hidden>/.test(homeSrc));
    ok('快捷入口渲染项来自 ROLE_PROFILE.quick',
        /profile\.quick \|\| \[\]/.test(homeSrc) && /class="qk"/.test(homeSrc));
    ok('快捷入口链接按 key 拼 /app/',
        /'<a class="qk" href="\/app\/' \+ CCR\.escape\(it\.key\)/.test(homeSrc));
    // 每档的入口条数与条目本身都要守：只判「六档都在」抓不到「给只读岗
    // 多塞一个新建课题」——那样的页面照样渲染，只是把用户送去吃 403。
    // 按档切出 quick 数组再逐个数，不靠全文件匹配 key 字面量。
    const quickOf = (role) => {
        const at = roleBlk.indexOf('\n            ' + role + ': {');
        if (at < 0) return [];
        const blk = roleBlk.slice(at, roleBlk.indexOf('\n            }', at));
        const arr = (blk.match(/quick:\s*\[([\s\S]*?)\n                \]/) || ['', ''])[1];
        return (arr.match(/key:\s*'([a-z]+)'/g) || []).map((s) => s.replace(/^key:\s*'|'$/g, ''));
    };
    ok('ENTERER 只有 3 个快捷入口（录入员无建课题/建数据集能力）',
        quickOf('ENTERER').length === 3, '实测 ' + quickOf('ENTERER').length + ' 个');
    ok('可写档位各有 4 个快捷入口',
        ['ADMIN', 'PI', 'RA', 'ANALYST', 'VIEWER'].every((r) => quickOf(r).length === 4),
        ['ADMIN', 'PI', 'RA', 'ANALYST', 'VIEWER'].map((r) => r + '=' + quickOf(r).length).join(' '));
    // 只读岗（VIEWER / ENTERER）的快捷入口不得含 projects：
    // 该页的「新建课题」背后是 requireWriter，只读角色点进去必然 403。
    ok('只读档位的快捷入口不含新建课题',
        quickOf('VIEWER').indexOf('projects') < 0 && quickOf('ENTERER').indexOf('projects') < 0,
        'VIEWER=' + quickOf('VIEWER').join('/') + ' ENTERER=' + quickOf('ENTERER').join('/'));
    // 所有快捷入口的 key 必须是真实存在的导航项，否则点了 404。
    const navKeySet = new Set((navBlock.match(/\['([a-z0-9-]+)'/g) || []).map((s) => s.replace(/[^\w-]/g, '')));
    const orphanQuick = ['ADMIN', 'PI', 'RA', 'ANALYST', 'VIEWER', 'ENTERER']
        .reduce((a, r) => a.concat(quickOf(r)), [])
        .filter((k) => !navKeySet.has(k));
    ok('快捷入口的 key 都在导航项内', orphanQuick.length === 0, '孤立键：' + orphanQuick.join(','));

    ok('平台运行态卡存在且默认隐藏',
        /<section class="card" id="platformCard"[^>]*hidden>/.test(homeSrc));
    // 角色判定必须先于请求：loadPlatform 的首条可执行语句就是非 ADMIN 直接 return。
    // 判据不能只写「A 在 B 之前」——把 return 注释掉之后，字符串仍在那句
    // 注释里且位置不变，indexOf 比较照样成立（变异测试实测漏报）。
    // 故这里同时要求：① 该行不是注释；② 它出现在函数体第一个语句的位置
    // （即紧跟在签名之后）；③ 位置在 loadEtlCell 调用之前。
    const platBlk = (homeSrc.match(/async function loadPlatform\(role\) \{[\s\S]*?\n        \}/) || [''])[0];
    const earlyReturn = "if (role !== 'ADMIN') return;";
    const firstStmt = /async function loadPlatform\(role\) \{\s*\n\s*if \(role !== 'ADMIN'\) return;/.test(homeSrc);
    ok('非 ADMIN 在发请求前就返回',
        firstStmt
        && platBlk.indexOf(earlyReturn) > -1
        && platBlk.indexOf(earlyReturn) < platBlk.indexOf('loadEtlCell()')
        // 排除「整行被注释掉」的假实现
        && !new RegExp('//\\s*' + earlyReturn.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')).test(platBlk));
    // /api/etl/control 的调用点只允许出现在 loadEtlCell 里，
    // 且 loadEtlCell 只能由 loadPlatform 调——文件级 includes 抓不到这种约束。
    const etlCtrlCalls = (homeSrc.match(/'\/api\/etl\/control'/g) || []).length;
    ok('ETL 控制接口只有一处调用点', etlCtrlCalls === 1, '实测 ' + etlCtrlCalls + ' 处');
    ok('ETL 控制接口的调用点在 loadEtlCell 内',
        (homeSrc.match(/async function loadEtlCell\(\) \{[\s\S]*?\n        \}/) || [''])[0]
            .includes("'/api/etl/control'"));
    // 单块失败只隐该块：三块各自 return null，整卡只在三块都空时才隐藏。
    ok('平台三块各自独立吞失败',
        (platBlk.match(/catch \(e\) \{\s*\n\s*return null;/g) || []).length === 0
        && (homeSrc.match(/catch \(e\) \{\s*\n\s*return null;    \/\/[^\n]*\n/g) || []).length
            + (homeSrc.match(/catch \(e\) \{\s*\n\s*return null;\n/g) || []).length >= 3);
    ok('三块全空时整卡隐藏', /if \(!html\) \{[\s\S]*?card\.hidden = true;/.test(platBlk));
    // 0 条规则算出的 0.0% 会被读成「全都不通过」，与实际相反
    ok('无质量样本时显示「—」而非 0.0%',
        /denom > 0 \? \(passed \/ denom \* 100\)\.toFixed\(1\) \+ '%' : '—'/.test(homeSrc));
    ok('平台运行态样式已沉淀', /\.plat-grid\s*\{/.test(cssCode) && /\.plat-cell\s*\{/.test(cssCode));
    ok('快捷入口样式已沉淀', /\.quick-row\s*\{[^}]*repeat\(4/.test(cssCode));

    // CTA 由能力驱动：写死 role 或恒给「去新建课题」都必须判失败。
    //
    // 判据必须是 WRITE，不是 PROJECT_WRITE。这两者在后端不是一回事：
    //   POST /api/projects → ApiController.requireWriter → RolePolicy.can(role, WRITE)
    //   WRITE       = PI | RA | ANALYST        （RolePolicy.java:161）
    //   PROJECT_WRITE = 仅 PI                  （RolePolicy.java:153）
    // 前端若拿 PROJECT_WRITE 判，RA/ANALYST 会在空态里看到「当前账号是浏览权限」，
    // 而同一屏顶部快捷入口正写着「新建课题」且他们点进去其实能建——
    // 页面自己打自己脸，这是 v6.4 修掉的 Bug，这条断言守住它不复发。
    ok('空态 CTA 由 WRITE 能力驱动（与 requireWriter 同源）',
        /hasCap\(caps, 'WRITE'\)/.test(homeSrc)
        && !/hasCap\(caps, 'PROJECT_WRITE'\)/.test(homeSrc)
        && /浏览全院课题/.test(homeSrc));
    // 老会话没有 capabilities 快照时按角色回落，回落范围必须覆盖
    // requireWriter 放行的全部三个角色——只认 PI 的话，RA/ANALYST
    // 在升级前建立的会话里又会掉回「浏览权限」。
    ok('无能力快照时回落角色覆盖 PI/RA/ANALYST',
        /var WRITER_ROLES = \['PI', 'RA', 'ANALYST'\]/.test(homeSrc)
        && /WRITER_ROLES\.indexOf\(session\.role\) > -1/.test(homeSrc));
    ok('能力判定兼容对象与数组两种形状',
        /Array\.isArray\(caps\)/.test(homeSrc) && /caps\[name\] === true/.test(homeSrc));

    // 里程碑置顶必须是两次 filter 拼接，不是 sort：
    // sort 比较函数返回 0 的稳定性依赖引擎实现，数据量一变顺序就漂。
    const pinBlk = (homeSrc.match(/function pinOverdueMilestones\([\s\S]*?\n        \}/) || [''])[0];
    ok('里程碑置顶用两次 filter 拼接（不用 sort）',
        (pinBlk.match(/\.filter\(/g) || []).length === 2
        && !/\.sort\(/.test(pinBlk)
        && /lead\.concat\(rest\)/.test(pinBlk));
    ok('里程碑判据是 bizType + URGENT',
        /m\.bizType === 'MILESTONE' && m\.level === 'URGENT'/.test(pinBlk));
    // 置顶必须发生在裁到 8 条之前，否则逾期的第 12 条永远上不来。
    // 判据只能盯「置顶调用点」与「唯一的 slice 调用」的相对位置，
    // 且调用点必须带 `= ` 前缀：直接找 `pinOverdueMilestones(rows` 会先命中
    // 函数定义那一行（定义永远在调用之前），反序实现照样过关——变异实测漏报。
    const pinCallAt = homeSrc.indexOf('= pinOverdueMilestones(rows');
    const sliceAt = homeSrc.indexOf('.slice(0, FEED_SIZE)');
    ok('置顶在截断之前生效',
        pinCallAt > -1 && sliceAt > -1 && pinCallAt < sliceAt
        && (homeSrc.match(/\.slice\(0, FEED_SIZE\)/g) || []).length === 1);

    // 偏好优先级：hiddenCards 的显式选择必须压过角色档位。
    // 判据是「isHidden 的检查在赋值/渲染之前」——它现在就在 loadMyWork 首行。
    const myWorkBlk = (homeSrc.match(/async function loadMyWork\(prefs, session\) \{[\s\S]*?\n        \}/) || [''])[0];
    ok('hiddenCards 检查在角色编排之前生效',
        /async function loadMyWork\(prefs, session\) \{\s*\n\s*if \(isHidden\(prefs, 'MY_PROJECTS'\)\) return;/
            .test(myWorkBlk));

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
        body: JSON.stringify({ username: TEST_USER, password: TEST_PASS }),
    });
    ok('登录成功', r.status === 200);

    // 页面返回的 HTML 必须包含挂载点（说明 forward 到正确文件）
    for (const [key, ids] of Object.entries({
        dashboard: ['kpisStay', 'kpisFact', 'trendChart', 'homeSearch', 'feedList'],
        cohort: ['filterForm', 'tableSlot'],
        settings: ['runtimeSlot'],
        // 自助绘图：左「数据来源」右「图型与字段」，下方挂 <canvas>。
        // 三个 id 分别对应一次取数会话的入口、图型开关与出图落点；
        // 缺任何一个，页面看着还在，实际点不动。
        visualize: ['moduleSel', 'codeSel', 'chartType', 'chart'],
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
