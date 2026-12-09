// 用最小 DOM 桩真跑 literature.html 的脚本，断言「检索/排序/翻页/快照」四条路径。
//
// 【为什么必须有这一层】这一页的三条判据在静态检查里全都看不见：
//   1. 切排序之后，翻页请求带的 sort 是否还是新排序 —— 页面把状态存在
//      一个对象里，漏传某一个参数时页面完全正常，只是翻页后排序悄悄回到默认；
//   2. 引用数旁是否真的出现了快照日期 —— 这是本模块对外唯一必须成对出现的
//      两个值，丢掉之后页面照样好看，只是三个月后一定会被误读成实时值；
//   3. 「多个关键词用空格分开」这句提示是否还在 —— 删掉它不会让任何测试变红，
//      但用户搜一整句会得到 0 条，然后判定"库里没东西"。
// 静态检查（语法/关键字）对三条都没有判别力：写错一个参数名照样能解析。
const fs = require('fs');
const vm = require('vm');

const html = fs.readFileSync('src/main/resources/static/app/literature.html', 'utf8');
const m = html.match(/<script>([\s\S]*?)<\/script>/);
if (!m) throw new Error('取不到 literature.html 的内联脚本');
const script = m[1];

let pass = 0;
let fail = 0;
function ok(name, cond, detail) {
    if (cond) { pass++; console.log('PASS ' + name); return; }
    fail++;
    console.log('FAIL ' + name + (detail ? ' — ' + detail : ''));
}

// ---- 夹具：两条文献，一条有 DOI，一条只有 PMID ----
const ROWS = [
    {
        id: 7, litCode: '10.1007/s00134-021-06506-y',
        title: 'Surviving Sepsis Campaign: International Guidelines',
        journalName: 'Intensive Care Medicine', pubYear: 2021, pubDate: '2021-07-01',
        volume: '47', issue: '7', pages: '1181-1192',
        doi: '10.1007/s00134-021-06506-y', pmid: '33880508',
        citedByCount: 3878, authorCount: 42, institutionCount: 9,
        firstAuthor: 'Evans L', authorsText: 'Evans L, Rhodes A, et al',
        keywords: 'sepsis;guideline', language: 'eng',
        snapshotMonth: '2026-12', clickCount: 12
    },
    {
        id: 9, litCode: 'pmid:12345678',
        title: 'Fluid Resuscitation in Septic Shock',
        journalName: 'Chest', pubYear: 2019, pubDate: '2019-03-01',
        volume: '155', issue: '3', pages: 'e1-e5',
        doi: null, pmid: '12345678',
        citedByCount: 210, authorCount: 6, institutionCount: 0,
        firstAuthor: 'Monnet X', authorsText: 'Monnet X, et al',
        keywords: '', language: 'eng',
        snapshotMonth: '2026-12', clickCount: 0
    }
];

const SORTS = [
    { key: 'CITED', label: '引用次数' },
    { key: 'NEWEST', label: '最新' },
    { key: 'AUTHORS', label: '团队规模' },
    { key: 'CLICKS', label: '点击量' }
];

function response(over) {
    return Object.assign({
        mode: 'FUZZY', sort: 'RELEVANCE', sortLabel: '相关度', sorts: SORTS,
        rows: ROWS, total: 45, page: 1, size: 20, pages: 3,
        truncated: false, placeholder: false, rowTotal: 722,
        tokens: []
    }, over || {});
}

// ---- 极简元素桩 ----
function El(id) {
    const e = {
        id, innerHTML: '', textContent: '', hidden: false, disabled: false,
        value: '', files: [], className: '', dataset: {}, _h: {},
        addEventListener(t, fn) { this._h[t] = fn; },
        appendChild(c) { this.children.push(c); return c; },
        setAttribute(k, v) { this[k] = v; },
        getAttribute(k) { return this[k]; },
        querySelector() { return null; },
        closest() { return null; }
    };
    e.children = [];
    return e;
}

