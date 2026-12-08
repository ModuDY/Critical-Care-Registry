/*
 * 标签权限守卫（TopicResourceTagAccessTest）判据有效性验证。
 *
 * 验证目标：bodyWithStringConsts 这层加固之后
 *   - 等价重构必须全绿（否则是误红 —— 误红的守卫会被删掉或放宽，比没有守卫更坏）
 *   - 真缺陷必须红（否则是漏红 —— 守卫形同虚设）
 *
 * 本脚本沉淀了三条来自实测的教训：
 *
 * 1. 还原源不能放 target/。第一版把备份放在 target/v4a/，实测中途被别人的构建清掉，
 *    备份一没，变异就失去了「还原正确性」的凭据。现改为 git HEAD 作还原源，
 *    并在启动时校验 HEAD 版本的 md5 必须等于原始态 md5。
 *
 * 2. 汇总行必须取末尾的全局总计，不能取第一个匹配。surefire 对每个 Nested 类各打一行
 *    「Tests run: N, Failures: 0, ...」，与末尾总计行长的一模一样。第一版正则
 *    匹配到第一个 Nested 类的 "Tests run: 2"，把 D1/D2 的真失败判成了 GREEN/BUILD-FAIL。
 *    判据抓错了对象，比判据本身错更隐蔽。
 *
 * 3. BUILD-FAIL 可能是并发干扰而非变异本身的问题。实测 F2/F4b 两个等价变体第一次
 *    BUILD-FAIL、单独复现却 BUILD SUCCESS，原因是同时有另一个 maven 进程抢 target/。
 *    故 BUILD-FAIL 一律重跑，并在重跑前等待并发 maven 退出。
 *
 * 判定不基于 BUILD 成败，而基于总计行的数字：
 *   有汇总行 且 Failures+Errors > 0        → RED
 *   有汇总行 且 数字全 0 且 用例数 == 24   → GREEN
 *   有汇总行 但用例数 != 24                → WRONG-COUNT（守卫没全跑起来，不算绿）
 *   无汇总行                               → BUILD-FAIL（编译失败，重跑后再判）
 */
const fs = require('fs');
const crypto = require('crypto');
const { execSync, execSync: exec } = require('child_process');
// 并发检测与互斥锁统一走共用模块（见 mutate-lock.js 头注释）。
// 本脚本原有 waitForConcurrentMaven 用 `tasklist /FI "IMAGENAME eq java.exe"`
// 按进程名数 java.exe —— 实测它读不到命令行，任何 java 进程（含 IDE language server）
// 都会让它空等，而真正的 maven 反而识别不出；且分不清「别人的 maven」与
// 「脚本自己刚起的 maven 残留」。mutate-lock.js 用 Get-CimInstance 读命令行 + 差集法，
// 两个问题一并解决。故此处删除旧实现，改为调用 lock.waitForMaven。
const lock = require('./mutate-lock.js');

const TARGET = 'src/main/java/com/ccr/web/topic/TopicService.java';
const ORIG_MD5 = '0b8320d730ecd5a6957581e55f5b6de0';
const EXPECTED_TESTS = 24;

const READ_BLOCK = `    private boolean canReadProjectTags(String code, String username, String role) {
        if ("ADMIN".equals(RolePolicy.normalize(role))) return true;
        String members = db + ".research_project_member";
        try {
            Integer matched = jdbc().queryForObject("SELECT COUNT(*) FROM " + db + ".research_project p"
                    + " WHERE p.project_code = ? AND p.del_flag = '0'"
                    + " AND (NOT EXISTS (SELECT 1 FROM " + members + " m"
                    + " WHERE m.project_code = p.project_code AND m.del_flag = '0')"
                    + " OR EXISTS (SELECT 1 FROM " + members + " m"
                    + " WHERE m.project_code = p.project_code AND m.del_flag = '0' AND m.username = ?))",
                    Integer.class, code, username);
            return matched != null && matched > 0;
        } catch (DataAccessException | IllegalStateException e) {
            log.warn("无法判定课题标签读权限 code={}：{}", code, e.getMessage());
            return true;
        }
    }`;

