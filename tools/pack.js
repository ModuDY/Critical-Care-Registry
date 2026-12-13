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
 *   node tools/pack.js --no-image         # 不出镜像（仅当确认只做宿主机直连部署）
 *   node tools/pack.js --out=<目录>       # 指定输出目录（默认 dist/）
 *   node tools/pack.js --check-jar        # 只校验 target/app.jar 完整性，不发包
 *
 * ⚠️ 默认会 docker build + docker save 把镜像打进包（规范 §3.3）。
 *    容器模式是默认部署方式，缺 image/*.tar 的包到现场必然卡住。
 *    打包机没有 docker 时**拒绝出包**，不做静默降级。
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
        // 大文件（镜像 tar）走 STORE 不压缩，两个原因：
        //   ① docker save 的 tar 里是已压缩的 layer，deflate 几乎压不动，
        //      level 9 只是白烧几分钟 CPU；实测 500MB 级别的 tar 甚至可能压后更大。
        //   ② writeZip 在内存里同时持有「原文 + 压缩结果」，一个大镜像会直接吃掉数 GB。
        // 阈值取 32MB：普通文档/脚本都远小于它，仍走 deflate 保持包体积。
        const big = data.length >= 32 * 1024 * 1024;
        const comp = big ? data : zlib.deflateRawSync(data, { level: 9 });
        entries.push({
          name: rel, isDir: false, data,
          comp, method: big ? 0 : 8,   // 0 = store, 8 = deflate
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

// ---------- jar（zip）结构读取 ----------
// 为什么自己解析中央目录，而不调 jar/unzip：
//   出包机上少一个命令就整包出不来，而本机已经踩过（无 zip 命令）。
//   另外「raw 字节 includes() 找某个字符串」只能回答「有没有」，
//   答不了「BOOT-INF/classes 下有几个条目」—— 而那正是
//   一次真实事故的判据（377 个条目、启动 NoClassDefFoundError）。
//
// 只解析中央目录（EOCD → 条目名 + 本地头偏移 + 压缩方法 + 压缩后长度），
// 需要读内容时再按本地头定位并 inflate。
// 校验报错时用「相对仓库根的路径」指认产物，别把 thin-test.jar 说成 app.jar。
let JAR_LABEL = 'target/app.jar';
const ZIP_EOCD_SIG = 0x06054b50;
const ZIP_CEN_SIG = 0x02014b50;
const ZIP_LOC_SIG = 0x04034b50;

/**
 * 找到 EOCD（中央目录结束记录）。
 *
 * <p>EOCD 在文件末尾，但后面可以跟一段最大 65535 字节的注释，所以要从尾部
 * 往前找签名，不能假定它就在最后 22 字节处。
 */
function findEocd(buf) {
  const maxComment = 65535;
  const start = Math.max(0, buf.length - 22 - maxComment);
  for (let p = buf.length - 22; p >= start; p--) {
    if (buf.readUInt32LE(p) === ZIP_EOCD_SIG) return p;
  }
  return -1;
}

/**
 * 读中央目录。
 *
 * @param {Buffer} buf jar 文件内容
 * @returns {{entries: Array<{name:string,method:number,compressedSize:number,localOffset:number}>, total:number}}
 */
function readCentralDirectory(buf) {
  const eocd = findEocd(buf);
  if (eocd < 0) die(`${JAR_LABEL} 不是合法 zip（找不到中央目录结束记录）`,
      '产物可能被截断：常见于打包途中被中断、或磁盘写满（docker build 与 mvn 同时跑时更易发生）。');
  const declared = buf.readUInt16LE(eocd + 10);
  const cdOffset = buf.readUInt32LE(eocd + 16);
  if (cdOffset === 0xffffffff || declared === 0xffff) {
    die(`${JAR_LABEL} 是 ZIP64 结构，本校验暂不支持`,
        '条目数超过 65535 时才会出现；若确实如此，请改用 `unzip -l` 人工核对 BOOT-INF/classes 条目数。');
  }
  if (cdOffset >= buf.length) {
    die(`${JAR_LABEL} 中央目录偏移越界（${cdOffset} >= ${buf.length}）`,
        '文件被截断或不是 zip。');
  }
  const entries = [];
  let p = cdOffset;
  while (p + 46 <= buf.length && buf.readUInt32LE(p) === ZIP_CEN_SIG) {
    const method = buf.readUInt16LE(p + 10);
    const compressedSize = buf.readUInt32LE(p + 20);
    const nameLen = buf.readUInt16LE(p + 28);
    const extraLen = buf.readUInt16LE(p + 30);
    const commentLen = buf.readUInt16LE(p + 32);
    const localOffset = buf.readUInt32LE(p + 42);
    const name = buf.slice(p + 46, p + 46 + nameLen).toString('utf8');
    entries.push({ name, method, compressedSize, localOffset });
    p += 46 + nameLen + extraLen + commentLen;
  }
  // 声明数与实读数不一致 = 中央目录被破坏。宁可现在失败，
  // 也不要让一个「少了一半条目」的包上车。
  if (entries.length !== declared) {
    die(`${JAR_LABEL} 中央目录条目数不符（声明 ${declared}，实读 ${entries.length}）`,
        '产物不完整或被截断，重打包前请先删掉该 jar。');
  }
  return { entries, total: declared };
}

/** 按中央目录条目读出文本内容（支持 stored 与 deflate）。 */
function readZipEntryText(buf, entry) {
  const lo = entry.localOffset;
  if (lo + 30 > buf.length || buf.readUInt32LE(lo) !== ZIP_LOC_SIG) {
    die(`${JAR_LABEL} 内 ${entry.name} 的本地头损坏`, '产物不完整，重打包前请先删掉该 jar。');
  }
  const nameLen = buf.readUInt16LE(lo + 26);
  const extraLen = buf.readUInt16LE(lo + 28);
  const dataStart = lo + 30 + nameLen + extraLen;
  const data = buf.slice(dataStart, dataStart + entry.compressedSize);
  if (entry.method === 0) return data.toString('utf8');
  if (entry.method === 8) return zlib.inflateRawSync(data).toString('utf8');
  die(`${JAR_LABEL} 内 ${entry.name} 使用未知压缩方法 ${entry.method}`,
      '只支持 stored(0) 与 deflate(8)；出现其它方法说明打包工具变了。');
  return '';
}

/**
 * 校验成品 jar 的完整性。
 *
 * <p>这里必须**失败即退出**，不能警告后继续：这类问题漏到现场的表现是
 * 「启动即崩」。一次真实事故里 `target/app.jar` 有几十秒是 1.66MB 的瘦包
 * （依赖还没 repackage 进去、没有 BOOT-INF、没有 Main-Class），恰好在这个
 * 窗口被复制出去当验证对象；更早一次是 `BOOT-INF/classes` 只有 377 个条目
 * （缺 DataSourceRegistry），启动报 NoClassDefFoundError 才发现。
 * 打包失败比装到现场再排查便宜得多。
 *
 * @param {string} file jar 路径
 * @returns {{entries:number,bootClasses:number,libs:number,mainClass:string}}
 */
