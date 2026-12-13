// 用最小 DOM 桩真跑 projects.html 的渲染逻辑，断言「进度」列与 KPI 到底写出了什么。
//
// 为什么要有这个脚本：列表页的「进度」此前是一个自报百分比（用户自己在表单里
// 填 0–100），改完之后主行换成客观的「已确认 n/5 步」，自报百分比降为副行，
// 同时 KPI 第四格的「落后」判据从 p.progress < 50 换成 stepProgress(...).done < 3。
// 这两处都是「给定服务器数据，页面上应当出现哪个数」的问题——纯靠肉眼点页面
// 只能验到当前这一条数据，验不到「结题的不算落后」「自报 0% 但五步全完成不算落后」
// 这类分支。所以照 ws-render-check 的路子，把真页面的脚本跑起来。
//
// 与 ws-render-check 同样的原则：判据只有一份实现，在 js/app.js 里（CCR.stepProgress）。
// 桩里再抄一份就等于在测试里复制判据——产品代码改了一边，测试仍然绿。
const fs = require('fs');
const vm = require('vm');

const html = fs.readFileSync('src/main/resources/static/app/projects.html', 'utf8');
const m = html.match(/<script>([\s\S]*?)<\/script>/);
if (!m) throw new Error('取不到内联脚本');
const script = m[1];
const appjs = fs.readFileSync('src/main/resources/static/js/app.js', 'utf8');

/**
 * @param data  /api/projects 的返回体
 */
function run(data) {
  const els = {};
  const mk = (id) => (els[id] = els[id] || {
    id, innerHTML: '', textContent: '', hidden: false, value: '', disabled: false,
    children: [], _h: {},
    addEventListener(t, fn) { this._h[t] = fn; },
    appendChild(c) { this.children.push(c); },
    focus() {},
    reset() {},
    querySelectorAll() { return []; },
    querySelector() { return null; },
  });

  const sandbox = {
    console,
    document: {
      getElementById: (id) => mk(id),
      // 阶段下拉与删除按钮是页面自己拼出来的 HTML，桩里没有真实 DOM 可查，
      // 给空集合即可——本脚本断言的是 innerHTML 的内容，不是事件绑定。
      querySelectorAll: () => [],
      addEventListener() {},
    },
    localStorage: { _d: {}, getItem(k) { return this._d[k] || null; }, setItem(k, v) { this._d[k] = v; } },
    location: { search: '', href: '' },
    URLSearchParams: class {
      constructor(s) { this.s = s || ''; }
      get() { return null; }
    },
    setTimeout,
  };
  sandbox.window = sandbox;
  vm.createContext(sandbox);
  // 顺序不能反：先跑 app.js 建出真的 CCR（含 stepProgress），再覆盖 DOM/网络入口。
  vm.runInContext(appjs, sandbox);
  Object.assign(sandbox.CCR, {
    escape: (s) => String(s == null ? '' : s),
    n: (x) => Number(x).toLocaleString('en-US'),
    dash: '—',
    time: (t) => String(t),
    tag: (label) => '<span class="tag">' + label + '</span>',
    api: async () => data,
    shell: async () => ({}),
    skeleton: { band() {}, table() {} },
    // KPI 桩：把入参原样留下，用于断言第四格的数值与说明文字。
    renderKpiBand: (node, items) => { node.kpis = items; node.innerHTML = JSON.stringify(items); },
    notice: (kind, label, text) => ({ textContent: label + text, kind }),
    errorNotice: (text) => ({ textContent: text }),
    warnNotice: (text) => ({ textContent: text }),
    placeholderNotice: (text) => ({ textContent: text }),
  });
  vm.runInContext(script, sandbox);
  return new Promise((res) => setTimeout(() => res({ els }), 30));
}

/** 造一个课题行；只给本脚本关心的字段，其余留默认。 */
function proj(o) {
  return Object.assign({
    projectCode: 'PRJ-X', projectName: '测试课题', ownerName: '张三',
    stage: 'draft', progress: 0, projectStatus: 'active',
    cohortSize: null, ethicNo: null, createTime: null, description: null,
  }, o);
}