const EDIT_BLOCK = `    private boolean canEditProjectTags(String code, String username, String role) {
        if ("ADMIN".equals(RolePolicy.normalize(role))) return true;
        if (username == null || username.isBlank()) return false;
        try {
            // 未配置成员的课题：全员只读，写要求高于 READ
            if (!users.configuredProjects().contains(code)) {
                return false;
            }
            // 已配置成员：必须是本人且成员行未软删（visibleProjects 只返回有效成员）
            Set<String> visible = users.visibleProjects(username, role);
            return visible != null && visible.contains(code);
        } catch (RuntimeException e) {
            log.warn("无法判定课题标签写权限 code={}：{}", code, e.getMessage());
            return false;
        }
    }`;

const VARIANTS = [
  {
    name: 'BASE 正确实现',
    expect: 'GREEN',
    apply: (s) => s,
  },
  {
    name: 'V4a 读侧整段 SQL 提成方法外 static final String 常量',
    expect: 'GREEN',
    why: '等价重构。本轮修的就是这个：bodyOf 只取方法体，会让 readSideKeepsNotExists 误红',
    apply: (s) => {
      const decl = `    private static final String PROJECT_TAG_READ_SQL =
            "SELECT COUNT(*) FROM %1$s.research_project p"
                    + " WHERE p.project_code = ? AND p.del_flag = '0'"
                    + " AND (NOT EXISTS (SELECT 1 FROM %1$s.research_project_member m"
                    + " WHERE m.project_code = p.project_code AND m.del_flag = '0')"
                    + " OR EXISTS (SELECT 1 FROM %1$s.research_project_member m"
                    + " WHERE m.project_code = p.project_code AND m.del_flag = '0' AND m.username = ?))";

`;
      const body = `    private boolean canReadProjectTags(String code, String username, String role) {
        if ("ADMIN".equals(RolePolicy.normalize(role))) return true;
        try {
            String sql = String.format(PROJECT_TAG_READ_SQL, db, db, db);
            Integer matched = jdbc().queryForObject(sql, Integer.class, code, username);
            return matched != null && matched > 0;
        } catch (DataAccessException | IllegalStateException e) {
            log.warn("无法判定课题标签读权限 code={}：{}", code, e.getMessage());
            return true;
        }
    }`;
      return s.replace(READ_BLOCK, decl + body);
    },
  },
  {
    name: 'F1 读侧签名折行',
    expect: 'GREEN',
    why: '等价。google-java-format 折行后整串签名不存在，上一版守卫会误红',
    apply: (s) =>
      s.replace(
        'private boolean canReadProjectTags(String code, String username, String role) {',
        'private boolean canReadProjectTags(\n            String code, String username, String role) {',
      ),
  },
  {
    name: 'F2 读侧 SQL 关键字改小写',
    expect: 'GREEN',
    why: '等价。norm() 已转大写',
    apply: (s) =>
      s.replace(
        '" AND (NOT EXISTS (SELECT 1 FROM " + members + " m"',
        '" and (not exists (select 1 from " + members + " m"',
      ),
  },
  {
    name: 'F4b 读侧 SQL 拆到方法内局部变量',
    expect: 'GREEN',
    why: '等价。SQL 仍在方法体内',
    apply: (s) =>
      s.replace(
        READ_BLOCK,
        `    private boolean canReadProjectTags(String code, String username, String role) {
        if ("ADMIN".equals(RolePolicy.normalize(role))) return true;
        String members = db + ".research_project_member";
        String sql = "SELECT COUNT(*) FROM " + db + ".research_project p"
                + " WHERE p.project_code = ? AND p.del_flag = '0'"
                + " AND (NOT EXISTS (SELECT 1 FROM " + members + " m"
                + " WHERE m.project_code = p.project_code AND m.del_flag = '0')"
                + " OR EXISTS (SELECT 1 FROM " + members + " m"
                + " WHERE m.project_code = p.project_code AND m.del_flag = '0' AND m.username = ?))";
        try {
            Integer matched = jdbc().queryForObject(sql, Integer.class, code, username);
            return matched != null && matched > 0;
        } catch (DataAccessException | IllegalStateException e) {
            log.warn("无法判定课题标签读权限 code={}：{}", code, e.getMessage());
            return true;
        }
    }`,
      ),
  },
  {
    name: 'D1 真缺陷：读侧删掉 NOT EXISTS 分支',
    expect: 'RED',
    why: '未配置成员的课题对非成员不可见，与 ApiController 两处既有口径矛盾',
    apply: (s) =>
      s.replace(
        `                    + " AND (NOT EXISTS (SELECT 1 FROM " + members + " m"
                    + " WHERE m.project_code = p.project_code AND m.del_flag = '0')"
                    + " OR EXISTS (SELECT 1 FROM " + members + " m"`,
        `                    + " AND (EXISTS (SELECT 1 FROM " + members + " m"`,
      ),
  },
  {
    name: 'D2 真缺陷：写侧出现内联 NOT EXISTS',
    expect: 'RED',
    why: '写侧照抄读侧放行写法 = 上一轮 6 条违规的根因',
    apply: (s) =>
      s.replace(
        EDIT_BLOCK,
        `    private boolean canEditProjectTags(String code, String username, String role) {
        if ("ADMIN".equals(RolePolicy.normalize(role))) return true;
        String members = db + ".research_project_member";
        try {
            Integer matched = jdbc().queryForObject("SELECT COUNT(*) FROM " + db + ".research_project p"
                    + " WHERE p.project_code = ? AND p.del_flag = '0'"
                    + " AND (NOT EXISTS (SELECT 1 FROM " + members + " m"
                    + " WHERE m.project_code = p.project_code AND m.del_flag = '0')"
                    + " OR EXISTS (SELECT 1 FROM " + members + " m"
                    + " WHERE m.project_code = p.project_code AND m.del_flag = '0' AND m.username = ?))",
                    Integer.class, code, username);
            return matched != null && matched > 0;
        } catch (RuntimeException e) {
            log.warn("无法判定课题标签写权限 code={}：{}", code, e.getMessage());
            return false;
        }
    }`,
      ),
  },
  {
    name: 'D3 写侧引用含 NOT EXISTS 的方法外常量',
    expect: 'RED',
    why: 'H1 不能只放宽读侧。若写侧把含 NOT EXISTS 的 SQL 提成常量再引用，仍必须红',
    apply: (s) => {
      const decl = `    private static final String PROJECT_TAG_EDIT_SQL =
            "SELECT COUNT(*) FROM %1$s.research_project p"
                    + " WHERE p.project_code = ? AND p.del_flag = '0'"
                    + " AND (NOT EXISTS (SELECT 1 FROM %1$s.research_project_member m"
                    + " WHERE m.project_code = p.project_code AND m.del_flag = '0')"
                    + " OR EXISTS (SELECT 1 FROM %1$s.research_project_member m"
                    + " WHERE m.project_code = p.project_code AND m.del_flag = '0' AND m.username = ?))";

`;
      const body = `    private boolean canEditProjectTags(String code, String username, String role) {
        if ("ADMIN".equals(RolePolicy.normalize(role))) return true;
        if (username == null || username.isBlank()) return false;
        try {
            String sql = String.format(PROJECT_TAG_EDIT_SQL, db, db, db);
            Integer matched = jdbc().queryForObject(sql, Integer.class, code, username);
            return matched != null && matched > 0;
        } catch (RuntimeException e) {
            log.warn("无法判定课题标签写权限 code={}：{}", code, e.getMessage());
            return false;
        }
    }`;
      return s.replace(EDIT_BLOCK, decl + body);
    },
  },
];

