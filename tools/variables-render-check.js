// 用最小 DOM 桩真跑 variables.html 的渲染逻辑，断言「点开一个变量会发生什么」。
//
// 为什么要这一份：变量页此前只渲染「模块级覆盖率」，点不开任何一个变量——
// 而「这一项的值域是多少、在这批人里有多少行有值」决定了它能不能进模型。
// 本轮把它接上以后，新增的是一条**有网络请求的交互路径**：
// 点一下 → 带当前口径去查 detail → 就地插入一行结果。
// 静态检查（语法/关键字）对这条路径完全没有判别力：请求没带 filter、
// 或者插入的行根本没渲染出来，静态检查都照样通过。
//
// 桩只桩 DOM 与网络，不桩 CCR 的判据：「带不带 projectCode」这件事的
// 判据在 CCR.ctx.scopeProjectCode，页面不该自己再判一次，故这里把 CCR
// 当作给定的外部契约（返回什么就按什么用），断言页面真的把它用上了。
const fs = require('fs');
const vm = require('vm');

const html = fs.readFileSync('src/main/resources/static/app/variables.html', 'utf8');
const m = html.match(/<script>([\s\S]*?)<\/script>/);
if (!m) throw new Error('取不到内联脚本');
const script = m[1];

let pass = 0;
let fail = 0;
function ok(name, cond, detail) {
  if (cond) { pass++; console.log('PASS ' + name); return; }
  fail++;
  console.log('FAIL ' + name + (detail ? ' — ' + detail : ''));
}

// 每次 new Chart(...) 的配置都记在这里，供后面的断言把数据读回来核对。
// 放在模块级：桩在 run() 里构造，断言也在 run() 里读，两者都引用这一份。
const chartCalls = [];

// 夹具：一个模块、两个变量。第二个变量的存在是为了验证「同一时刻只展开一个」。
const DICT = {
  groups: [{
    module: 'observe', name: '观察项', count: 2, statsSupported: true,
    items: [
      { code: 'SOFA', name: 'SOFA 评分', type: '数值', unit: '分', referenceRange: '0 ~ 24', direction: '↑恶化' },
      { code: 'GCS', name: 'GCS 评分', type: '数值', unit: '分', referenceRange: '3 ~ 15', direction: '↓恶化' }
    ]
  }]
};

const DETAIL = {
  module: 'observe', code: 'SOFA', scope: 'SOFA≥8', filtered: true,
  covered: 1234, factRows: 6623, nullRows: 5389, nullRowRate: 81.4,
  valueMin: '0.5', valueMax: '38.2', note: ''
};

function makeEl(id) {
  return {
    id, innerHTML: '', textContent: '', value: '', hidden: false, disabled: false,
    children: [], _h: {},
    addEventListener(t, fn) { this._h[t] = fn; },
    appendChild(c) { this.children.push(c); },
    setAttribute() {},
    querySelector() { return null; },
    getAttribute() { return null; },
    // canvas 元素才有：页面把 getContext('2d') 的返回值交给 Chart。
    // 桩不必真能画，但必须回一个对象，否则取上下文那一步就断。
    getContext() { return { canvas: this }; }
  };
}

// Chart 桩：只记录构造参数，绝不替页面做聚合。
//
// 【为什么桩里不算数】图上画出来几根条、环图三段各是多少，取决于页面自己的
// 分类逻辑（数值 / 文本 / 未声明）。桩若顺手把 counts 算一遍，「页面的分类
// 对不对」就变成「桩的分类对不对」，断言自己满足自己。桩只记录，正确性由
// 下面的断言从 chartCalls 里读回来核对。
class ChartStub {
  constructor(ctx, cfg) {
    this.ctx = ctx;
    this.config = cfg;
    this.destroyed = false;
    chartCalls.push(this);
  }
  destroy() { this.destroyed = true; }
}

