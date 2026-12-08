#!/usr/bin/env node
/**
 * 第七轮独立验证：87d554e（filterJson 11 字段补齐 + esc 控制字符转义）的变异测试。
 *
 * 纪律（吸取前几轮教训）：
 *   1. 备份放在 tools/qa-mutate/.bak/ —— 不放 target/（会被别人的构建清掉）。
 *   2. 还原只从备份 cp 回去，绝不用 git checkout / restore / stash。
 *   3. 每次变异前后都打印 md5，末尾必须回到基线。
 *   4. 互斥与前置校验走共用模块 ./mutate-lock.js：
 *      - requireCleanTarget：目标文件有未提交内容改动就拒绝跑（防覆盖别人的在途改动）
 *      - acquire/release：全局锁，锁里写明正在变异什么（让失败归因不被误导）
 *   5. 【每个变异前重新从备份取源】—— 第七轮我踩过：复用一份备份导致
 *      中途状态被覆盖，最后还原回了变异态。备份被污染就等于没有备份。
 *
 * <p><b>用例数 EXPECTED_TESTS 会随守卫演进变化</b>：e94022f 之前是 14，
 * 架构师补了转义用例后是 16。判 GREEN 时必须对上这个数，
 * 否则「守卫没全跑起来」会被误判成绿。
 */
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { execSync } = require('child_process');
const lock = require('./mutate-lock.js');

const ROOT = 'D:/work/ResearchDataBase';
const TARGET = 'src/main/java/com/ccr/web/DatasetBuilderService.java';
const ABS = path.join(ROOT, TARGET);
const BAKDIR = path.join(ROOT, 'tools/qa-mutate/.bak');
const BAK = path.join(BAKDIR, 'DatasetBuilderService.orig.java');
const TEST = 'CohortFilterJsonCoverageTest';
/** 守卫当前的用例总数（e94022f 起为 16）。判 GREEN 时必须等于它。 */
const EXPECTED_TESTS = 16;

const md5 = (p) => crypto.createHash('md5').update(fs.readFileSync(p)).digest('hex');

function runTests() {
  // 每次跑测试前强制清 class：还原只写回源码、md5 校验也只查源码，
  // 若期间有人用外部工具编译过 target/classes，maven 增量编译可能察觉不到源码已变，
  // 于是「源码已还原、class 仍是缺陷态」—— 缺陷继续生效而 md5 校验全绿。
  // 本轮实测踩过：gendersOrderIndependent 在正确实现上确定性失败（8/8）。
  const purged = lock.purgeClasses(ROOT);
  if (purged.removed > 0) {
    console.log(`  [重编] 已清 ${purged.removed} 个 class，强制全量重编`);
  }
  let out = '';
  try {
    out = execSync(`mvn -o test -Dtest=${TEST}`, { cwd: ROOT, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 });
  } catch (e) {
    out = (e.stdout || '') + (e.stderr || '');
  }
  const all = [...out.matchAll(/Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+)/g)];
  const last = all.length ? all[all.length - 1] : null;
  const failed = [...new Set([...out.matchAll(/^\[ERROR\]\s+(com\.ccr\.[\w.$]+)\s+--\s+Time elapsed[^\n]*<<<\s+(?:FAILURE|ERROR)!/gm)].map(m => m[1].split('.').pop()))];
  return {
    total: last ? Number(last[1]) : 0,
    failures: last ? Number(last[2]) : 0,
    errors: last ? Number(last[3]) : 0,
    failed,
    buildSuccess: /BUILD SUCCESS/.test(out),
    raw: out,
  };
}

