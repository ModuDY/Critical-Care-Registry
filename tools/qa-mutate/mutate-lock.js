'use strict';
/**
 * 变异窗口互斥锁 —— 供 tools/qa-mutate/ 下所有变异脚本共用。
 *
 * <h3>为什么需要它</h3>
 *
 * <p>2026-12-08 我们三个人（架构师 / team-lead / QA）同时在同一个工作区里跑变异与全量，
 * 互相污染了两次：
 * <ul>
 *   <li>架构师的全量跑撞进 team-lead 的注入窗口，报 3 条失败并归因为「别人在途工作」；</li>
 *   <li>team-lead 跑 genders 变异时编译失败报 StrobeFlowTest 找不到 Figure，
 *       真因是 target/ 被 QA 的并发操作弄成半损。</li>
 * </ul>
 *
 * <p><b>锁解决不了全部问题</b>：它只能防我们三个互相污染，防不住主人自己跑的构建
 * （maven 侧无法感知锁文件）。所以本模块同时提供另外两道防线：
 * <ol>
 *   <li>{@link acquire} 之前先 {@link requireCleanTarget} —— 目标文件有未提交改动就拒绝跑。
 *       这条最重要：即使窗口被撞，至少不会覆盖别人的在途改动。</li>
 *   <li>锁文件里写明「正在变异哪个文件、注入了什么缺陷」，任何人看到异常失败，
 *       先 {@code cat tools/qa-mutate/.lock} 就知道是不是撞进了变异窗口 ——
 *       <b>让失败归因不被误导，比防住污染本身更有价值</b>。</li>
 * </ol>
 *
 * <h3>锁的粒度：全局锁，不是单文件锁</h3>
 *
 * <p>三个变异脚本改的文件不同（TopicService / DatasetBuilderService），
 * 看似可以按文件分锁。但<b>它们共用同一个 target/ 目录</b>：
 * A 脚本跑 `mvn test` 时 B 脚本注入缺陷并触发重编，A 的 target/classes 会被 B 改掉，
 * 于是 A 的失败原因与 A 的变异无关 —— 这正是今天 team-lead 那次误判的形态。
 *
 * <p>故锁必须是全局的：<b>同一时刻只允许一个变异脚本在跑</b>。
 * 代价是三个脚本不能并行，但变异测试本来就不该并行（它依赖「除我之外一切不变」）。
 *
 * <h3>锁放在哪</h3>
 *
 * <p>{@code tools/qa-mutate/.lock}，<b>不放 target/</b> ——
 * 实测 target/ 会被别人的构建整个清掉（team-lead 的 target/v4a/ 与 QA 的
 * target/qa-r4/ 都被清过），脚本和备份一起没了。
 *
 * <h3>陈旧锁怎么兜底</h3>
 *
 * <p>进程被 kill 时锁不会释放。{@link acquire} 用三重判据识别陈旧锁：
 * <ol>
 *   <li>锁里的 pid 在本机已不存在（{@code process.kill(pid, 0)} 抛 ESRCH）；</li>
 *   <li>锁里的 pid 存在但不是 node 进程（被 pid 复用）；</li>
 *   <li>锁的 mtime 超过 {@link STALE_MS}（默认 30 分钟）—— 兜底前两条都判不出的情况。</li>
 * </ol>
 * 判定为陈旧时<b>不静默删除</b>，而是改名成 {@code .lock.stale-<时间戳>} 留证，
 * 再抢新锁。这样「锁为什么不见了」是可查的。
 *
 * <h3>waitForConcurrentMaven 的隐患（本模块一并修掉）</h3>
 *
 * <p>原实现用 {@code tasklist /FI "IMAGENAME eq java.exe"} 数进程，
 * <b>分不清「别人的 maven」与「脚本自己刚起的 maven 残留」</b> ——
 * 自己那次还没退完时会被当成别人，最坏空等 60×3=180 秒。
 *
 * <p>本模块的 {@link waitForMaven} 改为：脚本自己启动 maven 时用
 * {@code spawn} 拿到 child pid 并记在 {@link OWN_MAVEN_PIDS} 里，
 * 等待时<b>排除自己的 pid</b>。同时用 PowerShell CIM 读命令行确认是 maven 而非任意 java 进程
 * （IDE 的 language server 也是 java.exe，等它毫无意义）。
 *
 * <h3>【所有变异脚本必读】还原源码后必须强制重编</h3>
 *
 * <p>{@code restore()} 只把<b>源码</b>写回基线。若不重编，缺陷会继续在
 * {@code target/classes} 里生效，而 <b>md5 校验只查源码、查不出 class 陈旧</b>。
 * QA 第九轮踩了两次，表现为「<b>正确实现也红</b>」的假象：
 * <pre>
 *   源码 md5 已还原，但 target/classes 是变异态 →
 *   gendersOrderIndependent 在正确实现上确定性失败（8/8 次）
 *   mvn -o clean compile 之后 → 16 例全绿
 * </pre>
 * 这是变异测试里<b>最隐蔽的失效方式</b>：它不会报错，只会让结论反转。
 * 故每个变异脚本在「注入后」与「还原后」都应跑一次 {@link purgeClasses}。
 *
 * <p><b>为什么是 {@code purgeClasses()} 而不是 {@code mvn -o compile}</b>：
 * {@code compile} 靠<b>时间戳</b>判断是否重编，class 比源码新就不编。
 * 而用外部工具（javac / 其他脚本）编译出来的 class 时间戳会更新，
 * 于是「源码已还原、class 仍是缺陷态」而 {@code compile} <b>察觉不到</b>。
 * team-lead 实测：class 12:59:58 / 源码 12:59:45 → 不重编。
 *
 * <h3>【所有变异脚本必读】total=0 绝不能判绿</h3>
 *
 * <p>这条<b>不是某个脚本独有的问题</b>，任何变异脚本都可能犯，故写在本模块。
 *
 * <p>强制重编后首次编译较慢，maven 可能在<b>测试发现阶段</b>就失败，此时
 * {@code total=0} 且 {@code failures=0}。若判定只看
 * {@code failures + errors > 0}，就会把「<b>没跑到测试</b>」报成「<b>守卫绿</b>」——
 * 它把「没测」报成了「测过了」。team-lead 实测撞上过这个形态：
 * <pre>
 *   [重编] 已清 990 个 class，强制全量重编
 *   Tests run: 0, Failures: 0, Errors: 0
 *   判定: GREEN（!!! 守卫漏红）     ← 假的
 * </pre>
 *
 * <p><b>这比漏红更危险</b>：漏红是「守卫没抓住某个缺陷」，而这个是
 * 「守卫压根没跑，却报告它跑过且没发现问题」。后者会让人<b>采信一个不存在的证据</b>。
 *
 * <p>故判定必须分四档（{@code EXPECTED_TESTS} 写死，让「用例数不对」能被判出来）：
 * <pre>
 *   total == 0              → BUILD-FAIL（没跑到测试，不能判绿）
 *   total != EXPECTED_TESTS → WRONG-COUNT（守卫没全跑起来）
 *   failures + errors > 0   → RED（守卫抓住了缺陷）
 *   全绿                    → GREEN（!!! 守卫漏红）
 * </pre>
 *
 * <p><b>还有第三种形态：退出码恒为 0。</b>
 * 即使判定分档对了，若脚本只在<b>前置校验</b>处调 {@code process.exit}
 * 而结尾不按判定结果退出，则「全部变体都不符预期」时退出码仍是 0 ——
 * CI 会把它当通过。QA 第十二轮核查发现 {@code r5-mutate.js} 正是如此
 * （只有 {@code exit 3/4}，末尾无 {@code process.exit}），其余三个脚本都正确。
 *
 * <p><b>三档分完还不够</b>：{@code ok} 的判据也要能区分。
 * QA 第十二轮实测过一种看似可疑实则安全的写法 —— r5 用
 * {@code if (expect === 'RED') ok = red; else if (expect.startsWith('GREEN')) ok = green;}，
 * 其中 {@code green} 已含 {@code total === EXPECTED_TESTS}，
 * 故 {@code total=0} 时两种期望下 {@code ok} 均为 false（实测 5 组全安全）。
 * <b>但这依赖 {@code green} 里的用例数判据</b>；若哪天有人把
 * {@code green} 简化成 {@code !red}，就会立刻退化成「total=0 判绿」。
 * 故建议统一用 {@code ok = (actual === expect)} 严格相等，并保持 {@code actual} 分四档。
 */
