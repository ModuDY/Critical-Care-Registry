#!/usr/bin/env node
/**
 * esc 变异：把 esc() 退回只转四类（去掉 \t \b \f 与 < 0x20 兜底）。
 *
 * <p><b>本脚本原先只注入、不还原</b>，靠人工 `git checkout` 收尾 —— 那正是
 * QA 第三轮误删 `ApiController.java` 未提交改动的那类操作（净损失为零但纯属侥幸）。
 * 现已补齐：前置干净校验 → 抢锁 → 注入 → 跑守卫 → 从备份还原 → md5 校验 → 放锁。
 *
 * <p><b>为什么用正则而非字面量匹配</b>：本文件是 CRLF，且 Java 源码里反斜杠层数多，
 * 字面量拼串极易对不上 —— 上一版就因为这个「变异未生效」而白跑了一次。
 * 教训：变异没注入成功时跑出来的绿，是原始态的绿，不能当证据。
 *
 * <p><b>为什么每次跑前强制重编</b>：`restore()` 只写回源码，若不重编，
 * 缺陷会继续在 target/classes 里生效，而 md5 校验只查源码、查不出 class 陈旧。
 * QA 第九轮踩过两次（表现为「正确实现也红」的假象）。
 */
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { execSync } = require('child_process');
const lock = require('./mutate-lock.js');

const ROOT = path.resolve(__dirname, '../..');
const P = 'src/main/java/com/ccr/web/DatasetBuilderService.java';
const ABS = path.join(ROOT, P);
const BAKDIR = path.join(__dirname, '.bak');
const BAK = path.join(BAKDIR, 'DatasetBuilderService.orig.java');
const TEST = 'CohortFilterJsonCoverageTest';
// 守卫当前例数。写死是为了让「用例数不对」能被判出来 ——
// 守卫若被删掉若干条却仍全绿，total 会小于这个值，而 total=0 且 failures=0
// 若直接判 GREEN，就会把「没测」报成「测过了」。
const EXPECTED_TESTS = 16;
const MUTATION = 'esc 退回只转四类（去掉 \\t \\b \\f 与 <0x20 兜底）';

const md5 = (p) => crypto.createHash('md5').update(fs.readFileSync(p)).digest('hex');

function runGuard() {
  let out = '';
  try {
    out = execSync(`mvn -o test -Dtest=${TEST}`, {
      cwd: ROOT, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024,
    });
  } catch (e) {
    out = (e.stdout || '') + (e.stderr || '');
  }
  const all = [...out.matchAll(/Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+)/g)];
  const last = all.length ? all[all.length - 1] : null;
  const failed = [...new Set(
    [...out.matchAll(/^\[ERROR\]\s+(com\.ccr\.[\w.$]+)\s+--\s+Time elapsed[^\n]*<<<\s+(?:FAILURE|ERROR)!/gm)]
      .map((m) => m[1].split('.').pop())
  )];
  return {
    total: last ? Number(last[1]) : 0,
    failures: last ? Number(last[2]) : 0,
    errors: last ? Number(last[3]) : 0,
    failed,
  };
}

// ---------- 前置校验 ----------
console.log('================== 前置校验 ==================');
const clean = lock.requireCleanTarget(P, ROOT);
if (!clean.ok) {
  console.log('!! ' + clean.reason);
  process.exit(3);
}
if (clean.note) console.log('[前置]', clean.note);

const lk = lock.acquire({ target: P, mutation: MUTATION, script: 'esc-mutate.js' });
if (!lk.ok) {
  console.log('!! ' + lk.reason);
  process.exit(4);
}

fs.mkdirSync(BAKDIR, { recursive: true });
fs.copyFileSync(ABS, BAK);
const baseMd5 = md5(ABS);
const bakMd5 = md5(BAK);
console.log(`基线 md5 = ${baseMd5}`);
console.log(`备份 md5 = ${bakMd5}  ${baseMd5 === bakMd5 ? 'OK' : '!!! 不一致'}`);
if (baseMd5 !== bakMd5) { lock.release(); process.exit(5); }