// 变异清单
const MUTATIONS = [
  {
    name: 'M1 键名拼错 analysisUnit -> analysis_unit',
    kind: '漏红探针：应被 everyComponentNameAppears / roundTrip 抓到',
    expect: 'RED',
    apply: (s) => {
      const old = 'kv.add("\\"analysisUnit\\":\\"" + esc(f.analysisUnit().wire()) + "\\"");';
      if (!s.includes(old)) throw new Error('锚点未命中');
      return s.replace(old, 'kv.add("\\"analysis_unit\\":\\"" + esc(f.analysisUnit().wire()) + "\\"");');
    },
  },
  {
    name: 'M2 值互换 hospitalDaysMin <-> hospitalDaysMax',
    kind: '漏红探针：full() 刻意让值不重样，应被抓到',
    expect: 'RED',
    apply: (s) => {
      const a = 'put(kv, "hospitalDaysMin", f.hospitalDaysMin());';
      const b = 'put(kv, "hospitalDaysMax", f.hospitalDaysMax());';
      if (!s.includes(a) || !s.includes(b)) throw new Error('锚点未命中');
      return s.replace(a, 'put(kv, "hospitalDaysMin", f.hospitalDaysMax());')
              .replace(b, 'put(kv, "hospitalDaysMax", f.hospitalDaysMin());');
    },
  },
  {
    name: 'M3 值互换 losDaysMin <-> losDaysMax',
    kind: '漏红探针：同上',
    expect: 'RED',
    apply: (s) => {
      const a = 'put(kv, "losDaysMin", f.losDaysMin());';
      const b = 'put(kv, "losDaysMax", f.losDaysMax());';
      if (!s.includes(a) || !s.includes(b)) throw new Error('锚点未命中');
      return s.replace(a, 'put(kv, "losDaysMin", f.losDaysMax());')
              .replace(b, 'put(kv, "losDaysMax", f.losDaysMin());');
    },
  },
  {
    name: 'M4 genders 删掉 .stream().sorted()',
    kind: '原为缺口；架构师落地方案 C（gendersOrderIndependent）后应能抓住',
    expect: 'RED',
    apply: (s) => {
      const old = 'f.genders().stream().sorted()';
      if (!s.includes(old)) throw new Error('锚点未命中');
      return s.replace(old, 'f.genders().stream()');
    },
  },
  {
    name: 'M5 esc 退回只转四类（\\ " \\n \\r）',
    kind: 'team-lead 已跑过，本轮不重跑 —— 跳过',
    expect: 'SKIP',
    skip: true,
    apply: (s) => s,
  },
  {
    name: 'M6 esc 把 < 0x20 改成 <= 0x20（误转义 DEL）',
    kind: '反向边界：DEL 0x7F 若被转义成 \\u007f，往返仍应相等（等价改写）',
    expect: 'GREEN(等价)',
    apply: (s) => {
      const old = 'if (c < 0x20) {';
      if (!s.includes(old)) throw new Error('锚点未命中');
      return s.replace(old, 'if (c <= 0x20) {');
    },
  },
  {
    name: 'M7 esc 删掉反斜杠转义（case \'\\\\\'）',
    kind: '真缺陷：反斜杠不转义会破坏 JSON 结构，应被抓到',
    expect: 'RED',
    apply: (s) => {
      const old = "case '\\\\' -> sb.append(\"\\\\\\\\\");";
      if (!s.includes(old)) throw new Error('锚点未命中');
      return s.replace(old, "case '\\\\' -> sb.append('\\\\');");
    },
  },
  {
    name: 'M8 删掉 put(kv, "hospitalDaysMin", ...) 整行（模拟漏字段）',
    kind: '漏红探针：11 个补齐字段之一被删',
    expect: 'RED',
    apply: (s) => {
      const old = '        put(kv, "hospitalDaysMin", f.hospitalDaysMin());\n';
      if (!s.includes(old)) throw new Error('锚点未命中');
      return s.replace(old, '');
    },
  },
  {
    name: 'M9 删掉 analysisUnit 整行（枚举字段漏写）',
    kind: '漏红探针：默认单位不再显式写出',
    expect: 'RED',
    apply: (s) => {
      const old = '        kv.add("\\"analysisUnit\\":\\"" + esc(f.analysisUnit().wire()) + "\\"");\n';
      if (!s.includes(old)) throw new Error('锚点未命中');
      return s.replace(old, '');
    },
  },
];