const fs = require('fs');
const path = require('path');
const { execSync, spawn } = require('child_process');

const LOCK_DIR = path.join(__dirname);
const LOCK = path.join(LOCK_DIR, '.lock');
const STALE_MS = 30 * 60 * 1000; // 30 分钟

/** 脚本自己启动的 maven 进程 pid —— 等待并发时必须排除 */
const OWN_MAVEN_PIDS = new Set();

function pidAlive(pid) {
  try {
    process.kill(pid, 0);
    return true;
  } catch (e) {
    return e.code === 'EPERM'; // 存在但无权限
  }
}

/**
 * 读本机 java 进程的命令行，用于区分 maven 与 IDE language server。
 *
 * <p><b>为什么用 PowerShell 而不是 wmic</b>：实测本机（Windows 11）<b>wmic 已被移除</b>
 * （`wmic: command not found`），而 wmic 读不到命令行时本方法会退化成「只数 java.exe」，
 * 于是 {@link foreignMaven} 永远返回空数组 —— 等待并发 maven 的机制<b>整个失效</b>
 * 却看不出来（它只是「没等到任何东西」）。这类静默失效比报错更坏。
 *
 * <p><b>为什么把脚本写进临时 .ps1 而不是拼命令行</b>：实测拼命令行有两处坑：
 * <ul>
 *   <li>{@code powershell -File "D:/tmp/x.ps1"} —— <b>正斜杠路径被拒</b>
 *       （「路径中具有非法字符」），必须用反斜杠；</li>
 *   <li>{@code tasklist /FI "IMAGENAME eq java.exe"} 经 {@code cmd.exe /c} 传递时
 *       引号被吃掉，报「无效参数/选项 - 'eq'」。</li>
 * </ul>
 * 写成 .ps1 后两者都绕开，且脚本内容可读、易于维护。
 *
 * @returns {Array<{pid:number, cmd:string}>}
 */
