#!/usr/bin/env node
/**
 * 交付包构建器 —— 按《打包与版本管理规范》§2.3 生成 zing-ccr-platform-v<版本>.zip
 *
 * 设计取向：宁可拒绝出包，也不出一份「装不上」的包。
 * 每一步都做校验，任何一项不过就退出码 1，不产生半成品。
 *
 * 用法：
 *   node tools/pack.js                    # 出包（要求已定版，即无 -SNAPSHOT）
 *   node tools/pack.js --dev              # 开发期试打包（允许 -SNAPSHOT，产物名带 -dev）
 *   node tools/pack.js --skip-tests       # 跳过单测（仅用于反复调试打包流程）
 *   node tools/pack.js --no-build         # 复用已有的 target/app.jar
 *   node tools/pack.js --out=<目录>       # 指定输出目录（默认 dist/）
 *
 * 关于「一键执行」：包根的 install.sh 被复制为 setup.sh，
 * 现场只要 `bash setup.sh --env=ccr-install.conf` 一条命令。
 */

'use strict';

const fs = require('fs');
const path = require('path');
const cp = require('child_process');
const crypto = require('crypto');

const ROOT = path.resolve(__dirname, '..');

// ---------- 命令行 ----------
const argv = process.argv.slice(2);
const opt = {
  dev: argv.includes('--dev'),
  skipTests: argv.includes('--skip-tests'),
  noBuild: argv.includes('--no-build'),
  outDir: (argv.find((a) => a.startsWith('--out=')) || '').slice(6) || 'dist',
};

// ---------- 输出 ----------
const C = {
  reset: '\x1b[0m', dim: '\x1b[2m', bold: '\x1b[1m',
  green: '\x1b[32m', yellow: '\x1b[33m', red: '\x1b[31m',
};
const step = (s) => console.log(`\n${C.bold}== ${s}${C.reset}`);
const info = (s) => console.log(`  ${s}`);
const ok = (s) => console.log(`  ${C.green}[完成]${C.reset} ${s}`);
const warn = (s) => console.log(`  ${C.yellow}[注意]${C.reset} ${s}`);
const fail = (s) => { console.error(`  ${C.red}[失败]${C.reset} ${s}`); };

let failures = 0;
function die(msg, hint) {
  fail(msg);
  if (hint) console.error(`         ${hint}`);
  console.error(`\n${C.red}出包中止。${C.reset}\n`);
  process.exit(1);
}

// ---------- 最小 ZIP 写入器（UTF-8 文件名）----------
// 为什么不用 `jar cfM`：
//   实测它把中文文档名压成乱码（`DBA作业单-观测全量装载.md` → `DBA??ҵ??-???`），
//   zip 条目默认按机器本地代码页写入，不设 EFS(bit 11) 标志位时解压端按 CP437 解释，
//   于是院方打开包看到的是一堆问号文件名。
// 也不用 PowerShell Compress-Archive：它按系统区域设置写条目名，同样会坏，
// 且本机 bash 无 zip 命令，出包环境不能假定有这个工具。
// 所以直接写 ZIP 结构：signature + 本地文件头 + deflate 数据 + 中央目录 + EOCD。
// 关键只有一件事：通用标志位 bit 11 = 1（UTF-8），文件名用 UTF-8 编码写入。
const zlib = require('zlib');

function dosTime(d) {
  // DOS 时间：秒精度 2 秒，年份自 1980
  const time = ((d.getHours() & 0x1f) << 11) | ((d.getMinutes() & 0x3f) << 5) | ((d.getSeconds() >> 1) & 0x1f);
  const date = (((d.getFullYear() - 1980) & 0x7f) << 9) | ((d.getMonth() + 1) << 5) | (d.getDate() & 0x1f);
  return { time, date };
}

