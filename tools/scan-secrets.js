/**
 * 上传前涉密扫描。
 *
 * 本项目含院内真实库连接信息与患者数据路径，一旦推送到公开仓库即构成泄露。
 * 该脚本在 git init / push 前必须跑通，是《打包与版本管理规范》之外的独立红线。
 *
 * 用法：node tools/scan-secrets.js
 * 退出码：0 干净，1 命中敏感内容
 */

const fs = require('fs');
const path = require('path');

const ROOT = path.resolve(__dirname, '..');
const SKIP_DIRS = /^(target|\.git|node_modules|dist|\.idea|\.codebuddy)$/;

// 按危害程度分级：BLOCK 必须处理，WARN 需人工确认
const RULES = [
    // 不写死具体口令，只匹配其格式，避免扫描器自身成为泄露点
    { name: '数据库口令', re: /Sa_\d{8}/g, level: 'BLOCK' },
    // 只认 Sa_ 格式会漏掉别的口令（实测漏过 root 的口令）；这里查「PWD 直接赋字面量」这一形态
    { name: '代码内硬编码口令', re: /\b(?:MY_|DM_|DB_)?PWD\s*=\s*"[^"]{4,}"/g, level: 'BLOCK' },
    { name: '代码内硬编码账号', re: /\b(?:MY_|DM_|DB_)?USER\s*=\s*"(?:root|sysdba|sa|admin|zing)\s*"[,;]/gi, level: 'BLOCK' },
    { name: '内网 IP', re: /\b(?:172|10|192\.168)\.\d{1,3}\.\d{1,3}\.\d{1,3}\b/g, level: 'BLOCK' },
    { name: '明文本地密码字段', re: /password\s*[:=]\s*["']?([A-Za-z0-9_@#$%^&*!]{6,})["']?/gi, level: 'WARN' },
    { name: '达梦端口+主机串', re: /jdbc:dm:\/\/[^\s"']+/gi, level: 'WARN' },
    { name: '身份证/姓名样例', re: /(idcard|id_card|patient_name)\s*[:=]\s*["'][^"']{2,}["']/gi, level: 'WARN' },
];

const hits = [];

/**
 * 该路径是否被 .gitignore 忽略。
 * <p>
 * 用 `git check-ignore` 而不是自己解析 .gitignore：忽略规则支持通配、目录继承、
 * 否定模式等，手写一套只会漏判，而漏判的后果是「本该扫的文件被跳过」。
 * <p>
 * 失败方向必须保守：git 不存在或调用失败时返回 false（即「未忽略、照常扫描」）。
 * 宁可多扫一遍，不可误跳过——扫描器的错误方向决定了它是保护还是隐患。
 * <p>
 * 结果按目录缓存：walk 会逐文件调用，逐个起进程会慢到不可接受。
 */
const ignoreCache = new Map();
let gitUsable = null;

/**
 * 一次性取回全部被忽略的路径，避免逐文件起 git 进程。
 * <p>
 * 第一版是每个文件调一次 `git check-ignore`，实测把扫描耗时从 150ms 拖到 9.8s——
 * 门禁一旦变慢，人就不愿意在提交前跑它，等于自废。
 * `git ls-files --others --ignored --exclude-standard` 一次列出所有被忽略的未跟踪文件。
 * <p>
 * 注意它只覆盖「未跟踪且被忽略」的文件。已被跟踪的不可能被忽略，无需处理。
 */
function loadIgnoredSet() {
    try {
        require('child_process').execFileSync('git', ['--version'], { stdio: 'ignore' });
    } catch {
        gitUsable = false;
        return;
    }
    gitUsable = true;
    try {
        const out = require('child_process').execFileSync(
            'git', ['-C', ROOT, 'ls-files', '--others', '--ignored', '--exclude-standard'],
            { encoding: 'utf8', cwd: ROOT, maxBuffer: 16 * 1024 * 1024 });
        for (const line of out.split(/\r?\n/)) {
            const rel = line.trim();
            if (rel) ignoreCache.set(rel.replace(/\\/g, '/'), true);
        }
    } catch {
        // 调用失败时集合为空 → 全部照常扫描（保守方向）
    }
}

function isGitIgnored(absPath) {
    if (gitUsable === false) return false; // git 不可用：不跳过
    const rel = path.relative(ROOT, absPath).replace(/\\/g, '/');
    return ignoreCache.has(rel);
}

function walk(dir) {
    for (const f of fs.readdirSync(dir)) {
        if (SKIP_DIRS.test(f)) continue;
        const p = path.join(dir, f);
        let st;
        try { st = fs.statSync(p); } catch { continue; }
        if (st.isDirectory()) { walk(p); continue; }
        if (!/\.(md|yml|yaml|java|js|sh|sql|html|css|xml|properties|txt|json)$/.test(f)) continue;
        if (st.size > 3 * 1024 * 1024) continue;

        // 被 .gitignore 忽略的本地文件不参与扫描。
        // 理由：这类文件（如 dm-probe.local.properties）本来就是本机连库用的凭据，
        // 它绝不会进仓库，扫它只会产生一个永远无法清除的阻断——
        // 结果是门禁长期红着，人们开始习惯性忽略告警，真正该拦的反而被淹掉。
        // 判定交给 git 自己（git check-ignore），不在这里重新实现一套匹配规则。
        if (isGitIgnored(p)) continue;

        let text;
        try { text = fs.readFileSync(p, 'utf8'); } catch { continue; }

        scanText(path.relative(ROOT, p).replace(/\\/g, '/'), text);
    }
}

/** 对单份文本套用全部规则。工作区扫描与暂存区扫描共用，避免两处规则漂移。 */
function scanText(label, text) {
    for (const rule of RULES) {
        const lines = text.split(/\r?\n/);
        for (let i = 0; i < lines.length; i++) {
            rule.re.lastIndex = 0;
            if (!rule.re.test(lines[i])) continue;
            hits.push({
                level: rule.level,
                rule: rule.name,
                file: label,
                line: i + 1,
                text: lines[i].trim().slice(0, 100),
            });
        }
    }
}

const SCAN_EXT = /\.(md|yml|yaml|java|js|sh|sql|html|css|xml|properties|txt|json)$/;

/**
 * 只扫暂存区（index）内容——pre-commit 钩子用这一模式。
 * <p>
 * 为什么不直接扫工作区：钩子若扫整个工作区，**未暂存的文件也会阻断提交**。
 * 本项目有两个 AI 共用同一工作区，A 方未提交的半成品（例如一份还没打码的勘查文档）
 * 会连带卡死 B 方的每一次提交，双方互为阻塞。
 * <p>
 * 只扫 index 才是精确语义：这里的内容正是「即将进入仓库的东西」。
 * 它还能正确处理部分暂存（工作区与 index 不一致）——此时提交的是 index 版本。
 */
function scanStaged() {
    let out;
    try {
        out = require('child_process').execFileSync(
            'git', ['-C', ROOT, 'diff', '--cached', '--name-only', '--diff-filter=ACM'],
            { encoding: 'utf8', maxBuffer: 16 * 1024 * 1024 });
    } catch (e) {
        // 取不到暂存清单时不能放行：钩子的失败方向必须是「拦住」
        console.log('无法读取暂存区清单：' + e.message);
        process.exit(2);
    }

    let scanned = 0;
    for (const raw of out.split(/\r?\n/)) {
        const rel = raw.trim();
        if (!rel || !SCAN_EXT.test(rel)) continue;
        let text;
        try {
            // `git show :path` 取 index 中的内容，而非工作区文件
            text = require('child_process').execFileSync(
                'git', ['-C', ROOT, 'show', ':' + rel],
                { encoding: 'utf8', maxBuffer: 16 * 1024 * 1024 });
        } catch {
            continue; // 该路径在 index 中不是普通文件（如子模块），跳过
        }
        scanned++;
        scanText(rel, text);
    }
    return scanned;
}

// --staged：只扫暂存区（pre-commit 钩子用，避免连带阻断他人的未暂存工作）
const stagedMode = process.argv.includes('--staged');

let scannedCount = null;
if (stagedMode) {
    scannedCount = scanStaged();
} else {
    loadIgnoredSet();
    walk(ROOT);
}

const blocks = hits.filter(h => h.level === 'BLOCK');
const warns = hits.filter(h => h.level === 'WARN');

console.log(stagedMode ? '涉密扫描（仅暂存区）' : '上传前涉密扫描');
console.log('  根目录: ' + ROOT);
if (stagedMode) {
    console.log('  暂存文件: ' + scannedCount + ' 个参与扫描');
}
console.log('');

if (blocks.length) {
    console.log('【阻断】' + blocks.length + ' 处，必须处理后才能推送：');
    blocks.forEach(h => console.log('  - [' + h.rule + '] ' + h.file + ':' + h.line));
    console.log('');
}

if (warns.length) {
    console.log('【确认】' + warns.length + ' 处，需人工判断是否可为公开内容：');
    warns.slice(0, 20).forEach(h => console.log('  - [' + h.rule + '] ' + h.file + ':' + h.line + '  ' + h.text));
    if (warns.length > 20) console.log('  ... 另有 ' + (warns.length - 20) + ' 处');
    console.log('');
}

// 结论行必须无条件输出。
// 原先只阻断项存在时才走到结尾的 exit 分支，只有【确认】项时脚本列完明细就结束，
// 没有任何「结果：…」——单跑看不出问题，但接入 tools/check-all.js 后，
// 聚合层拿不到结论行，只能把最后一条明细当结论显示，看起来像"通过"又像"阻断"。
console.log(warns.length || blocks.length
    ? '结果：' + (blocks.length ? '存在 ' + blocks.length + ' 处阻断' : '无阻断') + '，' + warns.length + ' 处待确认'
    : '结果：未发现敏感信息');

process.exit(blocks.length ? 1 : 0);