const PS1 = path.join(LOCK_DIR, '.java-procs.ps1');

function javaCmdlines() {
  try {
    fs.writeFileSync(PS1, [
      '$ErrorActionPreference = "Stop"',
      "$procs = Get-CimInstance Win32_Process -Filter \"Name='java.exe'\"",
      'foreach ($p in $procs) {',
      '  Write-Output ($p.ProcessId.ToString() + "|" + $p.CommandLine)',
      '}',
    ].join('\n'), 'utf8');
    // 注意：-File 的路径必须是反斜杠（正斜杠会被 PowerShell 判为非法字符）
    const ps1Win = PS1.replace(/\//g, '\\');
    const out = execSync(
      `powershell -NoProfile -ExecutionPolicy Bypass -File "${ps1Win}"`,
      { encoding: 'utf8', maxBuffer: 16 * 1024 * 1024, stdio: ['ignore', 'pipe', 'ignore'] }
    );
    const rows = [];
    for (const line of out.split(/\r?\n/)) {
      const t = line.trim();
      if (!t) continue;
      const at = t.indexOf('|');
      if (at < 0) continue;
      const pid = Number(t.slice(0, at));
      if (!Number.isFinite(pid) || pid <= 0) continue;
      rows.push({ pid, cmd: t.slice(at + 1) });
    }
    return rows;
  } catch (e) {
    // 读不到命令行时把 cmd 标成 MAVEN_UNKNOWN，让 foreignMaven 保守地全部当成 maven
    try {
      const out = execSync('tasklist /FI "IMAGENAME eq java.exe" /NH', {
        encoding: 'utf8', shell: false,
      });
      return out
        .split(/\r?\n/)
        .map((l) => {
          const m = l.match(/java\.exe\s+(\d+)/);
          return m ? { pid: Number(m[1]), cmd: 'MAVEN_UNKNOWN' } : null;
        })
        .filter(Boolean);
    } catch (e2) {
      return [];
    }
  } finally {
    try { fs.unlinkSync(PS1); } catch (e) { /* 已不存在 */ }
  }
}

/**
 * 别人的 maven 进程（排除自己启动的）。
 *
 * <p>命令行读不到时（tasklist 退化分支，cmd 标为 {@code MAVEN_UNKNOWN}）
 * <b>保守地全部当成 maven</b> —— 宁可多等，不可漏等。漏等的代价是
 * 两个变异脚本互相污染 target/，而那正是这个模块要防的事。
 *
 * @returns {Array<{pid:number, cmd:string}>}
 */
function foreignMaven() {
  return javaCmdlines().filter((r) => {
    if (OWN_MAVEN_PIDS.has(r.pid)) return false;
    if (r.cmd === 'MAVEN_UNKNOWN') return true; // 读不到命令行，保守当成 maven
    return /maven|mvn|plexus|surefire/i.test(r.cmd);
  });
}

/**
 * 等别人的 maven 退出。
 * @param {number} maxSec 最多等几秒
 * @returns {boolean} true=已无别人 maven；false=超时仍有
 */
function waitForMaven(maxSec = 60) {
  const deadline = Date.now() + maxSec * 1000;
  for (;;) {
    const others = foreignMaven();
    if (others.length === 0) return true;
    if (Date.now() >= deadline) {
      console.log(`  [等待超时] 仍有 ${others.length} 个别人的 maven：` +
        others.map((o) => `pid=${o.pid}`).join(', '));
      return false;
    }
    console.log(`  [等待] ${others.length} 个别人的 maven 在跑（pid=${others.map((o) => o.pid).join(',')}），` +
      `自己启动的 ${OWN_MAVEN_PIDS.size} 个已排除`);
    Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 2000);
  }
}