function writeZip(zipPath, baseDir, topName) {
  const entries = [];   // { name, isDir, data, crc, comp, method, offset, mtime }

  // 收集：显式压入顶层目录（这样解压即得 <topName>/）
  const now = new Date();
  function addDir(relPath) {
    entries.push({
      name: relPath.replace(/\\/g, '/') + '/',
      isDir: true, data: Buffer.alloc(0),
      comp: Buffer.alloc(0), method: 0,
      crc: 0, mtime: now,
    });
  }
  function walk(absDir, relDir) {
    addDir(relDir);
    for (const e of fs.readdirSync(absDir, { withFileTypes: true }).sort((a, b) => a.name.localeCompare(b.name))) {
      const abs = path.join(absDir, e.name);
      const rel = path.posix.join(relDir, e.name);
      if (e.isDirectory()) walk(abs, rel);
      else if (e.isFile()) {
        const data = fs.readFileSync(abs);
        const crc = crc32(data);
        const comp = zlib.deflateRawSync(data, { level: 9 });
        entries.push({
          name: rel, isDir: false, data,
          comp, method: 8,       // 8 = deflate
          crc, mtime: fs.statSync(abs).mtime,
        });
      }
    }
  }
  walk(baseDir, topName);

  const chunks = [];
  let offset = 0;
  for (const en of entries) {
    en.offset = offset;
    const { time, date } = dosTime(en.mtime);
    const nameBuf = Buffer.from(en.name, 'utf8');
    const nameLen = nameBuf.length;

    // 本地文件头固定 30 字节 + 名称
    const lfh = Buffer.alloc(30);
    lfh.writeUInt32LE(0x04034b50, 0);       // local file header signature
    lfh.writeUInt16LE(20, 4);                // version needed
    // bit 11 (0x0800) = UTF-8 文件名；bit 0 不设（不加密）
    lfh.writeUInt16LE(0x0800, 6);
    lfh.writeUInt16LE(en.method, 8);
    lfh.writeUInt16LE(time, 10);
    lfh.writeUInt16LE(date, 12);
    lfh.writeUInt32LE(en.crc, 14);
    lfh.writeUInt32LE(en.comp.length, 18);
    lfh.writeUInt32LE(en.data.length, 22);
    lfh.writeUInt16LE(nameLen, 26);
    lfh.writeUInt16LE(0, 28);                // extra len

    chunks.push(lfh, nameBuf, en.comp);
    offset += 30 + nameLen + en.comp.length;
  }

  // 中央目录
  const cdStart = offset;
  const cdChunks = [];
  for (const en of entries) {
    const { time, date } = dosTime(en.mtime);
    const nameBuf = Buffer.from(en.name, 'utf8');
    const cdh = Buffer.alloc(46);
    cdh.writeUInt32LE(0x02014b50, 0);        // central directory signature
    cdh.writeUInt16LE(20, 4);                // version made by
    cdh.writeUInt16LE(20, 6);                // version needed
    cdh.writeUInt16LE(0x0800, 8);            // ⚠️ UTF-8 标志位
    cdh.writeUInt16LE(en.method, 10);
    cdh.writeUInt16LE(time, 12);
    cdh.writeUInt16LE(date, 14);
    cdh.writeUInt32LE(en.crc, 16);
    cdh.writeUInt32LE(en.comp.length, 20);
    cdh.writeUInt32LE(en.data.length, 24);
    cdh.writeUInt16LE(nameBuf.length, 28);
    cdh.writeUInt16LE(0, 30);                // extra len
    cdh.writeUInt16LE(0, 32);                // comment len
    cdh.writeUInt16LE(0, 34);                // disk number
    cdh.writeUInt16LE(0, 36);                // internal attrs
    // 外部属性：文件 0644 / 目录 0755（unix 权限在低 16 位，高 16 位是 unix 模式）
    // ⚠️ 必须先 >>> 0：JS 的 << 按有符号 32 位算，0o100644 << 16 会溢出成负数，
    //    writeUInt32LE 直接抛 ERR_OUT_OF_RANGE。
    const mode = en.isDir ? 0o040755 : 0o100644;
    const extAttr = (((mode << 16) >>> 0) | (en.isDir ? 0x10 : 0)) >>> 0;
    cdh.writeUInt32LE(extAttr, 38);
    cdh.writeUInt32LE(en.offset, 42);
    cdChunks.push(cdh, nameBuf);
    offset += 46 + nameBuf.length;
  }

  const cdSize = offset - cdStart;
  // 结束记录
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  eocd.writeUInt16LE(0, 4);
  eocd.writeUInt16LE(0, 6);
  eocd.writeUInt16LE(entries.length, 8);
  eocd.writeUInt16LE(entries.length, 10);
  eocd.writeUInt32LE(cdSize, 12);
  eocd.writeUInt32LE(cdStart, 16);
  eocd.writeUInt16LE(0, 20);

  fs.writeFileSync(zipPath, Buffer.concat([...chunks, ...cdChunks, eocd]));
  return entries.length;
}

// CRC-32（ZIP 必需）
const crcTable = (() => {
  const t = new Int32Array(256);
  for (let i = 0; i < 256; i++) {
    let c = i;
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    t[i] = c;
  }
  return t;
})();
function crc32(buf) {
  let c = -1;
  for (let i = 0; i < buf.length; i++) c = crcTable[(c ^ buf[i]) & 0xff] ^ (c >>> 8);
  return (c ^ -1) >>> 0;
}

// ---------- 小工具 ----------
function sh(cmd, opts = {}) {
  return cp.execSync(cmd, { cwd: ROOT, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], ...opts });
}

