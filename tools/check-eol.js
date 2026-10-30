/**
 * 交付脚本行尾校验。依据 .gitattributes 的 eol=lf 约定。
 *
 * 用法：
 *   node tools/check-eol.js              # 检查交付相关文件
 *   node tools/check-eol.js --all        # 检查全仓文本文件
 *
 * 退出码：0 通过；1 仓库内存在 CRLF（真正要拦的）；工作区差异只告警不失败。
 *
 * 【为什么把「仓库」与「工作区」分开判定】
 * 一开始的判断是错的，留下记录以免重犯：
 * Windows 下 core.autocrlf=true 会把检出的文件变 CRLF，于是工作区里
 * 几乎每个文件都是 CRLF。若只看工作区，会得出「全仓 CRLF 污染」的结论；
 * 而 `git ls-files --eol` 显示 i/lf、w/crlf——仓库里其实是干净的 LF。
 * 交付走 git archive，导出物实测全部 LF（entrypoint.sh 33 行、001 65 行均无 CR）。
 * 所以「工作区 CRLF」是本地检出形态，既不是缺陷，也不该让检查失败。
 * 真正该拦的只有一种：仓库内（i 列）不是 lf。
 *
 * 【为什么必须用 git ls-files --eol，而不能自己读文件判定】
 * 排查时还犯过第二个错：用 PowerShell `Out-String` 读文件后数 CRLF，
 * 它把输出行按 CRLF 重新拼装，于是「每个文件 100% CRLF」，与事实相反。
 * 任何会重排行的中间层都不能用来判定行尾。本工具直接调 git，
 * 且保留一个自检用例，确认解析出的 i/w 两列可信后再下结论。
 */

const { execFileSync } = require('child_process');
const path = require('path');

const ROOT = path.resolve(__dirname, '..');

/** 在 Linux 容器/宿主上被直接执行或解析的文件——这些一旦进包是 CRLF 就会出事 */
const MUST_LF = [
    { p: 'deploy/entrypoint.sh', why: '容器 ENTRYPOINT，CRLF 报 bad interpreter: /bin/sh^M' },
    { p: 'deploy/run.sh', why: '宿主启动脚本，CRLF 报 bad interpreter' },
    { p: 'deploy/Dockerfile', why: '构建解析，CRLF 可能使 RUN 续行符失效' },
    { dir: 'deploy/sql', ext: ['.sql'], why: 'DBA 在 Linux 侧执行建库/建表脚本' },
    { dir: 'src/main/resources/dialect', ext: ['.sql'], why: '随 jar 进容器后执行' },
];

/**
 * 调 git 拿真实行尾信息。
 * 输出形如：`i/lf    w/crlf  attr/text eol=lf      \tREADME.md`
 */
function gitEol(paths) {
    const args = ['-C', ROOT, 'ls-files', '--eol', '--'].concat(paths);
    const raw = execFileSync('git', args, { encoding: 'utf8' });
    const rows = [];
    for (const line of raw.split(/\r?\n/)) {
        if (!line.trim()) continue;
        const m = line.match(/^i\/(\S+)\s+w\/(\S+)\s+(.*?)\t(.*)$/);
        if (!m) continue;
        rows.push({ index: m[1], worktree: m[2], attrs: m[3].trim(), file: m[4] });
    }
    return rows;
}

/** 自检：确认 git 输出解析可靠，且确实能区分 i/ 与 w/ */
function selfTest(rows) {
    if (rows.length === 0) {
        throw new Error('自检失败：git ls-files --eol 未返回任何行，无法据此判断行尾。');
    }
    const kinds = new Set(rows.map((r) => r.index).concat(rows.map((r) => r.worktree)));
    if (!kinds.has('lf')) {
        throw new Error('自检失败：未观察到任何 lf 行尾，解析可能有误，停止下结论。');
    }
}

function expand(rule) {
    const fs = require('fs');
    const out = [];
    const collect = (dirAbs) => {
        if (!fs.existsSync(dirAbs)) return;
        for (const name of fs.readdirSync(dirAbs)) {
            if (/^(target|\.git|node_modules)$/.test(name)) continue;
            const abs = path.join(dirAbs, name);
            if (fs.statSync(abs).isDirectory()) collect(abs);
            else if (!rule.ext || rule.ext.some((e) => name.endsWith(e))) {
                out.push(path.relative(ROOT, abs).replace(/\\/g, '/'));
            }
        }
    };
    if (rule.p) out.push(rule.p);
    else collect(path.join(ROOT, rule.dir));
    return out;
}

function main() {
    const all = process.argv.includes('--all');
    const whyOf = {};
    const targets = [];

    if (all) {
        const rows = gitEol(['.']);
        selfTest(rows);
        for (const r of rows) {
            targets.push(r.file);
            whyOf[r.file] = '全仓文本文件约定 LF';
        }
    } else {
        for (const rule of MUST_LF) {
            for (const f of expand(rule)) {
                targets.push(f);
                whyOf[f] = rule.why;
            }
        }
    }

    const rows = gitEol(targets);
    selfTest(rows);

    const repoProblems = [];   // 仓库内非 LF —— 真缺陷，会让交付物带 CRLF
    const wtNotes = [];        // 仅工作区差异 —— 本地检出形态，不失败

    for (const r of rows) {
        if (r.index === 'lf' || r.index === 'none') {
            if (r.worktree === 'crlf' || r.worktree === 'mixed') {
                wtNotes.push(r);
            }
            continue;
        }
        repoProblems.push(r);
    }

    if (wtNotes.length > 0) {
        console.log('工作区提示（非缺陷，不影响交付）：' + wtNotes.length + ' 个文件在本机被检出为 CRLF');
        console.log('  原因：core.autocrlf=true 会把 eol=lf 的文件检出成 CRLF。');
        console.log('  仓库内（i 列）仍为 lf，交付走 git archive 导出即 LF——已实测确认。');
        console.log('  若要本地也统一：git add --renormalize . 后重新检出。\n');
    }

    if (repoProblems.length === 0) {
        console.log('行尾检查：通过（仓库内 ' + rows.length + ' 个文件均为 LF）');
        return;
    }

    console.log('行尾检查：仓库内有 ' + repoProblems.length + ' 个文件不是 LF\n');
    for (const r of repoProblems) {
        console.log('  ' + r.file);
        console.log('    仓库内：i/' + r.index + '（应为 lf）');
        console.log('    原因：' + (whyOf[r.file] || '约定 LF'));
    }
    console.log('\n修复：git add --renormalize <file> 并提交；确认 .gitattributes 的 eol=lf 已覆盖该类型。');
    process.exit(1);
}

main();
