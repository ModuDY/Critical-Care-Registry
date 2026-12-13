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
 * @param opts prefs / banner / content / recommendations / session（会话与能力快照）的覆盖
 */
function run(home, projects, opts) {
  const o = opts || {};
  const els = {};
  const calls = [];
  const mk = (id) => (els[id] = els[id] || {
    id, innerHTML: '', textContent: '', hidden: false, value: '',
    children: [], _h: {},
    addEventListener(t, fn) { this._h[t] = fn; },
    closest() { return this; },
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
      calls.push(path);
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
      // v6.4 角色化编排新增的三个接口。calls 记下全部路径，
      // 「非 ADMIN 绝不请求 /api/etl/control」这条才有判别力——
      // 只断言「卡没显示」抓不到「请求照发、只是渲染失败」。
      if (path === '/api/etl/control') {
        if (o.etlThrow) throw new Error('boom');
        return o.etl || { degraded: false, total: 0, rows: [] };
      }
      if (path === '/api/quality') {
        if (o.qualityThrow) throw new Error('boom');
        return o.quality || { placeholder: false, rules: [] };
      }
      if (path === '/api/notify/messages?unread=1') {
        if (o.unreadThrow) throw new Error('boom');
        return o.unread || { unread: 0, rows: [] };
      }
      if (path === '/api/notify/messages') return o.messages || { rows: [], total: 0 };
      return {};
    },
    icon: (key) => '<svg data-icon="' + key + '"></svg>',
    shell: async () => (o.session || {}),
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
  mk('quickRow').hidden = true;
  mk('platformCard').hidden = true;
  vm.runInContext(script, sandbox);
  return new Promise((res) => setTimeout(() => res({ els, calls }), 120));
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

  // 场景 A：一个在研课题，只确认了看文献
  const A = (await run(
    { rows: [homeProj()] },
    { rows: [fullProj({ stepKeys: ['literature'] })] })).els;
  console.log('场景 A：在研，1 步已确认');
  check('区块显示出来', A.myWork.hidden === false);
  check('写明已确认 1/7 步', A.myWorkList.innerHTML.includes('已确认 1/7 步'));
  check('下一步指向第 2 步', A.myWorkList.innerHTML.includes('下一步：第 2 步'));
  check('给出「继续」入口', A.myWorkList.innerHTML.includes('>继续</a>'));
  check('链接带上课题编码', A.myWorkList.innerHTML.includes('/app/workspace?code=PRJ-X'));
  check('计数写明共 1 个', A.myWorkMeta.textContent === '共 1 个', A.myWorkMeta.textContent);

  // 场景 B：七步已齐（队列那一步要靠 cohortSize 才成立，见 app.js 的 stepProgress）
  const B = (await run(
    { rows: [homeProj()] },
    { rows: [fullProj({ cohortSize: 1807,
      stepKeys: ['literature', 'pico', 'cohort', 'vars', 'table', 'fig', 'pack'] })] })).els;
  console.log('场景 B：七步已齐');
  check('显示 7/7', B.myWorkList.innerHTML.includes('已确认 7/7 步'));
  check('七步齐全时显示完成状态', B.myWorkList.innerHTML.includes('已完成全部步骤'));
  check('不出现「第 8 步」这种越界编号', !B.myWorkList.innerHTML.includes('第 8 步'));
  check('按钮改成「查看」', B.myWorkList.innerHTML.includes('>查看</a>'));

  // 当前服务端创建课题要求 PROJECT_WRITE，旧会话按角色判断。
  const C = (await run(
    { rows: [homeProj({ projectStatus: 'closed', projectCode: 'PRJ-OLD', projectName: '旧课题' })] },
    { rows: [] },
    { session: { role: 'PI', displayName: '张明', capabilities: { WRITE: true } } })).els;
  console.log('场景 C：只剩已结题课题（PI，可写）');
  check('不把结题课题算进在研', !C.myWorkList.innerHTML.includes('旧课题'));
  check('给出空态', C.myWorkList.innerHTML.includes('还没有在研课题'));
  check('可写角色空态里有「去新建课题」', C.myWorkList.innerHTML.includes('去新建课题'));

  // 场景 C2：只读角色（无 WRITE）
  // 给他「去新建课题」等于给一个点进去吃 403 的按钮——这一条守的就是那个缺口。
  const C2 = (await run(
    { rows: [] }, { rows: [] },
    { session: { role: 'VIEWER', displayName: '只读', capabilities: { WRITE: false } } })).els;
  console.log('场景 C2：只读角色、无在研课题');
  check('只读角色看到「浏览全院课题」而非「去新建课题」',
    C2.myWorkList.innerHTML.includes('浏览全院课题')
    && !C2.myWorkList.innerHTML.includes('去新建课题'));
  check('只读角色空态说明自己是浏览权限',
    C2.myWorkList.innerHTML.includes('浏览权限'));

  // 写研究记录和创建课题使用不同的能力。
  const C3 = (await run(
    { rows: [] }, { rows: [] },
    { session: { role: 'RA', displayName: '王琳',
      capabilities: { WRITE: true, PROJECT_WRITE: false } } })).els;
  console.log('场景 C3：RA，只有 WRITE 没有 PROJECT_WRITE');
  check('RA 空态进入已有课题', C3.myWorkList.innerHTML.includes('查看已有课题')
    && !C3.myWorkList.innerHTML.includes('去新建课题') && !C3.quickRow.innerHTML.includes('新建课题'));
  check('RA 空态不写「浏览权限」', !C3.myWorkList.innerHTML.includes('浏览权限'));
  check('RA 空态不给「浏览全院课题」', !C3.myWorkList.innerHTML.includes('浏览全院课题'));

  // 场景 C4：ANALYST —— 同上，WRITE 有、PROJECT_WRITE 无
  const C4 = (await run(
    { rows: [] }, { rows: [] },
    { session: { role: 'ANALYST', displayName: '陈昊',
      capabilities: { WRITE: true, PROJECT_WRITE: false } } })).els;
  console.log('场景 C4：ANALYST，只有 WRITE 没有 PROJECT_WRITE');
  check('分析员空态进入已有课题', C4.myWorkList.innerHTML.includes('查看已有课题')
    && !C4.myWorkList.innerHTML.includes('去新建课题'));
  check('ANALYST 空态不写「浏览权限」', !C4.myWorkList.innerHTML.includes('浏览权限'));

  // 场景 C5：老会话（没有 capabilities 快照）—— 按角色回落，
  // RA 可参与项目，PI 和管理员可创建课题。
  const C5 = (await run(
    { rows: [] }, { rows: [] },
    { session: { role: 'RA', displayName: '王琳' } })).els;
  console.log('场景 C5：RA，老会话无 capabilities 快照');
  check('旧会话 RA 可进入已有课题',
    C5.myWorkList.innerHTML.includes('查看已有课题') && !C5.myWorkList.innerHTML.includes('去新建课题'));
  const C5b = (await run(
    { rows: [] }, { rows: [] },
    { session: { role: 'VIEWER', displayName: '只读' } })).els;
  console.log('场景 C5b：VIEWER，老会话无 capabilities 快照');
  check('无能力快照时 VIEWER 仍是「浏览全院课题」',
    C5b.myWorkList.innerHTML.includes('浏览全院课题')
    && !C5b.myWorkList.innerHTML.includes('去新建课题'));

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

  const degraded = (await run({ rows: [], degraded: true }, { rows: [] })).els;
  check('课题接口降级时提示重试，避免误报空列表', degraded.myWork.hidden &&
    degraded.homeHint.textContent.includes('暂时无法读取'));
  const unknown = (await run({ rows: [homeProj()] },
    { rows: [fullProj({ stepsUnavailable: true })] })).els;
  check('缺少确认记录时能继续课题，进度不显示为零', unknown.myWorkList.innerHTML.includes('>继续</a>') &&
    !unknown.myWorkList.innerHTML.includes('0/7'));

  // 场景 F：课题清单拿到了，但步骤定义（/api/projects）失败
  const F = (await run({ rows: [homeProj({ stage: 'cohort' })] }, 'throw')).els;
  console.log('场景 F：步骤定义接口失败');
  check('列表照常显示', F.myWork.hidden === false && F.myWorkList.innerHTML.includes('测试课题'));
  check('不编造「已确认 0/0 步」', !F.myWorkList.innerHTML.includes('已确认 0/0 步'));
  check('用中文说明阶段，进度未知时不编造零步', F.myWorkList.innerHTML.includes('阶段：筛选患者')
    && !F.myWorkList.innerHTML.includes('已确认 0/7'));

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

  // ============ v6.4 角色化首页编排 ============
  // 这一组守的是「六种角色不再共用同一张脸」这件事本身：
  // 快捷入口项要跟着角色变、平台运行态只对 ADMIN 出现（且只在
  // ADMIN 分支才发那个 requireAdmin 的请求）、里程碑逾期对 PI/RA 置顶。

  // 场景 R1：ADMIN —— 有平台运行态、快捷入口是平台运维四项
  const R1 = await run({ rows: [] }, { rows: [] }, {
    session: { role: 'ADMIN', displayName: '管理员',
      capabilities: { WRITE: true, ETL_RUN: true } },
    etl: { degraded: false, total: 12, rows: [
      { taskCode: 'A', enabled: '1', paused: '0', registered: true },
      { taskCode: 'B', enabled: '0', paused: '0', registered: true },
      { taskCode: 'C', enabled: '1', paused: '1', registered: true },
      { taskCode: 'D', enabled: '1', paused: '0', registered: false },
    ] },
    quality: { rules: [{ passed: 900, failed: 100 }, { passed: 20, failed: 80 }, { passed: 0, failed: 0 }, { note: "未统计" }] },
    unread: { unread: 5, rows: [] },
  });
  console.log('场景 R1：ADMIN');
  check('快捷入口行显示出来', R1.els.quickRow.hidden === false);
  check('ADMIN 快捷入口是平台运维四项',
    R1.els.quickRow.innerHTML.includes('用户与权限')
    && R1.els.quickRow.innerHTML.includes('ETL 任务')
    && R1.els.quickRow.innerHTML.includes('数据质量')
    && R1.els.quickRow.innerHTML.includes('系统设置'));
  check('ADMIN 没有课题类快捷入口（不该看到「新建课题」）',
    !R1.els.quickRow.innerHTML.includes('新建课题'));
  check('平台运行态卡显示出来', R1.els.platformCard.hidden === false);
  check('平台卡有 ETL 通道块', R1.els.platformGrid.innerHTML.includes('ETL 通道'));
  check('ETL 块写明总条数', R1.els.platformGrid.innerHTML.includes('12 条'));
  check('ETL 块写明停用/暂停/未注册',
    R1.els.platformGrid.innerHTML.includes('停用 1')
    && R1.els.platformGrid.innerHTML.includes('暂停 1')
    && R1.els.platformGrid.innerHTML.includes('未注册 1'));
  check('质量块取最高单条失败率，空样本和未统计单列',
    R1.els.platformGrid.innerHTML.includes('80.0%') && R1.els.platformGrid.innerHTML.includes('2 条未判定'));
  check('质量块写明规则条数', R1.els.platformGrid.innerHTML.includes('2 条规则'));
  check('未读块显示未读数', R1.els.platformGrid.innerHTML.includes('5 条'));
  check('ADMIN 确实请求了 /api/etl/control',
    R1.calls.indexOf('/api/etl/control') > -1);

  // 场景 R2：PI —— 无平台卡、快捷入口是研究流程、里程碑逾期置顶
  const R2 = await run({ rows: [] }, { rows: [] }, {
    session: { role: 'PI', displayName: '张明', capabilities: { WRITE: true } },
    messages: { rows: [
      { id: 1, title: '普通进展', bizType: 'PACK', level: 'INFO',
        createTime: '2026-12-04 10:00:00' },
      { id: 2, title: '里程碑逾期：定变量', bizType: 'MILESTONE', level: 'URGENT',
        createTime: '2026-12-03 09:00:00' },
      { id: 3, title: '另一条普通进展', bizType: 'ETL', level: 'INFO',
        createTime: '2026-12-02 09:00:00' },
    ] },
  });
  console.log('场景 R2：PI');
  check('PI 不显示平台运行态卡', R2.els.platformCard.hidden === true);
  check('PI 绝不请求 /api/etl/control（那是 requireAdmin）',
    R2.calls.indexOf('/api/etl/control') < 0);
  check('PI 快捷入口直达新建表单', R2.els.quickRow.innerHTML.includes('新建课题') && R2.els.quickRow.innerHTML.includes('/app/projects?new=1'));
  check('PI 快捷入口含队列与出包',
    R2.els.quickRow.innerHTML.includes('队列检索')
    && R2.els.quickRow.innerHTML.includes('研究包'));
  // 置顶必须真的改变第一条：桩给的时间倒序首条是「普通进展」，
  // 置顶后首条应变成「里程碑逾期」。
  const feed2 = R2.els.feedList.innerHTML;
  check('PI 时间线首条是里程碑逾期',
    feed2.indexOf('里程碑逾期') < feed2.indexOf('普通进展'));
  check('PI 时间线不是按时间倒序的原始顺序（置顶确实生效）',
    feed2.indexOf('里程碑逾期') < feed2.indexOf('另一条普通进展'));

  // 场景 R3：ANALYST —— 「数据集入口上移」的落点；里程碑不置顶
  const R3 = await run({ rows: [] }, { rows: [] }, {
    session: { role: 'ANALYST', capabilities: { DATASET_BUILD: true } },
    messages: { rows: [
      { id: 1, title: '普通进展', bizType: 'PACK', level: 'INFO',
        createTime: '2026-12-04 10:00:00' },
      { id: 2, title: '里程碑逾期', bizType: 'MILESTONE', level: 'URGENT',
        createTime: '2026-12-03 09:00:00' },
    ] },
  });
  console.log('场景 R3：ANALYST');
  check('ANALYST 快捷入口首位是数据集',
    R3.els.quickRow.innerHTML.indexOf('数据集') > -1
    && R3.els.quickRow.innerHTML.indexOf('数据集') < R3.els.quickRow.innerHTML.indexOf('变量字典'));
  check('ANALYST 不显示平台运行态', R3.els.platformCard.hidden === true);
  check('ANALYST 时间线不置顶里程碑（仍按时间倒序）',
    R3.els.feedList.innerHTML.indexOf('普通进展')
    < R3.els.feedList.innerHTML.indexOf('里程碑逾期'));

  // 场景 R4：VIEWER —— 无写权限，快捷入口只给浏览面
  const R4 = await run({ rows: [] }, { rows: [] }, {
    session: { role: 'VIEWER', capabilities: { WRITE: false } },
  });
  console.log('场景 R4：VIEWER');
  check('VIEWER 快捷入口含文献与主题',
    R4.els.quickRow.innerHTML.includes('文献检索')
    && R4.els.quickRow.innerHTML.includes('科研主题'));
  check('VIEWER 快捷入口没有「新建课题」',
    !R4.els.quickRow.innerHTML.includes('新建课题'));
  check('VIEWER 不请求 /api/etl/control', R4.calls.indexOf('/api/etl/control') < 0);

  // 场景 R5：未知角色回落 VIEWER 档位（宁可少给入口）
  const R5 = await run({ rows: [] }, { rows: [] }, {
    session: { role: 'RESEARCHER', capabilities: {} },
  });
  console.log('场景 R5：未知角色 RESEARCHER（升级前的老会话）');
  check('未知角色仍渲染出快捷入口（回落 VIEWER 档位）',
    R5.els.quickRow.hidden === false
    && R5.els.quickRow.innerHTML.includes('文献检索'));
  check('未知角色不显示平台运行态', R5.els.platformCard.hidden === true);

  // 场景 R6：ADMIN 但 ETL 控制表未执行（degraded）——只隐该块，其余两块仍在
  const R6 = await run({ rows: [] }, { rows: [] }, {
    session: { role: 'ADMIN', capabilities: {} },
    etl: { degraded: true, note: '控制表不可读（036 未执行）', rows: [], total: 0 },
    quality: { rules: [{ passed: 50, failed: 50 }] },
    unread: { unread: 2, rows: [] },
  });
  console.log('场景 R6：ADMIN，但 ETL 控制表未执行');
  check('degraded 时不显示 ETL 通道块',
    !R6.els.platformGrid.innerHTML.includes('ETL 通道'));
  check('单块降级不连累其余两块',
    R6.els.platformCard.hidden === false
    && R6.els.platformGrid.innerHTML.includes('50.0%')
    && R6.els.platformGrid.innerHTML.includes('未读通知'));

  // 场景 R7：质量规则为空 —— 显示「—」而不是 0.0%
  // （0 条样本算出的 0.0% 会被读成「全都不通过」，与实际相反）
  const R7 = await run({ rows: [] }, { rows: [] }, {
    session: { role: 'ADMIN', capabilities: {} },
    etl: { degraded: false, total: 3, rows: [] },
    quality: { rules: [] },
    unread: { unread: 0, rows: [] },
  });
  console.log('场景 R7：ADMIN，质量规则为空');
  check('无规则时失败率显示「—」', R7.els.platformGrid.innerHTML.includes('—'));
  check('无规则时绝不显示 0.0%', !R7.els.platformGrid.innerHTML.includes('0.0%'));

  console.log('');
  if (fail) {
    console.log(fail + ' 项失败');
    process.exit(1);
  }
  console.log('全部通过');
})();