// jar/javac 不一定在 PATH 里，必须自己找。
// ⚠️ 不能用 `command -v`：那是 bash 内建命令，而 execSync 在 Windows 上走 cmd.exe，
//    它会直接报「不是内部或外部命令」——本机实测就是因此找不到明明存在的 javac。
//    改为「遍历 PATH 目录 + 试 .exe 后缀」，跨平台且不依赖任何 shell。
function whichSync(name) {
  const exts = process.platform === 'win32' ? ['.exe', '.cmd', '.bat', ''] : ['', '.exe'];
  const dirs = [];
  if (process.env.JAVA_HOME) dirs.push(path.join(process.env.JAVA_HOME, 'bin'));
  for (const d of (process.env.PATH || '').split(path.delimiter)) {
    if (d) dirs.push(d);
  }
  // Windows 上 Git 自带的 bash 通常不在 PATH（实测本机就是），
  // 但校验包内脚本语法需要它。补几个常见安装位置，找不到仍降级为警告。
  if (process.platform === 'win32' && name === 'bash') {
    for (const base of [
      'C:\\Program Files\\Git\\bin',
      'C:\\Program Files\\Git\\usr\\bin',
      'C:\\Program Files (x86)\\Git\\bin',
      'D:\\work\\app\\Git\\bin',
    ]) dirs.push(base);
  }
  for (const d of dirs) {
    for (const ext of exts) {
      const p = path.join(d, name + ext);
      try {
        if (fs.existsSync(p) && fs.statSync(p).isFile()) return p;
      } catch { /* 单个目录不可读就跳过 */ }
    }
  }
  return '';
}
const findTool = whichSync;
function trySh(cmd) {
  try { return { ok: true, out: sh(cmd, { stdio: 'pipe' }) }; }
  catch (e) { return { ok: false, out: `${e.stdout || ''}${e.stderr || ''}` }; }
}
function sha256(file) {
  return crypto.createHash('sha256').update(fs.readFileSync(file)).digest('hex');
}
function sizeMB(file) {
  return (fs.statSync(file).size / (1024 * 1024)).toFixed(1) + ' MB';
}
function copyFile(src, dst) {
  fs.mkdirSync(path.dirname(dst), { recursive: true });
  fs.copyFileSync(src, dst);
}
function copyDir(src, dst, filter) {
  fs.mkdirSync(dst, { recursive: true });
  for (const e of fs.readdirSync(src, { withFileTypes: true })) {
    const s = path.join(src, e.name);
    const d = path.join(dst, e.name);
    if (filter && !filter(s, e)) continue;
    if (e.isDirectory()) copyDir(s, d, filter);
    else if (e.isFile()) copyFile(s, d);
  }
}

// ---------- 1) 版本闸门 ----------
step('1/9 版本闸门（《打包与版本管理规范》§3.3）');
const verCheck = trySh(`node tools/check-version.js ${opt.dev ? '' : '--release'}`);
if (!verCheck.ok) {
  // 开发期打包是允许 -SNAPSHOT 的，但正式出包绝不允许
  if (!opt.dev) {
    console.error(verCheck.out);
    die('版本一致性检查未通过（正式出包禁止 -SNAPSHOT）',
        '先定版：把 pom.xml 的 1.0.0-SNAPSHOT 改成 1.0.0，再出包。');
  }
  warn('开发期模式：忽略版本闸门的 -SNAPSHOT 限制');
}
const pomVer = sh(`node tools/check-version.js --print-version`).trim();
const baseVer = pomVer.replace(/-SNAPSHOT$/, '');
info(`pom 版本 = ${pomVer}`);
info(`交付版本 = v${baseVer}${opt.dev ? '（开发期包）' : ''}`);

// ---------- 2) 仓库门禁 ----------
step('2/9 仓库门禁（命名 / 行尾 / 涉密）');
const gate = trySh('node tools/check-all.js');
if (!gate.ok) {
  console.error(gate.out);
  die('仓库门禁未通过，拒绝出包',
      '门禁不过的包不许交付：它意味着命名或行尾或涉密已有已知问题。');
}
const gateSummary = gate.out.split('\n').filter((l) => l.includes('结果：')).pop() || '';
info(gateSummary.trim());