/**
 * 启动 maven 并登记 pid（供 waitForMaven 排除自己）。
 *
 * <p><b>为什么不能只登记 {@code child.pid}</b>：实测 {@code shell:true} 下
 * {@code child.pid} 是 <b>cmd.exe 的 pid</b>，而 {@link javaCmdlines} 读的是
 * java.exe 的 pid —— 两者对不上，于是自己启动的 maven 仍会被
 * {@link foreignMaven} 认成「别人的」，排除机制<b>形同虚设</b>
 * （实测 A 项 FAIL：OWN_MAVEN_PIDS 有值但 foreignMaven 仍非空）。
 *
 * <p>故这里在启动后<b>立即扫一次 java 进程</b>，把当时已存在的 java pid
 * 记进「启动前快照」，启动后再扫一次取差集 —— 新出现的 java 进程就是本次
 * maven 派生出来的。差集法不依赖进程树 API（Windows 上无 {@code pgrep -P}）。
 *
 * @param {string[]} args maven 参数
 * @param {{cwd?:string}} opts
 * @returns {Promise<{code:number, out:string}>}
 */
function runMaven(args, opts = {}) {
  return new Promise((resolve, reject) => {
    // 启动前快照：此刻已有的 java pid 不属于本次 maven
    const before = new Set(javaCmdlines().map((r) => r.pid));
    const child = spawn('mvn', args, {
      cwd: opts.cwd || process.cwd(),
      shell: true,
      windowsHide: true,
    });
    OWN_MAVEN_PIDS.add(child.pid); // 兜底：非 shell 场景下 child.pid 就是 java
    let out = '';
    child.stdout.on('data', (d) => (out += d));
    child.stderr.on('data', (d) => (out += d));

    // 轮询登记本次派生的 java pid（maven 启动到 java 进程出现约需 0.5–2 秒）
    const reg = setInterval(() => {
      for (const r of javaCmdlines()) {
        if (!before.has(r.pid)) OWN_MAVEN_PIDS.add(r.pid);
      }
    }, 500);

    const done = (fn, v) => {
      clearInterval(reg);
      // 结束前再补一次，避免漏掉最后才出现的 java 进程
      for (const r of javaCmdlines()) {
        if (!before.has(r.pid)) OWN_MAVEN_PIDS.add(r.pid);
      }
      fn(v);
    };
    child.on('close', (code) => {
      // 结束后清掉本次所有 pid（保留给调用方看结果后再清）
      done((c) => resolve({ code: c, out }), code);
      // 延迟清理：maven 的 java 子进程可能还没完全退出
      setTimeout(() => {
        for (const p of [...OWN_MAVEN_PIDS]) OWN_MAVEN_PIDS.delete(p);
      }, 3000);
    });
    child.on('error', (e) => done(reject, e));
  });
}