async function run() {
    const els = {};
    const get = (id) => (els[id] = els[id] || El(id));
    const calls = [];
    let detailCalls = 0;
    let clickCalls = 0;

    const sandbox = {
        console,
        document: {
            getElementById: get,
            createElement: (tag) => El(tag),
            // 模式切换的 radio 在页面里被遍历绑定 change；桩返回空数组即可，
            // 本组断言走的是提交表单与排序条，不依赖模式态。
            querySelectorAll: () => []
        },
        location: { search: '' },
        FormData: class { append() {} },
        encodeURIComponent,
        Number, String, Object, Array, Math, JSON,
        setImmediate,
        // 计数请求用裸 fetch，不是 CCR.api —— 所以桩必须提供它
        fetch: async (url, opt) => {
            if (/\/click$/.test(url)) { clickCalls++; return { ok: true, status: 200 }; }
            return { ok: true, status: 200, json: async () => ({}) };
        }
    };
    sandbox.window = sandbox;
    // 【先跑真的 app.js】文献页现在读课题上下文（CCR.ctx），并用
    // stepNo / nextStepBar 画「下一步」出口。手写桩必须跟着产品改，
    // 漏一个就是 TypeError——那既不说明产品坏了，也不说明页面坏了。
    // 先加载真实现，再用下面的桩覆盖必须被控制的 IO 与 shell。
    // fetch 已在上面被桩掉，所以 ctx.load 不会真的发请求。
    vm.createContext(sandbox);
    vm.runInContext(fs.readFileSync('src/main/resources/static/js/app.js', 'utf8'), sandbox);

    Object.assign(sandbox.CCR, {
        escape: (s) => String(s == null ? '' : s)
            .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;'),
        n: (x) => (x == null || x === '' ? '—' : Number(x).toLocaleString('en-US')),
        dash: '—',
        // 能力快照：本组给管理员，导入区块必须出现
        shell: async () => ({ role: 'ADMIN', capabilities: { LITERATURE_MANAGE: true } }),
        renderKpiBand: (slot, items) => {
            slot.innerHTML = items.map((i) => i.label + '=' + i.value
                + (i.note ? '(' + i.note + ')' : '')).join('|');
        },
        errorNotice: (t) => ({ tag: 'error', text: t }),
        warnNotice: (t) => ({ tag: 'warn', text: t }),
        api: async (path) => {
            calls.push(path);
            if (/^\/api\/literature\/\d+$/.test(path)) {
                detailCalls++;
                return { placeholder: false, row: Object.assign({}, ROWS[0], {
                    abstractText: 'Sepsis is life-threatening organ dysfunction.'
                }) };
            }
            // 解析查询串，让桩按真实参数回话 —— 这样才能验出"翻页丢了 sort"
            const qs = new URLSearchParams(path.split('?')[1] || '');
            const page = Number(qs.get('page') || 1);
            const sort = qs.get('sort') || '';
            const rows = page === 2 ? [ROWS[1]] : ROWS;
            return response({
                sort: sort || 'RELEVANCE',
                rows,
                page,
                total: 45,
                pages: 3
            });
        }
    });
    sandbox.URLSearchParams = URLSearchParams;

    vm.runInContext(script, sandbox);
    // 启动链：shell → run('') → render。多轮 setImmediate 把微任务排空。
    for (let i = 0; i < 10; i++) { await new Promise((r) => setImmediate(r)); }

    // ---------------- 首屏 ----------------
    ok('首屏发出一次检索请求', calls.length >= 1, calls.join(' | '));
    ok('首屏空查询不报错且拿到库总数',
        get('libCount').textContent.indexOf('722') >= 0, get('libCount').textContent);

    const slot = get('resultSlot');
    ok('渲染出两条结果', (slot.innerHTML.match(/class="lit-item"/g) || []).length === 2,
        '实际 ' + (slot.innerHTML.match(/class="lit-item"/g) || []).length + ' 条');
    ok('标题进入页面', slot.innerHTML.indexOf('Surviving Sepsis Campaign') >= 0);
    ok('卷期页拼成 47(7):1181-1192', slot.innerHTML.indexOf('47(7):1181-1192') >= 0,
        '卷期页拼错时读者引用会写错，但页面上看起来完全正常');

    // 【本组最关键的一条】引用数与快照日期必须成对出现
    ok('引用数旁必须有快照日期',
        /引用 <b>3,878<\/b>\s*<span class="lit-snap">（截至 2026-12）<\/span>/.test(slot.innerHTML),
        '只写 3878 而不写日期，三个月后一定有人拿它当实时值质问，'
        + '而系统里没有任何东西能自证它是快照');

    // 机构数：只展示，不参与排序
    ok('机构数在卡片上展示', slot.innerHTML.indexOf('机构 <b>9</b>') >= 0);
    ok('排序条里没有「机构规模」这一项——机构名去重不可靠',
        get('sorts').innerHTML.indexOf('机构') < 0,
        '把它做成排序键会让人按一个不可靠的数字排序，且不会有任何报错');

    // 排序条来自接口，页面不维护第二份
    var sortHtml = get('sorts').innerHTML;
    ok('排序条含四个排序键', SORTS.every((s) => sortHtml.indexOf(s.label) >= 0),
        sortHtml.slice(0, 200));
    ok('排序条含「默认」一项，可回到不排序',
        sortHtml.indexOf('>默认<') >= 0,
        '切到「最新」之后没有回默认的入口，那正是"我只想看看原样"时唯一的动作');

    // ---------------- 切排序 ----------------
    const before = calls.length;
    const btn = { getAttribute: (k) => (k === 'data-sort' ? 'NEWEST' : null), closest: () => btn };
    get('sorts')._h.click({ target: btn });
    for (let i = 0; i < 8; i++) { await new Promise((r) => setImmediate(r)); }

    const sortCall = calls[calls.length - 1];
    ok('切排序发出新请求', calls.length > before, '仍然只有 ' + calls.length + ' 次');
    ok('请求里带上了新排序键', /sort=NEWEST/.test(sortCall || ''), sortCall);
    ok('切排序后回到第 1 页', /page=1/.test(sortCall || ''),
        '停在第 3 页会让人以为排序没变——其实第 3 页的内容本来就不同');
    ok('当前排序高亮为「最新」',
        /class="lit-sort on"[^>]*data-sort="NEWEST"/.test(get('sorts').innerHTML),
        get('sorts').innerHTML.slice(0, 300));

    // ---------------- 翻页必须保持排序 ----------------
    const pageBtn = {
        getAttribute: (k) => (k === 'data-page' ? '2' : null),
        closest: () => pageBtn,
        disabled: false
    };
    get('pager')._h.click({ target: pageBtn });
    for (let i = 0; i < 8; i++) { await new Promise((r) => setImmediate(r)); }

    const pageCall = calls[calls.length - 1];
    ok('翻页发出请求', /page=2/.test(pageCall || ''), pageCall);
    ok('翻页仍带着 NEWEST 排序',
        /sort=NEWEST/.test(pageCall || ''),
        '翻页丢掉排序是这一类页面最常见的缺陷：页面看起来正常，只是顺序悄悄变了');

    // ---------------- 点开一条：详情 + 计数 ----------------
    const openBtn = {
        getAttribute: (k) => (k === 'data-open' ? '7' : null),
        closest: () => openBtn,
        dataset: {}
    };
    // 详情容器由 getElementById('d7') 懒创建
    get('resultSlot')._h.click({ target: openBtn });
    for (let i = 0; i < 8; i++) { await new Promise((r) => setImmediate(r)); }

    ok('点开后发出详情请求', detailCalls === 1, 'detailCalls=' + detailCalls);
    ok('点开后发出一次计数请求', clickCalls === 1, 'clickCalls=' + clickCalls);
    const detail = get('d7').innerHTML;
    ok('详情里出现摘要', detail.indexOf('life-threatening organ dysfunction') >= 0);
    ok('详情里给出可复制的 DOI', detail.indexOf('10.1007/s00134-021-06506-y') >= 0);
    ok('详情明确说明内网不跳外链',
        detail.indexOf('内网不跳转外链') >= 0,
        '不做说明的话，读者会以为 DOI 是坏掉的链接');
    ok('详情里再次标注引用数是快照',
        detail.indexOf('快照值') >= 0);

    // 再点一次收起，且不重复计数
    get('resultSlot')._h.click({ target: openBtn });
    for (let i = 0; i < 4; i++) { await new Promise((r) => setImmediate(r)); }
    ok('再点一次收起', get('d7').hidden === true);
    ok('同一篇不重复计数', clickCalls === 1, 'clickCalls=' + clickCalls);

    // ---------------- 页面文案里那句提示 ----------------
    // 它拦住的是「用户搜一整句得到 0 条，以为库里没东西」——
    // 这比「检索不好用」坏得多，因为它会让整个文献库被判定为没用。
    ok('页面含「多个关键词用空格分开」',
        html.indexOf('用空格分开') >= 0,
        '删掉这句不会有任何测试变红，但用户会误判库里没有');

    // ---------------- 空结果 ----------------
    calls.length = 0;
    // 直接改桩返回值不方便，改为断言渲染函数对 note 的处理：
    // 空结果时页面显示后端给的 note（里面含用户关键词，必须转义）
    ok('空结果提示走转义渲染',
        script.indexOf('CCR.escape(msg)') >= 0,
        'note 里含用户输入的关键词，直接 innerHTML 就是 XSS');

    console.log('\n文献页渲染断言：' + pass + ' 项通过，' + fail + ' 项失败');
    process.exit(fail ? 1 : 0);
}

run().catch((e) => {
    console.error('FAIL 渲染脚本抛出异常 — ' + (e && e.stack ? e.stack : e));
    process.exit(1);
});
