// 用最小 DOM 桩真跑 dashboard.html 的「我的在研课题」「待回执」「运营位」「推荐」
// 四块渲染逻辑。
//
// 这一块是登录后第一屏第一件事：「继续哪个课题」。它有几条容易写错、
// 又不容易靠肉眼点到的分支——
//   ① 五步已齐时该说「可以出包交付」，而不是「下一步：第 6 步」；
//   ② 已结题的课题不该出现在「在研」里；
//   ③ 课题接口挂了，概览页本身不能跟着白屏；
//   ④ 置顶的课题必须排在前、且置顶数超过 3 条时不能被截掉
//      （用户置顶的意思就是"我要常看见"，被截掉等于置顶失效）；
//   ⑤ 拿不到步骤定义时只报阶段，不能编一个「已确认 0/0 步」出来。
//
// 所以照 ws-render-check 的路子，跑真页面的脚本，只桩掉 DOM 与网络。
//
// 【排序由后端给】：概览页不再自己 sort，桩必须按"后端已排好"的顺序给
// /api/home/projects 的行，否则测出来的顺序来自桩而不是实现。
const fs = require('fs');
const vm = require('vm');

const html = fs.readFileSync('src/main/resources/static/app/dashboard.html', 'utf8');
const m = html.match(/<script>([\s\S]*?)<\/script>/);
if (!m) throw new Error('取不到内联脚本');
const script = m[1];
const appjs = fs.readFileSync('src/main/resources/static/js/app.js', 'utf8');

/**
 * @param home /api/home/projects 的返回体；传 'throw' 模拟请求失败
 * @param projects /api/projects 的返回体（只用来补 stepKeys）；传 'throw' 模拟失败
 * @param opts prefs / banner / content / recommendations 的覆盖
 */
function run(home, projects, opts) {
  const o = opts || {};
  const els = {};
  const mk = (id) => (els[id] = els[id] || {
    id, innerHTML: '', textContent: '', hidden: false, value: '',
    children: [], _h: {},
    addEventListener(t, fn) { this._h[t] = fn; },
    appendChild(c) { this.children.push(c); },
    querySelector() { return null; },
    querySelectorAll() { return []; },
  });

  const sandbox = {
    console,
    document: {
      getElementById: (id) => mk(id),
      querySelectorAll: () => [],
      addEventListener() {},
    },
    localStorage: { _d: {}, getItem(k) { return this._d[k] || null; }, setItem(k, v) { this._d[k] = v; } },
    location: { search: '', href: '' },
    URLSearchParams: class { get() { return null; } },
    setTimeout,
  };
  sandbox.window = sandbox;
  vm.createContext(sandbox);
  vm.runInContext(appjs, sandbox);

  Object.assign(sandbox.CCR, {
    escape: (s) => String(s == null ? '' : s),
    n: (x) => Number(x).toLocaleString('en-US'),
    dash: '—',
    time: (t) => String(t),
    tag: (label) => '<span class="tag">' + label + '</span>',
    // 按路径分派：一律返回课题对象的话，KPI 与趋势会拿到课题数组，
    // 被解析成一张空表——测出来的「正常」其实来自桩写错（ws-render-check 踩过）。
    api: async (path) => {
      if (path === '/api/home/projects') {
        if (home === 'throw') throw new Error('boom');
        return home || { rows: [] };
      }
      if (path === '/api/projects') {
        if (projects === 'throw') throw new Error('boom');
        return projects || { rows: [] };
      }
      if (path === '/api/home/prefs') {
        if (o.prefsThrow) throw new Error('boom');
        return Object.assign({
          defaultPage: 'dashboard', pinnedProjects: [], hiddenCards: [],
          focusTopics: [], degraded: false,
          cardKeys: ['ANNOUNCE', 'PROMO', 'MY_PROJECTS', 'RECOMMEND', 'KPI', 'TREND'],
          defaultPages: ['dashboard'],
        }, o.prefs || {});
      }
      if (path === '/api/home/banner') return o.banner || { urgentPending: 0, items: [] };
      if (path === '/api/home/content') {
        return o.content || { announces: [], hots: [], keyProjects: [] };
      }
      if (path === '/api/home/recommendations') return o.rec || { rows: [] };
      if (path === '/api/dashboard/trend') return { values: [], labels: [] };
      if (path === '/api/dashboard/kpis') return { items: [], degraded: false };
      return {};
    },
    shell: async () => ({}),
    skeleton: { band() {}, table() {} },
    renderKpiBand() {},
    caption: (h) => h,
    notice: (kind, label, text) => ({ textContent: label + text, kind }),
    errorNotice: (text) => ({ textContent: text }),
    warnNotice: (text) => ({ textContent: text }),
    placeholderNotice: (text) => ({ textContent: text }),
  });

  // 页面里这些块初始都是 hidden，桩要照抄：
  // 否则「接口失败时这一块不该露出来」这条永远测不出东西——
  // 桩一建出来就是 visible，任何实现都会「通过」。
  mk('myWork').hidden = true;
  mk('recCard').hidden = true;
  mk('opContent').hidden = true;
  vm.runInContext(script, sandbox);
  return new Promise((res) => setTimeout(() => res({ els }), 80));
}

