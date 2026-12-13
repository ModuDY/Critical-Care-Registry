// 用最小 DOM 桩真跑 cohort.html 的脚本，断言「观察项 / 检验」这两块的行为。
//
// 【为什么必须有这一层】用户的原话是「查询的地方也没有啊」。后端 SQL 对不对，
// 真库探针（tools/dm-probe/ItemFilterE2EProbe）能证明；但「页面上有没有这块、
// 点了按钮有没有反应、填的条件有没有真的进 filter_json」只能在这一层证明。
// 静态检查（语法能否解析）在这里是无效的：一个永远不执行的函数照样语法正确。
//
// 【桩里不做的事】不解析表格那种复杂 HTML —— 只在真需要子节点时（item-row 的
// select/option）才懒解析。否则桩要实现的解析器和产品代码一样多，测的就是桩。
const fs = require('fs');
const vm = require('vm');

const html = fs.readFileSync('src/main/resources/static/app/cohort.html', 'utf8');
const m = html.match(/<script>([\s\S]*?)<\/script>/);
if (!m) throw new Error('取不到 cohort.html 的内联脚本');
const script = m[1];

const VOID = new Set(['input', 'br', 'img', 'hr', 'meta', 'link']);

let pass = 0;
const fails = [];
// 逐条打 PASS / FAIL：tools/check-render.js 就是按这两个前缀数断言的。
// 只在最后打一句「全部通过」会被它数成 0 项——门禁照样能拦失败（退出码非 0），
// 但「这一页有多少条断言在守着」这个数字就凭空消失了。
function ok(cond, name, extra) {
    if (cond) {
        pass++;
        console.log('PASS ' + name);
        return;
    }
    const line = name + (extra === undefined ? '' : '  → ' + extra);
    fails.push(line);
    console.log('FAIL ' + line);
}

/**
 * 等异步链跑完。
 *
 * 只 `setImmediate` 一次是不够的：页面的提交/重置处理是 async 函数，里面有
 * 若干次 await（取数、渲染）。而「出口按钮的可用状态」是在取数**成功之后**
 * 才刷新的，早一个 tick 读到的还是上一次的状态。多轮 setImmediate 每轮都会
 * 先把微任务队列排空，故 5 轮足够且与真实时序无关（不依赖机器快慢）。
 */
function settle(rounds) {
    let p = Promise.resolve();
    const n = rounds || 5;
    for (let i = 0; i < n; i++) {
        p = p.then(() => new Promise((r) => setImmediate(r)));
    }
    return p;
}

/** 极简元素桩：只实现页面脚本真用到的那几个入口 */class El {
    constructor(tag) {
        this.tagName = String(tag).toUpperCase();
        this.children = [];
        this.parent = null;
        this.attrs = {};
        this._cls = new Set();
        this._h = {};
        this._html = '';
        this._parsed = true;
        this.textContent = '';
        this.value = '';
        this.title = '';
        this.disabled = false;
        this.hidden = false;
        this.style = {};
        this.dataset = {};
        this.options = [];
    }
    // canvas 元素才需要：页面把 getContext('2d') 的结果交给 Chart。
    // 桩不必真能画，但必须回一个对象，否则 mkChart 在取上下文那一步就断。
    getContext() { return { canvas: this }; }
    get className() { return Array.from(this._cls).join(' '); }
    set className(v) { this._cls = new Set(String(v || '').split(/\s+/).filter(Boolean)); }
    get classList() {
        const s = this._cls;
        return {
            add: (c) => s.add(c),
            remove: (c) => s.delete(c),
            contains: (c) => s.has(c),
            toggle: (c, on) => { if (on === undefined) { s.has(c) ? s.delete(c) : s.add(c); } else if (on) { s.add(c); } else { s.delete(c); } }
        };
    }
    set innerHTML(v) { this._html = String(v); this.children = []; this.options = []; this._parsed = false; }
    get innerHTML() { return this._html; }
    setAttribute(k, v) {
        this.attrs[k] = v;
        if (k === 'disabled') this.disabled = true;
        if (k === 'value') this.value = v;
    }
    getAttribute(k) { return this.attrs[k] === undefined ? null : this.attrs[k]; }
    // 刻意做成空实现：浏览器里 form.reset() 只还原**表单当时就在**的控件，
    // 不会碰 createElement 插进来的行。桩若在这里顺手清零，下面
    // 「重置后行被清空」的断言就会被桩自己满足，测不出 clearItemRows 有没有被调。
    reset() { }
    addEventListener(t, fn) { this._h[t] = fn; }
    _ensure() {
        if (this._parsed) return;
        this._parsed = true;
        this.children = [];
        const stack = [this];
        const re = /<\/([a-zA-Z]+)\s*>|<([a-zA-Z]+)([^>]*?)(\/?)>|([^<]+)/g;
        let mm;
        while ((mm = re.exec(this._html)) !== null) {
            const top = stack[stack.length - 1];
            if (mm[1]) {
                if (stack.length > 1) stack.pop();
            } else if (mm[2]) {
                const el = new El(mm[2]);
                const attrStr = mm[3] || '';
                const are = /([a-zA-Z-]+)(?:="([^"]*)")?/g;
                let am;
                while ((am = are.exec(attrStr)) !== null) {
                    if (am[1] === 'class') el.className = am[2] || '';
                    else el.setAttribute(am[1], am[2] === undefined ? '' : am[2]);
                }
                el.parent = top;
                top.children.push(el);
                if (!VOID.has(el.tagName.toLowerCase()) && !mm[4]) stack.push(el);
            } else if (mm[5]) {
                const t = mm[5];
                if (t.trim()) top.textContent += t.trim();
            }
        }
        this._syncSelects();
    }
    _syncSelects() {
        (function walk(node) {
            node.children.forEach((c) => {
                if (c.tagName === 'SELECT') {
                    c.options = c.children.filter((x) => x.tagName === 'OPTION');
                    // 浏览器的默认行为：没显式选中时 value 就是第一个 option
                    if (c.options.length && !c.value) c.value = c.options[0].value;
                }
                walk(c);
            });
        })(this);
    }
    appendChild(c) {
        c.parent = this;
        this.children.push(c);
        if (this.tagName === 'SELECT' && c.tagName === 'OPTION') {
            this.options.push(c);
            if (!this.value) this.value = c.value;
        }
        return c;
    }
    removeChild(c) {
        const i = this.children.indexOf(c);
        if (i >= 0) this.children.splice(i, 1);
        c.parent = null;
        return c;
    }
    _match(sel) {
        if (sel.startsWith('.')) return this._cls.has(sel.slice(1));
        if (sel.startsWith('#')) return this.attrs.id === sel.slice(1);
        return this.tagName === sel.toUpperCase();
    }
    querySelectorAll(sel) {
        this._ensure();
        const out = [];
        (function walk(node) {
            node.children.forEach((c) => { if (c._match(sel)) out.push(c); walk(c); });
        })(this);
        return out;
    }
    querySelector(sel) { return this.querySelectorAll(sel)[0] || null; }
}

/**
 * @param {Object} payloads 各接口的样例响应
 * @param {string} pageHtml 页面原文（读初始 hidden/disabled 用）
 * @param {string} search location.search
 * @param {string=} patch 可选：替换页面脚本里的一段源码。
 *   用来把某一道守卫**恒等化**（如让往返校验恒返回 true），
 *   从而单独验前面那几道守卫自己挡不挡得住 —— 否则它们永远被第三关兜底，
 *   删掉了也不会有任何断言变红（QA 的 M6/M7 就是这样穿过两道门禁的）。
 */