// ---------- 工具 ----------
function md5OfStr(s) {
  return crypto.createHash('md5').update(s).digest('hex');
}
function md5Of(p) {
  return md5OfStr(fs.readFileSync(p));
}
function headSrc() {
  return execSync(`git show HEAD:${TARGET}`, { encoding: 'utf8', maxBuffer: 32 * 1024 * 1024 });
}
function restore() {
  fs.writeFileSync(TARGET, headSrc(), 'utf8');
}

/**
 * 等别人的 maven 退出 —— 委托给 mutate-lock.js。
 *
 * <p>原实现（已删）用 {@code tasklist /FI "IMAGENAME eq java.exe"} 按进程名数 java.exe，
 * 有两个实测确认的缺陷：① 读不到命令行，任何 java 进程（含 IDE language server）
 * 都会让它空等，而真正的 maven 反而识别不出；② 分不清「别人的 maven」与
 * 「脚本自己刚起的 maven 残留」，最坏空等 60×3=180 秒。
 *
 * <p>{@code lock.waitForMaven} 用 {@code Get-CimInstance Win32_Process} 读命令行
 * （识别 plexus-classworlds / maven.home），并用差集法排除脚本自己启动的进程。
 *
 * @param {number} maxWaitSec 最多等几秒
 */
function waitForConcurrentMaven(maxWaitSec) {
  return lock.waitForMaven(maxWaitSec);
}

