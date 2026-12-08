/*
 * 标签权限守卫加固（6 处误红修复）的判据有效性验证。
 *
 * 背景：QA 第四轮实测报出 bodyWithStringConsts 有 6 处误红（L2/L4/L5/L6/L7/W1）。
 * 本轮修复内容：
 *   - L2 声明跨行       → 匹配改用 \s+ 允许任意空白
 *   - L5 常量名小写     → 标识符正则放开为 [A-Za-z] 开头
 *   - L6 String[]       → 也并数组，取到配平的右花括号
 *   - L7 常量值含分号   → 找结尾分号时跳过字符串/字符字面量
 *   - W1 写侧并无害常量 → 写侧改用 bodyOf（只取方法体），不并常量
 *   - L4 拆到另一个类   → 刻意不修（单文件读不到），改在失败信息里写明
 *
 * 验证要求：等价改写必须绿、真缺陷必须红。
 *
 * 纪律（写进文件头，是因为本轮之前已经踩过）：
 *   1. 还原源用 git HEAD，不用 target/ 备份 —— target/ 会被别人的构建清掉，
 *      备份放那儿等于没有备份。
 *   2. 汇总行取末尾全局总计，不取第一个匹配 —— surefire 对每个 Nested 类各打一行，
 *      与总计行长的一模一样。
 *   3. 注入后必须确认「缺陷真的进了产物」：changed === true 且 md5 != 原始 md5。
 *      变异没注入成功时跑出来的绿是原始态的绿，不算证据。
 *   4. 判定基于总计行数字，不基于 BUILD 成败；用例数 != 24 判 WRONG-COUNT，不算绿。
 */
const fs = require('fs');
const crypto = require('crypto');
const { execSync } = require('child_process');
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

const SQL_CONST_BODY = `        if ("ADMIN".equals(RolePolicy.normalize(role))) return true;
        try {
            String sql = String.format(PROJECT_TAG_READ_SQL, db, db, db);
            Integer matched = jdbc().queryForObject(sql, Integer.class, code, username);
            return matched != null && matched > 0;
        } catch (DataAccessException | IllegalStateException e) {
            log.warn("无法判定课题标签读权限 code={}：{}", code, e.getMessage());
            return true;
        }
    }`;

const SQL_LITERAL = `"SELECT COUNT(*) FROM %1$s.research_project p"
                    + " WHERE p.project_code = ? AND p.del_flag = '0'"
                    + " AND (NOT EXISTS (SELECT 1 FROM %1$s.research_project_member m"
                    + " WHERE m.project_code = p.project_code AND m.del_flag = '0')"
                    + " OR EXISTS (SELECT 1 FROM %1$s.research_project_member m"
                    + " WHERE m.project_code = p.project_code AND m.del_flag = '0' AND m.username = ?))"`;