function verifyJar(file) {
  JAR_LABEL = path.relative(ROOT, file).replace(/\\/g, '/') || file;
  const buf = fs.readFileSync(file);
  const { entries, total } = readCentralDirectory(buf);
  const names = entries.map((e) => e.name);

  const bootClasses = names.filter(
      (n) => n.startsWith('BOOT-INF/classes/com/ccr/') && !n.endsWith('/')).length;
  const libs = names.filter((n) => n.startsWith('BOOT-INF/lib/') && !n.endsWith('/') && n.length > 'BOOT-INF/lib/'.length).length;

  let mainClass = '';
  const mf = entries.find((e) => e.name === 'META-INF/MANIFEST.MF');
  if (mf) {
    const text = readZipEntryText(buf, mf);
    const m = /^Main-Class:[ \t]*(\S+)[ \t]*$/m.exec(text);
    mainClass = m ? m[1] : '';
  }

  const hint = '常见原因：打包时 jar 被运行中的进程占用（Windows 下无法重命名 → 留在瘦包状态）、'
      + 'mvn 中途失败却复用了陈旧 target/classes。'
      + '处置：停掉占用端口的进程后 rm -rf target/classes target/app.jar 再 mvn package。';

  if (!mf) {
    die(`${JAR_LABEL} 不是可执行 Spring Boot 包（缺 META-INF/MANIFEST.MF；${total} 个条目）`, hint);
  }
  if (!/^org\.springframework\.boot\.loader\./i.test(mainClass)) {
    die(`${JAR_LABEL} 的 Main-Class 不是 Spring Boot 启动器（实际：${mainClass || '缺失'}）`, hint);
  }
  if (libs === 0) {
    die(`${JAR_LABEL} 的 BOOT-INF/lib 为空（${total} 个条目）—— 依赖没被 repackage 进去`, hint);
  }
  if (bootClasses <= 300) {
    die(`${JAR_LABEL} 是不完整包（BOOT-INF/classes 条目 ${bootClasses} / Main-Class ${mainClass}）。`, hint);
  }
  ok(`jar OK: entries=${total}, bootClasses=${bootClasses}, manifest=${mainClass.split('.').pop()}`);
  return { entries: total, bootClasses, libs, mainClass };
}