function build(payloads, pageHtml, search, patch) {
    const els = {};
    // 静态 HTML 上写死的初始属性必须搬进桩里。否则 `<span id="obsMatchWrap" hidden>`
    // 在桩里就是「可见」的，而断言「首屏不显示『且/或』」会被桩判成失败——
    // 那是桩与页面的差异，不是产品缺陷。反过来，桩若一律当成 hidden，
    // 又会让「该显示时显示了」这条断言白过。两边都得按 HTML 来。
    const initial = {};
    const tagRe = /<([a-zA-Z]+)([^>]*\bid="([^"]+)"[^>]*)>/g;
    let tm;
    while ((tm = tagRe.exec(pageHtml || '')) !== null) {
        const attrs = tm[2];
        initial[tm[3]] = {
            hidden: /(\s|^)hidden(\s|=|$)/.test(attrs),
            disabled: /(\s|^)disabled(\s|=|$)/.test(attrs)
        };
    }
    const get = (id) => {
        if (!els[id]) {
            els[id] = new El('div');
            els[id].attrs.id = id;
            const ini = initial[id];
            if (ini) { els[id].hidden = ini.hidden; els[id].disabled = ini.disabled; }
        }
        return els[id];
    };
    const apiCalls = [];

    // Chart 桩：只做两件事 —— 记下每次 new Chart 的配置，并提供 destroy()。
    //
    // 【为什么不直接跳过】图表块是 renderOverview 的一部分，语句顺序上排在
    // 表格之后、概览注脚之前。把 Chart 桩掉才能让 render() 整条走完；否则
    // 页面在这里抛错，后面所有断言读到的都是「渲染中断」的中间态。
    //
    // 【为什么桩里绝不算数】图上画出来几根柱子，取决于页面自己的分档逻辑
    // （10 岁一档、'未知' 单列、≥30 天合并）。桩若顺手把 counts 算一遍，
    // 「页面的分档对不对」就变成了「桩的分档对不对」，断言自己满足自己。
    // 桩只负责记录，分档的正确性由下面的断言从 chartCalls 里读回来核对。
    const chartCalls = [];
    class ChartStub {
        constructor(ctx, cfg) {
            this.ctx = ctx;
            this.config = cfg;
            this.destroyed = false;
            chartCalls.push(cfg);
        }
        destroy() { this.destroyed = true; }
    }

    const sandbox = {
        console,
        Chart: ChartStub,
        document: {
            getElementById: get,
            createElement: (t) => new El(t),
            querySelector: (sel) => (sel === '.shell' ? get('__shell') : null),
            querySelectorAll: () => [],
            addEventListener() { }
        },
        // search 可传：带 ?code= 进来时页面会把课题编码带进两个出口的地址，
        // 这一条只能在 location.search 有值时验，故做成参数。
        location: { search: search || '' },
        sessionStorage: { _d: {}, getItem(k) { return this._d[k] === undefined ? null : this._d[k]; }, setItem(k, v) { this._d[k] = v; } },
        URLSearchParams,
        setTimeout,
        Promise
    };
    sandbox.window = sandbox;

    // 【先跑真的 app.js，再覆盖 IO 入口】
    // 手写一个最小 CCR 桩的做法在这里是错的：页面脚本会调用 app.js 里
    // 越来越具体的函数（ctx / stepNo / nextStepBar），桩一漏就会
    // 「TypeError: xxx is not a function」——而这个失败既不说明产品有 bug，
    // 也不说明页面坏了，只说明桩追不上产品。工作台断言早就改成这个顺序了。
    // 顺序不能反：内联脚本一执行就要调这些函数，必须先存在。
    sandbox.window = sandbox;
    vm.createContext(sandbox);
    vm.runInContext(fs.readFileSync('src/main/resources/static/js/app.js', 'utf8'), sandbox);
    vm.runInContext(fs.readFileSync('src/main/resources/static/js/cohort-logic.js', 'utf8'), sandbox);
    vm.runInContext(fs.readFileSync('src/main/resources/static/js/cohort-wide.js', 'utf8'), sandbox);

    Object.assign(sandbox.CCR, {
        shell: async () => ({ role: 'PI', capabilities: { WRITE: true } }),
        escape: (s) => String(s == null ? '' : s),
        n: (x) => Number(x).toLocaleString('en-US'),
        dash: '—',
        caption: (t) => '<div class="caption">' + t + '</div>',
        tag: (t) => '<span class="tag">' + t + '</span>',
        // notice / warnNotice / errorNotice 必须返回**真元素**而不是 HTML 串：
        // 页面拿到它们之后是 slot.appendChild(n)，挂 HTML 串的桩会让
        // 「页首有一条提示」这类断言读不到节点。三者的形态按 app.js 原样
        // 复刻（.notice + n-{kind} + .k/.b），且 warnNotice 的标题是「说明」
        // 而不是「加载失败」—— 断言正是靠这个区分两者的语义。
        notice: (kind, label, text) => {
            const d = new El('div');
            d.className = 'notice n-' + kind;
            d.innerHTML = '<span class="k">' + String(label == null ? '' : label)
                + '</span><span class="b">' + String(text == null ? '' : text) + '</span>';
            return d;
        },
        errorNotice: (msg) => sandbox.CCR.notice('bad', '加载失败', sandbox.CCR.escape(msg)),
        warnNotice: (msg) => sandbox.CCR.notice('warn', '说明', sandbox.CCR.escape(msg)),
        skeleton: { table() { }, lines() { } },
        icon: () => '',
        NAV: [],
        api: async (path) => {
            apiCalls.push(path);
            const clean = path.split('?')[0];
            if (clean === '/api/projects/D10') return payloads.project || { projectCode: 'D10', cohortFilter: null };
            if (clean === '/api/variables') return payloads.variables;
            if (clean === '/api/variables/observe/stats') return payloads.obsStats;
            if (clean === '/api/variables/lab/stats') return payloads.labStats;
            if (clean === '/api/cohort/funnel') return payloads.funnel;
            if (clean === '/api/cohort') return payloads.cohort;
            throw new Error('桩未定义的接口：' + path);
        }
    });
    let src = script;
    if (patch) {
        // 找不到锚点就抛：桩若悄悄没打上，断言会白过，比测不到更糟
        if (src.indexOf(patch.from) < 0) {
            throw new Error('补丁锚点不存在：' + patch.from.slice(0, 60));
        }
        src = src.replace(patch.from, patch.to);
    }
    const done = vm.runInContext(src, sandbox);
    return { els, get, apiCalls, done, sandbox, chartCalls };
}

const VARIABLES = {
    groups: [
        {
            module: 'lab', name: '检验', items: [
                { code: '502227', name: '血小板计数', unit: '10^9/L', type: '数值（带单位）' },
                { code: '502229', name: '肌酐', unit: 'μmol/L', type: '数值（带单位）' }
            ]
        },
        {
            module: 'observe', name: '观察项', items: [
                { code: 'oi_tiwen', name: '体温', unit: '℃', type: '数值（带单位）' },
                { code: 'oi_cvp', name: '中心静脉压', unit: 'cmH2O', type: '数值（带单位）' },
                { code: 'oi_xinlv', name: '心率', unit: '次/分', type: '数值（带单位）' },
                { code: 'oi_dabian', name: '大便性状', unit: '', type: '文本' }
            ]
        }
    ]
};
const OBS_STATS = { items: [{ code: 'oi_tiwen', covered: 575 }, { code: 'oi_cvp', covered: 268 }, { code: 'oi_xinlv', covered: 574 }, { code: 'oi_dabian', covered: 12 }] };
const LAB_STATS = { items: [{ code: '502227', covered: 3154 }, { code: '502229', covered: 3151 }] };
const FUNNEL = { baseAvailable: 6623, finalCount: 523, consistent: true, steps: [] };
const COHORT = {
    total: 523, patientTotal: 498, filter: [], filterEmpty: false,
    rows: [{ patientId: 'P1', sex: '男', age: 67, ward: 'ICU-1', inDepart: '2025-01-04', outDepart: '2025-01-11', losDays: 7.2, diagnosis: '脓毒性休克', outcome: 'death' }],
    note: null,
    diagnosisCoverage: { covered: 511, total: 523, percent: 97.7 },
    // 观察项 8.8%（真库实测 576/6,623），检验 100%：
    // 两个数刻意一大一小，好让「<100% 才补成因、满覆盖不补」这条规则
    // 在同一次渲染里被正反各验一遍。
    itemCoverage: {
        observations: { covered: 46, total: 523, percent: 8.8 },
        labs: { covered: 523, total: 523, percent: 100 }
    }
};