// ---------- 3) 构建 jar ----------
step('3/9 构建后端产物');
const jarPath = path.join(ROOT, 'target', 'app.jar');
if (opt.noBuild) {
  if (!fs.existsSync(jarPath)) die('--no-build 但 target/app.jar 不存在');
  info(`复用已有 ${sizeMB(jarPath)}`);
} else {
  const mvnArgs = `clean package -DskipTests=${opt.skipTests ? 'true' : 'false'} -Dfile.encoding=UTF-8`;
  info(`mvn -o ${mvnArgs}（离线模式，不联网拉依赖）`);
  const r = trySh(`mvn -o ${mvnArgs}`);
  if (!r.ok) {
    console.error(r.out.split('\n').slice(-40).join('\n'));
    die('Maven 构建失败');
  }
  if (!fs.existsSync(jarPath)) die('构建后仍找不到 target/app.jar');
  ok(`target/app.jar = ${sizeMB(jarPath)}`);
}
// jar 完整性：必须含两个驱动，否则现场的 JDBC 兜底通道会失效。
// 这里直接扫 zip 中央目录的原始字节找条目名，不依赖 jar 命令是否在 PATH —— 
// 出包机器上缺一个工具就整包出不来，是很容易踩的坑。
const jarBytes = fs.readFileSync(jarPath);
for (const drv of ['BOOT-INF/lib/mariadb-java-client', 'BOOT-INF/lib/DmJdbcDriver']) {
  if (!jarBytes.includes(Buffer.from(drv))) {
    die(`app.jar 内缺少驱动：${drv}`,
        'JDBC 通道（无本机客户端时的兜底）依赖包内驱动，缺了现场就装不上。');
  }
}
ok('jar 内两种方言驱动齐全（mariadb / dm）');

// ---------- 4) 编译 DbInit（JDBC 兜底通道）----------
step('4/9 编译 JDBC 兜底工具 DbInit');
// ⚠️ 这一步是必需的：.gitignore 用 *.class 与 tools/db-init-classes/ 两条规则
// 把编译产物排除了，所以按 git 内容打的包里不会有 class。
// 现场若只有 JRE（无 javac）就没有任何可用通道，装机会直接失败在「无通道」。
const dbInitSrc = path.join(ROOT, 'tools', 'db-init', 'DbInit.java');
if (!fs.existsSync(dbInitSrc)) die('缺少 tools/db-init/DbInit.java');
const dbInitOut = path.join(ROOT, 'target', 'db-init-classes');
fs.mkdirSync(dbInitOut, { recursive: true });
const JAVAC = findTool('javac');
if (!JAVAC) {
  die('找不到 javac，无法编译 DbInit',
      '本机需要 JDK（javac），只装 JRE 无法出包；也可设 JAVA_HOME 指向 JDK。');
}
const javac = trySh(`"${JAVAC}" -encoding UTF-8 -d "${dbInitOut}" "${dbInitSrc}"`);
if (!javac.ok) {
  console.error(javac.out);
  die('DbInit.java 编译失败');
}
if (!fs.existsSync(path.join(dbInitOut, 'DbInit.class'))) die('编译后找不到 DbInit.class');
ok('DbInit.class 已编译（将随包分发，现场无 javac 也能用）');

// ---------- 5) 组织包内容 ----------
step('5/9 组织包内容（规范 §2.3 结构）');
const PKG_NAME = opt.dev
  ? `zing-ccr-platform-v${baseVer}-dev`
  : `zing-ccr-platform-v${baseVer}`;
const stageRoot = path.join(ROOT, 'target', 'stage');
const stageDir = path.join(stageRoot, PKG_NAME);
fs.rmSync(stageRoot, { recursive: true, force: true });
fs.mkdirSync(stageDir, { recursive: true });

// 5.1 jar 只放一份，用规范 §2.3 要求的带版本号命名。
//     原来同时复制 app.jar + 带版本号 jar，实测把包从 26 MB 撑到 52.5 MB ——
//     同一份 29 MB jar 存两遍，对现场毫无用处。
//     install.sh 已同步支持带版本号的文件名（见 _has_pkg_jar 与 JAR 解析段），
//     两者必须一起改，否则包能打出来但装不上。
const jarVersioned = `zing-ccr-platform-v${baseVer}.jar`;
copyFile(jarPath, path.join(stageDir, 'app', jarVersioned));
info(`app/${jarVersioned}（规范 §2.3 命名，install.sh 已支持此文件名）`);

// 5.2 SQL（两套方言都要，现场按 DB_DIALECT 选）
for (const dialect of ['mysql', 'dm']) {
  const src = path.join(ROOT, 'deploy', 'sql', dialect);
  if (!fs.existsSync(src)) die(`缺少 SQL 目录 deploy/sql/${dialect}`);
  copyDir(src, path.join(stageDir, 'sql', dialect), (p, e) =>
    e.isFile() && p.endsWith('.sql'));
  const n = fs.readdirSync(path.join(stageDir, 'sql', dialect)).length;
  info(`sql/${dialect}/  ${n} 份（含 013_sys_user 初始管理员）`);
}

