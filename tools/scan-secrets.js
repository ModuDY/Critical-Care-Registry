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

function isGitIgnored(absPath) {
    // 先确认 git 可用（只探一次）。不可用时不做任何跳过。
    if (gitUsable === null) {
        try {
            require('child_process').execFileSync('git', ['--version'], { stdio: 'ignore' });
            gitUsable = true;
        } catch {
            gitUsable = false;
        }
    }
    if (!gitUsable) return false;

    const rel = path.relative(ROOT, absPath).replace(/\\/g, '/');
    if (ignoreCache.has(rel)) return ignoreCache.get(rel);

    let ignored = false;
    try {
        // 退出码 0 = 被忽略，1 = 未被忽略，128 = 出错（按未忽略处理）
        require('child_process').execFileSync(
            'git', ['-C', ROOT, 'check-ignore', '-q', rel], { stdio: 'ignore' });
        ignored = true;
    } catch (e) {
        ignored = false;
    }
    ignoreCache.set(rel, ignored);
    return ignored;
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

        for (const rule of RULES) {
            const lines = text.split(/\r?\n/);
            for (let i = 0; i < lines.length; i++) {
                rule.re.lastIndex = 0;
                if (!rule.re.test(lines[i])) continue;
                hits.push({
                    level: rule.level,
                    rule: rule.name,
                    file: path.relative(ROOT, p).replace(/\\/g, '/'),
                    line: i + 1,
                    text: lines[i].trim().slice(0, 100),
                });
            }
        }
    }
}

walk(ROOT);

const blocks = hits.filter(h => h.level === 'BLOCK');
const warns = hits.filter(h => h.level === 'WARN');

console.log('上传前涉密扫描');
console.log('  根目录: ' + ROOT);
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

if (!blocks.length && !warns.length) {
    console.log('结果：未发现敏感内容');
}

process.exit(blocks.length ? 1 : 0);
