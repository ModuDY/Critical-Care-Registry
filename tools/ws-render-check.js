// 用最小 DOM 桩真跑 workspace.html 的渲染逻辑，断言关键输出。
// 目的不是「语法通过」，而是「给定服务器数据，页面上到底写出了什么」。
const fs = require('fs');
const vm = require('vm');

const html = fs.readFileSync('src/main/resources/static/app/workspace.html', 'utf8');
const m = html.match(/<script>([\s\S]*?)<\/script>/);
if (!m) throw new Error('取不到内联脚本');
const script = m[1];
// 判据现在只有一份实现，在 js/app.js 里（CCR.stepProgress / CCR.picoFromDescription）。
// 桩里再抄一份就等于在测试里复制判据：产品代码改了一边，测试仍然绿——
// 而「列表说 2/5、工作台说 3/5」正是这样漏出去的。所以真跑 app.js，只桩掉它的 DOM/网络入口。
const appjs = fs.readFileSync('src/main/resources/static/js/app.js', 'utf8');

function run(project, search, steps) {
  const els = {};
  const mk = (id) => (els[id] = els[id] || {
    id, innerHTML: '', textContent: '', hidden: false, value: '', disabled: false, children: [], _h: {},
    addEventListener(t, fn) { this._h[t] = fn; }, appendChild(c) { this.children.push(c); },
  });
  // 模板卡：bind 按 .tpl 取节点挂点击处理器。桩里只放一张 D10（它的层级是组合值 E1 + E3），
  // 用来验证「点模板不会把组合层级截成单项」。
  const tpl = {
    _h: {}, attributes: { 'data-tpl': 'D10' },
    classList: {
      _s: new Set(), add(c) { this._s.add(c); }, remove(c) { this._s.delete(c); },
      contains(c) { return this._s.has(c); },
    },
    getAttribute(k) { return this.attributes[k] === undefined ? null : this.attributes[k]; },
    addEventListener(t, fn) { this._h[t] = fn; },
  };
  const tpls = [tpl];
  // 工作台现在发两次请求：/api/projects 取课题，/api/projects/{code}/steps 取步骤证据。
  // 按路径分派而不是「一律返回同一个对象」——否则 steps 会拿到课题对象，
  // 被解析成一张空的步骤表，测出来的「0/5」看着正常，其实是因为桩写错了。
  const calls = [];
  const sandbox = {
    console,
    document: { getElementById: (id) => mk(id), querySelectorAll: (sel) => (sel === '.tpl' ? tpls : []), addEventListener() {} },
    localStorage: { _d: {}, getItem(k) { return this._d[k] || null; }, setItem(k, v) { this._d[k] = v; } },
    location: { search },
    URLSearchParams: class {
      constructor(s) { this.s = s || ''; }
      get(k) {
        const mm = new RegExp('[?&]' + k + '=([^&]*)').exec(this.s);
        return mm ? decodeURIComponent(mm[1]) : null;
      }
    },
    setTimeout,
  };
  // app.js 结尾是 window.CCR = CCR，vm 里没有 window，先把上下文自身挂上去
  sandbox.window = sandbox;
  vm.createContext(sandbox);
  // 顺序不能反：先跑 app.js 建出真的 CCR（含 stepProgress），再用桩覆盖
  // 会碰 DOM / 网络的入口。内联脚本一执行就要调 stepProgress，必须已存在。
  vm.runInContext(appjs, sandbox);
  Object.assign(sandbox.CCR, {
    escape: (s) => String(s == null ? '' : s),
    n: (x) => Number(x).toLocaleString('en-US'),
    api: async (path) => {
      calls.push(path);
      if (/\/steps$/.test(path)) {
        if (steps === 'degraded') {
          return { projectCode: 'PRJ-TEST', rows: [], degraded: true, note: '步骤证据表尚未创建' };
        }
        return { projectCode: 'PRJ-TEST', rows: steps || [] };
      }
      return { rows: [project] };
    },
    shell: async () => ({role:'PI',capabilities:{WRITE:true}}),
    notice: (kind, label, text) => ({ textContent: label + text, kind }),
    errorNotice: (text) => ({ textContent: text }),
  });
  vm.runInContext(script, sandbox);
  return new Promise((res) => setTimeout(() => res({ els, calls, tpl }), 30));
}