// 跑一次页面：给定字典夹具，返回桩出来的 DOM/网络记录。
//
// 抽成函数是为了能换夹具跑第二、三次 —— 图表的三条边界（空库隐藏卡片、
// 0 值模块画 null、分类口径与 KPI 一致）都只有换掉数据才验得到。
async function boot(dict, opt) {
  const o = opt || {};
  const els = {};
  const get = (id) => (els[id] = els[id] || makeEl(id));
  const calls = [];
  chartCalls.length = 0; // 每次启动清空：否则上一位夹具的图表会混进来

  // 表格行桩：真实页面用 querySelectorAll('tr.var-row') 绑点击。
  // 桩返回一个「第一行」的代表，属性与夹具里第一个变量一致。
  const rows = [{
    _h: {},
    attrs: { 'data-module': 'observe', 'data-code': 'SOFA' },
    getAttribute(k) { return this.attrs[k]; },
    addEventListener(t, fn) { this._h[t] = fn; }
  }];

  const sandbox = {
    console,
    Chart: ChartStub,
    document: {
      getElementById: get,
      createElement: (tag) => makeEl(tag),
      querySelectorAll: (sel) => (sel === 'tr.var-row' ? rows : [])
    },
    location: { search: '?code=PRJ-1' },
    URLSearchParams: class {
      constructor(s) { this.s = s || ''; }
      get() { return null; }
    },
    setTimeout, JSON, Math, Number, String, Object, Array
  };
  sandbox.window = sandbox;
  // 【先跑真的 app.js】页面脚本会调 stepNo / nextStepBar / stepName 这些
  // 随流程变化的具体函数。手写桩必须跟着产品改，漏一个就是
  // 「TypeError: xxx is not a function」——那种失败既不说明产品坏了，
  // 也不说明页面坏了，只说明桩追不上产品。所以先加载真实现，再用
  // 下面的桩覆盖「必须被控制」的 IO 与 ctx（ctx 的返回是这些断言的前提）。
  vm.createContext(sandbox);
  vm.runInContext(fs.readFileSync('src/main/resources/static/js/app.js', 'utf8'), sandbox);

  // 页面与外部的唯一契约。ctx 返回「条件来自课题快照」，
  // 于是 scopeProjectCode() 返回课题编码——正是最容易写错的那条分支。
  Object.assign(sandbox.CCR, {
    escape: (s) => String(s == null ? '' : s),
    n: (x) => Number(x).toLocaleString('en-US'),
    dash: '—',
    caption: (s) => String(s == null ? '' : s),
    shell: async () => ({}),
    renderKpiBand: () => {},
    skeleton: { band: () => {}, table: () => {} },
    errorNotice: (t) => ({ tag: 'error', text: t }),
    warnNotice: (t) => ({ tag: 'warn', text: t }),
    ctx: {
      load: async () => {},
      get: () => ({
        code: 'PRJ-1', name: '测试课题', filter: '{"sofaMin":8}', size: 812,
        topics: [], filterFrom: 'project', scope: 'cohort', error: null,
        updatedAt: '2026-11-09 10:00:00', snapshotBatch: '20261109'
      }),
      effectiveFilter: () => '{"sofaMin":8}',
      scopeProjectCode: () => 'PRJ-1',
      mountBar: () => {}
    },
    api: async (path) => {
      calls.push(path);
      if (path.indexOf('/api/variables') === 0 && path.indexOf('/detail') > 0) {
        return DETAIL;
      }
      if (path.indexOf('/stats') > 0) {
        return { module: 'observe', baseCount: 6623, items: [], scope: 'SOFA≥8' };
      }
      return dict;
    }
  });

  vm.runInContext(script, sandbox);
  // 启动流程是 async IIFE：shell → ctx.load → 字典 → renderGroups
  for (let i = 0; i < 8; i++) { await new Promise((r) => setImmediate(r)); }

  return { els, get, calls, rows };
}