/** /api/home/projects 的一行：后端已按「置顶顺序 + 活跃倒序」排好 */
function homeProj(x) {
  return Object.assign({
    projectCode: 'PRJ-X', projectName: '测试课题', projectStatus: 'active',
    stage: 'draft', progress: 0, memberRole: null, pinned: false,
    lastActiveTime: '2026-01-01 00:00:00', lastBuildTime: null,
  }, x);
}

/** /api/projects 的一行：这里只关心 stepKeys / cohortSize */
function fullProj(x) {
  return Object.assign({
    projectCode: 'PRJ-X', projectName: '测试课题', projectStatus: 'active',
    stepKeys: [], cohortSize: null,
  }, x);
}

(async () => {
  let fail = 0;
  const check = (name, cond, extra) => {
    console.log((cond ? '  PASS  ' : '  FAIL  ') + name + (cond ? '' : '   ' + (extra || '')));
    if (!cond) fail++;
  };

  // 场景 A：一个在研课题，只确认了立题
  const A = (await run(
    { rows: [homeProj()] },
    { rows: [fullProj({ stepKeys: ['pico'] })] })).els;
  console.log('场景 A：在研，1 步已确认');
  check('区块显示出来', A.myWork.hidden === false);
  check('写明已确认 1/5 步', A.myWorkList.innerHTML.includes('已确认 1/5 步'));
  check('下一步指向第 2 步', A.myWorkList.innerHTML.includes('下一步：第 2 步'));
  check('给出「继续」入口', A.myWorkList.innerHTML.includes('>继续</a>'));
  check('链接带上课题编码', A.myWorkList.innerHTML.includes('/app/workspace?code=PRJ-X'));
  check('计数写明共 1 个', A.myWorkMeta.textContent === '共 1 个', A.myWorkMeta.textContent);

  // 场景 B：五步已齐（队列那一步要靠 cohortSize 才成立，见 app.js 的 stepProgress）
  const B = (await run(
    { rows: [homeProj()] },
    { rows: [fullProj({ cohortSize: 1807, stepKeys: ['pico', 'cohort', 'vars', 'table', 'pack'] })] })).els;
  console.log('场景 B：五步已齐');
  check('显示 5/5', B.myWorkList.innerHTML.includes('已确认 5/5 步'));
  check('说「可以出包交付」', B.myWorkList.innerHTML.includes('五步已齐，可以出包交付'));
  check('不出现「第 6 步」这种越界编号', !B.myWorkList.innerHTML.includes('第 6 步'));
  check('按钮改成「查看」', B.myWorkList.innerHTML.includes('>查看</a>'));

  // 场景 C：只有已结题的课题
  const C = (await run(
    { rows: [homeProj({ projectStatus: 'closed', projectCode: 'PRJ-OLD', projectName: '旧课题' })] },
    { rows: [] })).els;
  console.log('场景 C：只剩已结题课题');
  check('不把结题课题算进在研', !C.myWorkList.innerHTML.includes('旧课题'));
  check('给出空态', C.myWorkList.innerHTML.includes('还没有在研课题'));
  check('空态里有「去新建课题」', C.myWorkList.innerHTML.includes('去新建课题'));

  // 场景 D：五个课题，其中两个置顶
  // 后端给的顺序是 [P9(置顶), P8(置顶), P7, P6, P5]——桩不排序，实现也不许排
  const D = (await run(
    {
      rows: [
        homeProj({ projectCode: 'P9', projectName: '置顶甲', pinned: true }),
        homeProj({ projectCode: 'P8', projectName: '置顶乙', pinned: true }),
        homeProj({ projectCode: 'P7', projectName: '普通丙' }),
        homeProj({ projectCode: 'P6', projectName: '普通丁' }),
        homeProj({ projectCode: 'P5', projectName: '普通戊' }),
      ],
    },
    { rows: [] })).els;
  console.log('场景 D：五个课题，两个置顶');
  check('只列三条', (D.myWorkList.innerHTML.match(/class="mywork-row"/g) || []).length === 3);
  check('计数写明共 5 个 · 置顶 2 个', D.myWorkMeta.textContent === '共 5 个 · 置顶 2 个',
    D.myWorkMeta.textContent);
  check('置顶排在最前', D.myWorkList.innerHTML.indexOf('P9') < D.myWorkList.innerHTML.indexOf('P7'));
  check('置顶课题带「置顶」标记',
    (D.myWorkList.innerHTML.match(/<span class="tag">置顶<\/span>/g) || []).length === 2);

  // 场景 D2：四个置顶时要全部显示（置顶多于三条也不能被截掉）
  const D2 = (await run(
    {
      rows: [
        homeProj({ projectCode: 'Q4', pinned: true }),
        homeProj({ projectCode: 'Q3', pinned: true }),
        homeProj({ projectCode: 'Q2', pinned: true }),
        homeProj({ projectCode: 'Q1', pinned: true }),
        homeProj({ projectCode: 'Q0' }),
      ],
    },
    { rows: [] })).els;
  console.log('场景 D2：四个置顶课题');
  check('四个置顶全部显示', (D2.myWorkList.innerHTML.match(/class="mywork-row"/g) || []).length === 4);

  // 场景 E：首页课题接口失败
  const E = (await run('throw', { rows: [] })).els;
  console.log('场景 E：课题接口失败');
  check('区块保持隐藏，不显示半截内容', E.myWork.hidden === true);
  check('概览页其它部分仍在（KPI 请求照发）', !!E.kpisStay);

  // 场景 F：课题清单拿到了，但步骤定义（/api/projects）失败
  const F = (await run({ rows: [homeProj({ stage: 'cohort' })] }, 'throw')).els;
  console.log('场景 F：步骤定义接口失败');
  check('列表照常显示', F.myWork.hidden === false && F.myWorkList.innerHTML.includes('测试课题'));
  check('不编造「已确认 0/0 步」', !F.myWorkList.innerHTML.includes('已确认 0/0 步'));
  check('改为报阶段与最近活动', F.myWorkList.innerHTML.includes('阶段：cohort'));

  // 场景 G：偏好里隐藏了「我的在研课题」与 KPI
  const G = (await run({ rows: [homeProj()] }, { rows: [fullProj({ stepKeys: ['pico'] })] },
    { prefs: { hiddenCards: ['MY_PROJECTS', 'KPI'] } })).els;
  console.log('场景 G：隐藏了「我的在研课题」与 KPI');
  check('我的课题整块不显示', G.myWork.hidden === true);
  check('不白屏（KPI 块仍在，只是隐藏）', !!G.kpiBlock);

  // 场景 H：有 URGENT 待回执 + 公告 + 推荐
  const H = (await run({ rows: [] }, { rows: [] }, {
    banner: {
      urgentPending: 1,
      items: [{ id: 42, title: '步骤已逾期：伦理批件归档', bizCode: 'M-1', level: 'URGENT',
        createTime: '2026-11-20 17:00:00' }],
    },
    content: {
      announces: [{ contentCode: 'HC-1', contentType: 'ANNOUNCE', title: '停机维护公告',
        body: '22:00-24:00', linkUrl: '/app/notify', effectStart: '2026-11-20 00:00:00' }],
      hots: [], keyProjects: [],
    },
    rec: { rows: [{ projectCode: 'PRJ-R', projectName: '相关课题', reason: '同主题',
      reasonDetail: '同属主题 脓毒症' }] },
  })).els;
  console.log('场景 H：待回执 + 公告 + 推荐');
  check('待回执块出现', H.urgentSlot.innerHTML.includes('待确认 1 条紧急通知'));
  check('待回执带确认按钮', H.urgentSlot.innerHTML.includes('data-ack="42"'));
  check('公告块出现并显示标题', !H.opContent.hidden && H.opList.innerHTML.includes('停机维护公告'));
  check('公告带内部跳转', H.opList.innerHTML.includes('href="/app/notify"'));
  check('推荐块出现', !H.recCard.hidden && H.recList.innerHTML.includes('相关课题'));
  check('推荐写明理由', H.recList.innerHTML.includes('同主题'));
  check('没有课题时也没有空态卡片（只留空态文案）', H.myWorkList.innerHTML.includes('还没有在研课题'));

  console.log('');
  if (fail) {
    console.log(fail + ' 项失败');
    process.exit(1);
  }
  console.log('全部通过');
})();
