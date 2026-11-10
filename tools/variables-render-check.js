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
    getAttribute() { return null; }
  };
}

async function run() {
  const els = {};
  const get = (id) => (els[id] = els[id] || makeEl(id));
  const calls = [];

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
  // 页面与外部的唯一契约。ctx 返回「条件来自课题快照」，
  // 于是 scopeProjectCode() 返回课题编码——正是最容易写错的那条分支。
  sandbox.CCR = {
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
      return DICT;
    }
  };

  vm.createContext(sandbox);
  vm.runInContext(script, sandbox);
  // 启动流程是 async IIFE：shell → ctx.load → 字典 → renderGroups
  for (let i = 0; i < 8; i++) { await new Promise((r) => setImmediate(r)); }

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
  ok('detail 请求带当前口径 filter', !!detailCall && detailCall.indexOf('filter=') > 0, detailCall);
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

  console.log('\n变量页渲染断言：' + pass + ' 项通过，' + fail + ' 项失败');
  process.exit(fail ? 1 : 0);
}

run().catch((e) => {
  console.error('FAIL 渲染脚本抛出异常 — ' + (e && e.stack ? e.stack : e));
  process.exit(1);
});
