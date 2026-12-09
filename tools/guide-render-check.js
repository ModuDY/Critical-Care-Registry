// 用最小 DOM 桩真跑 guide.html 的脚本，断言「研究路径」页在真实数据下写出了什么。
//
// 【为什么需要这一层】这一页的全部内容都由脚本渲染：
// 七步的定义是 JS 字面量、步骤卡片是拼出来的 HTML、「继续手上的课题」要读接口。
// 静态检查只能证明语法能解析——一个渲染函数永远不被调用，语法照样正确。
// GuideRouteGuardTest 守着「链接指向真实页面」与「每步都有产出和判据」，
// 但它读的是源码文本；页面上到底有没有渲染出 7 张卡、没有课题时会不会给出
// 建课题的入口、接口挂了会不会把整页顶白，只能在这一层证明。
//
// 【桩里不做的事】不解析复杂 HTML、不模拟滚动与样式。这一页没有表单，
// 只需 innerHTML 文本层面的断言。
const fs = require('fs');
const vm = require('vm');

const html = fs.readFileSync('src/main/resources/static/app/guide.html', 'utf8');
const m = html.match(/<script>([\s\S]*?)<\/script>/);
if (!m) throw new Error('取不到 guide.html 的内联脚本');
const script = m[1];
const appjs = fs.readFileSync('src/main/resources/static/js/app.js', 'utf8');

/**
 * @param projects /api/projects 的返回体；传 'fail' 表示接口抛错
 */
function run(projects) {
  const els = {};
  const mk = (id) => (els[id] = els[id] || {
    id, innerHTML: '', textContent: '', hidden: false, value: '', disabled: false,
    children: [], _h: {},
    addEventListener(t, fn) { this._h[t] = fn; },
    appendChild(c) { this.children.push(c); },
    focus() {}, reset() {},
    querySelectorAll() { return []; },
    querySelector() { return null; },
  });

  const sandbox = {
    console,
    document: {
      getElementById: (id) => mk(id),
      querySelectorAll: () => [],
      addEventListener() {},
      querySelector: () => null,
    },
    localStorage: {
      _d: {},
      getItem(k) { return this._d[k] || null; },
      setItem(k, v) { this._d[k] = v; },
    },
    location: { search: '', href: '' },
    URLSearchParams: class {
      constructor(s) { this.s = s || ''; }
      get() { return null; }
    },
    setTimeout,
  };
  sandbox.window = sandbox;
  vm.createContext(sandbox);
  // 顺序不能反：先跑 app.js 建出真的 CCR（含 escape / n），再覆盖网络入口。
  vm.runInContext(appjs, sandbox);
  Object.assign(sandbox.CCR, {
    escape: (s) => String(s == null ? '' : s),
    n: (x) => Number(x).toLocaleString('en-US'),
    shell: async () => ({}),
    api: async () => {
      if (projects === 'fail') throw new Error('接口不可用');
      return projects;
    },
  });
  vm.runInContext(script, sandbox);
  return new Promise((res) => setTimeout(() => res({ els }), 40));
}