function runOnce() {
  let out;
  try {
    out = execSync(`mvn -o test -Dtest=TopicResourceTagAccessTest -DfailIfNoTests=false`, {
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'pipe'],
      maxBuffer: 64 * 1024 * 1024,
    });
  } catch (e) {
    out = (e.stdout || '') + (e.stderr || '');
  }
  // 取末尾全局总计行，而非各 Nested 类的分批汇总行
  const all = [...out.matchAll(/Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+)/g)];
  const last = all.length ? all[all.length - 1] : null;
  const total = last ? Number(last[1]) : 0;
  const failures = last ? Number(last[2]) : 0;
  const errors = last ? Number(last[3]) : 0;
  const failedNames = [
    ...new Set(
      [...out.matchAll(/^\[ERROR\]\s+(com\.ccr\.[\w.$]+)\s+--\s+Time elapsed[^\n]*<<<\s+(?:FAILURE|ERROR)!/gm)].map(
        (x) => x[1],
      ),
    ),
  ];
  const summary = last
    ? `Tests run: ${total}, Failures: ${failures}, Errors: ${errors}, Skipped: ${last[4]}`
    : '(无汇总行)';
  return { summary, total, failures, errors, failedNames, raw: out };
}

function runTests() {
  // 每次跑测试前强制清 class：restore() 只写回源码、md5 校验也只查源码，
  // 若期间有人用外部工具编译过 target/classes，maven 增量编译可能察觉不到源码已变，
  // 于是「源码已还原、class 仍是缺陷态」—— 缺陷继续生效而 md5 校验全绿。
  // QA 第九轮实测踩过：gendersOrderIndependent 在正确实现上确定性失败（8/8）。
  const purged = lock.purgeClasses(process.cwd());
  if (purged.removed > 0) {
    console.log(`  [重编] 已清 ${purged.removed} 个 class，强制全量重编`);
  }
  let r = runOnce();
  let attempt = 1;
  // BUILD-FAIL 可能是并发 maven 抢 target/ 造成的假失败，重跑最多 3 次
  while (r.total === 0 && attempt < 3) {
    console.log(`  [重跑] 第 ${attempt} 次无汇总行（编译失败或并发干扰），等并发 maven 退出后重跑`);
    waitForConcurrentMaven(60);
    r = runOnce();
    attempt++;
  }
  return r;
}

// ---------- 前置校验 ----------
console.log('================== 前置校验 ==================');

// 目标文件必须没有未提交的内容改动：变异会覆盖它、还原也会覆盖它。
// 比 git stash 安全得多 —— stash 会动到别人所有的在途文件，这里只是拒绝跑。
const clean = lock.requireCleanTarget(TARGET, process.cwd());
if (!clean.ok) {
  console.log('!! ' + clean.reason);
  process.exit(3);
}
if (clean.note) console.log('[前置]', clean.note);

const head = headSrc();
const headMd5 = md5OfStr(head);
console.log('git HEAD 版本 md5:', headMd5);
if (headMd5 !== ORIG_MD5) {
  console.log(`!! HEAD 版本 md5 与原始态不符（期望 ${ORIG_MD5}）`);
  console.log('   说明 HEAD 上已不是本轮修复前的状态，脚本的还原源不可信。');
  console.log('   处置：请人工确认 HEAD 上的 TopicService.java 是否仍是「读 fail-open / 写 fail-closed」的正确实现，');
  console.log('         确认后再把 ORIG_MD5 改成实际值重跑。');
  process.exit(2);
}
const curMd5 = md5Of(TARGET);
console.log('工作区当前 md5 :', curMd5, curMd5 === ORIG_MD5 ? '(原始态 ✓)' : '(有改动，先还原)');
if (curMd5 !== ORIG_MD5) restore();

