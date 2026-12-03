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

function build(payloads, pageHtml, search) {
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

    sandbox.CCR = {
        shell: async () => { },
        escape: (s) => String(s == null ? '' : s),
        n: (x) => Number(x).toLocaleString('en-US'),
        dash: '—',
        caption: (t) => '<div class="caption">' + t + '</div>',
        tag: (t) => '<span class="tag">' + t + '</span>',
        notice: (tone, title, body) => '<div class="notice ' + tone + '">' + title + (body || '') + '</div>',
        errorNotice: (msg) => '<div class="error">' + msg + '</div>',
        skeleton: { table() { }, lines() { } },
        icon: () => '',
        NAV: [],
        api: async (path) => {
            apiCalls.push(path);
            const clean = path.split('?')[0];
            if (clean === '/api/variables') return payloads.variables;
            if (clean === '/api/variables/observe/stats') return payloads.obsStats;
            if (clean === '/api/variables/lab/stats') return payloads.labStats;
            if (clean === '/api/cohort/funnel') return payloads.funnel;
            if (clean === '/api/cohort') return payloads.cohort;
            throw new Error('桩未定义的接口：' + path);
        }
    };
    vm.createContext(sandbox);
    const done = vm.runInContext(script, sandbox);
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

    if (fails.length) {
        console.log('队列页渲染断言：' + fails.length + ' 项失败，' + pass + ' 项通过');
        process.exit(1);
    }
    console.log('队列页渲染断言：全部通过（' + pass + ' 项）');
})().catch((e) => {
    console.log('队列页渲染断言：执行中断 → ' + (e && e.stack || e));
    process.exit(1);
});