(async () => {
  let fail = 0;
  const check = (name, cond, extra) => {
    console.log((cond ? '  PASS  ' : '  FAIL  ') + name + (cond ? '' : '   ' + (extra || '')));
    if (!cond) fail++;
  };

  // 场景 A：有课题，其中一个带队列快照。
  // 断言的是「路径渲染了 7 步」与「继续做」区块给出的是工作台链接而不是空态。
  const A = (await run({
    rows: [
      { projectCode: 'PRJ-A1', projectName: '脓毒症乳酸清除率', cohortSize: 523, stepKeys: ['pico', 'cohort'] },
      { projectCode: 'PRJ-B2', projectName: 'AKI 分期与预后', cohortSize: null, stepKeys: [] },
    ],
  })).els;
  const route = A.route.innerHTML;

  console.log('场景 A：两个在研课题');
  // 七步各一张卡。数卡片数而不是数某个词：步数变了要能立刻发现。
  const cardCount = (route.match(/class="rt[ "]/g) || []).length;
  check('路径渲染出 7 步', cardCount === 7, '实际 ' + cardCount + ' 张');
  check('每步都带序号 1 到 7', [1, 2, 3, 4, 5, 6, 7].every(
    (i) => route.indexOf('>' + i + '. ') > -1), route.slice(0, 120));
  check('第 1 步是看文献', route.indexOf('看文献') > -1);
  check('第 2 步是立题', route.indexOf('立题') > -1);
  check('第 7 步是出包', route.indexOf('出包') > -1);
  // 两列小标题必须在：少了任何一列，卡片就退回成「一句话描述」，
  // 而这一页存在的理由正是「留下什么」这件事要说清。
  check('每张卡都有「这一步要留下什么」', (route.match(/这一步要留下什么/g) || []).length === 7);
  check('每张卡都有「怎样算做完」', (route.match(/怎样算做完（可核对）/g) || []).length === 7);
  // 七步现在都在系统内有落点，所以「系统外或半自动」这个标记不再指向任何一步。
  // 边界并没有消失，它被搬到页面的「系统不替你做的事」那一块——那里才是
  // 「系统到哪一步就结束了」的正确位置。断言跟着搬，而不是删掉：
  // 边界说明一旦整块丢失，卡片会看起来像「七步做完就能投稿」，那是更严重的误导。
  // 那块是静态 HTML（没有 id、不走 JS 渲染），只能对源码断言。
  check('七步都有对应页面，不再有步骤被标成「系统外」',
    route.indexOf('系统外或半自动') === -1);
  check('边界改写进「系统不替你做的事」且仍在页面上',
    html.indexOf('系统不替你做的事') > -1);
  check('边界里明确说明统计推断只到描述性',
    html.indexOf('统计推断只到描述性') > -1);
  check('边界里说明写作不在系统内',
    html.indexOf('写作不在系统内') > -1);

  const resume = A.resumeSlot.innerHTML;
  console.log('场景 A：继续手上的课题');
  check('给出工作台链接且带课题编码',
    resume.indexOf('/app/workspace?code=PRJ-A1') > -1, resume.slice(0, 200));
  check('显示队列例数', resume.indexOf('523') > -1);
  // 强断言：分子分母都要对。此前这里只查 '/5 步' 出现过，于是分母错了也通过，
  // 而同一课题在工作台是 2/7、在这一页是 2/5，两处各自看都「有依据」。
  // PRJ-A1 的 stepKeys 是 pico+cohort，队列有快照 → 两步成立 → 必须是 2/7。
  check('进度写作 2/7（分子分母都与 CCR.stepProgress 同源）',
    resume.indexOf('2/7 步') > -1, resume.slice(0, 400));
  // 步骤表未建时 keys 为空：不能显示成「0/5 步」——那是「一步没做」，
  // 与「进度未知」是两件事。此处第二个课题正是这种形态。
  check('步骤表未建时写「进度未知」而不是 0/5',
    resume.indexOf('进度未知') > -1, resume.slice(0, 300));

  // 场景 B：一个课题都没有。这时页面必须给出「先建一个」的明确入口，
  // 而不是留一片空白让人以为自己点错了。
  const B = (await run({ rows: [] })).els;
  console.log('场景 B：还没有课题');
  check('给出空态提示', B.resumeSlot.innerHTML.indexOf('你还没有课题') > -1,
    B.resumeSlot.innerHTML.slice(0, 200));
  check('空态里有建课题的入口', B.resumeSlot.innerHTML.indexOf('/app/projects') > -1);
  // 路径本身不该因为没课题就不渲染：正相反，没课题的人最需要看路径。
  check('空态下路径仍然渲染 7 步',
    (B.route.innerHTML.match(/class="rt[ "]/g) || []).length === 7);

  // 场景 C：接口挂了。路径不能跟着消失——这一页的主内容是路径，
  // 课题列表只是上面的便利块。把整页顶白，等于让一个次要接口拖垮主要功能。
  const C = (await run('fail')).els;
  console.log('场景 C：课题接口不可用');
  check('路径仍然渲染', (C.route.innerHTML.match(/class="rt[ "]/g) || []).length === 7);
  check('继续区块留空而不是报错整页',
    C.resumeSlot.innerHTML === '', C.resumeSlot.innerHTML.slice(0, 200));

  process.exitCode = fail ? 1 : 0;
  console.log(fail ? '  有 ' + fail + ' 项失败' : '  全部通过');
})();
