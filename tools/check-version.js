/**
 * 打包前版本一致性校验。
 * 依据《打包与版本管理规范》§3.3、§4。
 *
 * 用法：
 *   node tools/check-version.js            # 开发期检查（允许 -SNAPSHOT）
 *   node tools/check-version.js --release  # 出包检查（禁止 -SNAPSHOT）
 *   node tools/check-version.js --release v1.0.0   # 出包并核对指定版本
 *
 * 退出码：0 = 可出包；1 = 存在阻断项。
 */

const fs = require('fs');
const path = require('path');

const ROOT = path.resolve(__dirname, '..');

const args = process.argv.slice(2);
const release = args.includes('--release');
const printOnly = args.includes('--print-version');
const expectVer = args.filter(a => /^v?\d/.test(a))[0];

let blockers = [];
let warns = [];

function read(rel) {
    const p = path.join(ROOT, rel);
    if (!fs.existsSync(p)) {
        blockers.push(`文件缺失：${rel}`);
        return '';
    }
    return fs.readFileSync(p, 'utf8');
}

function fail(msg) { blockers.push(msg); }
function warn(msg) { warns.push(msg); }

// ---------- 1. pom.xml 版本 ----------
const pom = read('pom.xml');

// 取 project 自身的 <version>。
// 关键：必须先剥掉 <parent> 整块，否则会取到 spring-boot-starter-parent 的版本
// （实测该写法把 3.5.0 误报成 3.3.5）。
let pomVer = null;
const pomNoParent = pom.replace(/<parent>[\s\S]*?<\/parent>/g, '');
const pomMatch = pomNoParent.match(/<version>([^<]+)<\/version>/);
if (pomMatch) {
    pomVer = pomMatch[1].trim();
} else {
    fail('无法从 pom.xml 解析 <version>（未找到 project 版本）');
}

if (pomVer) {
    const fmt = /^\d+\.\d+\.\d+(-SNAPSHOT)?$/;
    if (!fmt.test(pomVer)) {
        fail(`pom.xml 版本格式非法：${pomVer}（应为 MAJOR.MINOR.PATCH 或加 -SNAPSHOT）`);
    }

    if (release && pomVer.includes('-SNAPSHOT')) {
        fail(`出包禁止 -SNAPSHOT：pom.xml 当前为 ${pomVer}，须先定版为 ${pomVer.replace('-SNAPSHOT', '')}`);
    }

    if (release && expectVer) {
        const norm = expectVer.replace(/^v/, '');
        if (norm !== pomVer) {
            fail(`指定版本 v${norm} 与 pom.xml（${pomVer}）不一致`);
        }
    }

    // MAJOR 合理性提示：文档版本号混入软件版本号的典型症状
    const major = parseInt(pomVer.split('.')[0], 10);
    if (major >= 2 && release) {
        warn(`MAJOR=${major} 偏大。若这是把方案文档版本当作软件版本，需按规范 §1.3 重置为 1.x`);
    }
}

// ---------- 2. Dockerfile 不得硬编码版本 ----------
const df = read('deploy/Dockerfile');
if (df) {
    // LABEL org.opencontainers.image.version="vX.Y.Z"
    const label = df.match(/org\.opencontainers\.image\.version\s*=\s*"[^"]*"/);
    if (label && !label[0].includes('<')) {
        const m = label[0].match(/"([^"]+)"/);
        if (m && /v?\d+\.\d+/.test(m[1])) {
            fail(`deploy/Dockerfile ${label[0]} 硬编码版本，应改为构建参数注入（规范 §1.1）`);
        }
    }

    // 注释中的 docker build -t 示例若写死版本，同样会误导
    const buildTag = df.match(/docker build -t\s+[^\s]*:v?(\d+\.\d+[^\s\\]*)/);
    if (buildTag) {
        fail(`deploy/Dockerfile 注释示例写死 tag（${buildTag[1]}），应改用 <版本> 占位（规范 §1.1）`);
    }
}

// ---------- 3. run.sh 不得硬编码版本 ----------
const runSh = read('deploy/run.sh');
if (runSh) {
    const img = runSh.match(/IMAGE="?\$\{?IMAGE:-?([^}"\n]*)"/);
    if (img && /v?\d+\.\d+\.\d+/.test(img[1])) {
        fail(`deploy/run.sh IMAGE 默认值写死版本（${img[1]}），应要求外部传入（规范 §1.1）`);
    }
    if (/IMAGE="zing-ccr-platform:v\d/.test(runSh)) {
        fail('deploy/run.sh IMAGE 硬编码版本 tag');
    }
}

// ---------- 4. dist/ 必须被忽略 ----------
const gi = read('.gitignore');
if (gi && !/^\s*dist\//m.test(gi)) {
    fail('.gitignore 未忽略 dist/ —— 30 MB 级交付包会被提交入库（规范 §6 R4）');
}

// ---------- 5. git 可追溯性 ----------
if (!fs.existsSync(path.join(ROOT, '.git'))) {
    warn('当前目录不是 git 仓库，无法记录 git_commit。包内只能写 no-git（规范 §6 R1）');
}

// ---------- 输出 ----------
// --print-version 必须最先返回且只输出裸版本号：
// 若先打印头部，shell 里 $(...) 捕到的是整段文字，会把镜像 tag 写成乱码。
if (printOnly) {
    if (pomVer) {
        process.stdout.write(pomVer.replace('-SNAPSHOT', '') + '\n');
        process.exit(0);
    }
    process.exit(1);
}

const ok = blockers.length === 0;

console.log('打包版本一致性校验');
console.log('  模式    : ' + (release ? '出包（禁止 -SNAPSHOT）' : '开发期'));
console.log('  pom 版本: ' + (pomVer || '解析失败'));
if (pomVer) {
    const base = pomVer.replace('-SNAPSHOT', '');
    console.log('  标准包名: zing-ccr-platform-v' + base + '.zip');
    console.log('  镜像 tag: zing-ccr-platform:v' + base);
}
console.log('');

if (warns.length) {
    console.log('警告：');
    warns.forEach(w => console.log('  - ' + w));
    console.log('');
}

if (blockers.length) {
    console.log('阻断项：');
    blockers.forEach(b => console.log('  - ' + b));
    console.log('');
}

console.log(ok ? '结果：可出包' : `结果：不可出包（${blockers.length} 项阻断）`);
process.exit(ok ? 0 : 1);