// 单独校验成品 jar，不发包：node tools/pack.js --check-jar[=路径]
// 部署/交付前想确认手上的 jar 是不是胖包时，不必跑完整出包流程。
const checkJarArg = argv.find((a) => a === '--check-jar' || a.startsWith('--check-jar='));
if (checkJarArg) {
  const p = checkJarArg.includes('=')
      ? path.resolve(checkJarArg.slice('--check-jar='.length))
      : path.join(ROOT, 'target', 'app.jar');
  if (!fs.existsSync(p)) die(`${p} 不存在`);
  info(p);
  verifyJar(p);
  process.exit(0);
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
// 成品完整性：必须是 repackage 之后的胖包。宁可这里失败，
// 也不要把一个「启动即崩」的包发到现场。
verifyJar(jarPath);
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
// ⚠️ 必须 --release 8：现场宿主机常常是 Java 8（实测 B 院 NWSC-ICU-04 就是），
//    而 DbInit 是「现场无 mysql/disql 客户端时的唯一自动通道」。
//    若按 21 编译，class 主版本 65，Java 8 上直接 UnsupportedClassVersionError，
//    于是三通道只剩「手工指引」——装机会卡在建表那步。
//    源码已同步改写为 Java 8 兼容（不用 record / Path.of / Files.readString / isBlank）。
const javac = trySh(`"${JAVAC}" --release 8 -encoding UTF-8 -d "${dbInitOut}" "${dbInitSrc}"`);
if (!javac.ok) {
  console.error(javac.out);
  die('DbInit.java 编译失败（目标 Java 8）',
      '源码必须保持 Java 8 兼容：不要用 record / var / Path.of / Files.readString / isBlank。');
}
if (!fs.existsSync(path.join(dbInitOut, 'DbInit.class'))) die('编译后找不到 DbInit.class');
// ⚠️ 必须把「全部」编译产物带走，不能只挑 DbInit.class。
//    javac 会把内部类单独产出为 DbInit$Failure.class，运行时才加载 ——
//    只带主 class 时，装机能正常探测、正常建表，却在中途抛
//    NoClassDefFoundError: DbInit$Failure，且那一轮已经建好了若干表。
//    现场表现最容易误导：日志里有「表已存在，跳过」，看起来离成功很近，
//    实际是「跑了一半才崩」，而崩溃点在错误处理路径上，光看主流程完全想不到。
//    故这里按「目录里实际有哪些 class」全量收集，以后再加内部类也不会漏。
const dbInitClasses = fs.readdirSync(dbInitOut).filter((f) => f.endsWith('.class')).sort();
if (!dbInitClasses.includes('DbInit.class')) {
  die('编译产物里没有 DbInit.class', '打包机 javac 输出目录异常，需人工确认。');
}
ok(`DbInit 已编译：${dbInitClasses.join(', ')}（目标 Java 8，现场无 javac 且 Java 8 也能用）`);

// ---------- 4.1) 跑 pkcheck 判据测试 ----------
// 【为什么在打包时跑，而不是只放在 CI 里】
// `DbInit --pkcheck` 决定「这张事实表算不算 020 未迁移」。判错的后果是双向的：
//   判成「已迁移」→ 装出一个会静默产生跨批次重复的库（不报错，只把同一行算两遍）；
//   判成「未迁移」→ 明明干净的库被拦下，装不了机。
// 这既是新代码（v1.4.2 才加），又是纯字符串判断、读代码很难看出对错，
// 所以让出包流程自己验一遍：红了就不出包。成本不到 1 秒。
const pkTestSrc = path.join(ROOT, 'tools', 'db-init', 'DbInitPkCheckTest.java');
if (!fs.existsSync(pkTestSrc)) die('缺少 tools/db-init/DbInitPkCheckTest.java（pkcheck 判据测试）');
const pkOut = path.join(ROOT, 'target', 'db-init-pktest');
fs.mkdirSync(pkOut, { recursive: true });
const pkCompile = trySh(
    `"${JAVAC}" --release 8 -encoding UTF-8 -d "${pkOut}" "${dbInitSrc}" "${pkTestSrc}"`);
if (!pkCompile.ok) {
  console.error(pkCompile.out);
  die('pkcheck 判据测试编译失败');
}
const pkRun = trySh(`"${findTool('java') || 'java'}" -Dfile.encoding=UTF-8 -cp "${pkOut}" DbInitPkCheckTest`);
if (!pkRun.ok) {
  console.error(pkRun.out);
  die('pkcheck 判据测试未通过',
      '「主键里有没有 load_batch」的判断可能写反了 —— 会拦错或放错，不可出包。');
}
ok('pkcheck 判据测试通过（含「已迁移不误报」与「未迁移必检出」两个方向）');

// ---------- 5) 组织包内容 ----------
step('5/9 组织包内容（规范 §2.3 结构）');
const PKG_NAME = opt.dev
  ? `zing-ccr-platform-v${baseVer}-dev`
  : `zing-ccr-platform-v${baseVer}`;
// zip 文件名带版本号（可追溯），但**解压出来的顶层目录固定叫 zing-ccr**。
// 原因：顶层目录名带版本号时，每装一次就多一个 zing-ccr-platform-v1.0.x/，
// 现场目录越堆越多，且配置与密钥落在各自目录里 —— 升级一次等于换一套环境。
// 固定顶层目录后，`unzip -o 包.zip` 始终覆盖到同一个 zing-ccr/，
// 配置与密钥自然延续（见《打包与版本管理规范》§2.4）。
const ZIP_TOP = 'zing-ccr';
const stageRoot = path.join(ROOT, 'target', 'stage');
const stageDir = path.join(stageRoot, ZIP_TOP);
fs.rmSync(stageRoot, { recursive: true, force: true });
fs.mkdirSync(stageDir, { recursive: true });

// 5.0 镜像：规范 §2.3 要求包内含 image/zing-ccr-platform-v<版本>-image.tar
//
// 【为什么这一步必须存在】
// 容器模式是默认部署方式（install.sh 探测到 docker 就走容器），因此
// 「包里没有镜像」等于「包装不上」。此前本打包器从不构建镜像，
// VERSION.txt 里 image_sha256 两个分支都硬写 'not-included'（连 --no-build
// 与常规分支都写同一句，本身就该看出异常），于是问题一直没被发现：
// 出包一路绿灯，现场解压后在第 4 步停住「本地不存在镜像」——
// 而库已经建好了，看起来离成功只差一步，实际少的是几百 MB 的镜像本体。
//
// 没有 docker 时**必须显式传 --no-image**才能出包。静默出一个装不上的包，
// 正是本项目「宁可拒绝出包，也不出一份装不上的包」要避免的情况。
const IMG_REPO = 'zing-ccr-platform';
const IMG_TAG = `v${baseVer}`;
const IMG_TAR = `${IMG_REPO}-${IMG_TAG}-image.tar`;
const optNoImage = argv.includes('--no-image');
let imageSha = 'not-included';
// 镜像架构必须如实记录：x86 机器出包、ARM 麒麟（飞腾/鲲鹏）上部署时，
// docker load 不校验架构，docker run 才报 exec format error ——
// 而那时库已经建好了，现场只看到「装完了却起不来」。
// 现场的 install.sh 会用 uname -m 与镜像 Architecture 比对，这里的记录是给人看的证据。
let imageArch = 'not-included';
let DOCKER = '';
if (optNoImage) {
  warn('已指定 --no-image：包内**不含镜像**，此包不能用于容器模式安装');
  // 这条提示要跟着「包里到底有没有 JRE」变化：
  // 有 JRE 时直连模式自己能起来，与「什么运行时都没有」是两回事，
  // 一律说「只能走直连」会让人以为这包没法用。
  // ⚠️ 此处必须直接检查文件路径，不能引用下方的 JRE_TGZ 常量：
  //    它在 5.4b 才定义，提前引用会因 const 的暂时性死区直接抛错。
  if (fs.existsSync(path.join(ROOT, 'vendor', 'jre',
      'OpenJDK21U-jre_x64_linux_hotspot_21.0.13_9.tar.gz'))) {
    warn('  但包内自带 JRE 21（jre/），现场可用直连模式装起来：bash install.sh --direct');
  } else {
    warn('  且包内没有自带 JRE：现场必须已有 Java 21 走直连，否则这个包装不上。');
  }
} else {
  DOCKER = findTool('docker');
  if (!DOCKER) {
    die('本机没有 docker，无法构建镜像 —— 出包会缺 image/*.tar，容器模式必然装不上',
        '二选一：① 在装有 Docker 的机器上出包（推荐）；② 确认只做直连部署时显式加 --no-image。');
  }
  // 实际 build/save 放到 5.9（包内容全部就位之后）：
  // 用 stage 目录自身作为构建上下文，APP_JAR 指向包内那份带版本号的 jar，
  // 这样「镜像里的 jar」与「包里的 jar」是同一份字节，不会出现两者不一致
  // （若用仓库 target/app.jar 构建，包内 jar 一旦重命名或替换就悄悄对不上了）。
  info(`准备构建镜像 ${IMG_REPO}:${IMG_TAG}（待包内容就位后执行，基础镜像需本地已有）`);
}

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

  // 5.2b 合成一份 install-all.sql：给「DBA 在另一台机器上建库」用。
  //     现场常常是「应用机不能连库、或库侧只允许 DBA 操作」，此时让人照着
  //     001~014 逐份敲 14 条命令，既容易漏也容易顺序错。拼成一份，一条命令搞定。
  //     每份都带来源标题，出问题能直接看出是哪一份脚本的语句。
  // 【必须排除两类脚本】它们都不该出现在「一次性初始化脚本」里：
  //
  // 1) 017_perf_index.sql —— 大表建索引。
  //    拼进去等于让 DBA 用一条命令就把索引建到 1,812 万行的表上
  //    （一次全表扫描 + 排序，长时间占满 I/O），与「按需 opt-in」正好相反。
  //
  // 2) 018_factor_batch_dedup.sql —— **内含真实 DELETE 语句**。
  //    它是「一次性数据修复」，文件头已写明在 A 院执行完毕、保留仅为口径记录。
  //    拼进初始化脚本后后果有两层：
  //      · 全新库上执行 —— 拿 DELETE ... LIMIT 5000 去删刚建好的空表，无害但莫名其妙；
  //      · 存量库上重跑 install-all.sql —— 这条 DELETE 会真的删数据。
  //    「初始化脚本里出现 DELETE」本身就不可接受：DBA 拿到的应是纯建库语句。
  // 3) 020_fact_pk_drop_batch.sql —— 存量库升级用。全新库执行 install-all.sql 时
  //    主键本就正确，拼进去只会把 7 张刚建好的空表各重建一遍，纯属浪费；
  //    而它一旦被误当初始化语句，还会在「已有数据的库」上重建大表。
  // 4) 037_pack_extra_figures.sql —— 给 research_pack_task 补 extra_figures_json。
  //    它与上面三类不同：**语句本身是对的**，只是不该出现在这份文件里。
  //    022 的 CREATE TABLE 已经包含该列（780bb8f 加建表、8891eb4 补 037 加列，
  //    两次提交分别服务「新装」与「已装」，都是对的）；而 install-all.sql 只服务
  //    「全新库一次性执行」——对它而言 037 是一条必然撞车的重复加列。
  //    本文件自己声明「裸语句、不幂等、对象已存在会报错中止」，DBA 跑到 037 就会
  //    停在「列名重复」，前面 34 份全白跑。排除它不丢任何信息：全新库的列由 022
  //    建好，已装库的列由 install.sh 走 DbInit（ensureColumn 先查 ALL_TAB_COLUMNS）。
  const BUNDLE_EXCLUDED = [
    '017_perf_index.sql', '018_factor_batch_dedup.sql', '020_fact_pk_drop_batch.sql',
    '037_pack_extra_figures.sql',
  ];
  const files = fs.readdirSync(src)
      .filter(f => f.endsWith('.sql') && !BUNDLE_EXCLUDED.includes(f)).sort();
  const parts = [
    '-- ============================================================',
    `-- 重症科研数据库（CCR）一次性初始化脚本（${dialect}）`,
    '-- 本文件由 tools/pack.js 打包时自动合成，请勿手工编辑。',
    '--',
    '-- 用法（在能连库的机器上执行一次即可）：',
    dialect === 'mysql'
      ? '--   mysql -h <HOST> -P <PORT> -u <USER> -p < install-all.sql'
      : '--   disql <USER>/<PWD>@<HOST>:<PORT> `start install-all.sql`',
    '--',
    '-- ⚠️ 本文件是「裸语句」，用客户端直接执行时【不幂等】：',
    '--    已存在的库/表/索引会报「已存在」而中止，中途失败不能直接重跑。',
    '--    手写幂等分派的是 tools/db-init/DbInit（install.sh 走的那条通道），',
    '--    客户端没有这个能力 —— 不要指望客户端把重复对象自动跳过。',
    '--    因此：本文件适合「全新库一次性执行」，或由 DBA 手工挑出失败的那几条重跑。',
    '--',
    '-- 唯一写成幂等的语句是 013 的初始管理员（INSERT ... WHERE NOT EXISTS），',
    '-- 那一条可以安全重复执行。',
    '--',
    '-- 推荐做法：应用机上直接跑 install.sh，由 DbInit 执行（幂等、可重跑、逐表复核），',
    '-- 只有在「应用机不能连库」时才用本文件，并请 DBA 全程参与。',
    '-- 用本文件建完库后，在应用机跑 install.sh --skip-db，跳过建库直接起服务。',
    '-- ============================================================',
    '',
  ];
  // 中文种子数据（初始管理员「系统管理员」）需要客户端按 UTF-8 解释：
  // 客户端默认字符集跟随 locale，LANG=C（sudo / 未配 locale）时是 latin1，
  // 中文会被按字节解释后存成双重编码，页面上显示成乱码。
  if (dialect === 'mysql') parts.push('SET NAMES utf8mb4;', '');
  for (const f of files) {
    const body = fs.readFileSync(path.join(src, f), 'utf8');
    parts.push(`-- >>>>>>>>>> ${f} >>>>>>>>>> --`);
    // 保证文件之间至少有一个换行：某些编辑器保存时去掉末尾换行，
    // 直接拼接会把下一份的首行并进上一份的末行注释里，那条语句就凭空消失。
    parts.push(body.endsWith('\n') ? body : body + '\n');
  }
  const outFile = path.join(stageDir, 'sql', dialect, 'install-all.sql');
  fs.writeFileSync(outFile, parts.join('\n'), 'utf8');
  info(`sql/${dialect}/install-all.sql  已合成（${files.length} 份合并为一条命令）`);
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
for (const f of ['install.sh', 'run.sh', 'entrypoint.sh', 'healthcheck.sh', 'Dockerfile']) {
  const src = path.join(ROOT, 'deploy', f);
  if (!fs.existsSync(src)) { warn(`缺少 deploy/${f}`); continue; }
  copyFile(src, path.join(stageDir, 'deploy', f));
}
copyFile(path.join(ROOT, 'deploy', 'install.sh'), path.join(stageDir, 'install.sh'));
// 扫宿主 JDK 的探测器放包根：现场第一件该做的事就是「机器上到底有没有 21」。
// 有 21 就不必做镜像（直连即可），比让现场去找/传 500 MB tar 省事得多。
// build-image.sh 也按相对路径 ./find-java21.sh 调它，故必须与它同目录。
copyFile(path.join(ROOT, 'deploy', 'find-java21.sh'), path.join(stageDir, 'find-java21.sh'));

// 5.4b 运行时（Linux JRE 21）打进包内
//
// 【为什么必须带这一份】
// 现场实测：NWSC-ICU-04 上 9 个含 Java 的镜像全是 1.8.0_202，无外网、无 21，
// 于是两条常规路同时堵死 —— 容器模式建不出镜像，直连模式又没有 Java 21。
// 而交付机（打包这台）能连外网，把官方 Temurin JRE 打进包只需 +50 MB，
// 现场 `tar -xzf` 解压即得一个可用的 21 —— 不依赖 Docker、不依赖外网、
// 不必动系统默认 java，也不影响机器上已有服务。
// 这是唯一能同时满足「无外网 + 无 21 + 无可用镜像」的选择。
const JRE_TGZ = path.join(ROOT, 'vendor', 'jre',
  'OpenJDK21U-jre_x64_linux_hotspot_21.0.13_9.tar.gz');
let jrePacked = false;
if (fs.existsSync(JRE_TGZ)) {
  const jreDst = path.join(stageDir, 'jre');
  fs.mkdirSync(jreDst, { recursive: true });
  const jreName = path.basename(JRE_TGZ);
  copyFile(JRE_TGZ, path.join(jreDst, jreName));
  // 包内 JRE 的枚举手写一份：现场解压后 install.sh 按这个名字找 bin/java，
  // 版本升级换了文件名时，靠它而不是靠猜路径。
  fs.writeFileSync(path.join(jreDst, 'JRE.txt'),
    `file=${jreName}\n` +
    `version=21.0.13\n` +
    `vendor=Eclipse Temurin\n` +
    `arch=x86_64\n` +
    `sha256=${crypto.createHash('sha256').update(fs.readFileSync(JRE_TGZ)).digest('hex')}\n`,
    'utf8');
  info(`jre/${jreName}（${(fs.statSync(JRE_TGZ).size / 1048576).toFixed(1)} MB，自带 Java 21，现场无需联网/Docker）`);
  jrePacked = true;
} else {
  // 不阻断出包：有 Docker 的现场照样能装。但必须明确告警 ——
  // 少了它，「无外网 + 无 21」的机器就装不上，这是已知会发生的场景。
  warn(`未找到 ${path.relative(ROOT, JRE_TGZ)}，本包不带内置 JDK 21`);
  warn('  后果：内网且主机无 Java 21 的机器将无法部署（容器建不出镜像、直连缺 JVM）');
  warn('  补法：从镜像站下载 Temurin 21 JRE 放到 vendor/jre/ 后重跑打包');
}

// 5.5 tools/db-init：java 源码 + 全部预编译 class + 两个离线校验脚本
const toolsDst = path.join(stageDir, 'tools', 'db-init');
copyFile(dbInitSrc, path.join(toolsDst, 'DbInit.java'));
// install.sh 会依次在 tools/db-init 与 tools/db-init-classes 里找 DbInit.class，
// 两处都要放全，且必须是「全部 class」——内部类漏一个就是运行期 NoClassDefFoundError。
for (const c of dbInitClasses) {
  copyFile(path.join(dbInitOut, c), path.join(toolsDst, c));
  copyFile(path.join(dbInitOut, c),
           path.join(stageDir, 'tools', 'db-init-classes', c));
}
info(`tools/db-init/ 预编译 class ${dbInitClasses.length} 个（含内部类，无需现场 javac）`);

// 5.6 文档
const docsDst = path.join(stageDir, 'docs');
fs.mkdirSync(docsDst, { recursive: true });
const docFiles = [
  ['deploy/README.md', 'README.md'],
  ['deploy/装机作业单-A院.md', '装机作业单-A院.md'],
  ['deploy/装机作业单-B院.md', '装机作业单-B院.md'],
  ['deploy/DBA作业单-观测全量装载.md', 'DBA作业单-观测全量装载.md'],
  // 020 主键迁移作业单：**必须随包**。README 与 install.sh 的报错文案都指向它，
  // 而 v1.4.1 之前它没被打进来 —— B 院现场按提示去找「020主键迁移作业单.md」
  // 会得到「文件不存在」，于是只能凭报错里那句「执行 020 脚本」自己猜步骤。
  // 这份单子恰好写清了「先预检、先停 ETL、逐条 ALTER、怎么回滚」，缺了它，
  // 一个必须人工介入的迁移就变成了没有作业指导的高风险操作。
  ['deploy/020主键迁移作业单.md', '020主键迁移作业单.md'],
  // v1.4.8 现场处置作业单：**必须随包**，理由与 020 那份同构。
  // v1.4.7 及更早的现场升级到 v1.4.8 时，read() 会因 watermark_type 由
  // id 变 time_id 而抛「类型不符，拒绝续跑」——那是设计意图（宁可停下
  // 也不静默错位），但现场只会看到一条报错，不知道该清哪些水位线、
  // 清完怎么核对、首轮日志该长什么样。
  // 039 脚本只有 30 条 TRUNCATE，不写清楚「为什么清、清错了怎么办」，
  // 一份能毁掉整个库的脚本就躺在包里等人误用。
  ['deploy/v1.4.8-B院现场处置作业单.md', 'v1.4.8-B院现场处置作业单.md'],
  ['deploy/T1.1执行记录模板.md', 'T1.1执行记录模板.md'],
  ['docs/打包与版本管理规范.md', '打包与版本管理规范.md'],
  // LIS 编码配置的功能设计与待实现项：现场实施时解释「这三项编码为什么必须自己填」
  ['docs/LIS项目编码配置功能设计.md', 'LIS项目编码配置功能设计.md'],
  // 现场补数/派生重算的 runbook，含只读核查基线与对账 SQL：夜里补数时照它执行
  ['docs/补数与派生重算-runbook.md', '补数与派生重算-runbook.md'],
  // 1.10.0 方向 C 的升级作业单：**必须随包**。理由与 020 那份同构 ——
  // 这次升级有三处「看起来像故障、其实是设计行为」的地方（首跑重读窗口内全部
  // STG、跨批重复自检首跑跳过、水位线为空时不探测），不写清楚，现场第一眼就会
  // 判定「ETL 出问题了」而去回退。另外 051 索引是方向 C 生效的前提（不建则每次
  // 装载全表扫），而它是可选脚本、不会被自动执行 —— 只有这份单子会告诉现场
  // 「这一份虽然标着可选，但这次必须做」。
  ['docs/1.10.0-升级作业单-方向C.md', '1.10.0-升级作业单-方向C.md'],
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
# 提示：不想手填就直接 bash setup.sh，缺项会当场逐项询问并自动存盘。
# ⚠️ 但 LIS 三项编码与库地址没有默认值：直接跑会逐项询问，不会替你猜。
#
# ⚠️ 本文件放在包内（zing-ccr/ccr-install.conf）。交付包顶层目录固定为
#    zing-ccr，升级时 unzip -o 覆盖到同一目录，本文件与 conf/、config/
#    都会延续，不会被新目录取代。

# ---- 方言：A 院 MariaDB 填 mysql，B 院达梦填 dm ----
DB_DIALECT=mysql

# ---- 三库地址（同一实例时只改库名部分）----
# ⚠️ 必须把 <HOST> / <PORT> 换成真实值。留着尖括号等于没填：
#    脚本会把它当空值处理并在第 2 步告警，第 3 步直接停手（不会拿着 <HOST> 去连）。
# ⚠️ 值必须用单引号包住：本文件是由 bash 解析的，裸写的 < 会被当成重定向，
#    于是整个参数文件语法报错（syntax error near unexpected token），
#    而那一刻还没读到任何变量 —— 现场看到的只是「解析失败」，看不出是尖括号的错。
#    换成真实地址后引号可以去掉，但留着更安全（口令里的 @ # $ 同理）。
ICU_URL='jdbc:mariadb://<HOST>:<PORT>/zing_icu_db_prod?useSsl=false'
DOC_URL='jdbc:mariadb://<HOST>:<PORT>/zing_doctor_db_prod?useSsl=false'
RESEARCH_URL='jdbc:mariadb://<HOST>:<PORT>/zing_ccr_db_prod?useSsl=false'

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

# ---- 配置与密钥的存放目录（一般不用填）----
# 留空 = 就放在包目录（zing-ccr/ 下的 config/ 与 conf/）。
# 交付包顶层目录固定为 zing-ccr，升级 unzip -o 覆盖同一目录，
# 配置与脱敏密钥都会延续，不需要额外目录。
# 只有想把配置集中到别处（多实例/集中运维）时才填绝对路径：
#   PERSIST_DIR=/data/zing-ccr/persist
# ⚠️ 一旦填了就必须一直用同一个值：脱敏密钥建库后不可更换，
#    换目录等于换密钥，历史患者标识会全部无法关联。
PERSIST_DIR=

# ---- LIS 三项编码：必填，没有默认值 ----
# 这三项决定从 8125 万行的检验表里取哪三个指标，支撑 SOFA 凝血/肝/肾、
# KDIGO 分期与 APACHE II 肾功能项。两院编码体系完全不同，无任何推导规律：
#   A 院：血小板 502227 / 总胆红素 502330 / 肌酐 502338
#   B 院：血小板 200050 / 总胆红素 100010 / 肌酐 100210
# ⚠️ 留空会拒绝生成配置（不是警告，是停手）——这是故意的：
#    曾给默认值，导致 B 院漏传时配置"不是空的"、启动自检放行、服务照常起来，
#    但 LIS 一行都抽不到，对账还报「通过 0 = 0」一路绿灯。
# ⚠️ 易混的邻近编码（选错不报错，只会静默取到另一个指标的值）：
#    502227 血小板计数 ≠ 502228 血小板比容
#    502330 总胆红素   ≠ 502331 直接胆红素 / 502332 间接胆红素
# 核对方法：SELECT item_code,item_name FROM config_lis_item，确认名称后再填。
LIS_PLT_CODE=
LIS_BIL_CODE=
LIS_CRT_CODE=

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
# 用法（在解压后的 zing-ccr 目录里执行）：
#   bash setup.sh                              # 直接跑；缺必填项会当场逐项询问
#   bash setup.sh --env=ccr-install.conf       # 显式指定参数文件（无人值守）
#   bash setup.sh --no-start                   # 只备库与配置，不启动服务
#   bash setup.sh --skip-db                    # 库已由 DBA 建好，只起服务
#
# 有参数文件时自动带上；没有就走 install.sh 的交互提问（问过之后自动存盘）。
# ⚠️ 不再强制要求先手填 ccr-install.conf：那是「装不上」的主要来源 ——
#    现场看到「未找到 ccr-install.conf」就以为必须先编辑文件，进而去改
#    application.yml，而真正该做的是把库地址告诉脚本。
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

if [ -n "$CONF" ]; then
  # 不在这里 source：install.sh 自己会 source 并做权限检查，
  # 避免「两处都 source」导致同一份口令被解析两遍、行为不一致。
  exec bash ./install.sh --env="$CONF" "$@"
fi
exec bash ./install.sh "$@"
`;
fs.writeFileSync(path.join(stageDir, 'setup.sh'), setupSh, 'utf8');
ok('已生成 setup.sh 与 ccr-install.conf.example');

// 5.9 构建镜像并放进包（必须在包内容就位后、逐文件摘要之前）
//
// 用 stageDir（zing-ccr/）当构建上下文，APP_JAR 指到包内那份带版本号的 jar：
//   - 镜像里的 jar 与包里的 jar 是同一份字节，不可能对不上
//   - 不依赖仓库的 target/app.jar，也避开 .dockerignore 的各种坑
// 交付包里同时附 build-image.sh，现场有 Docker 时也能自行构建（见 5.10）。
if (!optNoImage) {
  fs.mkdirSync(path.join(stageDir, 'image'), { recursive: true });
  const ctxDockerfile = path.join(stageDir, 'deploy', 'Dockerfile');
  if (!fs.existsSync(ctxDockerfile)) {
    die('包内缺少 deploy/Dockerfile，无法构建镜像');
  }
  info(`docker build（上下文=包内容，APP_JAR=app/${jarVersioned}）`);
  const rBuild = trySh(
    `"${DOCKER}" build -f "${ctxDockerfile}" -t ${IMG_REPO}:${IMG_TAG} ` +
    `--build-arg APP_VERSION=${baseVer} ` +
    `--build-arg APP_JAR=app/${jarVersioned} ` +
    `"${stageDir}"`);
  if (!rBuild.ok) {
    console.error(rBuild.out.split('\n').slice(-30).join('\n'));
    die('docker build 失败',
        '常见原因：连不上 registry 拉不到基础镜像（离线内网需先 docker load eclipse-temurin:21-jre-alpine）。');
  }
  ok('镜像构建完成');
  // 读实际架构，而不是猜宿主架构：buildx --platform 构建的镜像可能与宿主不同。
  // 读不到只告警不阻断 —— 架构判定的权威位置是现场的 install.sh（它比宿主 uname -m）。
  imageArch = (trySh(`"${DOCKER}" image inspect --format "{{.Architecture}}" ${IMG_REPO}:${IMG_TAG}`).out || '').trim();
  if (!imageArch) {
    imageArch = 'unknown';
    warn('无法读取镜像架构，VERSION.txt 记为 unknown（现场仍按 uname -m 校验）');
  } else {
    ok(`镜像架构：${imageArch}`);
    if (/arm|aarch/i.test(imageArch)) {
      info('  目标为 ARM 机型（飞腾/鲲鹏 · 麒麟 ARM 版）：这个包只能在 ARM 部署机上用。');
    }
  }
  const tarPath = path.join(stageDir, 'image', IMG_TAR);
  info(`导出镜像为 image/${IMG_TAR}（体积通常数百 MB，需要一些时间）`);
  const rSave = trySh(`"${DOCKER}" save -o "${tarPath}" ${IMG_REPO}:${IMG_TAG}`);
  if (!rSave.ok || !fs.existsSync(tarPath) || fs.statSync(tarPath).size === 0) {
    die('docker save 失败（或导出的 tar 为空）');
  }
  imageSha = sha256(tarPath);
  ok(`image/${IMG_TAR} = ${sizeMB(tarPath)}，sha256=${imageSha.slice(0, 16)}...`);
}

// 5.10 现场自建镜像的脚本：包里没带 tar 时的第二条路
//
// 为什么需要：离线内网的构建机常常与院方服务器是两台机器，
// 而「把 500 MB 的 tar 传过去」不如「在院方服务器上直接构建」。
// 这个脚本让现场自己 build + load，不必等打包方重新出包。
// ⚠️ 它构建用的上下文就是本包目录（app/ 下的 jar + deploy/Dockerfile），
//    因此不依赖 src/ 或 pom.xml —— 那两样交付包里本来就没有。
const buildImgSh = `#!/usr/bin/env bash
# 在院方服务器上直接构建镜像（无需等待含 tar 的交付包）。
#
# 用法（在 zing-ccr 目录执行）：
#   bash build-image.sh
#
# 【为什么默认不联网】
# 医院内网几乎都出不去。docker build 的 FROM 一行会去
# registry-1.docker.io 拉基础镜像，结果是
#   lookup registry-1.docker.io on [::1]:53: connection refused
# 而 apk add tzdata curl、以及任何 pip/npm 类的 RUN 同样会失败。
# 所以本脚本先在本机已有镜像里找 Java 21，找到就 --network=none 纯离线构建；
# 找不到才明确告诉你缺的到底是什么，而不是抛一段 registry 报错让人猜。
set -eu
cd "$(dirname "\${BASH_SOURCE[0]}")"

VER="$(sed -n 's/^version[[:space:]]*=[[:space:]]*//p' VERSION.txt 2>/dev/null | head -1)"
[ -n "$VER" ] || { echo "读不到 VERSION.txt 的 version 行" >&2; exit 1; }

JAR=""
for c in app/zing-ccr-platform-v"$VER".jar app/zing-ccr-platform-*.jar app/app.jar; do
  [ -f "$c" ] && { JAR="$c"; break; }
done
[ -n "$JAR" ] || { echo "app/ 下找不到 jar" >&2; exit 1; }

echo "版本=$VER  jar=$JAR"

# ---------- 1. 找可用的基础镜像（Java 21 运行时） ----------
# 默认值是 alpine 版（体积小）。但现场若已有别的 21 JRE（比如 debian slim，
# 或某个中间件自带 JRE），用它同样正确 —— 本镜像只需要「能跑 Java 21 的 JRE」，
# 不关心发行版。所以候选按「越接近默认越好」的顺序排列。
has_java21() {
  # 用镜像里的 java -version 实测，而不是看 tag 名。
  # tag 写 jre21 但里面是 8 的情况真实存在（有人把镜像 retag 后复用）。
  local img="$1" out
  out="$(docker run --rm --network=none --entrypoint java "$img" -version 2>&1 || true)"
  printf '%s' "$out" | grep -qE '(version|openjdk) "?21[."]' 
}

pick_base() {
  # 用户显式指定优先（支持已经 docker load 进任意名字的镜像）
  if [ -n "\${BASE_IMAGE:-}" ]; then
    echo "$BASE_IMAGE"; return 0
  fi
  local c
  for c in eclipse-temurin:21-jre-alpine eclipse-temurin:21-jre \\
           openjdk:21-jre-slim openjdk:21-jre openjdk:21 \\
           eclipse-temurin:21-jdk-alpine eclipse-temurin:21-jdk; do
    if docker image inspect "$c" >/dev/null 2>&1 && has_java21 "$c"; then
      echo "$c"; return 0
    fi
  done
  # 兜底：扫描本机全部镜像，挑第一个 java -version 是 21 的。
  # 现场机器上已跑着十几个容器（nginx/minio/redis/自研服务），
  # 其中很可能就有带 JRE 21 的 —— 逐个实测比列一堆「请先 docker load」有用。
  local id
  for id in $(docker images --format '{{.Repository}}:{{.Tag}}' 2>/dev/null | grep -v '<none>'); do
    if has_java21 "$id"; then
      echo "$id"; return 0
    fi
  done
  return 1
}

BASE="$(pick_base || true)"
if [ -z "$BASE" ]; then
  # 先查一件比「找镜像」更省事的事：宿主上是不是本来就装了 JDK 21。
  # 多数医院服务器装了多个 JDK（或系统升级时带了新版），但默认 PATH 里的
  # java 仍指向 8 —— 于是 java -version 显示 8，看起来像「没有 21」。
  # 真有 21 的话根本不用做镜像：直连 java -jar 就能跑，一步到位。
  HOSTJAVA=""
  if [ -f find-java21.sh ]; then
    HOSTJAVA="$(sh find-java21.sh --path 2>/dev/null || true)"
  fi

  cat >&2 <<'EOF'
FATAL: 本机没有可用的 Java 21 基础镜像，且当前网络拉不到官方镜像。
       已实测本机所有已有镜像，没有一个里面是 Java 21。
EOF
  if [ -n "$HOSTJAVA" ]; then
    cat >&2 <<EOF

   ✅ 但本机装了 Java 21：$HOSTJAVA
      那就不必做镜像了 —— 直接以 java -jar 运行（不需要任何 Docker 镜像）：
        bash install.sh --direct JAVA_CMD=$HOSTJAVA
      （配置与密钥会沿用，已建好的库不会重建，只换启动方式。）
EOF
  else
    cat >&2 <<'EOF'

   本机也没装 Java 21（find-java21.sh 已扫过 /usr/lib/jvm、/opt、JAVA_HOME 等位置）。
EOF
  fi
  cat >&2 <<'EOF'

   其他出路：
     a) 从有外网的机器导出基础镜像，拷过来导入（一次即可永久复用）：
          有网机器:  docker pull eclipse-temurin:21-jre-alpine
                     docker save eclipse-temurin:21-jre-alpine -o temurin21.tar
          本机:      docker load -i temurin21.tar
          然后重跑:  bash build-image.sh

     b) 若本机已有某个含 Java 21 的镜像（名字随意），直接指定它：
          BASE_IMAGE=<那个镜像名:tag> bash build-image.sh

     c) 本机装个 JDK 21（只需解压，不必动系统默认 java）：
          tar -xzf jdk-21*.tar.gz -C /opt
          bash install.sh --direct JAVA_CMD=/opt/jdk-21*/bin/java