// 5.3 配置样例（占位符版，不含真实地址口令）
const cfgDir = path.join(stageDir, 'config');
fs.mkdirSync(cfgDir, { recursive: true });
for (const f of ['application.example.yml', 'application.b-dm.example.yml']) {
  const src = path.join(ROOT, 'deploy', f);
  if (fs.existsSync(src)) copyFile(src, path.join(cfgDir, f));
  else warn(`缺少配置样例 deploy/${f}（不阻断，但包里少一份参考）`);
}

// 5.4 部署脚本：install.sh 放包根（规范 §2.3 未列，但「一键执行」必需）
//     ⚠️ 绝不复制 config/application.yml 与 conf/ccr.env：
//     本机这两个文件含真实院内库地址与口令、以及真实脱敏密钥，是凭据。
for (const f of ['install.sh', 'run.sh', 'entrypoint.sh', 'Dockerfile']) {
  const src = path.join(ROOT, 'deploy', f);
  if (!fs.existsSync(src)) { warn(`缺少 deploy/${f}`); continue; }
  copyFile(src, path.join(stageDir, 'deploy', f));
}
copyFile(path.join(ROOT, 'deploy', 'install.sh'), path.join(stageDir, 'install.sh'));

// 5.5 tools/db-init：java 源码 + 预编译 class + 两个离线校验脚本
const toolsDst = path.join(stageDir, 'tools', 'db-init');
copyFile(dbInitSrc, path.join(toolsDst, 'DbInit.java'));
copyFile(path.join(dbInitOut, 'DbInit.class'), path.join(toolsDst, 'DbInit.class'));
// install.sh 也可能去 tools/db-init-classes 找；同时放一份，两个判据都满足
copyFile(path.join(dbInitOut, 'DbInit.class'),
         path.join(stageDir, 'tools', 'db-init-classes', 'DbInit.class'));
info('tools/db-init/DbInit.class（预编译，无需现场 javac）');

// 5.6 文档
const docsDst = path.join(stageDir, 'docs');
fs.mkdirSync(docsDst, { recursive: true });
const docFiles = [
  ['deploy/README.md', 'README.md'],
  ['deploy/装机作业单-A院.md', '装机作业单-A院.md'],
  ['deploy/装机作业单-B院.md', '装机作业单-B院.md'],
  ['deploy/DBA作业单-观测全量装载.md', 'DBA作业单-观测全量装载.md'],
  ['deploy/T1.1执行记录模板.md', 'T1.1执行记录模板.md'],
  ['docs/打包与版本管理规范.md', '打包与版本管理规范.md'],
];
for (const [src, name] of docFiles) {
  const s = path.join(ROOT, src);
  if (fs.existsSync(s)) copyFile(s, path.join(docsDst, name));
  else warn(`缺少文档 ${src}`);
}

// 5.7 一键安装参数文件模板（现场填空即可，不用敲一长串环境变量）
const ansTmpl = `# CCR 一键安装参数文件
# 用法：填好后执行 bash setup.sh --env=ccr-install.conf
# ⚠️ 本文件含口令，权限设为 600：chmod 600 ccr-install.conf

# ---- 方言：A 院 MariaDB 填 mysql，B 院达梦填 dm ----
DB_DIALECT=mysql

# ---- 三库地址（同一实例时只改库名部分）----
ICU_URL=jdbc:mariadb://<HOST>:<PORT>/zing_icu_db_prod?useSsl=false
DOC_URL=jdbc:mariadb://<HOST>:<PORT>/zing_doctor_db_prod?useSsl=false
RESEARCH_URL=jdbc:mariadb://<HOST>:<PORT>/zing_ccr_db_prod?useSsl=false

# ---- 库名（单库方案：四层共用 RESEARCH 这一个库）----
ICU_SCHEMA=zing_icu_db_prod
DOC_SCHEMA=zing_doctor_db_prod

# ---- 账号与口令 ----
ICU_USER=
ICU_PWD=
DOC_USER=
DOC_PWD=
RESEARCH_USER=
RESEARCH_PWD=

# ---- 部署形态：三库同机 colocated；分机 separated ----
DEPLOY_MODE=colocated

# ---- LIS 三项编码（A 院 502227/502330/502338；B 院 200050/100010/100210）----
# 三项必须一起换；只改其中一两项会生成跨院混搭编码，抽到 0 行的项不报错
LIS_PLT_CODE=502227
LIS_BIL_CODE=502330
LIS_CRT_CODE=502338

# ---- 观测取数口径：没有这个开关 ----
# 5 张模块表统一取 _record（本身就是当前值，带唯一键），_history 缺 item_unit /
# del_flag 且不是全量，详见 docs/开发任务清单.md 的 T3.1。
# 早期版本这里有一个 OBSERVE_SOURCE=history-dedup，已随代码删除；
# 脚本不再认它，填了也只会被 Spring 静默忽略，徒增误解。
`;
fs.writeFileSync(path.join(stageDir, 'ccr-install.conf.example'), ansTmpl, 'utf8');