let exitCode = 1;
try {
  // ---------- 注入 ----------
  let s = fs.readFileSync(BAK, 'utf8');
  const before = s;
  const re = /case '\\t' -> sb\.append\("\\\\t"\);[\s\S]*?default -> \{\s*if \(c < 0x20\) \{\s*sb\.append\(String\.format\("\\\\u%04x", \(int\) c\)\);\s*\} else \{\s*sb\.append\(c\);\s*\}\s*\}/;
  if (!re.test(s)) {
    console.log('!! 正则未命中，变异作废');
    const i = s.indexOf('private static String esc');
    console.log(JSON.stringify(s.substring(i, i + 800)));
    exitCode = 2;
  } else {
    s = s.replace(re, 'default -> sb.append(c);');
    if (s === before) {
      console.log('!! 替换未生效');
      exitCode = 2;
    } else {
      fs.writeFileSync(ABS, s, 'utf8');
      console.log(`变异已注入：${MUTATION}`);
      console.log(`变异后 md5 = ${md5(ABS)}`);

      // ---------- 跑守卫（先强制重编，避免 class 陈旧）----------
      // 这里必须用 purgeClasses() 而不是 `mvn -o compile`：
      // compile 靠时间戳判断是否重编，若 class 比源码新就不编。
      // 而用外部工具（javac / 其他脚本）编译出来的 class 时间戳会更新，
      // 于是「源码已还原、class 仍是缺陷态」—— mvn -o compile 察觉不到，
      // 缺陷继续生效而 md5 校验全绿。QA 第九轮实测踩过这个坑。
      const purged = lock.purgeClasses(ROOT);
      console.log(`  [重编] 已清 ${purged.removed} 个 class，强制全量重编`);
      const r = runGuard();
      console.log(`Tests run: ${r.total}, Failures: ${r.failures}, Errors: ${r.errors}`);
      if (r.failed.length) console.log('失败用例:', r.failed.join(', '));

      // 判定必须先排除「根本没跑到测试」：
      // 强制重编后首次编译较慢，maven 可能在测试发现阶段就失败，此时 total=0。
      // 而 total=0 且 failures=0 会被判成 GREEN —— 那比漏红更危险，因为它把
      // 「没测」报成了「测过了」。本轮实测就撞上了这个形态。
      let verdict;
      if (r.total === 0) {
        verdict = 'BUILD-FAIL（没跑到测试，不能判绿）';
        exitCode = 7;
      } else if (r.total !== EXPECTED_TESTS) {
        verdict = `WRONG-COUNT(${r.total}，应为 ${EXPECTED_TESTS}，守卫没全跑起来)`;
        exitCode = 8;
      } else if (r.failures + r.errors > 0) {
        verdict = 'RED（守卫抓住了缺陷）';
        exitCode = 0;
      } else {
        verdict = 'GREEN（!!! 守卫漏红）';
        exitCode = 1;
      }
      console.log(`判定: ${verdict}`);
    }
  }
} finally {
  // ---------- 还原 ----------
  fs.copyFileSync(BAK, ABS);
  const back = md5(ABS);
  console.log(`还原后 md5 = ${back}  ${back === baseMd5 ? 'OK（回到基线）' : '!!! 停在变异态'}`);
  if (back !== baseMd5) exitCode = 6;
  // 重编，让 class 也回到基线（否则缺陷仍在 target/classes 里生效）。
  // 同样必须用 purgeClasses() 而非 mvn -o compile —— 理由见上面注入处。
  const purgedBack = lock.purgeClasses(ROOT);
  console.log(`  [重编] 已清 ${purgedBack.removed} 个 class，让 class 回到基线`);
  lock.release();
  lock.printAttributionNote();
}

process.exit(exitCode);