EOF
  exit 1
fi
echo "基础镜像：$BASE"

# ---------- 2. 离线构建 ----------
# --network=none：构建期不允许联网。
# 这样「能不能构建成功」只取决于本机已有之物，不会出现
# 「前半段卡在拉基础镜像、后半段卡在 apk，报错还每次都不同」。
# Dockerfile 里的 apk add 已能容忍失败（装不上就用 busybox 兜底）。
docker build --network=none -f deploy/Dockerfile -t "zing-ccr-platform:v$VER" \\
  --build-arg JRE_IMAGE="$BASE" \\
  --build-arg APP_VERSION="$VER" --build-arg APP_JAR="$JAR" .

echo
echo "镜像已就位：zing-ccr-platform:v$VER"
echo "接着执行：bash setup.sh --env=ccr-install.conf"
`;
fs.writeFileSync(path.join(stageDir, 'build-image.sh'), buildImgSh, 'utf8');
info('build-image.sh 已生成（现场无 tar 时可自行构建镜像）');

// ---------- 6) 包内自检 ----------
step('6/9 包内自检（缺任何一项都会让现场装不上）');
const required = [
  'install.sh', 'setup.sh', 'ccr-install.conf.example',
  `app/${jarVersioned}`,
  'sql/mysql/001_schemas.sql', 'sql/dm/001_schemas.sql',
  'tools/db-init/DbInit.class',
  // 现场自建镜像的入口。没有它，包一旦缺 tar 就只能回退到「找打包方」，
  // 而内网传 500 MB tar 往往比就地构建慢得多。
  'build-image.sh',
  // 扫宿主 JDK：能否「不做镜像、直接 java -jar」的先决判据，
  // build-image.sh 找不到镜像时也会调它给出现成可用路径。
  'find-java21.sh',
  'deploy/Dockerfile', 'deploy/entrypoint.sh', 'deploy/healthcheck.sh',
];
let missing = [];
for (const r of required) {
  if (!fs.existsSync(path.join(stageDir, r))) missing.push(r);
}
if (missing.length) die(`包内缺少必需文件: ${missing.join(', ')}`);

// 镜像必须有：容器模式是默认部署方式，缺了现场就卡在第 4 步。
// 只在显式 --no-image 时豁免，且给出明确警告（见第 5.0 步）。
if (!optNoImage) {
  const imgInPkg = path.join(stageDir, 'image', IMG_TAR);
  if (!fs.existsSync(imgInPkg)) {
    die(`包内缺少镜像 image/${IMG_TAR}`,
        '容器模式安装必需。若确实只做直连部署，请显式加 --no-image 出包。');
  }
  ok(`image/${IMG_TAR} 已在包内（${sizeMB(imgInPkg)}）`);
}

// DbInit 的 class 必须「一个不少」地进包，两个查找目录都要齐。
// 只查 DbInit.class 是不够的：内部类缺失时装机能跑到一半才崩（见第 4 步注释），
// 那种残缺包此前已经流到现场一次，故在这里硬性拦住。
for (const dir of ['tools/db-init', 'tools/db-init-classes']) {
  const lost = dbInitClasses.filter((c) => !fs.existsSync(path.join(stageDir, dir, c)));
  if (lost.length) {
    die(`包内 ${dir}/ 缺少 DbInit class: ${lost.join(', ')}`,
        '内部类缺失会在建表跑到一半时抛出 NoClassDefFoundError，必须全部打进包。');
  }
}
ok(`DbInit 全部 ${dbInitClasses.length} 个 class 已进包（两个查找目录均已核对）`);

// SQL 清单：两套方言的必装脚本都必须齐备，少一份就会静默少表。
// 份数以 install.sh 的 SQL_FILES 为准（脚本清单真实长度）；这里不写死数字，
// 因为写死的数字漂了没人报错——它已经在「13 份」这个旧值上漂过一次
// （历史事实，不是当前值：021/022 各加一份后仍写着 13，而按清单存在性判定，
//  所以从来没红过。当前份数以 install.sh 的 SQL_FILES 数组长度为准）。
// 份数的权威校验在 SqlManifestTest.commentScriptCountMatchesArray()。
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
    '013_sys_user.sql', '014_fact_revision.sql', '015_research_project.sql',
    '016_research_export.sql', '019_etl_watermark.sql', '021_dataset_manifest.sql',
    '022_research_pack_task.sql', '023_dataset_snapshot_batch.sql',
    '027_rbac.sql', '025_stg_diagnosis.sql', '026_fact_diagnosis.sql',
    '029_project_step.sql', '028_topics.sql', '030_notify.sql', '031_datasource.sql',
    '032_project_cohort_batch.sql',
    '033_home.sql', '034_notify.sql',
    '035_tags.sql', '036_etl_ctrl.sql',
    '037_pack_extra_figures.sql', '038_variable_def.sql',
    '040_literature.sql',
    // 042/043 是课题伦理字段与修订记录（2026-12-08）。两者都自动执行：
    // 042 缺了课题页保存会 400；043 缺了「改过两版」与「改过一版」在库里
    // 长得一样 —— 而那正是审计要回答的问题。
    '042_project_ethics.sql', '043_ethic_revision.sql',
    '044_etl_gateway.sql',
    '045_gateway_record_key.sql',
    '046_research_data_entry.sql',
    // 047 把 RULE-DQ-ALERT 的收件人从 @owner 改成 @admins。
    // 缺了它，老库上这条规则仍然发不出去（030 种子用 WHERE NOT EXISTS 不会重跑）。
    '047_notify_fix_dq_receivers.sql',
    // 048 伦理批件到期提醒规则。缺了它，EthicScanner 扫到的到期批件没人收到通知
    // —— 批件过期后继续做研究属于违规，这是合规红线。
    '048_ethic_notify_rules.sql',
    // 049 里程碑临期提醒分三档。缺了它，MilestoneScanner emit 的
    // MILESTONE_DUE_SOON / MILESTONE_DUE_TODAY 没有规则命中 = 提醒发不出去。
    '049_milestone_tiers.sql',
    // 052 追平 fact_diagnosis 两个主要诊断标志的列注释（2026-12 口径改造）。
    // 只改注释、无结构/数据变更、可重复执行。缺了它库里留着旧注释
    // 「is_primary = 源 diag_type_name 为主要诊断」，而那句在 B 院已不成立
    // （该取值 0 行）—— 下一个人会照着旧注释把写死字符串的 bug 装回来。
    // 不建表，故不进 KEY_TABLES。
    '052_diag_primary_semantics.sql',
    '053_baseline_snapshot.sql',
    '054_study_examples.sql',
  ];
  const miss = expected.filter((f) => !files.includes(f));
  if (miss.length) die(`sql/${dialect} 缺脚本: ${miss.join(', ')}`);

  // 可选脚本：随包交付但 install.sh 绝不自动执行。
  // 单独登记而不是混进 expected：混进去会让「包里有但没跑」被当成缺脚本，
  // 而不登记又会落进 extra 的泛化警告里 —— 那条警告说的是
  // 「有未登记脚本」，与「这份脚本按设计就不该自动执行」是两回事，
  // 运维看到会以为打包漏了登记。
  //
  // 017：大表建索引，按需 opt-in。
  // 018：一次性数据修复，内含真实 DELETE，必须由运维在确认重复形态后手工执行。
  // 020：存量库升级（事实表主键去 load_batch），要重建整表 + 停 ETL，走维护窗口。
  // 024：dim_stay 两列假 0 的数据纠正。全新库不需要（004 已改 DEFAULT NULL），
  //      存量库才要跑，故与 020 同属「随包交付但不自动执行」。
  //      漏跑不会崩，只会让 Table 1 继续显示「非计划入科 100.0%」——
  //      一条看着完全正常的假结论，比报错更难发现。
  // 039：v1.4.8 的清库重搬处置（仅 dm）。含 30 条 TRUNCATE，绝不能自动执行；
  //      但必须随包交付——旧口径的现场升级后 read() 会因 watermark_type
  //      由 id 变 time_id 而拒绝续跑，得靠它告诉运维该清哪些、怎么核对。
  //      MySQL 侧没有对应脚本（A 院源 id 是 BIGINT，无 UUID 混入问题），
  //      故只在 dm 目录登记。
  const optional = [
    '017_perf_index.sql', '018_factor_batch_dedup.sql', '020_fact_pk_drop_batch.sql',
    '024_stay_flags_unknown.sql',
    // 041 是文献库种子数据（722 条 INSERT）。随包交付但不自动执行：
    // 内网抓不了数据，不带就等于「装完是个空库」；但各院学科范围不同，
    // 自动灌一遍只会让「先清掉再导自己的」成为第一步。见 install.sh 同项注释。
    '041_literature_seed.sql',
    // 050 是 ETL 搁浅的只读诊断（6 条判据，纯 SELECT）。不自动执行——
    // 装机时没有搁浅数据，跑完只会印一堆 0 行，被当成「已检查、没问题」。
    // 用途是故障时手工执行；内网传不进文件，包里没有就得凭记忆手写 SQL，
    // 而每条判据的口径（判据 4 只数非 stg_ 通道、判据 6 看值不看 type）
    // 都是踩过坑才定下来的。见 install.sh 同项注释。
    '050_stranded_check.sql',
    // 051 是方向 C（区间取数）配套的 STG 批号索引补丁。随包交付但不自动执行，
    // 与 017 同一处理。watch：017 是「可选优化」，051 是「方向 C 生效的前提」——
    // 不跑它功能正确但每次装载 3 次全表扫，观测表 1,753 万行会顶穿
    // socketTimeout=15000。见 install.sh 同项注释。
    '051_etl_batch_index.sql',
  ];
  if (dialect === 'dm') {
    optional.push('039_v148_full_reload_prep.sql');
  }
  const optionalMiss = optional.filter((f) => !files.includes(f));
  if (optionalMiss.length) die(`sql/${dialect} 缺可选脚本: ${optionalMiss.join(', ')}`);

  // install-all.sql 是 5.2b 刚合成的产物，就落在这个目录里。
  // 不排除它，每次打包都会报「有未登记脚本: install-all.sql」——
  // 而那条警告的本意是「有人加了脚本但忘了登记」，被自己的产物触发后
  // 会让人习以为常，真出现未登记脚本时反而没人看了。
  const extra = files.filter((f) => !expected.includes(f) && !optional.includes(f)
      && f !== 'install-all.sql');
  if (extra.length) warn(`sql/${dialect} 有未登记脚本: ${extra.join(', ')}`);
  info(`sql/${dialect}: ${expected.length + optional.length} 份齐全`
      + `（含可选脚本 ${optional.length} 份，不自动执行）`);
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

// 「包版本」与「jar 内声明的版本」可能不同 —— 当本轮没重编 jar 时（--no-build
// 复用上一轮产物），jar 里的 META-INF/maven/.../pom.properties 仍是旧版本号。
// 这不是错误，是刻意的取舍：重编会改变字节（JAR 内嵌构建时间），使既有回归
// 结论对应的实体消失、必须全部重验。但**必须写进 VERSION.txt**，否则审计时
// 看到「交付版本 1.4.1、jar 自称 1.4.0」会以为是打包事故。
// ⚠️ 不要把这个版本号写死成字面量：写死的话 v1.4.2 重编后这句话就成了假的。
//    这里直接读 jar 内的实际声明，只有「不一致」时才追加说明，永远自洽。
const jarInnerVer = (() => {
  try {
    const buf = fs.readFileSync(path.join(stageDir, 'app', jarVersioned));
    const { entries } = readCentralDirectory(buf);
    const pe = entries.find((e) => /^META-INF\/maven\/[^/]+\/[^/]+\/pom\.properties$/.test(e.name));
    if (!pe) return '';
    const m = /^version[ \t]*=[ \t]*(\S+)[ \t]*$/m.exec(readZipEntryText(buf, pe));
    return m ? m[1] : '';
  } catch (e) {
    return '';   // 读不出来就不写这句，绝不因为一句附注让整包出不来
  }
})();
// 是否本轮复用了旧 jar。判据用 --no-build 与版本不一致两者取或：
// 只认 --no-build 会漏掉「未传 --no-build 但因复用缓存而字节未变」的情况，
// 只认版本不一致又会在恰巧同版本时漏报。
const jarReused = opt.noBuild || (jarInnerVer !== '' && jarInnerVer !== (opt.dev ? pomVer : baseVer));

const versionTxt = [
  'product      = zing-ccr-platform',
  `version      = ${opt.dev ? pomVer : baseVer}`,
  `build_time   = ${new Date().toISOString()}`,
  `build_host   = ${require('os').hostname()}`,
  `built_by     = ${process.env.USERNAME || process.env.USER || 'unknown'}`,
  // JVM 把 -version 写到 stderr，execSync 只回传 stdout：不加 2>&1 时这一行是空的。
  // 医疗软件审计要看版本文件，空版本行不能留在交付包里。
  `java_version = ${(trySh('java -version 2>&1').out.split('\n')[0] || '').replace(/"/g, '').trim()}`,
  `pom_version  = ${pomVer}`,
  `jar_sha256   = ${jarSha}`,
  // 原来两个分支都写 'not-included'（三元两边一模一样），等于把「镜像从未进包」
  // 这个事实伪装成「本次恰好没带」。现在如实反映真实状态。
  `image_sha256 = ${imageSha}`,
  // 架构必须与部署机一致。docker load 不校验，docker run 才报 exec format error。
  `image_arch   = ${imageArch}`,
  `host_arch    = ${(require('os').arch() || 'unknown')}（打包机 uname 口径，仅供对照）`,
  `git_commit   = ${gitCommit}`,
  // 显式 --no-image 出包时必须写进 notes：否则现场只看到 image_sha256=not-included，
  // 分不清是「本次故意不带」还是「打包器漏了」，而这个区别决定该找谁解决。
  `notes        = ${opt.dev ? '开发期试打包，不可交付；' : ''}`
                + `含 sql/mysql 与 sql/dm 两套方言初始化脚本；安装用 setup.sh`
                + `${optNoImage ? '；⚠️ 本包不含镜像（--no-image），只能用于宿主机直连部署，不能用于容器模式' : ''}`
                // 复用旧 jar 时必须交代清楚，否则「交付版本 1.4.1 / jar 自称 1.4.0」
                // 在审计眼里就是事故。这句话由上面读出的 jarInnerVer 驱动，
                // 不写死版本号，重编后自动消失。
                + `${jarReused && jarInnerVer ? `；jar 沿用 v${jarInnerVer} 的构建产物` : ''}`
                + `${jarReused ? `（sha256 ${jarSha.slice(0, 8)}…），本次未重新编译 Java 源码；`
                    + `重编会改变字节使既有回归结论失效，故不重编` : ''}`,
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
// ⚠️ 第三个参数是 zip 内的顶层目录名，传 ZIP_TOP 而不是 PKG_NAME：
//    传 PKG_NAME 会让解压产生带版本号的新目录，升级几次就堆几份。
const entryCount = writeZip(zipPath, stageDir, ZIP_TOP);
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
  restored = path.join(verifyDir, ZIP_TOP);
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

// 镜像单独核对：几百 MB 的条目最容易在压缩/解压这一层出问题，
// 而它恰恰是「装不上」的那一项。体积也要对得上，不能只看文件存在。
if (!optNoImage) {
  const imgBack = path.join(restored, 'image', IMG_TAR);
  if (!fs.existsSync(imgBack)) {
    die(`解压后缺少 image/${IMG_TAR}`, 'zip 环节丢了镜像，现场容器模式一定装不上。');
  }
  const srcSize = fs.statSync(path.join(stageDir, 'image', IMG_TAR)).size;
  const bakSize = fs.statSync(imgBack).size;
  if (srcSize !== bakSize) {
    die(`解压后镜像大小不符（原 ${srcSize} → 解出 ${bakSize}）`,
        '镜像 tar 被截断，docker load 会失败。');
  }
  ok(`解压后 image/${IMG_TAR} 完整（${sizeMB(imgBack)}，字节数一致）`);
}
// zip 压缩/解压这一层单独再核对一遍全部 class：
// 上面的 stageDir 检查只证明「放进了暂存目录」，而现场拿到的是 zip。
for (const c of dbInitClasses) {
  if (!fs.existsSync(path.join(restored, 'tools', 'db-init', c))) {
    die(`解压后 tools/db-init/ 缺少 ${c}`, 'zip 环节丢了 class，现场建表会中途崩溃。');
  }
}
ok(`解压后 DbInit 全部 ${dbInitClasses.length} 个 class 仍在（zip 环节无丢失）`);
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
console.log(`\n  包内顶层: ${ZIP_TOP}/（固定名，升级不产生新目录）`);
console.log(`  现场安装: 解压后 cd ${ZIP_TOP} && bash setup.sh --env=ccr-install.conf`);
console.log(`  完整性:   sha256sum -c ${PKG_NAME}.zip.sha256`);
if (opt.dev) console.log(`\n  ${C.yellow}[注意] 这是开发期包（含 -SNAPSHOT），不可交付院方。${C.reset}`);
console.log(`${C.bold}${'='.repeat(64)}${C.reset}\n`);