// 5.8 一键执行入口 setup.sh：
//     它不是 install.sh 的复制品，而是「固定了行为」的包装：
//     现场打一条命令就走完整流程，避免记参数顺序。
const setupSh = `#!/usr/bin/env bash
# CCR 一键安装入口 —— 由打包流程生成，请勿手工编辑安装脚本本身。
#
# 用法（在解压后的目录里执行）：
#   bash setup.sh                              # 全自动（需先填 ccr-install.conf）
#   bash setup.sh --env=ccr-install.conf       # 显式指定参数文件
#   bash setup.sh --no-start                   # 只备库与配置，不启动服务
#   bash setup.sh --skip-db                     # 库已由 DBA 建好，只起服务
#
# 有参数文件时自动带上；没有就按环境变量走（并给出提示）。
set -e
cd "$(dirname "\${BASH_SOURCE[0]}")"

CONF=""
for a in "$@"; do
  case "$a" in
    --env=*) CONF="\${a#--env=}" ;;
    --help|-h) sed -n '2,20p' "$0"; exit 0 ;;
  esac
done

if [ -z "$CONF" ] && [ -f ./ccr-install.conf ]; then
  CONF=./ccr-install.conf
fi
if [ -z "$CONF" ]; then
  echo "  [注意] 未找到 ccr-install.conf，将按环境变量安装。"
  echo "         推荐先复制模板并填写：cp ccr-install.conf.example ccr-install.conf"
fi

if [ -n "$CONF" ]; then
  # 不在这里 source：install.sh 自己会 source 并做权限检查，
  # 避免「两处都 source」导致同一份口令被解析两遍、行为不一致。
  exec bash ./install.sh --env="$CONF" "$@" 
fi
exec bash ./install.sh "$@"
`;
fs.writeFileSync(path.join(stageDir, 'setup.sh'), setupSh, 'utf8');
ok('已生成 setup.sh 与 ccr-install.conf.example');

// ---------- 6) 包内自检 ----------
step('6/9 包内自检（缺任何一项都会让现场装不上）');
const required = [
  'install.sh', 'setup.sh', 'ccr-install.conf.example',
  `app/${jarVersioned}`,
  'sql/mysql/001_schemas.sql', 'sql/dm/001_schemas.sql',
  'tools/db-init/DbInit.class',
];
let missing = [];
for (const r of required) {
  if (!fs.existsSync(path.join(stageDir, r))) missing.push(r);
}
if (missing.length) die(`包内缺少必需文件: ${missing.join(', ')}`);

// SQL 清单：两套方言都必须 13 份，少一份就会静默少表
// ⚠️ 这份清单与 install.sh 的 SQL_FILES / KEY_TABLES 必须保持一致。
//    三个清单各自独立硬编码是刻意的（各自服务于不同校验目的），
//    但因此新增脚本时三处都要改，漏一处就会出现「能打包但装不全」。
for (const dialect of ['mysql', 'dm']) {
  const dir = path.join(stageDir, 'sql', dialect);
  const files = fs.readdirSync(dir).filter((f) => f.endsWith('.sql')).sort();
  const expected = [
    '001_schemas.sql', '002_p1_identity.sql', '003_etl_queue.sql', '004_p1_dims.sql',
    '005_p2_facts.sql', '006_p3_derived.sql', '007_stg_events.sql',
    '008_stg_pipeline_lab.sql', '009_stg_advice_tube_patient.sql',
    '010_stg_score.sql', '011_etl_checkpoint.sql', '012_table_stat.sql',
    '013_sys_user.sql', '014_fact_revision.sql',
  ];
  const miss = expected.filter((f) => !files.includes(f));
  if (miss.length) die(`sql/${dialect} 缺脚本: ${miss.join(', ')}`);
  const extra = files.filter((f) => !expected.includes(f));
  if (extra.length) warn(`sql/${dialect} 有未登记脚本: ${extra.join(', ')}`);
  info(`sql/${dialect}: ${expected.length} 份齐全`);
}

// 绝不能进包的东西：真实配置与密钥
const poison = [
  'config/application.yml', 'conf/ccr.env', '.env',
  'config/application-prod.yml',
];
for (const p of poison) {
  if (fs.existsSync(path.join(stageDir, p))) {
    die(`包内含敏感文件 ${p}`, '交付包里绝不能有真实库地址/口令/脱敏密钥。');
  }
}
ok('包内无真实配置与密钥（已确认不含 config/application.yml、conf/ccr.env）');