(async () => {
  let fail = 0;
  const check = (name, cond, extra) => {
    console.log((cond ? '  PASS  ' : '  FAIL  ') + name + (cond ? '' : '   ' + (extra || '')));
    if (!cond) fail++;
  };
  const byLabel = (kpis, label) => (kpis || []).filter((k) => k.label === label)[0] || {};

  // 场景 A：自报 80%，但只确认了 1 步（立题）。
  // 这是本次改动的核心场景：两个数字不一致时，页面上必须以客观那个为主。
  const A = (await run({
    rows: [proj({ progress: 80, stepKeys: ['pico'] })],
    total: 1, byStatus: { active: 1, closed: 0 },
  })).els;
  const ah = A.tableSlot.innerHTML;
  console.log('场景 A：自报 80% / 客观 1 步');
  check('主行显示客观进度 1/7', ah.includes('<b>1/7</b>'), ah.slice(0, 200));
  check('自报百分比降为副行并标明「自报」', ah.includes('自报 80%'));
  check('不再出现自报进度条（.prog / .pct）',
    !ah.includes('class="prog"') && !ah.includes('class="pct'));
  check('点状条只填 1 格', (ah.match(/<i class="on"><\/i>/g) || []).length === 1);
  check('点状条共 7 格（空格 6 个）', (ah.match(/<i><\/i>/g) || []).length === 6);

  const akpi = byLabel(A.kpis.kpis, '进度不足一半');
  check('KPI 第四格按「不足 4/7 步」计数为 1', akpi.value === '1', JSON.stringify(akpi));
  check('KPI 说明写明判据是步数而不是自评', /4\/7 步/.test(akpi.note || ''), akpi.note);

  // 场景 B：自报 0%（从不拖进度条），七步全确认。
  // 若判据还挂在 progress 上，这里会被算成「落后」——那正是改动的理由。
  // 注意 cohortSize 必须给真值：队列那一步的判据是「末步例数已记录」，
  // 而例数就是 cohort_size，所以「七步全完成」的真实形态必然带一个正数。
  const B = (await run({
    rows: [proj({
      progress: 0, cohortSize: 1807,
      stepKeys: ['literature', 'pico', 'cohort', 'vars', 'table', 'fig', 'pack'],
    })],
    total: 1, byStatus: { active: 1, closed: 0 },
  })).els;
  console.log('场景 B：自报 0% / 七步全完成');
  check('主行显示 7/7', B.tableSlot.innerHTML.includes('<b>7/7</b>'),
    (B.tableSlot.innerHTML.match(/<div class="stepdots">[\s\S]{0,80}/) || [''])[0]);
  check('KPI 不算落后', byLabel(B.kpis.kpis, '进度不足一半').value === '0',
    JSON.stringify(byLabel(B.kpis.kpis, '进度不足一半')));
  check('KPI 说明为「无」', byLabel(B.kpis.kpis, '进度不足一半').note === '无');

  // 场景 B2：步骤表里有 cohort 行，但课题上没有队列快照。
  // 此时不能算完成：队列那一步的判据是「末步例数已记录」，而例数在
  // research_project.cohort_size 上。步骤行只能证明「有人确认过」，
  // 证明不了「有多少例」——把它当权威，等于让这一步退回人工勾选。
  const B2 = (await run({
    rows: [proj({
      progress: 0, cohortSize: null,
      stepKeys: ['literature', 'pico', 'cohort', 'vars', 'table', 'fig', 'pack'],
    })],
    total: 1, byStatus: { active: 1, closed: 0 },
  })).els;
  console.log('场景 B2：有 cohort 步骤行但没有队列快照');
  check('不算完成，显示 6/7', B2.tableSlot.innerHTML.includes('<b>6/7</b>'),
    (B2.tableSlot.innerHTML.match(/<div class="stepdots">[\s\S]{0,80}/) || [''])[0]);

  // 场景 C：已结题且一步没确认。结题课题不该进「落后」计数——
  // 它已经不在研了，算进去会把管理者注意力引到已归档的课题上。
  const C = (await run({
    rows: [proj({ projectStatus: 'closed', progress: 0, stepKeys: [] })],
    total: 1, byStatus: { active: 0, closed: 1 },
  })).els;
  console.log('场景 C：已结题 / 0 步');
  check('KPI 为 0', byLabel(C.kpis.kpis, '进度不足一半').value === '0');
  check('行显示 0/7', C.tableSlot.innerHTML.includes('<b>0/7</b>'));

  // 场景 D：后端未附 stepKeys（旧版本 / 字段缺失）。
  // 不能抛错，也不能把 undefined 当前缀拼进 HTML——退化成 0/7 是正确行为：
  // 没有证据行就是没确认过。
  const D = (await run({
    rows: [proj({ progress: 40 })],
    total: 1, byStatus: { active: 1, closed: 0 },
  })).els;
  console.log('场景 D：stepKeys 缺失');
  check('降级为 0/7 而不是 undefined', D.tableSlot.innerHTML.includes('<b>0/7</b>'));
  check('页面上不出现 undefined', !D.tableSlot.innerHTML.includes('undefined'));

  const unknown = (await run({
    rows: [proj({ stepsUnavailable: true, stepKeys: [] })], total: 1, byStatus: { active: 1 },
  })).els;
  check('步骤表不可读时不报告零进度', unknown.tableSlot.innerHTML.includes('进度暂不可读') &&
    !unknown.tableSlot.innerHTML.includes('0/7'));
  check('步骤表不可读时不推断落后课题数', byLabel(unknown.kpis.kpis, '进度不足一半').value === '—');
  const failed = (await run({ error: '课题列表不可读', rows: [] })).els;
  check('列表失败不会引导重复建题', failed.firstRun.hidden && failed.tableSlot.innerHTML.includes('暂时无法读取课题'));

  // 场景 E：空列表
  const E = (await run({ rows: [], total: 0, byStatus: {} })).els;
  console.log('场景 E：空列表');
  check('给出可执行的空态而不是一张表头', /还没有课题/.test(E.tableSlot.innerHTML));

  console.log('');
  if (fail) {
    console.log(fail + ' 项失败');
    process.exit(1);
  }
  console.log('全部通过');
})();