// ---------- 主流程 ----------
const results = [];
let hardFail = false;

for (const v of VARIANTS) {
  console.log('\n==================================================');
  console.log('变体:', v.name);
  console.log('期望:', v.expect, v.why ? '—— ' + v.why : '');

  // 每个变体独立抢锁：锁里写明「正在变异哪个文件、注入什么缺陷」，
  // 任何人撞进窗口时 cat tools/qa-mutate/.lock 就能判断失败归因。
  const lk = lock.acquire({ target: TARGET, mutation: v.name, script: 'tag-guard-mutate.js' });
  if (!lk.ok) {
    console.log('!! ' + lk.reason);
    results.push({ name: v.name, expect: v.expect, actual: 'LOCKED', ok: false, failed: [] });
    hardFail = true;
    break;
  }

  if (md5Of(TARGET) !== ORIG_MD5) {
    console.log('  [还原] 起始 md5 不符，先还原');
    restore();
  }

  const origSrc = headSrc();
  const mutated = v.apply(origSrc);
  const changed = mutated !== origSrc;

  if (v.name.startsWith('BASE')) {
    console.log('  基线：不改动');
  } else if (!changed) {
    console.log('!! 变异未生效（替换没命中）—— 本变体作废，不能算通过');
    results.push({ name: v.name, expect: v.expect, actual: 'INVALID(替换未命中)', ok: false, failed: [] });
    hardFail = true;
    lock.release();
    continue;
  } else {
    fs.writeFileSync(TARGET, mutated, 'utf8');
    console.log('  已注入变异，md5 =', md5Of(TARGET));
  }

  const r = runTests();
  console.log('  汇总:', r.summary);
  if (r.failedNames.length) console.log('  失败用例:', r.failedNames.join(', '));

  let actual;
  if (!r.total) actual = 'BUILD-FAIL';
  else if (r.failures > 0 || r.errors > 0) actual = 'RED';
  else if (r.total !== EXPECTED_TESTS) actual = `WRONG-COUNT(${r.total})`;
  else actual = 'GREEN';

  const ok = actual === v.expect;
  console.log(`  判定: 实际=${actual} 期望=${v.expect} → ${ok ? 'PASS' : '*** 不符 ***'}`);
  results.push({ name: v.name, expect: v.expect, actual, ok, failed: r.failedNames, summary: r.summary });

  restore();
  const after = md5Of(TARGET);
  lock.release();
  if (after !== ORIG_MD5) {
    console.log(`!! 还原后 md5 不符（${after}），停止`);
    hardFail = true;
    break;
  }
  console.log('  已还原，md5 校验通过');
}

// ---------- 收尾 ----------
console.log('\n================== 汇总 ==================');
for (const r of results) {
  const mark = r.ok === true ? 'OK' : r.ok === false ? 'XX' : '??';
  console.log(`${mark}  [${r.expect}→${r.actual}] ${r.name}`);
  if (r.failed && r.failed.length) console.log(`      失败用例: ${r.failed.join(', ')}`);
}
const finalMd5 = md5Of(TARGET);
console.log('\n最终 md5:', finalMd5, finalMd5 === ORIG_MD5 ? '(与原始态一致 ✓)' : '(!! 与原始态不一致)');
console.log('硬失败:', hardFail ? '有' : '无');
const allOk = results.length === VARIANTS.length && results.every((r) => r.ok === true);
console.log('结论:', allOk && finalMd5 === ORIG_MD5 ? '判据有效 —— 等价重构全绿、真缺陷全红' : '判据无效或未验完');

fs.writeFileSync(
  'tools/qa-mutate/tag-guard-result.json',
  JSON.stringify({ origMd5: ORIG_MD5, finalMd5, expectedTests: EXPECTED_TESTS, results }, null, 2),
  'utf8',
);
lock.release(); // 幂等
lock.printAttributionNote();
process.exit(allOk && finalMd5 === ORIG_MD5 && !hardFail ? 0 : 1);