// 达梦占位符必须原样保留（由 install.sh 在执行时替换成实际账号）
const dm001 = fs.readFileSync(path.join(stageDir, 'sql/dm/001_schemas.sql'), 'utf8');
if (!dm001.includes('<RESEARCH_RW_USER>')) {
  warn('sql/dm/001_schemas.sql 里没有 <RESEARCH_RW_USER> 占位符，请确认脚本未被误改');
}

// ---------- 7) VERSION.txt ----------
step('7/9 生成 VERSION.txt');
let gitCommit = 'no-git';
const gitTry = trySh('git rev-parse --short HEAD');
if (gitTry.ok) gitCommit = gitTry.out.trim();

const jarSha = sha256(path.join(stageDir, 'app', jarVersioned));
const versionTxt = [
  'product      = zing-ccr-platform',
  `version      = ${opt.dev ? pomVer : baseVer}`,
  `build_time   = ${new Date().toISOString()}`,
  `build_host   = ${require('os').hostname()}`,
  `built_by     = ${process.env.USERNAME || process.env.USER || 'unknown'}`,
  `java_version = ${(trySh('java -version').out.split('\n')[0] || '').replace(/"/g, '').trim()}`,
  `pom_version  = ${pomVer}`,
  `jar_sha256   = ${jarSha}`,
  `image_sha256 = ${opt.noBuild ? 'not-included' : 'not-included'}`,
  `git_commit   = ${gitCommit}`,
  `notes        = ${opt.dev ? '开发期试打包，不可交付' : '含 sql/mysql 与 sql/dm 两套方言初始化脚本；安装用 setup.sh'}`,
  '',
].join('\n');
fs.writeFileSync(path.join(stageDir, 'VERSION.txt'), versionTxt, 'utf8');
info(`jar sha256 = ${jarSha.slice(0, 16)}...`);

// ---------- 7.5) 逐文件摘要（必须在压缩之前）----------
// ⚠️ 顺序很关键：sha256.txt 要进包，就必须在压缩前写好。
//    原来放在压缩后，结果包里根本没有这个文件 —— 规范 §2.3 明确要求它在包内。
const shaList = [];
(function walk(dir) {
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, e.name);
    if (e.isDirectory()) walk(p);
    else if (e.isFile()) {
      shaList.push(`${sha256(p)}  ${path.relative(stageDir, p).replace(/\\/g, '/')}`);
    }
  }
})(stageDir);
fs.writeFileSync(path.join(stageDir, 'sha256.txt'), shaList.join('\n') + '\n', 'utf8');
info(`sha256.txt 已生成（${shaList.length} 个文件）`);

// ---------- 8) 打 zip ----------
step('8/9 压缩为 zip');const outDir = path.resolve(ROOT, opt.outDir);
fs.mkdirSync(outDir, { recursive: true });
const zipPath = path.join(outDir, `${PKG_NAME}.zip`);
fs.rmSync(zipPath, { force: true });

// 用自写的 writeZip：唯一能保证中文文件名不乱码的方式（见函数上方注释）。
const entryCount = writeZip(zipPath, stageDir, PKG_NAME);
if (!fs.existsSync(zipPath)) die('压缩失败：未见产物');
ok(`已生成 ${path.relative(ROOT, zipPath)}（${sizeMB(zipPath)}，${entryCount} 个条目）`);