/**
 * 目标文件必须没有未提交改动，否则拒绝跑。
 *
 * <p>这条比 `git stash` 安全得多：stash 会动到别人<b>所有</b>的在途文件，
 * 而这里只是「拒绝跑」。变异会覆盖目标文件、还原也会覆盖它，
 * 若别人正在改这个文件，变异会吃掉他的改动。
 *
 * <h3>为什么必须用 {@code --ignore-cr-at-eol}（本仓库特有的坑）</h3>
 *
 * <p>本仓库 <b>CRLF/LF 行尾符混用</b>：`git status` 会把纯行尾符差异报成 ` M`，
 * 而内容一字未改。QA 在第三、六、七、九轮<b>四次</b>因此误判：
 * 一次差点用 `git checkout` 还原（会连带删掉真实改动），三次以为工作区被污染。
 *
 * <p>故判据分两层：
 * <ol>
 *   <li>{@code git status --porcelain -- <target>} 非空才继续查；</li>
 *   <li>{@code git diff --ignore-cr-at-eol --numstat -- <target>} 为空
 *       → <b>视为干净</b>（只是行尾符），放行并记一条 note。</li>
 * </ol>
 * <b>反过来也要注意</b>：md5 <b>不是</b>可靠的干净判据 —— 它对行尾符敏感，
 * 会把「内容一致」报成「md5 不同」。判断内容是否一致只能用
 * {@code git diff --ignore-cr-at-eol}。
 *
 * @param {string} relTarget 相对仓库根的路径
 * @param {string} cwd 仓库根目录
 * @returns {{ok:boolean, reason?:string, note?:string}}
 */
function requireCleanTarget(relTarget, cwd = process.cwd()) {
  try {
    const out = execSync(`git status --porcelain -- "${relTarget}"`, {
      cwd, encoding: 'utf8',
    }).trim();
    if (!out) return { ok: true };
    // 只关心是否有「内容」差异，行尾符差异不算
    const numstat = execSync(`git diff --ignore-cr-at-eol --numstat -- "${relTarget}"`, {
      cwd, encoding: 'utf8',
    }).trim();
    if (!numstat) {
      return { ok: true, note: '仅行尾符差异，视为干净' };
    }
    return {
      ok: false,
      reason: `目标文件 ${relTarget} 有未提交的内容改动：\n${out}\n${numstat}\n` +
        `变异会覆盖它、还原也会覆盖它。可能是别人正在改这个文件。\n` +
        `请等他提交，或换一个目标文件跑。`,
    };
  } catch (e) {
    return { ok: false, reason: `git status 失败：${e.message}` };
  }
}