(async function main() {
    const env = build({ variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS, funnel: FUNNEL, cohort: COHORT }, html);
    await env.done;
    // loadFunnel 是挂了不等的，放一个 tick 让它落定，免得后续断言读到半截
    await new Promise((r) => setImmediate(r));

    // ---- 1. 首屏：两块新区存在且为空 ----
    ok(env.get('obsRows').querySelectorAll('.item-row').length === 0, '首屏观察项区没有残留行');
    ok(env.get('obsRows').innerHTML === '', '首屏观察项区无占位噪声');
    ok(env.get('obsMatchWrap').hidden === true, '只有 1 行以下时不显示「且/或」');
    ok(env.get('total').textContent.indexOf('523') >= 0, '首屏显示人数', env.get('total').textContent);
    ok(env.get('itemCoverageNote').innerHTML === '', '没按项目筛时不说覆盖率（空表单下它没有对象）');

    // ---- 1b. 两个出口：首屏没有可带走的条件，必须禁用且说清为什么 ----
    // 这一条守的是「点过去条件丢了」那次事故：出口是链接时不带参数也能点，
    // 到了下游是一页全库结果，看起来完全正常，只是人换成了 6,623 例。
    ok(env.get('toDatasets').disabled === true, '首屏「保存为数据集」禁用（还没查过，没有条件可带）');
    ok(env.get('toBaseline').disabled === true, '首屏「去出 Table 1」禁用');
    // 禁用的理由必须写在 title 里：只灰掉不解释，用户会以为按钮坏了；
    // 而首屏那次自动查询带的是排序字段（sortBy/sortDesc），筛人条件其实是空的，
    // 故这里要的正是「跳过去就是全库」这句话。
    ok(String(env.get('toBaseline').title).indexOf('全库') > -1,
        '禁用时 title 说清「跳过去就是全库口径」', env.get('toBaseline').title);
    ok((env.get('toDatasets').getAttribute('data-href') || '') === '',
        '禁用时不留地址（留着就会带走上一组条件）');

    // ---- 2. 字典到位后按钮可用（此前是 disabled，防止「点了弹没有项目」）----
    ok(env.get('obsAdd').disabled === false, '字典到位后「＋ 添加观察项」可用');
    ok(env.get('labAdd').disabled === false, '字典到位后「＋ 添加检验项目」可用');

    // ---- 2b. 结果概览四张图：分档规则（桩只记录配置，断言从配置里读回来核对）----
    // 【为什么这块必须验】图上画错了不会报错，也不会有人发现 —— 一根柱子少算
    // 两例，看起来和真相一模一样。而分档是本页唯一「把连续值切成桶」的逻辑，
    // 切错的表现是「70 岁的人被算进 60–69」。故用边界值钉：
    // 0/9/10/89/90 与 0.5/3/7/14/30 各卡一次，再验缺失值单列「未知」而不是被当 0。
    await checkOverviewBins();

    // 同一份截断明细，只有四个分布都覆盖完整分析分母时才能出图。
    const summary = {
        count: 250, age: [0, 0, 0, 0, 0, 0, 240, 10, 0, 0, 0],
        los: [12, 20, 120, 98, 0, 0], sex: { 男: 150, 女: 100 },
        outcome: { discharge: 220, death: 30 }
    };
    for (const overview of [summary, undefined, { ...summary, sex: { 男: 150 } }]) {
        const page = build({
            variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS, funnel: FUNNEL,
            cohort: {
                total: 350, patientTotal: 280, unitTotal: 250, unitLabel: '例患者',
                rows: [{ age: 32, sex: '男', losDays: 2 }], filter: [], filterEmpty: false, overview
            }
        }, html);
        await settle();
        if (overview === summary) {
            ok(page.chartCalls.length === 4 && page.chartCalls.every(chart =>
                chart.data.datasets[0].data.reduce((sum, n) => sum + n, 0) === 250),
                '明细截断后四图均使用完整分析分母');
            ok(page.get('resultScope').textContent.includes('250 例患者'), '概况显示索引后的单位及数量');
        } else {
            ok(page.chartCalls.length === 0 && page.get('overviewCharts').hidden
                && page.get('resultScope').textContent.includes('暂不可用'), '汇总缺失或分母不匹配时隐藏图表并说明原因');
        }
    }

    async function checkOverviewBins() {
        // 每个人都在某个边界上：年龄 0、9、10、89、90、缺失；停留 0.5、3、7、14、30、缺失
        const rows = [
            { patientId: 'A', sex: '男', age: 0, losDays: 0.5, outcome: 'discharge' },
            { patientId: 'B', sex: '男', age: 9, losDays: 3, outcome: 'death' },
            { patientId: 'C', sex: '女', age: 10, losDays: 7, outcome: 'transfer_ward' },
            { patientId: 'D', sex: '女', age: 89, losDays: 14, outcome: 'hospice' },
            { patientId: 'E', sex: '', age: 90, losDays: 30, outcome: '' },
            { patientId: 'F', sex: '未知', age: null, losDays: null, outcome: null }
        ];
        const env2 = build({
            variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS, funnel: FUNNEL,
            cohort: {
                total: 6, patientTotal: 6, filter: [], filterEmpty: false, rows,
                note: null, diagnosisCoverage: null, itemCoverage: null
            }
        }, html);
        // 这个页面的启动链靠定时回调推进（不等 await），故用 settle 让队列排空；
        // 不能等 build 返回的 done —— 它不是 Promise。
        await settle();
        {
            const calls = env2.chartCalls;
            ok(calls.length === 4, '渲染 4 张概览图（年龄/停留/性别/结局）', String(calls.length));
            if (calls.length !== 4) return;

            const [age, los, sex, out] = calls;

            // 年龄：0–9 一档，故 0 与 9 落同一桶、10 进下一桶；90+ 单列
            ok(age.type === 'bar', '年龄用柱状（分布要看形状）', age.type);
            const ageD = age.data.datasets[0].data;
            const ageAt = (label) => ageD[age.data.labels.indexOf(label)];
            ok(ageAt('0–9') === 2, '0 岁与 9 岁同属 0–9', String(ageAt('0–9')));
            ok(ageAt('10–19') === 1, '10 岁进 10–19（不留在 0–9）', String(ageAt('10–19')));
            ok(ageAt('80–89') === 1, '89 岁进 80–89', String(ageAt('80–89')));
            ok(ageAt('90+') === 1, '90 岁进 90+ 而不是截到 89', String(ageAt('90+')));
            ok(ageAt('未知') === 1, '年龄缺失单列「未知」而不是并入 0–9',
                String(ageAt('未知')));
            ok(ageD.reduce((a, b) => a + b, 0) === rows.length,
                '年龄各桶之和等于行数（不重不漏）', String(ageD.reduce((a, b) => a + b, 0)));

            // 停留：临床分界 3 / 7 / 14 / 30
            const losD = los.data.datasets[0].data;
            const losAt = (label) => losD[los.data.labels.indexOf(label)];
            ok(losAt('0–2') === 1, '0.5 天进 0–2', String(losAt('0–2')));
            ok(losAt('3–6') === 1, '整 3 天进 3–6（边界归右桶）', String(losAt('3–6')));
            ok(losAt('7–13') === 1, '整 7 天进 7–13', String(losAt('7–13')));
            ok(losAt('14–29') === 1, '整 14 天进 14–29', String(losAt('14–29')));
            ok(losAt('≥ 30') === 1, '整 30 天进 ≥ 30', String(losAt('≥ 30')));
            ok(losAt('未知') === 1, '停留缺失单列「未知」', String(losAt('未知')));
            ok(losD.reduce((a, b) => a + b, 0) === rows.length, '停留各桶之和等于行数');

            // 性别/结局：构成图用环图，且空值归「未知」而不是丢掉
            ok(sex.type === 'doughnut', '性别用环图（看构成）', sex.type);
            const sexLabels = sex.data.labels;
            ok(sexLabels.indexOf('男') > -1 && sexLabels.indexOf('女') > -1, '性别含男/女', sexLabels.join(','));
            ok(sexLabels.indexOf('未知') > -1, '性别空值归「未知」（不是被丢掉）', sexLabels.join(','));
            ok(sex.data.datasets[0].data.reduce((a, b) => a + b, 0) === rows.length,
                '性别各片之和等于行数');

            ok(out.type === 'doughnut', '结局用环图', out.type);
            const outLabels = out.data.labels;
            // 结局码要翻成中文再上标签：图上直接印 death 就是没给读者看
            ok(outLabels.indexOf('死亡') > -1, '结局标签翻成中文（死亡）', outLabels.join(','));
            ok(outLabels.indexOf('death') < 0, '不得把原始码 death 印在图上', outLabels.join(','));
            ok(outLabels.indexOf('未知') > -1, '结局空值归「未知」', outLabels.join(','));
            ok(out.data.datasets[0].data.reduce((a, b) => a + b, 0) === rows.length,
                '结局各片之和等于行数');

            // 概览注脚必须写清分母：队列 6 行全返回时说的是「6 例」
            const note = env2.get('overviewNote').textContent;
            ok(note.indexOf('6') > -1, '概览注脚写出分母', note);
            ok(note.indexOf('前 6 行') < 0, '没被截断时不说「前 N 行」', note);
        }
    }

    // ---- 3. 点一次「＋ 添加观察项」真的加出一行 ----
    env.get('obsAdd')._h.click();
    const rows1 = env.get('obsRows').querySelectorAll('.item-row');
    ok(rows1.length === 1, '点「＋ 添加观察项」出现 1 行', String(rows1.length));
    const sel = rows1[0].querySelector('.item-code');
    // 覆盖数降序：体温 575 > 心率 574 > 中心静脉压 268 > 大便性状 12
    const codes = sel.options.map((o) => o.value);
    ok(codes.length === 4, '下拉包含字典里全部观察项', codes.join(','));
    ok(codes[0] === 'oi_tiwen', '首项是覆盖最高的项目（体温 575）', codes[0]);
    ok(codes[codes.length - 1] === 'oi_dabian', '覆盖最低的沉到最后（大便性状 12）', codes[codes.length - 1]);
    ok(rows1[0].querySelector('.unit').textContent === '℃', '单位跟着项目走', rows1[0].querySelector('.unit').textContent);

    // ---- 4. 文本型项目：数值框置灰，不隐藏 ----
    sel.value = 'oi_dabian';
    sel._h.change();
    ok(rows1[0].querySelector('.item-min').disabled === true, '文本型项目把「≥」框置灰');
    ok(rows1[0].querySelector('.item-max').disabled === true, '文本型项目把「≤」框置灰');
    ok(rows1[0].querySelector('.item-min').style.display !== 'none', '置灰而不是隐藏（隐藏会被读成点坏了）');
    sel.value = 'oi_cvp';
    sel._h.change();
    ok(rows1[0].querySelector('.item-min').disabled === false, '换回数值型项目后重新可用');

    // ---- 5. 第二行才出现「且/或」 ----
    env.get('obsAdd')._h.click();
    ok(env.get('obsMatchWrap').hidden === false, '≥2 行时出现「且/或」');
    const rows2 = env.get('obsRows').querySelectorAll('.item-row');
    ok(rows2.length === 2, '第二行加出来了', String(rows2.length));

    // ---- 6. 删掉一行后「且/或」又收起 ----
    rows2[1].querySelector('.item-del')._h.click();
    ok(env.get('obsMatchWrap').hidden === true, '删到只剩 1 行时「且/或」收起');

    // ---- 7. 检验一行 ----
    env.get('labAdd')._h.click();
    const labRows = env.get('labRows').querySelectorAll('.item-row');
    ok(labRows.length === 1, '点「＋ 添加检验项目」出现 1 行', String(labRows.length));
    ok(labRows[0].querySelector('.item-code').options[0].value === '502227',
        '检验首项是按覆盖降序的血小板计数');

    // ---- 8. 填条件 → 提交 → 校验真的进了 filter_json ----
    const obsRow = env.get('obsRows').querySelectorAll('.item-row')[0];
    obsRow.querySelector('.item-code').value = 'oi_cvp';
    obsRow.querySelector('.item-code')._h.change();
    obsRow.querySelector('.item-min').value = '10';
    obsRow.querySelector('.item-hours').value = '24';
    const labRow = env.get('labRows').querySelectorAll('.item-row')[0];
    labRow.querySelector('.item-min').value = '200';

    env.apiCalls.length = 0;
    const prevented = { v: false };
    await env.get('filterForm')._h.submit({ preventDefault() { prevented.v = true; } });
    await new Promise((r) => setImmediate(r));
    ok(prevented.v === true, '表单提交被拦下（不整页刷新）');

    const cohortCall = env.apiCalls.find((p) => p.indexOf('/api/cohort?') === 0 || p.indexOf('/api/cohort') === 0 && p.indexOf('funnel') < 0);
    ok(!!cohortCall, '提交后发出了队列查询', env.apiCalls.join(' | '));
    const fm = /filter=([^&]+)/.exec(cohortCall || '');
    ok(!!fm, '查询串里带 filter', cohortCall);
    const f = fm ? JSON.parse(decodeURIComponent(fm[1])) : {};

    ok(Array.isArray(f.observations) && f.observations.length === 1, 'observations 进了 filter_json',
        JSON.stringify(f.observations));
    ok(f.observations && f.observations[0].itemCode === 'oi_cvp', '用的是项目编码',
        f.observations && f.observations[0].itemCode);
    ok(f.observations && f.observations[0].itemName === '中心静脉压', '带上项目名称（离线回显要用）',
        f.observations && f.observations[0].itemName);
    ok(f.observations && f.observations[0].min === 10, '下限进了条件', f.observations && f.observations[0].min);
    ok(f.observations && f.observations[0].withinHours === 24, '时间窗进了条件', f.observations && f.observations[0].withinHours);
    ok(f.observations && !('max' in f.observations[0]), '没填的上限不得凭空补一个值',
        JSON.stringify(f.observations && f.observations[0]));
    ok(f.observationMatch === undefined, '单项不传连接方式（传了就是 filter_json 里的噪声）', String(f.observationMatch));
    ok(Array.isArray(f.labs) && f.labs.length === 1, 'labs 进了 filter_json', JSON.stringify(f.labs));
    ok(f.labs && f.labs[0].min === 200, '检验下限进了条件', f.labs && f.labs[0].min);
    ok(f.labs && !('withinHours' in f.labs[0]), '检验没填时间窗就不传（= 住院全程）');

    // ---- 8b. 查询成功后两个出口放开，地址里带的是同一份条件 ----
    // 逐项比对而不是只查「有没有 filter=」：出口带错条件的表现是
    // 「下游算的是另一批人」，而地址栏里一个 filter= 一样能让断言通过。
    ok(env.get('toDatasets').disabled === false, '查询后「保存为数据集」可用');
    ok(env.get('toBaseline').disabled === false, '查询后「去出 Table 1」可用');
    const dsHref = env.get('toDatasets').getAttribute('data-href') || '';
    const baseHref = env.get('toBaseline').getAttribute('data-href') || '';
    ok(dsHref.indexOf('/app/datasets?filter=') === 0, '「保存为数据集」指向数据集页并带 filter', dsHref);
    ok(baseHref.indexOf('/app/baseline?filter=') === 0, '「去出 Table 1」指向基线页并带 filter', baseHref);
    ok(dsHref.indexOf('code=') < 0, '没有课题时不塞一个空的 code 参数', dsHref);
    const dsFilter = JSON.parse(decodeURIComponent((/filter=([^&]+)/.exec(dsHref) || [])[1] || 'null'));
    ok(dsFilter && dsFilter.observations && dsFilter.observations[0].itemCode === 'oi_cvp'
        && dsFilter.labs && dsFilter.labs[0].min === 200,
        '出口带走的条件与本次查询逐项一致', dsHref);
    const baseFilter = JSON.parse(decodeURIComponent((/filter=([^&]+)/.exec(baseHref) || [])[1] || 'null'));
    ok(baseFilter && JSON.stringify(baseFilter) === JSON.stringify(dsFilter),
        '两个出口带的是同一份条件（不是各存一份）', baseHref);

    // ---- 9. 空串不能变成 0 ----
    obsRow.querySelector('.item-min').value = '';
    env.apiCalls.length = 0;
    await env.get('filterForm')._h.submit({ preventDefault() { } });
    const fm2 = /filter=([^&]+)/.exec(env.apiCalls.find((p) => p.indexOf('/api/cohort') === 0) || '');
    const f2 = fm2 ? JSON.parse(decodeURIComponent(fm2[1])) : {};
    ok(!('min' in (f2.observations || [])[0]), '清空下限后不得留下 min:0（Number("")===0 的坑）',
        JSON.stringify((f2.observations || [])[0]));

    // ---- 10. 覆盖率提示：只在按项目筛时出现，且成因写「没装载」 ----
    const covNote = env.get('itemCoverageNote').innerHTML;
    ok(covNote.indexOf('46/523') >= 0, '覆盖率分子分母都用后端的数', covNote);
    ok(covNote.indexOf('8.8%') >= 0, '百分比用后端给的，不自己另算一遍', covNote);
    ok(covNote.indexOf('条停留') >= 0, '覆盖率分母写「条停留」', covNote);
    ok(covNote.indexOf('尚未装载到全部停留') >= 0,
        '覆盖率不足时补成因，且成因写「没装载」', covNote);
    ok(covNote.indexOf('病人没做过') < 0,
        '不得写成「病人没做过」（那是把数据缺口说成临床事实）', covNote);
    // 满覆盖（检验 100%）时那句话必须不出现：成因解释的是「人为什么少」，
    // 人没少就不需要。两种情形在同一次渲染里各验一遍，规则才算被钉住。
    ok(covNote.indexOf('没接进来的项目') < 0,
        '覆盖率 100% 时不再补成因（解释对象不存在）', covNote);

    // ---- 11. 表注：命中依据不在表格列里 ----
    const tableNote = env.get('tableNote').innerHTML;
    ok(tableNote.indexOf('表格各列不含观察值') >= 0, '表注说明命中依据不在表里', tableNote);
    ok(tableNote.indexOf('任一时刻') >= 0, '表注说明「任一时点」口径', tableNote);

    // ---- 12. 重置：动态行必须被清掉（form.reset 碰不到它们）----
    env.get('resetBtn')._h.click();
    await new Promise((r) => setImmediate(r));
    ok(env.get('obsRows').querySelectorAll('.item-row').length === 0, '重置后观察项行被清空');
    ok(env.get('labRows').querySelectorAll('.item-row').length === 0, '重置后检验行被清空');
    ok(env.get('obsMatchWrap').hidden === true, '重置后「且/或」收起');
    ok(env.get('itemCoverageNote').innerHTML === '', '重置后覆盖率提示被清掉（否则挂在新条件下面）');
    // 重置把条件清空了，出口必须跟着收回去：留着可用态，点过去就是全库
    await settle();
    ok(env.get('toDatasets').disabled === true, '重置后「保存为数据集」重新禁用（条件已清空）');
    ok(env.get('toBaseline').disabled === true, '重置后「去出 Table 1」重新禁用');
    ok((env.get('toBaseline').getAttribute('data-href') || '') === '', '重置后不残留旧地址');

    // ---- 13. 带 ?code= 进来：出口地址里一并带课题编码 ----
    // 不带编码的表现是「下游页不知道自己在给哪个课题干活」，而带一个空 code=
    // 更糟：后端会按一个不存在的课题去查快照。
    const env2 = build({
        variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS,
        funnel: FUNNEL, cohort: COHORT
    }, html, '?code=D10');
    await env2.done;
    await settle();
    ok(env2.get('boundBar').hidden === false, '带编码进来时显示「正在为课题 D10 框队列」');
    ok(env2.get('toDatasets').disabled === true, '带编码但还没查询时出口仍禁用（条件不能凭空带走）');

    env2.get('q').value = 'P1';
    env2.apiCalls.length = 0;
    await env2.get('filterForm')._h.submit({ preventDefault() { } });
    await new Promise((r) => setImmediate(r));
    const dsHref2 = env2.get('toDatasets').getAttribute('data-href') || '';
    const baseHref2 = env2.get('toBaseline').getAttribute('data-href') || '';
    ok(dsHref2.indexOf('/app/datasets?filter=') === 0, '带编码时「保存为数据集」也带 filter', dsHref2);
    ok(/[?&]code=D10(&|$)/.test(dsHref2), '「保存为数据集」地址里带课题编码', dsHref2);
    ok(/[?&]code=D10(&|$)/.test(baseHref2), '「去出 Table 1」地址里带课题编码', baseHref2);
    const f13 = JSON.parse(decodeURIComponent((/filter=([^&]+)/.exec(dsHref2) || [])[1] || 'null'));
    ok(f13 && f13.keyword === 'P1', '编码与条件并存时两者都在（不互相顶掉）', dsHref2);

    // ====================================================================
    const projectPage = async project => {
        const page = build({ variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS,
            funnel: FUNNEL, cohort: COHORT, project }, html, '?code=D10');
        await page.done;
        await settle();
        return page;
    };
    const restored = await projectPage({ projectName: '测试课题', cohortFilter: '{"ageMin":18}', cohortSize: COHORT.total });
    const queries = restored.apiCalls.filter(path => path.startsWith('/api/cohort?'));
    ok(queries.length === 1 && JSON.parse(new URLSearchParams(queries[0].split('?')[1]).get('filter')).ageMin === 18,
        '从课题进入时首次查询直接使用已保存条件');
    ok(restored.get('ageMin').value === '18', '课题年龄条件回填到可编辑表单');
    const failed = await projectPage({ error: '课题读取失败' });
    ok(!failed.apiCalls.some(path => path.startsWith('/api/cohort')), '读取课题失败时暂停查询');
    const missing = await projectPage({ cohortSize: 25, cohortFilter: null });
    ok(!missing.apiCalls.some(path => path.startsWith('/api/cohort')), '已存停留数但缺少条件时暂停查询');
    const full = await projectPage({ cohortSize: COHORT.total, cohortFilter: '{}' });
    ok(full.sandbox.CCR.ctx.scopeProjectCode() === 'D10', '明确保存全部停留时保留该课题的数据范围');
    const unbound = await projectPage({ cohortSize: 0, cohortFilter: '{}' });
    ok(!unbound.sandbox.CCR.ctx.scopeProjectCode(), '空条件配零条停留时不认作已保存的全库队列');
    const malformed = await projectPage({ cohortFilter: '{"ageMin":"无效年龄"}' });
    ok(!malformed.apiCalls.some(path => path.startsWith('/api/cohort')), '课题条件无法还原时不会查询全库');

    // 14. 入口 ?filter=：从数据集 / Table 1 页回到本页复核，条件必须接回来。
    //
    // 【为什么这一组断言是本页最要紧的一组】出口 exportHref() 一直会带
    // filter=，而入口只读 ?code=。于是「构建数据集后回队列复核」这一跳
    // 回来时表单是空的、页面按无条件下发 /api/cohort?limit=200 ——
    // 出来的是全库口径。科研场景里这张表会被当成「我筛过的那批人」
    // 写进论文，而它只是分母从 523 换成了 6,623。
    // ====================================================================
    await checkEntryFilter();

    async function checkEntryFilter() {
        // ---- 14a. 带真条件 + code 进来：表单、请求、出口三处同源 ----
        const entryFilter = {
            keyword: 'P100231',
            diagnosisKeywords: ['脓毒症', '急性肾损伤'],
            diagnosisMode: 'ANY',
            excludedDiagnosisKeywords: ['排除甲', '排除乙'],
            drugKeyword: '万古霉素',
            ageMin: 18, ageMax: 80,
            sofaMin: 8,
            kdigoMax: 2,
            inDepartFrom: '2025-01-01', inDepartTo: '2025-12-31',
            genders: ['男'],
            onlyDeceased: true,
            observations: [{ itemCode: 'oi_cvp', itemName: '中心静脉压', min: 10, withinHours: 24 }],
            labs: [{ itemCode: '502229', itemName: '肌酐', min: 120 }],
            sortBy: 'sofa', sortDesc: false
        };
        const envF = build({
            variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS,
            funnel: FUNNEL, cohort: COHORT
        }, html, '?code=D10&filter=' + encodeURIComponent(JSON.stringify(entryFilter)));
        await envF.done;
        await settle();

        // 表单控件必须真的显示这组条件：用户回这一页是要复核自己筛了什么，
        // 一个空表单等于什么都没接回来。
        ok(envF.get('q').value === 'P100231', '入口回填：关键词写回表单', envF.get('q').value);
        ok(envF.get('drugKeyword').value === '万古霉素', '入口回填：用药写回表单', envF.get('drugKeyword').value);
        ok(envF.get('ageMin').value === '18' && envF.get('ageMax').value === '80',
            '入口回填：年龄区间两端都写回', envF.get('ageMin').value + '/' + envF.get('ageMax').value);
        ok(envF.get('sofaMin').value === '8' && envF.get('sofaMax').value === '',
            '入口回填：只填一端时另一端保持空（不凭空补 0）', envF.get('sofaMin').value + '/' + envF.get('sofaMax').value);
        ok(envF.get('kdigoMax').value === '2', '入口回填：KDIGO 上限写回', envF.get('kdigoMax').value);
        ok(envF.get('inDepartFrom').value === '2025-01-01' && envF.get('inDepartTo').value === '2025-12-31',
            '入口回填：时间窗写回', envF.get('inDepartFrom').value + '~' + envF.get('inDepartTo').value);
        ok(envF.get('sexM').checked === true && envF.get('sexF').checked === false,
            '入口回填：性别只勾选带过来的那一个');
        ok(envF.get('onlyDeceased').checked === true, '入口回填：仅已故勾上');
        // 诊断两个词 → 提示块与「且/或」必须出现，且拆回来还是两个词
        ok(envF.get('diagHint').hidden === false, '入口回填：多诊断时提示块出现');
        ok(envF.get('diagParsed').textContent.indexOf('已识别 2 个诊断') >= 0,
            '入口回填：诊断仍被拆成 2 个词（没被回填自己劈开或并掉）', envF.get('diagParsed').textContent);
        ok(envF.get('diagnosisMode').value === 'ANY', '入口回填：诊断连接方式写回', envF.get('diagnosisMode').value);
        // 项目条件行必须真的建出来（字典已到位）
        const obsRowsF = envF.get('obsRows').querySelectorAll('.item-row');
        ok(obsRowsF.length === 1, '入口回填：观察项条件行建出来了', String(obsRowsF.length));
        ok(obsRowsF.length === 1 && obsRowsF[0].querySelector('.item-code').value === 'oi_cvp',
            '入口回填：观察项选中的就是带过来的编码');
        ok(obsRowsF.length === 1 && obsRowsF[0].querySelector('.item-min').value === '10'
            && obsRowsF[0].querySelector('.item-max').value === ''
            && obsRowsF[0].querySelector('.item-hours').value === '24',
            '入口回填：观察项的下限/上限/时间窗逐项写回',
            obsRowsF.length ? obsRowsF[0].querySelector('.item-min').value + '|'
                + obsRowsF[0].querySelector('.item-max').value + '|'
                + obsRowsF[0].querySelector('.item-hours').value : '');
        const labRowsF = envF.get('labRows').querySelectorAll('.item-row');
        ok(labRowsF.length === 1 && labRowsF[0].querySelector('.item-code').value === '502229'
            && labRowsF[0].querySelector('.item-min').value === '120',
            '入口回填：检验条件行与下限写回');
        ok(envF.get('sortBy').value === 'sofa' && envF.get('sortDesc').value === 'false',
            '入口回填：排序方式写回（复核的表要与当初同一顺序）',
            envF.get('sortBy').value + '/' + envF.get('sortDesc').value);
        // 表单必须展开：收起态 + 条件区 = 用户看不见自己筛了什么
        ok(envF.get('filterForm').hidden === false, '入口回填：带条件进来时表单展开');
        ok(envF.get('filterForm').hidden === false
            && envF.sandbox.sessionStorage.getItem('ccr.cohort.filterOpen') !== '1',
            '入口回填：展开但不写 sessionStorage（那是用户自己的偏好）',
            String(envF.sandbox.sessionStorage.getItem('ccr.cohort.filterOpen')));
        // 带 code 时 boundBar 照旧
        ok(envF.get('boundBar').hidden === false, '带 filter 时 code 的 boundBar 逻辑不变');

        // 请求必须带条件 —— 这是本次修复的核心判据：不能下发全库口径。
        const cohortCallF = envF.apiCalls.filter((p) => p.indexOf('/api/cohort') === 0
            && p.indexOf('funnel') < 0);
        ok(cohortCallF.length === 1, '带条件进来时只发一次队列查询（不先白跑一趟全库）',
            String(cohortCallF.length) + ' 次: ' + cohortCallF.join(' | '));
        const fmF = /filter=([^&]+)/.exec(cohortCallF[0] || '');
        ok(!!fmF, '入口回填后队列请求带 filter（不是 /api/cohort?limit=200）', cohortCallF[0]);
        const sentF = fmF ? JSON.parse(decodeURIComponent(fmF[1])) : {};
        ok(envF.get('excludedDiagnosisKeywords').value === '排除甲，排除乙'
            && sentF.excludedDiagnosisKeywords?.join(',') === '排除甲,排除乙',
            '回填排除条件和纳入条件后，两者独立提交');
        ok(sentF.keyword === 'P100231' && sentF.drugKeyword === '万古霉素'
            && sentF.ageMin === 18 && sentF.sofaMin === 8 && sentF.kdigoMax === 2
            && sentF.onlyDeceased === true,
            '请求带的是带过来的那组条件', JSON.stringify(sentF));
        ok(Array.isArray(sentF.diagnosisKeywords) && sentF.diagnosisKeywords.length === 2
            && sentF.diagnosisMode === 'ANY',
            '请求里诊断仍是 2 个词 + 且/或连接方式', JSON.stringify(sentF.diagnosisKeywords));
        ok(Array.isArray(sentF.observations) && sentF.observations.length === 1
            && sentF.observations[0].itemCode === 'oi_cvp' && sentF.observations[0].min === 10
            && sentF.observations[0].withinHours === 24,
            '请求里观察项条件逐项一致', JSON.stringify(sentF.observations));
        ok(Array.isArray(sentF.labs) && sentF.labs.length === 1
            && sentF.labs[0].itemCode === '502229' && sentF.labs[0].min === 120,
            '请求里检验条件逐项一致', JSON.stringify(sentF.labs));

        // 出口必须继续带条件：否则回填了也带不走，下一跳又丢一遍。
        const hrefF = envF.get('toDatasets').getAttribute('data-href') || '';
        ok(envF.get('toDatasets').disabled === false, '入口回填后出口可用（有条件、有结果）');
        ok(hrefF.indexOf('/app/datasets?filter=') === 0, '入口回填后出口仍带 filter', hrefF);
        const outF = JSON.parse(decodeURIComponent((/filter=([^&]+)/.exec(hrefF) || [])[1] || 'null'));
        ok(outF?.excludedDiagnosisKeywords?.join(',') === '排除甲,排除乙', '保存数据集时保留排除条件');
        ok(outF && outF.keyword === 'P100231' && outF.sofaMin === 8
            && outF.observations && outF.observations[0].itemCode === 'oi_cvp'
            && outF.labs && outF.labs[0].min === 120,
            '出口带走的是同一份条件（回填后 lastFilter 已同步）', hrefF);
        ok(/[?&]code=D10(&|$)/.test(hrefF), '出口仍带课题编码（filter 不把 code 顶掉）', hrefF);

        // ---- 14b. JSON.parse 失败：静默降级 + 温和提示，绝不白屏 ----
        const envBad = build({
            variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS,
            funnel: FUNNEL, cohort: COHORT
        }, html, '?filter=' + encodeURIComponent('这不是JSON'));
        await envBad.done;
        await settle();
        const badCall = envBad.apiCalls.filter((p) => p.indexOf('/api/cohort') === 0
            && p.indexOf('funnel') < 0);
        ok(badCall.length >= 1, 'filter 损坏时仍然发出队列查询（不白屏、不停在骨架）',
            badCall.join(' | '));
        // 桩里 <select id="sortBy"> 没有 options，value 是空串，collect() 会
        // 写进 sortBy:''——那是排序字段、不是筛人条件（hasRealFilter 判 false）。
        // 故「无条件下发」的判据是「请求里没有任何筛人字段」，而不是「没有 filter=」。
        const noScreening = (call) => {
            const m = /filter=([^&]+)/.exec(call || '');
            if (!m) return true;
            let o;
            try { o = JSON.parse(decodeURIComponent(m[1])); } catch (e) { return false; }
            return Object.keys(o).every((k) => k === 'sortBy' || k === 'sortDesc');
        };
        ok(badCall.length >= 1 && noScreening(badCall[0]),
            'filter 损坏时按无条件下发（不带半份坏条件）', badCall[0]);
        const badSlot = envBad.get('noticeSlot');
        ok(badSlot.children.length === 1, 'filter 损坏时页首有一条提示', String(badSlot.children.length));
        ok(badSlot.children.length === 1 && badSlot.children[0].className.indexOf('n-warn') >= 0,
            '提示用 warn 语义（口径需要说明，不是「加载失败」）',
            badSlot.children.length ? badSlot.children[0].className : '');
        const badText = badSlot.children.length ? badSlot.children[0].innerHTML : '';
        ok(badText.indexOf('全库口径') >= 0, '提示写明「下面是全库口径」', badText);
        ok(badText.indexOf('不是筛过的队列') >= 0, '提示写明「不是筛过的队列」', badText);
        // 不得把「加载失败」当结论：接口是通的、数据是真数据
        ok(badText.indexOf('加载失败') < 0, '提示不得自称「加载失败」（接口是通的）', badText);
        // 降级后表单必须是空的：留半份条件，提示说无条件而请求带条件，两处对不上
        ok(envBad.get('q').value === '' && envBad.get('ageMin').value === ''
            && envBad.get('obsRows').querySelectorAll('.item-row').length === 0,
            'filter 损坏时表单保持空态（不留半份条件）');
        ok(envBad.get('total').textContent.indexOf('523') >= 0,
            'filter 损坏时结果照常渲染（不白屏）', envBad.get('total').textContent);

        // ---- 14c. 结构不符（合法 JSON 但不是条件对象）：同样降级 ----
        // 数组、字符串、数字都是「解析成功但不可用」，走的是另一条分支，
        // 只验 14b 会漏掉它 —— 而 URL 被手改时最常见的正是这一类。
        for (const bad of ['[1,2,3]', '"只是字符串"', '42', 'null']) {
            const envBad2 = build({
                variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS,
                funnel: FUNNEL, cohort: COHORT
            }, html, '?filter=' + encodeURIComponent(bad));
            await envBad2.done;
            await settle();
            const c2 = envBad2.apiCalls.filter((p) => p.indexOf('/api/cohort') === 0
                && p.indexOf('funnel') < 0);
            ok(c2.length >= 1 && noScreening(c2[0])
                && envBad2.get('noticeSlot').children.length === 1,
                'filter=' + bad + ' 时降级为无条件并给提示',
                (c2[0] || '(无请求)') + ' / 提示 ' + envBad2.get('noticeSlot').children.length + ' 条');
        }

        // ---- 14d. 未知字段：宁可整条判不可用，也不悄悄放宽 ----
        // 跳过一个不认识字段 = 悄悄放宽条件，页面照出一张「看起来筛过」的表。
        const envUnknown = build({
            variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS,
            funnel: FUNNEL, cohort: COHORT
        }, html, '?filter=' + encodeURIComponent(JSON.stringify({ ageMin: 18, hospitalId: 7 })));
        await envUnknown.done;
        await settle();
        const cU = envUnknown.apiCalls.filter((p) => p.indexOf('/api/cohort') === 0
            && p.indexOf('funnel') < 0);
        ok(cU.length >= 1 && noScreening(cU[0]),
            '含未知字段时整条判不可用（不得只回填认得的那部分）', cU[0]);
        ok(envUnknown.get('ageMin').value === '', '含未知字段时已回填的部分被清掉',
            envUnknown.get('ageMin').value);
        ok(envUnknown.get('noticeSlot').children.length === 1
            && envUnknown.get('noticeSlot').children[0].innerHTML.indexOf('hospitalId') >= 0,
            '提示里点名是哪个字段不认识');

        // ---- 14e. 项目编码不在字典里：同样判不可用，不静默丢掉那一行 ----
        const envNoItem = build({
            variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS,
            funnel: FUNNEL, cohort: COHORT
        }, html, '?filter=' + encodeURIComponent(JSON.stringify({
            ageMin: 18,
            observations: [{ itemCode: 'oi_不存在的项目', min: 1 }]
        })));
        await envNoItem.done;
        await settle();
        const cN = envNoItem.apiCalls.filter((p) => p.indexOf('/api/cohort') === 0
            && p.indexOf('funnel') < 0);
        ok(cN.length >= 1 && noScreening(cN[0]),
            '项目编码不在字典时判不可用（不得少筛一项照出表）', cN[0]);
        ok(envNoItem.get('obsRows').querySelectorAll('.item-row').length === 0,
            '项目编码不在字典时不留半行条件');
        ok(envNoItem.get('noticeSlot').children.length === 1
            && envNoItem.get('noticeSlot').children[0].innerHTML.indexOf('oi_不存在的项目') >= 0,
            '提示里点名是哪个项目不在字典');

        // ---- 14f. 日期被控件静默清掉：第三关必须拦住 ----
        // <input type="date"> 收到 2025-02-31 会静默清成空串。若只验前两关，
        // 这里会带着「少了时间窗」的条件去查 —— 表看着对、人却换了。
        // 桩的 input 不做日期清洗，故直接验 round-trip 判据本身。
        const envDate = build({
            variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS,
            funnel: FUNNEL, cohort: COHORT
        }, html, '?filter=' + encodeURIComponent(JSON.stringify({
            ageMin: 18, inDepartFrom: '2025-02-31'
        })));
        await envDate.done;
        await settle();
        const cD = envDate.apiCalls.filter((p) => p.indexOf('/api/cohort') === 0
            && p.indexOf('funnel') < 0);
        ok(cD.length >= 1 && noScreening(cD[0]),
            '日期不是存在的日历日期时判不可用（控件会静默清掉它）', cD[0]);
        // 形状对但日子不存在的日期必须被拦住：只验 \d{4}-\d{2}-\d{2} 会漏
        ok(envDate.get('inDepartFrom').value === '',
            '2025-02-31 不得写进日期框（形状对、日子不存在）',
            envDate.get('inDepartFrom').value);
        // 反过来，真正存在的日期必须照常回填，否则上面那条拦得太宽
        const envDate2 = build({
            variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS,
            funnel: FUNNEL, cohort: COHORT
        }, html, '?filter=' + encodeURIComponent(JSON.stringify({
            ageMin: 18, inDepartFrom: '2024-02-29', inDepartTo: '2025-12-31'
        })));
        await envDate2.done;
        await settle();
        ok(envDate2.get('inDepartFrom').value === '2024-02-29',
            '闰年 2 月 29 日照常回填（不是把整条日期规则拦死）',
            envDate2.get('inDepartFrom').value);
        const cD2 = envDate2.apiCalls.filter((p) => p.indexOf('/api/cohort') === 0
            && p.indexOf('funnel') < 0);
        ok(cD2.length >= 1 && cD2[0].indexOf('filter=') >= 0
            && cD2[0].indexOf('2024-02-29') >= 0,
            '合法日期照常进请求', cD2[0]);

        // ---- 14f2. 回填后从表单读回来走样：第三关必须拦住 ----
        // 前两关只验「参数长什么样」，验不了「表单收不收」。collect() 会 trim
        // 文本、会把勾选框折叠成去重后的性别数组 —— 这两处都会让回填后的
        // 条件与链接里那份不再逐项相同。少了这一关，页面就带着一份「少了
        // 或松了一点」的条件去查，而表看起来完全正常。
        for (const [label, broken] of [
            ['首尾带空格的关键词（collect 会 trim）', { keyword: ' P100231 ', ageMin: 18 }],
            ['重复的性别（勾选框只能表达勾没勾）', { genders: ['男', '男'], ageMin: 18 }]
        ]) {
            const envRt = build({
                variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS,
                funnel: FUNNEL, cohort: COHORT
            }, html, '?filter=' + encodeURIComponent(JSON.stringify(broken)));
            await envRt.done;
            await settle();
            const cRt = envRt.apiCalls.filter((p) => p.indexOf('/api/cohort') === 0
                && p.indexOf('funnel') < 0);
            ok(cRt.length >= 1 && noScreening(cRt[0]),
                '回填走样时判不可用：' + label, cRt[0]);
            ok(envRt.get('noticeSlot').children.length === 1,
                '回填走样时给提示：' + label,
                String(envRt.get('noticeSlot').children.length));
            // 走样降级后表单必须被清空：留半份条件，提示说无条件而请求带条件
            ok(envRt.get('q').value === '' && envRt.get('ageMin').value === ''
                && envRt.get('sexM').checked === false,
                '回填走样时已写进表单的半份条件被清掉：' + label,
                envRt.get('q').value + '/' + envRt.get('ageMin').value);
        }

        // ---- 14g. 只带排序字段：回填但必须说清等于全库 ----
        const envSortOnly = build({
            variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS,
            funnel: FUNNEL, cohort: COHORT
        }, html, '?filter=' + encodeURIComponent(JSON.stringify({ sortBy: 'sofa' })));
        await envSortOnly.done;
        await settle();
        ok(envSortOnly.get('sortBy').value === 'sofa', '只带排序字段时排序照回填',
            envSortOnly.get('sortBy').value);
        ok(envSortOnly.get('noticeSlot').children.length === 1
            && envSortOnly.get('noticeSlot').children[0].innerHTML.indexOf('全库口径') >= 0,
            '只带排序字段时说清「下面是全库口径」');

        // ---- 14g2. 只含空容器：语义等于全库，必须与「只带排序」同口径提示 ----
        //
        // 【这条守的是什么】hasRealFilter 只看「有没有非排序键」，不看值。于是
        // 空数组/空串会判成「有条件」进入回填分支，可 collect() 对它们不产出
        // 字段 —— 往返校验拿空对象比空对象判为通过，于是按无条件下发、出全库
        // 6,623 条，而页首一句提示都没有。问题不在降级，在于静默：读者看到
        // 6,623 条且无提示，只会认为「链接带来的条件就是这些」。
        //
        // 它们不是坏链接而是「真的没有筛人条件」：keyword:"" 本来就是空条件，
        // genders:[] 的语义是「男女都不限」。故走与排序同一条 sortOnly 提示。
        const noScreening2 = noScreening;
        for (const [label, f] of [
            ['诊断是空数组', { diagnosisKeywords: [] }],
            ['观察项是空数组', { observations: [] }],
            ['检验是空数组', { labs: [] }],
            ['性别是空数组', { genders: [] }],
            ['关键词是空串', { keyword: '' }],
            ['用药是空串', { drugKeyword: '' }],
            ['关键词是纯空白', { keyword: '   ' }],
            ['只有连接方式、没有配对数组', { diagnosisMode: 'ANY' }],
            ['只有观察项连接方式', { observationMatch: 'ANY' }],
            ['只有检验连接方式', { labMatch: 'ANY' }],
            ['onlyDeceased 为 false（collect 不产出）', { onlyDeceased: false }],
            // 混合：空容器 + 排序，仍无筛人条件
            ['空数组配排序', { diagnosisKeywords: [], sortBy: 'sofa' }]
        ]) {
            const envE = build({
                variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS,
                funnel: FUNNEL, cohort: COHORT
            }, html, '?filter=' + encodeURIComponent(JSON.stringify(f)));
            await envE.done;
            await settle();
            const cE = envE.apiCalls.filter((p) => p.indexOf('/api/cohort') === 0
                && p.indexOf('funnel') < 0);
            // ① 绝不能静默：必须有一条提示（这是本组的唯一硬要求）
            const slotE = envE.get('noticeSlot');
            ok(slotE.children.length === 1,
                '空容器必须有提示（不得静默出全库）：' + label,
                '提示 ' + slotE.children.length + ' 条');
            const textE = slotE.children.length ? slotE.children[0].innerHTML : '';
            ok(textE.indexOf('全库口径') >= 0,
                '空容器的提示必须写明「下面是全库口径」：' + label, textE.slice(0, 90));
            // ② 提示语义是「真的没有筛人条件」，不是「链接坏了」
            ok(textE.indexOf('无法还原') < 0 && textE.indexOf('加载失败') < 0,
                '空容器不得说成「无法还原」或「加载失败」（它不是坏链接）：' + label,
                textE.slice(0, 90));
            // ③ 行为与只带排序一致：无条件下发、不白屏
            ok(cE.length >= 1 && noScreening2(cE[0]),
                '空容器按无条件下发：' + label, cE[0]);
            ok(envE.get('total').textContent.indexOf('523') >= 0,
                '空容器时结果照常渲染（不白屏）：' + label,
                envE.get('total').textContent);
        }

        // ---- 14g3. 空容器不得被当成「有条件」而启用出口 ----
        // 出口一旦可用，用户点过去带的是空条件 = 下一页又是全库。
        const envE2 = build({
            variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS,
            funnel: FUNNEL, cohort: COHORT
        }, html, '?filter=' + encodeURIComponent(JSON.stringify({ genders: [] })));
        await envE2.done;
        await settle();
        ok(envE2.get('toDatasets').disabled === true,
            '空容器时出口禁用（没有可带走的条件）');
        ok((envE2.get('toDatasets').getAttribute('data-href') || '') === '',
            '空容器时出口不留地址');
        // 表单里也不该留下任何条件行
        ok(envE2.get('obsRows').querySelectorAll('.item-row').length === 0
            && envE2.get('labRows').querySelectorAll('.item-row').length === 0,
            '空容器时不建项目条件行');

        // ---- 14g3b. 关键词首尾带空格：有内容，不是空容器 ----
        // 它必须走「往返校验」降级（有提示），而不是被空容器判据当成
        // 「没有条件」——两条路径的提示文案不同，混了就会把一类真缺陷
        // （条件走样）误报成另一类（条件为空）。这里把两者分开钉住。
        const envSp = build({
            variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS,
            funnel: FUNNEL, cohort: COHORT
        }, html, '?filter=' + encodeURIComponent(JSON.stringify({ keyword: ' P1 ' })));
        await envSp.done;
        await settle();
        const spText = envSp.get('noticeSlot').children.length
            ? envSp.get('noticeSlot').children[0].innerHTML : '';
        ok(spText.indexOf('无法还原') >= 0,
            '首尾带空格的关键词走「无法还原」降级（不是「没有条件」）', spText.slice(0, 100));
        ok(envSp.get('noticeSlot').children.length === 1
            && envSp.get('noticeSlot').children[0].className.indexOf('n-warn') >= 0,
            '首尾带空格时同样给 warn 提示');

        // ---- 14g4. 反向：真的带值时不能被这条新判据误伤 ----
        // 新判据比 hasRealFilter 严，必须钉住它没有宽到把真条件判成空。
        for (const [label, f] of [
            ['只带一个数值', { ageMin: 18 }],
            ['只带一个日期', { inDepartFrom: '2025-01-01' }],
            ['只带一个诊断词', { diagnosisKeywords: ['脓毒症'] }],
            ['只带一个性别', { genders: ['男'] }],
            ['只带 onlyDeceased', { onlyDeceased: true }],
            ['只带一项观察项', { observations: [{ itemCode: 'oi_cvp', min: 10 }] }],
            ['只带一项检验', { labs: [{ itemCode: '502229', min: 120 }] }],
            ['关键词有内容', { keyword: 'P1' }]
        ]) {
            const envT = build({
                variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS,
                funnel: FUNNEL, cohort: COHORT
            }, html, '?filter=' + encodeURIComponent(JSON.stringify(f)));
            await envT.done;
            await settle();
            const cT = envT.apiCalls.filter((p) => p.indexOf('/api/cohort') === 0
                && p.indexOf('funnel') < 0);
            ok(cT.length >= 1 && !noScreening2(cT[0]),
                '真条件不得被空容器判据误伤：' + label, cT[0]);
            ok(envT.get('noticeSlot').children.length === 0,
                '真条件不得弹提示：' + label,
                String(envT.get('noticeSlot').children.length));
        }

        // ---- 14i2. 第一关的诊断词守卫：把第三关恒等化后单独验 ----
        //
        // 【为什么必须这么做】诊断词守卫（首尾空格 / 含分隔符 / 重复项）目前
        // 靠往返校验兜底：守卫删掉时，回填后 collect() 读回来的词与原文不同，
        // 第三关照样会降级 —— 行为上仍安全，但**没有任何断言守着这道守卫**。
        // QA 实测删掉它 render-check 0 FAIL、e2e 0 FAIL。
        //
        // 风险是真的：守卫缺失 + 往返校验被绕过（M1+M6 组合）时，重复诊断被
        // 去重、ANY 被改成 ALL、含分隔符的词被劈开，页面照出 523 条且无提示。
        // 这里把往返校验恒等化，让第一关独自面对这几类输入。
        const NO_ROUNDTRIP = {
            from: 'if (!filterRoundTripped(entryFilterPending, collect())) {',
            to: 'if (false) {'
        };
        for (const [label, f, why] of [
            ['诊断词首尾带空格', { diagnosisKeywords: [' 脓毒症 '] },
                'collect 会 trim，条件被悄悄收紧/放宽'],
            ['诊断词含逗号', { diagnosisKeywords: ['脓毒症,急性肾损伤'] },
                '回填后被 diagList 劈成两个词，ANY/ALL 语义全变'],
            ['诊断词含顿号', { diagnosisKeywords: ['脓毒症、急性肾损伤'] },
                '同上'],
            ['诊断词重复', { diagnosisKeywords: ['脓毒症', '脓毒症'] },
                'diagList 去重后少一个词']
        ]) {
            const envG = build({
                variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS,
                funnel: FUNNEL, cohort: COHORT
            }, html, '?filter=' + encodeURIComponent(JSON.stringify(f)), NO_ROUNDTRIP);
            await envG.done;
            await settle();
            const cG = envG.apiCalls.filter((p) => p.indexOf('/api/cohort') === 0
                && p.indexOf('funnel') < 0);
            // 第一关必须自己挡住：无条件下发 + 有提示
            ok(cG.length >= 1 && noScreening(cG[0]),
                '第一关独立挡住诊断词走样：' + label, cG[0] || '(无请求)');
            const gText = envG.get('noticeSlot').children.length
                ? envG.get('noticeSlot').children[0].innerHTML : '';
            ok(envG.get('noticeSlot').children.length === 1
                && gText.indexOf('无法还原') >= 0 && gText.indexOf('全库口径') >= 0,
                '第一关挡住时给「无法还原 + 全库口径」提示：' + label,
                gText.slice(0, 90) || '(无提示)');
            // 不得把走样的条件带出去：523 条会看起来像筛过了
            ok(envG.get('total').textContent.indexOf('523') < 0
                || noScreening(cG[0] || ''),
                '走样的诊断不得被当成筛过的结果：' + label,
                envG.get('total').textContent);
            // 表单必须清空：留半份走样条件，提示与实际请求对不上
            ok(envG.get('diagnosisKeywords').value === '',
                '第一关挡住时表单不留半份条件：' + label,
                envG.get('diagnosisKeywords').value);
        }

        // ---- 14i3. 第一关的数值类型守卫：同样单独验 ----
        // QA 实测 M7（删数值类型校验）穿过两道门禁。字符串数值会被
        // <input type="number"> 收下或清掉，两种都不是链接里的原意。
        for (const [label, f] of [
            ['年龄下限是字符串', { ageMin: '18' }],
            ['年龄下限是 null', { ageMin: null }],
            ['年龄下限是布尔', { ageMin: true }],
            ['年龄下限是数组', { ageMin: [18] }],
            ['SOFA 上限是字符串', { sofaMax: '24' }],
            ['观察项下限是字符串', { observations: [{ itemCode: 'oi_cvp', min: '10' }] }],
            ['检验时间窗是字符串', { labs: [{ itemCode: '502229', withinHours: '24' }] }]
        ]) {
            const envN = build({
                variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS,
                funnel: FUNNEL, cohort: COHORT
            }, html, '?filter=' + encodeURIComponent(JSON.stringify(f)), NO_ROUNDTRIP);
            await envN.done;
            await settle();
            const cN2 = envN.apiCalls.filter((p) => p.indexOf('/api/cohort') === 0
                && p.indexOf('funnel') < 0);
            ok(cN2.length >= 1 && noScreening(cN2[0]),
                '第一关独立挡住数值类型走样：' + label, cN2[0] || '(无请求)');
            const nText = envN.get('noticeSlot').children.length
                ? envN.get('noticeSlot').children[0].innerHTML : '';
            ok(envN.get('noticeSlot').children.length === 1
                && nText.indexOf('无法还原') >= 0,
                '数值类型走样时给「无法还原」提示：' + label, nText.slice(0, 90) || '(无提示)');
            ok(envN.get('ageMin').value === '' && envN.get('sofaMax').value === '',
                '数值类型走样时表单不留半份条件：' + label,
                envN.get('ageMin').value + '/' + envN.get('sofaMax').value);
        }

        // ---- 14i4. 反向：合法数值不得被类型守卫误伤 ----
        // 类型守卫删掉会放行坏值，但它也可能是被写严了 —— 把 0 和小数也拦掉
        // 就成了新缺陷。0 与小数都是 collect() 会原样产出的值。
        for (const [label, f] of [
            ['年龄下限是 0（不是空值）', { ageMin: 0 }],
            ['停留下限是 0.5（小数）', { losDaysMin: 0.5 }],
            ['住院天数上下限', { hospitalDaysMin: 3.5, hospitalDaysMax: 7 }],
            ['SOFA 上限是 24', { sofaMax: 24 }],
            // 两个不同的词 + ANY 是完全合法的输入（正是场景 A 的形状）。
            // 诊断守卫拦它就是新缺陷 —— 单项化只发生在「回填后词数变了」时，
            // 那是往返校验的事，不是第一关的事。
            ['两个不同的诊断词配 ANY', { diagnosisKeywords: ['脓毒症', '急性肾损伤'], diagnosisMode: 'ANY' }],
            ['两个不同的诊断词配 ALL', { diagnosisKeywords: ['脓毒症', '急性肾损伤'], diagnosisMode: 'ALL' }]
        ]) {
            const envOk = build({
                variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS,
                funnel: FUNNEL, cohort: COHORT
            }, html, '?filter=' + encodeURIComponent(JSON.stringify(f)), NO_ROUNDTRIP);
            await envOk.done;
            await settle();
            const cOk = envOk.apiCalls.filter((p) => p.indexOf('/api/cohort') === 0
                && p.indexOf('funnel') < 0);
            ok(cOk.length >= 1 && !noScreening(cOk[0]),
                '合法数值不得被类型守卫误伤：' + label, cOk[0] || '(无请求)');
            ok(envOk.get('noticeSlot').children.length === 0,
                '合法数值不得弹提示：' + label,
                String(envOk.get('noticeSlot').children.length));
            // 诊断连接方式必须原样带回：ANY 被悄悄改成 ALL 会换掉整个人群
            if (f.diagnosisMode) {
                const sent = JSON.parse(decodeURIComponent(
                    (/filter=([^&]+)/.exec(cOk[0]) || [])[1] || '{}'));
                ok(sent.diagnosisMode === f.diagnosisMode
                    && (sent.diagnosisKeywords || []).length === 2,
                    '诊断连接方式与词数原样带回：' + label,
                    JSON.stringify(sent.diagnosisKeywords) + '/' + sent.diagnosisMode);
            }
        }

        // ---- 14h. 无 filter 参数：行为与现在完全一致 ----
        // 这一页仍要支持「不建课题先看看数据长什么样」的正当用途。
        const envNone = build({
            variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS,
            funnel: FUNNEL, cohort: COHORT
        }, html, '');
        await envNone.done;
        await settle();
        const cNone = envNone.apiCalls.filter((p) => p.indexOf('/api/cohort') === 0
            && p.indexOf('funnel') < 0);
        ok(cNone.length === 1 && noScreening(cNone[0]),
            '无 filter 参数时行为不变：无条件查询一次', cNone.join(' | '));
        ok(envNone.get('noticeSlot').children.length === 0,
            '无 filter 参数时不弹任何提示', String(envNone.get('noticeSlot').children.length));
        ok(envNone.get('filterForm').hidden === false, '首次筛选直接显示常用条件');
        ok(envNone.get('q').value === '' && envNone.get('ageMin').value === ''
            && envNone.get('obsRows').querySelectorAll('.item-row').length === 0,
            '无 filter 参数时表单是空的');
        ok(envNone.get('toDatasets').disabled === true,
            '无 filter 参数时出口仍禁用（没有可带走的条件）');

        // ---- 14i. 空 filter 参数（?filter=）：按无 filter 处理 ----
        const envEmpty = build({
            variables: VARIABLES, obsStats: OBS_STATS, labStats: LAB_STATS,
            funnel: FUNNEL, cohort: COHORT
        }, html, '?filter=');
        await envEmpty.done;
        await settle();
        ok(envEmpty.get('noticeSlot').children.length === 0
            && envEmpty.apiCalls.filter((p) => p.indexOf('/api/cohort') === 0
                && p.indexOf('funnel') < 0).every(noScreening),
            '空 filter 参数按无 filter 处理（不报错、不提示）');

        // ---- 14j. 不改写 history：URL 必须原样留着 ----
        // replaceState 会把可分享链接变味 —— 桩里 location 只有 search，
        // 没有 replaceState 可调用；页面若调它会直接抛错，故这一条由
        // 「页面从不碰 history」保证，桩在此确认 sandbox 里确实没有该入口。
        ok(envF.sandbox.history === undefined,
            '页面不调用 history.replaceState（URL 保持原样）',
            String(typeof envF.sandbox.history));
    }

    if (fails.length) {
        console.log('队列页渲染断言：' + fails.length + ' 项失败，' + pass + ' 项通过');
        process.exit(1);
    }
    console.log('队列页渲染断言：全部通过（' + pass + ' 项）');
})().catch((e) => {
    console.log('队列页渲染断言：执行中断 → ' + (e && e.stack || e));
    process.exit(1);
});