// ---------- 9) 终验：解压后能跑 ----------
step('9/9 终验（解回临时目录，确认解压后的包与打包前一致）');
// 真正的风险是「压缩过程把文件弄丢或改名」——stage 目录是对的，
// 不代表 zip 解出来还对（中文名、目录层级都可能在这步出问题）。
// 所以必须真解一次，验证关键文件确实在解压结果里。
const verifyDir = path.join(ROOT, 'target', 'verify');
fs.rmSync(verifyDir, { recursive: true, force: true });
fs.mkdirSync(verifyDir, { recursive: true });
// 用自己的读取器解压：这样校验的就是「院方拿到包时看到的内容」。
// 若换成外部工具解压，「打包端乱码但解压端正常」这类不一致就查不出来。
let restored;
try {
  const eocdPos = (() => {
    const b = fs.readFileSync(zipPath);
    for (let i = b.length - 22; i >= 0; i--) {
      if (b.readUInt32LE(i) === 0x06054b50) return { buf: b, pos: i };
    }
    return null;
  })();
  if (!eocdPos) throw new Error('不是合法 zip（找不到 EOCD）');
  const buf = eocdPos.buf;
  const total = buf.readUInt16LE(eocdPos.pos + 10);
  let p = buf.readUInt32LE(eocdPos.pos + 16);   // 中央目录起始偏移
  for (let i = 0; i < total; i++) {
    if (buf.readUInt32LE(p) !== 0x02014b50) throw new Error('中央目录损坏');
    const method = buf.readUInt16LE(p + 10);
    const compSize = buf.readUInt32LE(p + 20);
    const nameLen = buf.readUInt16LE(p + 28);
    const extraLen = buf.readUInt16LE(p + 30);
    const commentLen = buf.readUInt16LE(p + 32);
    const localOff = buf.readUInt32LE(p + 42);
    // 条目名按 UTF-8 读（我们写入时已置 bit 11）
    const name = buf.slice(p + 46, p + 46 + nameLen).toString('utf8');
    // 从本地文件头取数据
    const lNameLen = buf.readUInt16LE(localOff + 26);
    const lExtraLen = buf.readUInt16LE(localOff + 28);
    const dataStart = localOff + 30 + lNameLen + lExtraLen;
    const raw = buf.slice(dataStart, dataStart + compSize);
    const out = method === 0 ? raw : zlib.inflateRawSync(raw);
    const dest = path.join(verifyDir, name);
    if (name.endsWith('/')) {
      fs.mkdirSync(dest, { recursive: true });
    } else {
      fs.mkdirSync(path.dirname(dest), { recursive: true });
      fs.writeFileSync(dest, out);
    }
    p += 46 + nameLen + extraLen + commentLen;
  }
  restored = path.join(verifyDir, PKG_NAME);
} catch (err) {
  die(`zip 解压校验失败：${err.message}`, '解压失败的包，现场一定装不上。');
}
const mustExist = [
  'install.sh', 'setup.sh', 'VERSION.txt', 'sha256.txt',
  `app/${jarVersioned}`, 'sql/mysql/001_schemas.sql', 'sql/dm/013_sys_user.sql',
  'tools/db-init/DbInit.class', 'ccr-install.conf.example',
];
const lostInZip = mustExist.filter((r) => !fs.existsSync(path.join(restored, r)));
if (lostInZip.length) die(`解压后缺少文件: ${lostInZip.join(', ')}`);
// 中文文件名是这一层的独立风险：compression 对非 ASCII 名可能改名
const cnDoc = fs.readdirSync(path.join(restored, 'docs')).filter((f) => /[\u4e00-\u9fa5]/.test(f));
if (cnDoc.length === 0) {
  warn('解压后 docs/ 内未发现中文文件名，可能被改名，请人工确认');
} else {
  info(`解压后中文文档名正常: ${cnDoc.length} 个`);
}
ok(`解压校验通过（${mustExist.length} 个关键文件在位）`);

const innerInstall = path.join(restored, 'install.sh');
if (!fs.existsSync(innerInstall)) die('包内 install.sh 丢失');

// bash -n 检查包内两个脚本语法（这是唯一能在无库环境自动验证的东西）
// ⚠️ 必须检查「解压出来的」那份，不是打包前 stage 里的：
// 要验证的是交付到现场后真正被执行的文件。
// ⚠️ 出包机不一定有 bash 在 PATH（Windows 上通常没有），找不到就降级为警告：
//    这是出包机的环境限制，不该阻断打包 —— 现场 Linux 一定有 bash。
const BASH = findTool('bash');
if (!BASH) {
  warn('本机 PATH 无 bash，跳过脚本语法检查');
  warn('  这不阻碍出包（Linux 现场必有 bash），但请在 Linux 上复跑一次 node tools/pack.js 确认');
} else {
  for (const s of ['install.sh', 'setup.sh']) {
    const p = path.join(restored, s);
    const r = trySh(`"${BASH}" -n "${p}"`);
    if (!r.ok) { console.error(r.out); die(`包内 ${s} 语法检查失败`); }
  }
  ok('包内 install.sh / setup.sh 语法通过');
}

// 包外同名 .sha256：交付时随包给院方，一行命令即可验完整性
fs.writeFileSync(`${zipPath}.sha256`,
  `${sha256(zipPath)}  ${PKG_NAME}.zip\n`, 'utf8');

// ---------- 汇总 ----------
console.log(`\n${C.bold}${'='.repeat(64)}${C.reset}`);
ok(`交付包: ${path.relative(ROOT, zipPath)}`);
ok(`校验值: ${path.relative(ROOT, zipPath)}.sha256`);
console.log(`\n  包内顶层: ${PKG_NAME}/`);
console.log(`  现场安装: 解压后 cd ${PKG_NAME} && bash setup.sh --env=ccr-install.conf`);
console.log(`  完整性:   sha256sum -c ${PKG_NAME}.zip.sha256`);
if (opt.dev) console.log(`\n  ${C.yellow}[注意] 这是开发期包（含 -SNAPSHOT），不可交付院方。${C.reset}`);
console.log(`${C.bold}${'='.repeat(64)}${C.reset}\n`);