/**
 * 抢锁。
 * @param {{target:string, mutation:string, script:string}} info 写进锁文件，供他人排查
 * @returns {{ok:boolean, reason?:string, staleRecovered?:string}}
 */
/**
 * 本进程<b>首次</b>成功抢锁时写进锁文件的载荷。
 *
 * <p><b>为什么锁模块要自己记</b>：{@link printAttributionNote} 需要「脚本名 + 起始时间」，
 * 而它有 4 个调用点（r5 / esc / tag-guard / tag-guard-r2）。若靠调用方传参，
 * 漏传一个就会打印「(未知脚本)」「(未知)」—— 那比改之前信息更少，
 * 属于「修复本身带来的回归」。新增第 5 个脚本时还会再漏一次。
 *
 * <p><b>为什么记「首次」而不是「最近一次」</b>：r5 与两个 tag-guard 脚本是
 * <b>每个变异各抢一次锁</b>。若取最近一次，时间窗会只报最后一个变异的窗口，
 * 读日志的人会把自己撞进前几个变异窗口的失败判成「窗外」——
 * 把窗口报短，与本项目吃过的亏同形（total=0 判绿、release 静默吞异常）。
 * 整轮变异窗口 = 首次抢锁 → 现在。
 */
let FIRST_ACQUIRE = null;

function acquire(info) {
  const payload = {
    pid: process.pid,
    script: info.script || path.basename(process.argv[1] || '?'),
    target: info.target,
    mutation: info.mutation,
    at: new Date().toISOString(),
    owner: process.env.USERNAME || process.env.USER || '?',
  };
  const succeed = () => {
    if (!FIRST_ACQUIRE) FIRST_ACQUIRE = payload;
    return { ok: true };
  };
  try {
    fs.writeFileSync(LOCK, JSON.stringify(payload, null, 2), { flag: 'wx' });
    return succeed();
  } catch (e) {
    if (e.code !== 'EEXIST') return { ok: false, reason: e.message };
  }
  // 锁已存在 —— 判断是否陈旧
  let cur = null;
  try {
    cur = JSON.parse(fs.readFileSync(LOCK, 'utf8'));
  } catch (e) {
    cur = null;
  }
  const stat = fs.statSync(LOCK);
  const ageMs = Date.now() - stat.mtimeMs;
  const reasons = [];
  if (cur && Number.isFinite(cur.pid)) {
    if (!pidAlive(cur.pid)) reasons.push(`持锁 pid ${cur.pid} 已不存在`);
    else if (cur.pid === process.pid) reasons.push('锁是自己上次崩溃留下的');
  } else {
    reasons.push('锁内容无法解析');
  }
  if (ageMs > STALE_MS) reasons.push(`锁已存在 ${Math.round(ageMs / 60000)} 分钟（超过 ${STALE_MS / 60000} 分钟）`);

  if (reasons.length === 0) {
    return {
      ok: false,
      reason: `抢锁失败：${LOCK} 已被占用。\n` +
        `  持锁脚本: ${cur && cur.script}\n` +
        `  持锁 pid : ${cur && cur.pid}（仍在运行）\n` +
        `  变异目标: ${cur && cur.target}\n` +
        `  注入缺陷: ${cur && cur.mutation}\n` +
        `  开始时间: ${cur && cur.at}\n` +
        `请等它跑完。若你确认它已死，删掉锁文件再跑。`,
    };
  }
  // 陈旧锁：改名留证，不静默删除
  const stale = LOCK + '.stale-' + Date.now();
  fs.renameSync(LOCK, stale);
  console.log(`[锁] 检测到陈旧锁（${reasons.join('；')}），已改名为 ${path.basename(stale)} 留证`);
  try {
    fs.writeFileSync(LOCK, JSON.stringify(payload, null, 2), { flag: 'wx' });
    const ok = succeed();
    ok.staleRecovered = stale;
    return ok;
  } catch (e) {
    return { ok: false, reason: `改名后仍抢不到锁：${e.message}` };
  }
}