const VARIANTS = [
  { name: 'BASE 正确实现', expect: 'GREEN', apply: (s) => s },

  // ---- 应绿：等价改写 ----
  {
    name: 'V4a 读侧 SQL 提成方法外 static final String',
    expect: 'GREEN',
    why: '本轮之前修的基线回归',
    apply: (s) =>
      s.replace(
        READ_BLOCK,
        `    private static final String PROJECT_TAG_READ_SQL =\n            ${SQL_LITERAL};\n\n    private boolean canReadProjectTags(String code, String username, String role) {\n${SQL_CONST_BODY}`,
      ),
  },
  {
    name: 'L2 声明跨行 static final\\n String',
    expect: 'GREEN',
    why: 'QA 第四轮误红之一，本轮修',
    apply: (s) =>
      s.replace(
        READ_BLOCK,
        `    private static final\n            String PROJECT_TAG_READ_SQL =\n            ${SQL_LITERAL};\n\n    private boolean canReadProjectTags(String code, String username, String role) {\n${SQL_CONST_BODY}`,
      ),
  },
  {
    name: 'L5 常量名小写 projectTagReadSql',
    expect: 'GREEN',
    why: 'QA 第四轮误红之一，本轮修',
    apply: (s) =>
      s.replace(
        READ_BLOCK,
        `    private static final String projectTagReadSql =\n            ${SQL_LITERAL};\n\n    private boolean canReadProjectTags(String code, String username, String role) {\n${SQL_CONST_BODY.replace('PROJECT_TAG_READ_SQL', 'projectTagReadSql')}`,
      ),
  },
  {
    name: 'L6 常量用 String[]',
    expect: 'GREEN',
    why: 'QA 第四轮误红之一，本轮修',
    apply: (s) =>
      s.replace(
        READ_BLOCK,
        `    private static final String[] PROJECT_TAG_READ_SQL = {\n            ${SQL_LITERAL}};\n\n    private boolean canReadProjectTags(String code, String username, String role) {\n        if ("ADMIN".equals(RolePolicy.normalize(role))) return true;\n        try {\n            String sql = String.format(PROJECT_TAG_READ_SQL[0], db, db, db);\n            Integer matched = jdbc().queryForObject(sql, Integer.class, code, username);\n            return matched != null && matched > 0;\n        } catch (DataAccessException | IllegalStateException e) {\n            log.warn("无法判定课题标签读权限 code={}：{}", code, e.getMessage());\n            return true;\n        }\n    }`,
      ),
  },
  {
    name: 'L7 常量值含分号',
    expect: 'GREEN',
    why: 'QA 第四轮误红之一，本轮修：值里带分号会让结尾分号被提前找到',
    apply: (s) =>
      s.replace(
        READ_BLOCK,
        `    private static final String PROJECT_TAG_READ_SQL =\n            "SELECT COUNT(*) FROM %1$s.research_project p"\n                    + " WHERE p.project_code = ? AND p.del_flag = '0' /* a;b;c */"\n                    + " AND (NOT EXISTS (SELECT 1 FROM %1$s.research_project_member m"\n                    + " WHERE m.project_code = p.project_code AND m.del_flag = '0')"\n                    + " OR EXISTS (SELECT 1 FROM %1$s.research_project_member m"\n                    + " WHERE m.project_code = p.project_code AND m.del_flag = '0' AND m.username = ?))";\n\n    private boolean canReadProjectTags(String code, String username, String role) {\n${SQL_CONST_BODY}`,
      ),
  },
  {
    name: 'W1 写侧引用无关审计常量（含 NOT EXISTS）',
    expect: 'GREEN',
    why: 'QA 第四轮 W1：本轮改写侧用 bodyOf 后不再误红',
    apply: (s) =>
      s.replace(
        EDIT_BLOCK,
        `    private static final String UNRELATED_AUDIT_SQL =\n            "SELECT 1 FROM x WHERE NOT EXISTS (SELECT 1 FROM y)";\n\n    private boolean canEditProjectTags(String code, String username, String role) {\n        if ("ADMIN".equals(RolePolicy.normalize(role))) return true;\n        if (username == null || username.isBlank()) return false;\n        try {\n            log.debug("audit {}", UNRELATED_AUDIT_SQL);\n            if (!users.configuredProjects().contains(code)) {\n                return false;\n            }\n            Set<String> visible = users.visibleProjects(username, role);\n            return visible != null && visible.contains(code);\n        } catch (RuntimeException e) {\n            log.warn("无法判定课题标签写权限 code={}：{}", code, e.getMessage());\n            return false;\n        }\n    }`,
      ),
  },
  {
    name: 'F1 读侧签名折行',
    expect: 'GREEN',
    why: '回归：之前修过的误红',
    apply: (s) =>
      s.replace(
        'private boolean canReadProjectTags(String code, String username, String role) {',
        'private boolean canReadProjectTags(\n            String code, String username, String role) {',
      ),
  },

  // ---- 应红：真缺陷 ----
  {
    name: 'D1 真缺陷：读侧删掉 NOT EXISTS 分支',
    expect: 'RED',
    why: '未配置成员的课题对非成员不可见',
    apply: (s) =>
      s.replace(
        `                    + " AND (NOT EXISTS (SELECT 1 FROM " + members + " m"
                    + " WHERE m.project_code = p.project_code AND m.del_flag = '0')"
                    + " OR EXISTS (SELECT 1 FROM " + members + " m"`,
        `                    + " AND (EXISTS (SELECT 1 FROM " + members + " m"`,
      ),
  },
  {
    name: 'D2 真缺陷：写侧回到内联 SQL',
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
    name: 'D3 真缺陷：写侧引用含 NOT EXISTS 的方法外常量',
    expect: 'RED',
    why: '写侧改成 bodyOf 后，若把含 NOT EXISTS 的 SQL 提成常量再引用，仍必须红',
    apply: (s) =>
      s.replace(
        EDIT_BLOCK,
        `    private static final String PROJECT_TAG_EDIT_SQL =\n            ${SQL_LITERAL};\n\n    private boolean canEditProjectTags(String code, String username, String role) {\n        if ("ADMIN".equals(RolePolicy.normalize(role))) return true;\n        if (username == null || username.isBlank()) return false;\n        try {\n            String sql = String.format(PROJECT_TAG_EDIT_SQL, db, db, db);\n            Integer matched = jdbc().queryForObject(sql, Integer.class, code, username);\n            return matched != null && matched > 0;\n        } catch (RuntimeException e) {\n            log.warn("无法判定课题标签写权限 code={}：{}", code, e.getMessage());\n            return false;\n        }\n    }`,
      ),
  },
  {
    name: 'D4 真缺陷：读侧 catch 改 return false（破坏 fail-open）',
    expect: 'RED',
    why: '读侧 fail-open 被破坏；M6 修复后判据应抓得住',
    apply: (s) => {
      const i = s.indexOf('private boolean canReadProjectTags(');
      const at = s.indexOf('return true;', s.indexOf('catch', i));
      return at < 0 ? s : s.substring(0, at) + 'return false;' + s.substring(at + 'return true;'.length);
    },
  },
];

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
 * @param {number} maxWaitSec 最多等几秒
 */