(async () => {
  let fail = 0;
  const check = (name, cond, extra) => {
    console.log((cond ? '  PASS  ' : '  FAIL  ') + name + (cond ? '' : '   ' + (extra || '')));
    if (!cond) fail++;
  };

  // 场景 A：已存队列 1807 例，立题未填，服务器无步骤记录
  const a = (await run({
    projectCode: 'PRJ-TEST', projectName: '测试课题', stage: 'draft',
    ownerName: '张三', cohortSize: 1807, ethicNo: null,
  }, '?code=PRJ-TEST', [])).els;
  const A = a.bodySlot.innerHTML;
  console.log('场景 A：已存队列、立题未填、无步骤记录');
  check('头部显示队列 1,807 条停留', a.wsHead.innerHTML.includes('1,807 条停留'));
  check('队列那步显示「已存队列 1,807 条停留（以服务器记录为准…）」', A.includes('已存队列 1,807 条停留（以服务器记录为准'));
  check('队列那步不再提供「标记完成」按钮', !A.includes('data-toggle="cohort"'));
  check('队列链接带上课题编码', A.includes('href="/app/cohort?code=PRJ-TEST"'));
  check('已完成计数为 1/7', A.includes('已完成 1/7 步'));
  // 第一步现在是「看文献」：它未确认时，当前步就停在它，不应跳过直接指向立题。
  check('当前步指向第 1 步「看文献」', A.includes('id="task-literature" class="ws-detail"><div class="ws-step-state">第 1 步 · 建议下一步'));
  check('选择研究变量链接带上课题编码', A.includes('href="/app/variables?code=PRJ-TEST"'));

  // 场景 B：未存队列
  const b = (await run({
    projectCode: 'PRJ-TEST', projectName: '测试课题', stage: 'draft',
    ownerName: '张三', cohortSize: null, ethicNo: null,
  }, '?code=PRJ-TEST', [])).els;
  console.log('场景 B：未存队列');
  check('头部显示「未定」', b.wsHead.innerHTML.includes('未定'));
  check('队列须进入筛选页保存，禁止用空标记代替', !b.bodySlot.innerHTML.includes('data-toggle="cohort"')
    && b.bodySlot.innerHTML.includes('/app/cohort?code=PRJ-TEST'));
  const planned = (await run({projectCode:'PRJ-TEST', projectName:'排期', cohortSize:null},
    '?code=PRJ-TEST', [{stepKey:'literature',doneAt:null,planDate:'2027-01-01'}])).els;
  check('计划日期不计为完成', planned.bodySlot.innerHTML.includes('已完成 0/7 步') &&
    planned.bodySlot.innerHTML.includes('2027-01-01') && planned.bodySlot.innerHTML.includes('data-toggle="literature">标记为完成'));
  check('已完成计数为 0/7（第一步未填）',
    b.bodySlot.innerHTML.includes('已完成 0/7 步'));

  // 场景 C：队列 0 例 —— 存过，但不该算完成
  const c = (await run({
    projectCode: 'PRJ-TEST', projectName: '测试课题', stage: 'draft',
    ownerName: '张三', cohortSize: 0, ethicNo: null,
  }, '?code=PRJ-TEST', [])).els;
  console.log('场景 C：队列 0 例');
  check('标签如实显示「已存队列 0 条停留」', c.bodySlot.innerHTML.includes('已存队列 0 条停留'));
  check('但不计入已完成（仍是 0/7）', c.bodySlot.innerHTML.includes('已完成 0/7 步'));
  check('当前步仍是第 1 步「看文献」（队列那步并未完成，不会跳过去）',
    c.bodySlot.innerHTML.includes('id="task-literature" class="ws-detail"><div class="ws-step-state">第 1 步 · 建议下一步'));

  // 场景 D：服务器上已有 vars 证据行 —— 必须算完成，且不再是「标记为完成」按钮
  const d = (await run({
    projectCode: 'PRJ-TEST', projectName: '测试课题', stage: 'draft',
    ownerName: '张三', cohortSize: 1807, ethicNo: null,
  }, '?code=PRJ-TEST', [
    { stepKey: 'vars', doneAt: '2026-11-09T18:20:00', evidence: '{"module":"lab"}', note: '' },
  ])).els;
  const D = d.bodySlot.innerHTML;
  console.log('场景 D：服务器已有 vars 证据');
  check('已完成计数变成 2/7（队列 + 定变量）', D.includes('已完成 2/7 步'));
  const varsPanel = D.match(/<section id="task-vars"[\s\S]*?<\/section>/)?.[0] || '';
  check('选择研究变量的三条完成标准全部点亮', (varsPanel.match(/<li class="on">/g) || []).length === 3);
  check('选择研究变量后可撤销完成',
    D.includes('data-toggle="vars">撤销完成'));
  // 定变量有证据，但「看文献」「立题」都还没有 —— 当前步必须停在第一个未完成的，
  // 不能因为后面的步骤有证据就跳过去，否则用户会以为前面不用做了。
  check('当前步停在第一个未完成的「看文献」，不因后面有证据而跳过',
    D.includes('id="task-literature" class="ws-detail"><div class="ws-step-state">第 1 步 · 建议下一步'));

  // 场景 E：steps 返回 degraded（表未建）—— 页面不能白，也不能假装完成
  const eRun = await run({
    projectCode: 'PRJ-TEST', projectName: '测试课题', stage: 'draft',
    ownerName: '张三', cohortSize: 1807, ethicNo: null,
  }, '?code=PRJ-TEST', 'degraded');
  const E = eRun.els.bodySlot.innerHTML;
  console.log('场景 E：步骤表未建（degraded）');
  check('页面主体照常渲染（不是空白）', E.includes('研究流程') && E.includes('已完成'));
  check('不把降级当成完成', E.includes('已完成 1/7 步'));
  check('确实请求了 /steps 接口（说明不是压根没接）',
    eRun.calls.some((p) => /\/steps$/.test(p)));
  check('提示了降级原因', (eRun.els.noticeSlot.children.length > 0)
    || String(eRun.els.noticeSlot.innerHTML).includes('步骤'));

  // 场景 F：立题已作为结构化证据写入服务器 —— 必须计完成，且三个输入框被回填
  const fRun = await run({
    projectCode: 'PRJ-TEST', projectName: '测试课题', stage: 'draft',
    ownerName: '张三', cohortSize: 1807, ethicNo: null, description: null,
  }, '?code=PRJ-TEST', [
    {
      stepKey: 'pico', doneAt: '2026-11-09T18:30:00', note: '立题三项',
      evidence: '{"outcome":"差异的可加分解量表","level":"E1","avoid":"不得报两院 AKI 发生率差异"}',
    },
  ]);
  const F = fRun.els.bodySlot.innerHTML;
  console.log('场景 F：服务器已有 pico 证据');
  check('立题计入已完成（队列 + 立题 = 2/7）', F.includes('已完成 2/7 步'));
  check('第 1 步的三条判据全部点亮', F.includes('<li class="on">主终点已写明'));
  check('主终点输入框被回填', F.includes('value="差异的可加分解量表"'));
  check('「不做」输入框被回填', F.includes('value="不得报两院 AKI 发生率差异"'));
  check('证据层级选中 E1', F.includes('<option value="E1" selected>'));
  check('步骤卡不再声称「填写后自动完成」', !F.includes('填写后自动完成'));

  // 场景 G：组合证据层级（E1 + E3）—— 下拉必须显示这组值，而不是回落到「请选择」
  const g = (await run({
    projectCode: 'PRJ-TEST', projectName: '测试课题', stage: 'draft',
    ownerName: '张三', cohortSize: 1807, ethicNo: null, description: null,
  }, '?code=PRJ-TEST', [
    {
      stepKey: 'pico', doneAt: '2026-11-09T18:35:00', note: '立题三项',
      evidence: '{"outcome":"差异的可加分解量表","level":"E1 + E3","avoid":"不得报两院 AKI 发生率差异"}',
    },
  ])).els;
  const G = g.bodySlot.innerHTML;
  console.log('场景 G：组合证据层级 E1 + E3');
  check('下拉选中「E1 + E3」而不是「— 请选择 —」', G.includes('<option value="E1 + E3" selected'));
  check('没有被截成单项 E1', !G.includes('<option value="E1" selected'));
  check('立题仍计入完成（队列 + 立题 = 2/7）', G.includes('已完成 2/7 步'));

  // 场景 H：取值域外的层级（历史数据/API 直接写入的自由文本）—— 必须补成临时选项
  const h = (await run({
    projectCode: 'PRJ-TEST', projectName: '测试课题', stage: 'draft',
    ownerName: '张三', cohortSize: 1807, ethicNo: null, description: null,
  }, '?code=PRJ-TEST', [
    {
      stepKey: 'pico', doneAt: '2026-11-09T18:36:00', note: '',
      evidence: '{"outcome":"x","level":"E4 自定义层级","avoid":"y"}',
    },
  ])).els;
  const H = h.bodySlot.innerHTML;
  console.log('场景 H：取值域外的证据层级');
  check('自由文本被补成临时选项并选中', H.includes('<option value="E4 自定义层级" selected'));
  check('没有退化成空值选项被选中', !H.includes('<option value="" selected'));

  // 场景 I：点模板卡 —— 组合层级必须整段填入，不能被空格截断
  const i = await run({
    projectCode: 'PRJ-TEST', projectName: '测试课题', stage: 'draft',
    ownerName: '张三', cohortSize: null, ethicNo: null, description: null,
  }, '?code=PRJ-TEST', []);
  const beforeClick = i.els.bodySlot.innerHTML;
  i.tpl._h.click();
  console.log('场景 I：点模板卡（D10 的层级是 E1 + E3）');
  check('wLevel 填入完整组合值', i.els.wLevel.value === 'E1 + E3', JSON.stringify(i.els.wLevel.value));
  check('主终点与「不做」也被填入', !!i.els.wOutcome.value && !!i.els.wAvoid.value);
  check('点模板不改变完成计数（只是改本机草稿，未落库）',
    i.els.bodySlot.innerHTML === beforeClick);
  check('模板卡被高亮', i.tpl.classList.contains('on'));

  console.log(fail === 0 ? '\n全部通过' : '\n失败 ' + fail + ' 项');
  process.exit(fail === 0 ? 0 : 1);
})();