function release() {
  try {
    const cur = JSON.parse(fs.readFileSync(LOCK, 'utf8'));
    if (cur.pid !== process.pid) {
      console.log(`[锁] 锁已被 pid ${cur.pid} 持有，不释放（可能是陈旧锁被回收后别人抢到的）`);
      return;
    }
  } catch (e) {
    /* 锁不存在或读不到，直接尝试删 */
  }
  try {
    fs.unlinkSync(LOCK);
  } catch (e) {
    // 【不能静默吞】此前这里写 `catch (e) { /* 已不存在 */ }` —— 注释说「已不存在」，
    // 但它实际吞掉的是所有失败原因（被拒绝删除 / 被占用 / 权限不足 / 杀软拦截）。
    // 锁删不掉 = 变异窗口没真正收尾，而没有任何迹象：
    //   - 下一个人跑变异脚本会把它当陈旧锁回收，归因链断掉；
    //   - 若残留锁的 pid 恰好还在（脚本被 kill 但 pid 被复用），acquire 会拒绝跑
    //     并提示「请等它跑完」—— 那人会一直等一个已死的脚本。
    // 实测复现：Agent 环境的 safe-delete 钩子拦截 unlinkSync 时，锁静默残留 9 次。
    // 这与本项目反复吃过的亏同形（wmic 失效 / 陈旧 class / withKeyword 短路）：
    // 静默失效比报错更坏。
    if (e.code !== 'ENOENT') {
      console.error(`[锁] !!! 释放失败：${e.code || '(无 code)'} ${e.message}`);
      console.error(`[锁] !!! 请手动删除 ${LOCK}，否则后续变异脚本会把它当陈旧锁回收。`);
    }
  }
}

/**
 * 打印收尾提示 —— 让「撞进变异窗口」的失败不被误归因。
 *
 * <p><b>为什么必须给出时间窗</b>：读日志的人需要判断自己那次失败是否落在窗内，
 * 而「本轮变异窗口内」没有起止时间，他无从判断。锁里有 {@code at} 字段，这里必须用上。
 *
 * <p><b>为什么参数是可选的</b>：4 个调用点原先全无参调用。改为收 {@code info} 后若
 * 不给默认值，它们会打印「(未知脚本)」「(未知)」—— 比改之前信息更少，是修复带来的回归。
 * 故默认从 {@link LAST_ACQUIRE} 取（抢锁时的事实已在内存里），调用方传参只作覆盖。
 *
 * <p><b>为什么不能承诺「已还原并校验 md5」</b>：源码确实还原了，但锁释放可能失败
 * （见 {@link release}），而那个失败此前是静默的。承诺一件可能没做到的事，
 * 比不承诺更坏 —— 下一个人会信它。故改为陈述已验证的部分。
 *
 * <p><b>为什么改成脚本自查锁文件</b>：上一版让读者「收尾后请确认 tools/qa-mutate/ 下无 .lock」。
 * 那是一条<b>把可机器判定的事推给人</b>的要求，而人会跳过它 —— 与本项目反复吃过的亏同形
 * （total=0 判绿、withKeyword 短路、release 静默吞异常）。这里直接查，并如实报告结果。
 *
 * @param {{script?:string, startedAt?:string, endedAt?:string, baseMd5?:string}} info
 */