function main() {
  // ---- 前置校验：目标文件必须没有未提交的内容改动 ----
  // 变异会覆盖目标文件、还原也会覆盖它；若别人正在改它，变异会吃掉他的改动。
  // 用 --ignore-cr-at-eol：本仓库存在 CRLF/LF 行尾符差异，只看内容差异。
  const clean = lock.requireCleanTarget(TARGET, ROOT);
  if (!clean.ok) {
    console.error(clean.reason);
    process.exit(3);
  }
  if (clean.note) console.log(`[前置] ${clean.note}`);

  fs.mkdirSync(BAKDIR, { recursive: true });
  const baseMd5 = md5(ABS);
  fs.copyFileSync(ABS, BAK);
  const bakMd5 = md5(BAK);
  console.log(`基线 md5 = ${baseMd5}`);
  console.log(`备份 md5 = ${bakMd5}  ${baseMd5 === bakMd5 ? 'OK' : '!!! 不一致'}`);
  if (baseMd5 !== bakMd5) { process.exit(4); }

  const results = [];
  try {
    for (const mu of MUTATIONS) {
      if (mu.skip) { console.log(`\n--- ${mu.name}：跳过（team-lead 已跑）`); continue; }
      console.log(`\n--- ${mu.name}`);

      // 【每个变异前重新抢锁 + 重新备份】
      // 第七轮我踩过：复用一份备份，中途状态被覆盖，最后还原回了变异态。
      // 「备份放在会被自己下一次写入污染的位置，就等于没有备份」。
      const lk = lock.acquire({ target: TARGET, mutation: mu.name, script: 'r5-mutate.js' });
      if (!lk.ok) {
        console.error(`  ${lk.reason}`);
        results.push({ name: mu.name, expect: mu.expect, actual: 'LOCKED', ok: false });
        break;
      }
      // 重新从基线取源，杜绝上一轮残留
      fs.copyFileSync(BAK, ABS);
      const curMd5 = md5(ABS);
      if (curMd5 !== baseMd5) {
        console.error(`  !!! 备份已被污染（md5=${curMd5} != 基线 ${baseMd5}），中止`);
        lock.release();
        break;
      }

      let mutated;
      try {
        mutated = mu.apply(fs.readFileSync(ABS, 'utf8'));
      } catch (e) {
        console.log(`  变异失败：${e.message}`);
        results.push({ name: mu.name, expect: mu.expect, actual: 'ANCHOR-MISS', ok: false });
        lock.release();
        continue;
      }
      fs.writeFileSync(ABS, mutated, 'utf8');
      console.log(`  变异后 md5 = ${md5(ABS)}`);
      const r = runTests();
      console.log(`  Tests run: ${r.total}, Failures: ${r.failures}, Errors: ${r.errors}  BUILD ${r.buildSuccess ? 'SUCCESS' : 'FAILURE'}`);
      if (r.failed.length) console.log(`  失败用例: ${r.failed.join(', ')}`);
      const red = r.failures + r.errors > 0;
      const green = r.total === EXPECTED_TESTS && !red;
      let actual = red ? 'RED' : (green ? 'GREEN' : (r.total === 0 ? 'BUILD-FAIL' : `WRONG-COUNT(${r.total})`));
      let ok;
      if (mu.expect === 'RED') ok = red;
      else if (mu.expect.startsWith('GREEN')) ok = green;
      else ok = false;
      console.log(`  期望 ${mu.expect} / 实际 ${actual}  => ${ok ? '符合' : '不符合'}`);
      results.push({ name: mu.name, expect: mu.expect, actual, ok, failed: r.failed, summary: `Tests run: ${r.total}, Failures: ${r.failures}, Errors: ${r.errors}` });
      // 还原
      fs.copyFileSync(BAK, ABS);
      const back = md5(ABS);
      console.log(`  还原后 md5 = ${back}  ${back === baseMd5 ? 'OK' : '!!! 还原失败'}`);
      lock.release();
      if (back !== baseMd5) { console.error('还原失败，中止'); break; }
    }
  } finally {
    fs.copyFileSync(BAK, ABS);
    const final = md5(ABS);
    console.log(`\n最终 md5 = ${final}  ${final === baseMd5 ? 'OK（回到基线）' : '!!! 停在变异态'}`);
    lock.release(); // 幂等：已被上面释放过也无妨
  }

  console.log('\n=== 汇总 ===');
  for (const r of results) console.log(`${r.ok ? 'OK ' : '!! '} ${r.name}\n     期望 ${r.expect} / 实际 ${r.actual}  ${r.failed && r.failed.length ? '失败用例: ' + r.failed.join(',') : ''}`);
  fs.writeFileSync(path.join(ROOT, 'tools/qa-mutate/r5-result.json'), JSON.stringify({ baseMd5, results }, null, 2));
  lock.printAttributionNote();
}

main();
