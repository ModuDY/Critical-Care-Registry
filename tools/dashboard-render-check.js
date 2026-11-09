// 用最小 DOM 桩真跑 dashboard.html 的「我的在研课题」渲染逻辑。
//
// 这一块是新加的入口：登录后第一屏第一件事是「继续哪个课题」。它有三条
// 容易写错、又不容易靠肉眼点到的分支——
//   ① 五步已齐时该说「可以出包交付」，而不是「下一步：第 6 步」；
//   ② 已结题的课题不该出现在「在研」里；
//   ③ 课题接口挂了，概览页本身不能跟着白屏。
// 所以照 ws-render-check 的路子，跑真页面的脚本，只桩掉 DOM 与网络。
const fs = require('fs');
const vm = require('vm');

const html = fs.readFileSync('src/main/resources/static/app/dashboard.html', 'utf8');
const m = html.match(/<script>([\s\S]*?)<\/script>/);
if (!m) throw new Error('取不到内联脚本');
const script = m[1];
const appjs = fs.readFileSync('src/main/resources/static/js/app.js', 'utf8');

/**
 * @param projects /api/projects 的返回体；传 'throw' 模拟请求失败
 */
function run(projects) {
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
      if (path === '/api/projects') {
        if (projects === 'throw') throw new Error('boom');
        return projects;
      }
      if (path === '/api/dashboard/trend') return { values: [], labels: [] };
      if (path === '/api/dashboard/kpis') return { items: [], degraded: false };
      return {};
    },
    shell: async () => ({}),
    skeleton: { band() {}, table() {} },
    renderKpiBand() {},
    notice: (kind, label, text) => ({ textContent: label + text, kind }),
    errorNotice: (text) => ({ textContent: text }),
    warnNotice: (text) => ({ textContent: text }),
    placeholderNotice: (text) => ({ textContent: text }),
  });

  // 页面里 <section id="myWork" hidden> 是初始隐藏态，桩要照抄：
  // 否则「接口失败时这一块不该露出来」这条永远测不出东西——
  // 桩一建出来就是 visible，任何实现都会「通过」。
  mk('myWork').hidden = true;
  vm.runInContext(script, sandbox);
  return new Promise((res) => setTimeout(() => res({ els }), 60));
}

function proj(o) {
  return Object.assign({
    projectCode: 'PRJ-X', projectName: '测试课题', projectStatus: 'active',
    stage: 'draft', progress: 0, cohortSize: null, createTime: '2026-01-01T00:00:00',
  }, o);
}

(async () => {
  let fail = 0;
  const check = (name, cond, extra) => {
    console.log((cond ? '  PASS  ' : '  FAIL  ') + name + (cond ? '' : '   ' + (extra || '')));
    if (!cond) fail++;
  };

  // 场景 A：一个在研课题，只确认了立题
  const A = (await run({ rows: [proj({ stepKeys: ['pico'] })] })).els;
  console.log('场景 A：在研，1 步已确认');
  check('区块显示出来', A.myWork.hidden === false);
  check('写明已确认 1/5 步', A.myWorkList.innerHTML.includes('已确认 1/5 步'));
  check('下一步指向第 2 步', A.myWorkList.innerHTML.includes('下一步：第 2 步'));
  check('给出「继续」入口', A.myWorkList.innerHTML.includes('>继续</a>'));
  check('链接带上课题编码', A.myWorkList.innerHTML.includes('/app/workspace?code=PRJ-X'));
  check('计数写明共 1 个', A.myWorkMeta.textContent === '共 1 个', A.myWorkMeta.textContent);

  // 场景 B：五步已齐（队列那一步要靠 cohortSize 才成立，见 app.js 的 stepProgress）
  const B = (await run({
    rows: [proj({
      cohortSize: 1807,
      stepKeys: ['pico', 'cohort', 'vars', 'table', 'pack'],
    })],
  })).els;
  console.log('场景 B：五步已齐');
  check('显示 5/5', B.myWorkList.innerHTML.includes('已确认 5/5 步'));
  check('说「可以出包交付」', B.myWorkList.innerHTML.includes('五步已齐，可以出包交付'));
  check('不出现「第 6 步」这种越界编号', !B.myWorkList.innerHTML.includes('第 6 步'));
  check('按钮改成「查看」', B.myWorkList.innerHTML.includes('>查看</a>'));

  // 场景 C：只有已结题的课题
  const C = (await run({
    rows: [proj({ projectStatus: 'closed', projectCode: 'PRJ-OLD', projectName: '旧课题' })],
  })).els;
  console.log('场景 C：只剩已结题课题');
  check('不把结题课题算进在研', !C.myWorkList.innerHTML.includes('旧课题'));
  check('给出空态', C.myWorkList.innerHTML.includes('还没有在研课题'));
  check('空态里有「去新建课题」', C.myWorkList.innerHTML.includes('去新建课题'));

  // 场景 D：多于三条时只列三条，但计数要如实说总数
  const D = (await run({
    rows: [
      proj({ projectCode: 'P1', createTime: '2026-01-01T00:00:00' }),
      proj({ projectCode: 'P2', createTime: '2026-02-01T00:00:00' }),
      proj({ projectCode: 'P3', createTime: '2026-03-01T00:00:00' }),
      proj({ projectCode: 'P4', createTime: '2026-04-01T00:00:00' }),
    ],
  })).els;
  console.log('场景 D：四个课题');
  check('只列三条', (D.myWorkList.innerHTML.match(/class="mywork-row"/g) || []).length === 3);
  check('计数写明共 4 个', D.myWorkMeta.textContent === '共 4 个，这里列最近 3 个',
    D.myWorkMeta.textContent);
  check('最近建的排最前', D.myWorkList.innerHTML.indexOf('P4') < D.myWorkList.innerHTML.indexOf('P3'));

  // 场景 E：课题接口失败
  const E = (await run('throw')).els;
  console.log('场景 E：课题接口失败');
  check('区块保持隐藏，不显示半截内容', E.myWork.hidden === true);
  check('概览页其它部分仍在（KPI 请求照发）', !!E.kpisStay);

  console.log('');
  if (fail) {
    console.log(fail + ' 项失败');
    process.exit(1);
  }
  console.log('全部通过');
})();