function printAttributionNote(info = {}) {
  const script = info.script || (FIRST_ACQUIRE && FIRST_ACQUIRE.script) || '(未知脚本)';
  const from = info.startedAt || (FIRST_ACQUIRE && FIRST_ACQUIRE.at) || '(未知)';
  const to = info.endedAt || new Date().toISOString();
  const baseMd5 = info.baseMd5 || null;

  console.log('\n' + '='.repeat(72));
  console.log(`【归因提示】变异窗口 ${from} → ${to}（${script}）`);
  console.log('  窗口内若有其他构建报出失败，那是临时注入的缺陷造成的，不是代码缺陷。');
  if (baseMd5) {
    console.log(`  源码已还原并校验 md5（基线 ${baseMd5}）。`);
  } else {
    console.log('  源码已还原（调用方未传基线 md5，故此处不报具体值）。');
  }

  // 锁是否真的放掉了 —— 自己查，不要求读者去查
  let lockLeft = false;
  let lockDetail = '';
  try {
    const cur = JSON.parse(fs.readFileSync(LOCK, 'utf8'));
    if (cur.pid === process.pid) {
      lockLeft = true;
      lockDetail = `仍残留（pid ${cur.pid} = 本脚本），变异窗口未正常收尾`;
    } else {
      lockDetail = `已被 pid ${cur.pid} 持有（别人正在跑变异），不是本脚本残留`;
    }
  } catch (e) {
    lockDetail = e.code === 'ENOENT' ? '已释放干净' : `读不到：${e.code || e.message}`;
  }
  if (lockLeft) {
    console.error(`  !!! 锁未释放：${lockDetail}`);
    console.error(`  !!! 请手动删除 ${LOCK}，并勿采信本轮任何失败结论 ——`);
    console.error('      工作区可能仍是变异态、target/classes 可能仍是缺陷态。');
  } else {
    console.log(`  锁状态：${lockDetail}。`);
  }
  console.log('  若你在窗口内看到过异常失败，请重跑一次确认。');
  console.log('='.repeat(72));
}

/**
 * 删掉 target 下的 class，强制下一轮 maven 全量重编。
 *
 * <p><b>为什么必须有这一步</b>：变异脚本的 {@code restore()} 只写回<b>源码</b>，
 * 而 md5 校验也只查源码。若期间有人用外部脚本（javac / 其他工具）编译过
 * {@code target/classes}，maven 的增量编译可能<b>察觉不到源码已变</b>，
 * 于是「源码已还原、class 仍是缺陷态」——缺陷继续生效，而 md5 校验全绿。
 *
 * <p>QA 第九轮实测踩到过两次：{@code gendersOrderIndependent} 在<b>正确实现</b>
 * 上确定性失败（8/8），根因就是 {@code target/classes} 里留着变异态的陈旧 class。
 * 那条假象极难分辨 —— 源码 md5 是对的、git status 是干净的，只有 class 是错的。
 *
 * <p><b>只删 class 不跑 {@code mvn clean}</b>：{@code clean} 要删整个 target，
 * 而 target 常被并发构建占用（实测 {@code mvn -o clean} 因占用失败）。
 * 删 class 已足够让增量编译失效，且不会碰 target 下别人的产物。
 *
 * @param {string} cwd
 * @returns {{removed:number}}
 */
function purgeClasses(cwd = process.cwd()) {
  const fs = require('fs');
  const path = require('path');
  let removed = 0;
  for (const dir of ['target/classes', 'target/test-classes']) {
    const abs = path.join(cwd, dir);
    if (!fs.existsSync(abs)) continue;
    const walk = (p) => {
      let entries;
      try {
        entries = fs.readdirSync(p, { withFileTypes: true });
      } catch (e) {
        return;
      }
      for (const e of entries) {
        const full = path.join(p, e.name);
        if (e.isDirectory()) walk(full);
        else if (e.name.endsWith('.class')) {
          try {
            fs.unlinkSync(full);
            removed++;
          } catch (err) {
            /* 被占用就跳过，下一轮重编仍会覆盖它 */
          }
        }
      }
    };
    walk(abs);
  }
  return { removed };
}

module.exports = {
  LOCK,
  STALE_MS,
  acquire,
  release,
  requireCleanTarget,
  waitForMaven,
  foreignMaven,
  runMaven,
  printAttributionNote,
  purgeClasses,
  OWN_MAVEN_PIDS,
};