function waitForConcurrentMaven(maxWaitSec) {
  return lock.waitForMaven(maxWaitSec);
}

function runOnce() {
  let out;
  try {
    out = execSync('mvn -o test -Dtest=TopicResourceTagAccessTest -DfailIfNoTests=false', {
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'pipe'],
      maxBuffer: 64 * 1024 * 1024,
    });
  } catch (e) {
    out = (e.stdout || '') + (e.stderr || '');
  }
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
  const compiled = !/COMPILATION ERROR|cannot find symbol|符号:/.test(out) || total > 0;
  return {
    summary: last
      ? `Tests run: ${total}, Failures: ${failures}, Errors: ${errors}, Skipped: ${last[4]}`
      : '(无汇总行)',
    total,
    failures,
    errors,
    failedNames,
    compiled,
    raw: out,
  };
}

function runTests() {
  // 每次跑测试前强制清 class：restore() 只写回源码、md5 校验也只查源码，
  // 若期间有人用外部工具编译过 target/classes，maven 增量编译可能察觉不到源码已变，
  // 于是「源码已还原、class 仍是缺陷态」—— 缺陷继续生效而 md5 校验全绿。
  const purged = lock.purgeClasses(process.cwd());
  if (purged.removed > 0) {
    console.log(`  [重编] 已清 ${purged.removed} 个 class，强制全量重编`);
  }
  let r = runOnce();
  let attempt = 1;
  while (r.total === 0 && attempt < 3) {
    console.log(`  [重跑] 第 ${attempt} 次无汇总行（编译失败或并发干扰），等并发 maven 退出后重跑`);
    waitForConcurrentMaven(60);
    r = runOnce();
    attempt++;
  }
  return r;
}