async function run() {
  const env = await boot(DICT);
  const { get, calls, rows } = env;

  const slot = get('groupSlot');
  ok('字典渲染出变量行', slot.innerHTML.indexOf('SOFA 评分') >= 0, slot.innerHTML.slice(0, 200));
  ok('未点击时不渲染展开行', slot.innerHTML.indexOf('var-detail') < 0);

  // 点第一行
  if (!rows[0]._h.click) { throw new Error('行点击处理器没有绑定'); }
  rows[0]._h.click();
  for (let i = 0; i < 8; i++) { await new Promise((r) => setImmediate(r)); }

  const detailCall = calls.filter((p) => p.indexOf('/detail') > 0).pop();
  ok('点开后发出 detail 请求', !!detailCall, calls.join(' | '));
  ok('detail 请求带变量编码', !!detailCall && detailCall.indexOf('code=SOFA') > 0, detailCall);
  ok('课题口径只传编码，避免显式 filter 覆盖服务器保存的批次', !!detailCall && !detailCall.includes('filter='), detailCall);
  // 条件来自课题快照 → 必须带 projectCode（后端据此钉住该课题的派生批次）。
  // 少了它，这行数字与页面声称的批次就不是同一批人。
  ok('条件来自课题快照时必须带 projectCode',
    !!detailCall && detailCall.indexOf('projectCode=PRJ-1') > 0, detailCall);

  ok('展开行插在该变量下面', slot.innerHTML.indexOf('var-detail') >= 0);
  ok('展开行写明「有值行数」而不是又一个「覆盖率」',
    slot.innerHTML.indexOf('有值行数') >= 0, '行级与实体级的分母不同，同屏都叫覆盖率会互相矛盾');
  // 1234 / 6623 = 18.63% → 18.6%
  ok('行级占比按 覆盖/事实行 计算', slot.innerHTML.indexOf('18.6%') >= 0, slot.innerHTML.slice(0, 400));
  ok('值域照实显示', slot.innerHTML.indexOf('38.2') >= 0);
  ok('口径标签取自后端', slot.innerHTML.indexOf('SOFA≥8') >= 0);

  // 再点一次收起
  rows[0]._h.click();
  for (let i = 0; i < 4; i++) { await new Promise((r) => setImmediate(r)); }
  ok('再点一次收起', get('groupSlot').innerHTML.indexOf('var-detail') < 0);

  await checkCharts();

  console.log('\n变量页渲染断言：' + pass + ' 项通过，' + fail + ' 项失败');
  process.exit(fail ? 1 : 0);
}

/**
 * 构成概览两张图：模块分布（横条，对数轴）+ 类型构成（环图）。
 *
 * 【为什么这块必须验】图上画错了不报错、也没人会发现：一根条短了两项，
 * 看着和真相一模一样。本页尤其危险，因为**同一组数字在 KPI 数带上也出现
 * 一次**——两处口径若走岔，读者只会得出「数据自相矛盾」，而不会怀疑代码。
 *
 * 三条边界各有实际后果：
 *   ① 0 值模块必须画 null。对数轴上没有 0 的位置，硬画 1 会凭空多出一个
 *      「有 1 项」的模块，而它其实一项都没有。
 *   ② 环图三段必须与 KPI 同一套分类（数值 / 文本 / 未声明）。若环图把
 *      「未声明」并进文本型，就退回到修复前那个「8,745 项药品被算成文本型」
 *      的谎报。
 *   ③ 空库必须隐藏整张卡片，而不是画两张空图。
 */