console.log('================== 前置校验 ==================');

// 目标文件必须没有未提交的内容改动：变异会覆盖它、还原也会覆盖它。
// 比 git stash 安全得多 —— stash 会动到别人所有的在途文件，这里只是拒绝跑。
const clean = lock.requireCleanTarget(TARGET, process.cwd());
if (!clean.ok) {
  console.log('!! ' + clean.reason);
  process.exit(3);
}
if (clean.note) console.log('[前置]', clean.note);

const headMd5 = md5OfStr(headSrc());
console.log('git HEAD 版本 md5:', headMd5);
if (headMd5 !== ORIG_MD5) {
  console.log(`!! HEAD 版本 md5 与原始态不符（期望 ${ORIG_MD5}），还原源不可信，退出`);
  process.exit(2);
}
if (md5Of(TARGET) !== ORIG_MD5) {
  console.log('工作区有改动，先还原');
  restore();
}

const results = [];
let hardFail = false;

for (const v of VARIANTS) {
  console.log('\n==================================================');
  console.log('变体:', v.name);
  console.log('期望:', v.expect, v.why ? '—— ' + v.why : '');

  // 每个变体独立抢锁：锁里写明「正在变异哪个文件、注入什么缺陷」，
  // 任何人撞进窗口时 cat tools/qa-mutate/.lock 就能判断失败归因。
  const lk = lock.acquire({ target: TARGET, mutation: v.name, script: 'tag-guard-r2-mutate.js' });
  if (!lk.ok) {
    console.log('!! ' + lk.reason);
    results.push({ name: v.name, expect: v.expect, actual: 'LOCKED', ok: false, failed: [] });
    hardFail = true;
    break;
  }

  if (md5Of(TARGET) !== ORIG_MD5) restore();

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
    // 纪律 3：注入后必须确认缺陷真的进了产物
    const mutatedMd5 = md5OfStr(mutated);
    if (mutatedMd5 === ORIG_MD5) {
      console.log('!! 变异后 md5 与原始态相同 —— 注入无效，本变体作废');
      results.push({ name: v.name, expect: v.expect, actual: 'INVALID(md5 未变)', ok: false, failed: [] });
      hardFail = true;
      lock.release();
      continue;
    }
    fs.writeFileSync(TARGET, mutated, 'utf8');
    console.log('  已注入变异，md5 =', mutatedMd5);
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
  lock.release();
  if (md5Of(TARGET) !== ORIG_MD5) {
    console.log('!! 还原后 md5 不符，停止');
    hardFail = true;
    break;
  }
  console.log('  已还原，md5 校验通过');
}

console.log('\n================== 汇总 ==================');
for (const r of results) {
  const mark = r.ok === true ? 'OK' : r.ok === false ? 'XX' : '??';
  console.log(`${mark}  [${r.expect}→${r.actual}] ${r.name}`);
  if (r.failed && r.failed.length) console.log(`      失败用例: ${r.failed.join(', ')}`);
}
const finalMd5 = md5Of(TARGET);
console.log('\n最终 md5:', finalMd5, finalMd5 === ORIG_MD5 ? '(与原始态一致 ✓)' : '(!! 不一致)');
const allOk = results.length === VARIANTS.length && results.every((r) => r.ok === true);
console.log('结论:', allOk && finalMd5 === ORIG_MD5 ? '判据有效' : '判据无效或未验完');
fs.writeFileSync(
  'tools/qa-mutate/tag-guard-r2-result.json',
  JSON.stringify({ origMd5: ORIG_MD5, finalMd5, expectedTests: EXPECTED_TESTS, results }, null, 2),
  'utf8',
);
lock.release(); // 幂等
lock.printAttributionNote();
process.exit(allOk && finalMd5 === ORIG_MD5 && !hardFail ? 0 : 1);