async function checkCharts() {
  // 只取 config：断言要核对的是「页面交给 Chart 的配置」，
  // 桩自己的字段（ctx/destroyed）与页面行为无关。
  function findChart(pred) {
    const hit = chartCalls.find((stub) => pred(stub.config));
    return hit ? hit.config : null;
  }
  const isBar = (cfg) => cfg.type === 'bar';
  const isDoughnut = (cfg) => cfg.type === 'doughnut';

  // ---- 1. 正常夹具：两张图各画一张，配置可从记录里读回 ----
  const bar = findChart(isBar);
  const donut = findChart(isDoughnut);
  ok('渲染出模块分布图', !!bar);
  ok('渲染出类型构成图', !!donut);
  if (!bar || !donut) { return; }

  ok('模块分布是横条（indexAxis=y）',
    bar.options && bar.options.indexAxis === 'y',
    bar.options && bar.options.indexAxis);
  ok('模块分布用对数轴',
    bar.options.scales.x && bar.options.scales.x.type === 'logarithmic',
    bar.options.scales.x && bar.options.scales.x.type);

  // 夹具：一个模块、两个数值型变量 → 模块分布 1 条、值为 2
  ok('模块条数为模块数（不把变量当模块）', bar.data.labels.length === 1, bar.data.labels);
  ok('模块条的值取模块变量数',
    bar.data.datasets[0].data[0] === 2, bar.data.datasets[0].data);
  ok('模块名照实显示', bar.data.labels[0] === '观察项', bar.data.labels[0]);

  // ---- 2. 环图三段与 KPI 同一分类 ----
  ok('环图三段为 数值/文本/未声明',
    donut.data.labels.join('/') === '数值型/文本型/未声明', donut.data.labels);
  // 夹具：total=2、numeric=2、text=0 → undeclared=0
  ok('全为数值型时未声明为 0',
    donut.data.datasets[0].data.join(',') === '2,0,0', donut.data.datasets[0].data);

  // ---- 3. 0 值模块画 null，不是 0 也不是 1 ----
  await boot(ZERO_DICT);
  const barZero = findChart(isBar);
  ok('0 值模块仍占一个标签（不丢模块）',
    !!barZero && barZero.data.labels.indexOf('药品') >= 0,
    barZero && barZero.data.labels);
  {
    const vals = barZero ? barZero.data.datasets[0].data : [];
    ok('0 值模块画 null 而不是 0/1（对数轴上 0 无位置，硬画 1 是撒谎）',
      vals.some((v) => v === null),
      JSON.stringify(vals));
    ok('非 0 模块照常画真实数值',
      vals.some((v) => typeof v === 'number' && v > 0),
      JSON.stringify(vals));
  }

  // ---- 4. 未声明类型单列，不并进文本型 ----
  await boot(MIXED_DICT);
  const donut2 = findChart(isDoughnut);
  // 夹具：A 数值、B 文本、C 未声明 → 1/1/1
  ok('未声明类型单列，不被并进文本型',
    !!donut2 && donut2.data.datasets[0].data.join(',') === '1,1,1',
    donut2 && donut2.data.datasets[0].data);

  // ---- 5. 空库隐藏整张卡片，且不画图 ----
  const emptyEnv = await boot({ groups: [] });
  ok('空库不画图', chartCalls.length === 0, chartCalls.length + ' 张');
  ok('空库隐藏概览卡片', emptyEnv.get('varChartCard').hidden === true,
    emptyEnv.get('varChartCard').hidden);
}

// 0 值模块：药品 0 项、观察项 3 项。用于验「对数轴上的 0 怎么画」。
const ZERO_DICT = {
  groups: [
    { module: 'drug', name: '药品', count: 0, statsSupported: false, items: [] },
    { module: 'observe', name: '观察项', count: 3, statsSupported: true, items: [
      { code: 'A', name: 'A', type: '数值' },
      { code: 'B', name: 'B', type: '数值' },
      { code: 'C', name: 'C', type: '数值' }
    ] }
  ]
};

// 三种类型各一个：验「未声明」是否被单独成段。
const MIXED_DICT = {
  groups: [
    { module: 'observe', name: '观察项', count: 3, statsSupported: true, items: [
      { code: 'A', name: 'A', type: '数值' },
      { code: 'B', name: 'B', type: '文本' },
      { code: 'C', name: 'C', type: null }
    ] }
  ]
};

run().catch((e) => {
  console.error('FAIL 渲染脚本抛出异常 — ' + (e && e.stack ? e.stack : e));
  process.exit(1);
});
