/**
 * 页面脚本语法检查：把 static 下每个内联 `<script>` 与每个 `.js` 交给 JS 引擎真解析一遍。
 *
 * 用法：
 *   node tools/check-page-scripts.js              # 检查 src/main/resources/static
 *   node tools/check-page-scripts.js --verbose    # 额外列出每个文件扫到的脚本段数
 *
 * 退出码：0 通过；1 有脚本无法解析（页面会整页白屏）。
 *
 * 【为什么需要这一项】
 * 2026-11 有一次提交（986627b）在诊断列的 tooltip 行末漏了一个闭合单引号。
 * 后果是整段内联脚本解析失败：页面一片空白、控制台只有一行 SyntaxError、
 * 服务端不报错、接口也正常——是最难从现象倒推原因的一类故障。
 *
 * 现有 `StaticPageScriptTest` 抓到了它，但**是碰巧**：那条测试数的是括号，
 * 不是语法。漏掉的引号把后面 `['outcome', …]` 一起吞进字符串，括号计数才失衡。
 * 换一处漏引号（例如在块的最后一行）、或少一个分号、或多一个全角字符，
 * 括号数量不变，那条测试照样绿，而页面已经打不开。
 *
 * 所以这里换判据：不解释、不数括号，直接让 V8 解析。它给出的错误位置
 * （文件名 + 行号）就是修复入口，不需要人再去猜。
 *
 * 【与 StaticPageScriptTest 的判据必须一致】
 *   · 跳过 `<script src=...>` 外链（不是本文件的代码，读不到内容）
 *   · 内联块为空、或整块既无 `function` 也无 `=>` 的跳过（判据照抄测试）
 * 两处判据一旦分叉，就会出现「测试绿了但门禁红」或反向，两边都不可信。
 * `.js` 文件不套用这条跳过规则：它们是纯 JS，没有「这不是脚本块」的可能。
 *
 * 【行号必须是 HTML 文件里的绝对行号】
 * 报「块内第 403 行」等于没报——使用者会拿 403 去 HTML 里翻，翻到的是另一个位置。
 * 实现上用 vm.Script 的 lineOffset 把块的起始行偏置进去，让 V8 自己算绝对行号。
 *
 * 【已知边界】
 * 按 classic script 解析（vm.Script）。若将来某个页面脚本改成 ESM
 * （`import`/`export`），这里会报错——那时应当教会本工具识别模块，
 * 而不是给它开一个「import 报错就跳过」的豁免：豁免会把同类真错误一起放过去。
 */

const fs = require('fs');
const path = require('path');
const vm = require('vm');

const ROOT = path.resolve(__dirname, '..');
const SCAN_ROOT = path.join(ROOT, 'src', 'main', 'resources', 'static');

/** 目录遍历时跳过的目录：前两个是构建产物，第三个是依赖 */
const SKIP_DIRS = new Set(['target', '.git', 'node_modules']);

/**
 * 提取内联脚本块。正则与 StaticPageScriptTest.INLINE_SCRIPT 等价：
 * 允许块内出现 `<`（如 `a < b`、字符串里的 `<div>`），只把 `</script` 当结束符。
 * 用 `[\s\S]*?` 会错在另一头：字符串里写 `'</script>'` 时会提前截断，
 * 而那种写法在 HTML 里本来就无法表达，不值得为它牺牲对 `a < b` 的处理。
 */
const INLINE_SCRIPT = /<script(?:\s[^>]*)?>([^<]*(?:<(?![\/]script)[^<]*)*)<\/script>/gi;

/** 与测试一致的「明显不是脚本块」判据：空块，或既无 function 也无箭头函数 */
function looksLikeScriptBlock(js) {
    if (!js || !js.trim()) return false;
    return js.indexOf('function') >= 0 || js.indexOf('=>') >= 0;
}

/** 字符下标 → 所在行号（1 起） */
function lineAt(text, index) {
    let line = 1;
    for (let i = 0; i < index && i < text.length; i++) {
        if (text.charCodeAt(i) === 10) line++;
    }
    return line;
}

/**
 * 编译一段脚本。失败时返回 {line, message}，成功返回 null。
 *
 * @param {string} code   要解析的脚本源码
 * @param {string} rel    报错用的文件名（相对仓库根）
 * @param {number} lineOffset 该段脚本第一行在文件中的行号 - 1（HTML 内联块用）
 */
function compile(code, rel, lineOffset) {
    try {
        // 只编译不执行：vm.Script 的构造阶段就是解析阶段，不会跑任何一行
        new vm.Script(code, { filename: rel, lineOffset: lineOffset || 0 });
        return null;
    } catch (e) {
        return { line: lineOfError(e, rel, lineOffset || 0), message: e.message };
    }
}

/** 从异常里取绝对行号；取不到就退回「块起始行」，绝不编一个数 */
function lineOfError(e, rel, lineOffset) {
    const stack = String(e && e.stack ? e.stack : '');
    // stack 首行形如：C:\...\cohort.html:775
    const first = stack.split(/\r?\n/)[0] || '';
    const m = first.match(/:(\d+)\s*$/);
    if (m) {
        const n = Number(m[1]);
        if (Number.isFinite(n) && n > 0) return n;
    }
    return lineOffset + 1;
}

/** 递归收集 .html / .js */
function collectFiles(dirAbs, out) {
    let entries;
    try {
        entries = fs.readdirSync(dirAbs, { withFileTypes: true });
    } catch (e) {
        return out;
    }
    for (const ent of entries) {
        if (SKIP_DIRS.has(ent.name)) continue;
        const abs = path.join(dirAbs, ent.name);
        if (ent.isDirectory()) {
            collectFiles(abs, out);
        } else if (/\.(html|js)$/i.test(ent.name)) {
            out.push(abs);
        }
    }
    return out;
}

/** 扫一个 HTML 文件，返回 {blocks, errors} */
function checkHtml(rel, text, verbose) {
    const errors = [];
    let blocks = 0;
    INLINE_SCRIPT.lastIndex = 0;
    let m;
    while ((m = INLINE_SCRIPT.exec(text)) !== null) {
        const whole = m[0];
        const openEnd = whole.indexOf('>');
        const attrs = openEnd >= 0 ? whole.slice(0, openEnd + 1) : '';
        if (/\bsrc\s*=/i.test(attrs)) continue;              // 外链，读不到内容
        const js = m[1];
        if (!looksLikeScriptBlock(js)) continue;             // 与测试同一判据

        // 内容在 HTML 里的绝对起始位置：块起点 + '<script ...>' 的长度
        const contentStart = m.index + openEnd + 1;
        const startLine = lineAt(text, contentStart);
        blocks++;
        if (verbose) console.log('    ' + rel + ':' + startLine + '  ' + js.split('\n').length + ' 行');

        const bad = compile(js, rel, startLine - 1);
        if (bad) errors.push({ rel: rel, line: bad.line, message: bad.message, kind: '内联脚本' });
    }
    return { blocks: blocks, errors: errors };
}

/** 扫一个 .js 文件：整文件解析，不套用「无 function 就跳过」的判据 */
function checkJs(rel, text) {
    const bad = compile(text, rel, 0);
    return { blocks: 1, errors: bad ? [{ rel: rel, line: bad.line, message: bad.message, kind: 'js 文件' }] : [] };
}

/**
 * 自检：检查器自己必须能判出「我们真的犯过的那类错」，否则它绿着也没意义。
 *
 * 用例照抄 986627b 的形态（行末漏闭合单引号），并额外确认：
 *   · 修好后不再报错（避免永远红）；
 *   · 报出的行号是 HTML 里的绝对行号，不是块内相对行号；
 *   · 没有 function/=> 的块被跳过（与测试同一判据，不能把文案块当脚本）。
 */
function selfTest() {
    const problems = [];

    // 构造一段 HTML：第 1 行声明，第 2-3 行是块前内容，块从第 4 行开始。
    // 块里必须有 function —— 否则会命中「既无 function 也无 => 则跳过」这条判据，
    // 自检就退化成「我没扫它所以它没问题」。真实的页面脚本块都含 function。
    // ---- 用例 A：复现 986627b 的真实形态（行末漏闭合单引号），只断言「检出了」----
    // 不断言行号：未闭合字符串会把后面的代码吞进去，V8 报错位置落在哪一行取决于
    // 后面还有没有引号，那是它的口径，不是我的。这条用例证明的是「这类错拦得住」。
    // 结构照抄 cohort.html 的真实形态：外层数组的元素是内层数组，漏引号发生在
    // 内层数组最后那个字符串的末尾（修法就是补一个 `'`）。
    const brokenHtml = [
        '<!DOCTYPE html>',
        '<html><body>',
        '<script>',
        'function render(){',                            // 第 4 行
        '    var cols = [',                              // 第 5 行
        "        ['x', 'y', '', '',",                    // 第 6 行
        "            '住院级：说明],",                     // 第 7 行 —— 漏了闭合单引号
        "        ['z', 'w']",                            // 第 8 行
        '    ];',                                        // 第 9 行
        '}',                                             // 第 10 行
        '</script>',
        '</body></html>',
    ].join('\n');

    const r1 = checkHtml('selftest-broken.html', brokenHtml, false);
    if (r1.blocks !== 1) {
        // 块都没扫到，后面的断言就没有意义了，先报这个
        problems.push('自检块未被识别（含 function 的内联块被跳过）：blocks=0');
    } else if (r1.errors.length !== 1) {
        problems.push('漏引号未被检出（检出 ' + r1.errors.length + ' 处）');
    } else if (!(r1.errors[0].line >= 4 && r1.errors[0].line <= 10)) {
        problems.push('报错行号落在块外：' + r1.errors[0].line + '（应在本块 4-10 行内）');
    }

    // ---- 用例 B：位置明确的语法错，用来证明报的是 HTML 绝对行号 ----
    // `var b = 2);` 多一个右括号，V8 会精确指到那一行。块内相对行号是 3，
    // 绝对行号是 6 —— 两者不同，才能区分「加了 lineOffset」和「没加」。
    const definiteHtml = [
        '<!DOCTYPE html>',
        '<html><body>',
        '<script>',
        'function render(){',                            // 第 4 行
        'var a = 1;',                                    // 第 5 行
        'var b = 2);',                                   // 第 6 行 —— 多一个 )
        '}',                                             // 第 7 行
        '</script>',
        '</body></html>',
    ].join('\n');
    const r2 = checkHtml('selftest-definite.html', definiteHtml, false);
    if (r2.errors.length !== 1) {
        problems.push('多一个右括号未被检出（检出 ' + r2.errors.length + ' 处）');
    } else if (r2.errors[0].line !== 6) {
        problems.push('行号不是 HTML 绝对行号：期望 6，实际 ' + r2.errors[0].line
            + '（若为 3 说明只报了块内相对行号）');
    }

    // ---- 用例 C：修好之后必须不再报错，否则门禁永远红、谁都会去关掉它 ----
    const fixedHtml = brokenHtml.replace("'住院级：说明],", "'住院级：说明'],");
    const r3 = checkHtml('selftest-fixed.html', fixedHtml, false);
    if (r3.errors.length !== 0) {
        problems.push('修好之后仍然报错（会导致门禁永远红）：' + r3.errors[0].message);
    }
    if (r3.blocks !== 1) {
        problems.push('修好后块数异常：期望 1，实际 ' + r3.blocks);
    }

    // ---- 用例 D：跳过判据与 StaticPageScriptTest 一致：无 function/=> 跳过、外链跳过 ----
    const skipHtml = [
        '<script>var x = 1;</script>',
        '<script src="/js/app.js"></script>',
        '<script>function f(){ return 1; }</script>',
    ].join('\n');
    const r4 = checkHtml('selftest-skip.html', skipHtml, false);
    if (r4.blocks !== 1) {
        problems.push('跳过判据不对：期望只算 1 段，实际 ' + r4.blocks);
    }

    // ---- 用例 E：.js 文件整文件解析，不套用「无 function 就跳过」----
    const r5 = checkJs('selftest.js', 'var a = 1;');
    if (r5.errors.length !== 0) {
        problems.push('无 function 的 .js 文件被误判为错误：' + r5.errors[0].message);
    }
    const r6 = checkJs('selftest-bad.js', 'var a = 1);');
    if (r6.errors.length !== 1) {
        problems.push('.js 文件里的语法错未被检出');
    }

    return problems;
}

function main() {
    const verbose = process.argv.includes('--verbose');
    // 位置参数：只查指定文件（排查单个页面用，例如临时导出一份历史提交来复现）。
    // 不带参数时按门禁口径扫整个 static 目录。
    const extra = process.argv.slice(2).filter((a) => !a.startsWith('--'));

    const selfProblems = selfTest();
    if (selfProblems.length > 0) {
        console.log('页面脚本语法检查：检查器自检未通过，不能据此判定任何页面');
        selfProblems.forEach((p) => console.log('  ' + p));
        console.log('\n结果：阻断（检查器自身失效，先修 tools/check-page-scripts.js）');
        process.exit(1);
    }

    if (extra.length === 0 && !fs.existsSync(SCAN_ROOT)) {
        console.log('页面脚本语法检查：阻断（扫描目录不存在：' + SCAN_ROOT + '）');
        console.log('  目录不存在时「0 个文件通过」与「真的没问题」看起来一样，故判阻断。');
        process.exit(1);
    }

    const files = extra.length > 0
        ? extra.map((p) => path.resolve(p)).sort()
        : collectFiles(SCAN_ROOT, []).sort();
    const errors = [];
    let blocks = 0;

    if (verbose) {
        console.log(extra.length > 0 ? '检查指定文件：\n' : '扫描目录：'
            + path.relative(ROOT, SCAN_ROOT).replace(/\\/g, '/') + '\n');
    }
    for (const abs of files) {
        const rel = path.relative(ROOT, abs).replace(/\\/g, '/');
        if (!fs.existsSync(abs)) {
            errors.push({ rel: rel, line: 0, message: '文件不存在', kind: '参数' });
            continue;
        }
        const text = fs.readFileSync(abs, 'utf8');
        const r = /\.html$/i.test(abs) ? checkHtml(rel, text, verbose) : checkJs(rel, text);
        blocks += r.blocks;
        errors.push.apply(errors, r.errors);
    }

    if (errors.length === 0) {
        console.log('页面脚本语法检查：通过（' + files.length + ' 个文件、' + blocks + ' 段脚本全部可解析）');
        return;
    }

    console.log('页面脚本语法检查：' + errors.length + ' 段脚本无法解析（该页面会整页白屏、控制台只有一行 SyntaxError）\n');
    for (const e of errors) {
        console.log('  ' + e.rel + ':' + e.line + '   （' + e.kind + '）');
        console.log('    ' + e.message);
    }
    console.log('\n修复：行号是文件内的绝对行号，直接跳到该行。最常见的是字符串未闭合');
    console.log('（漏一个引号会让后面的代码整段被吞进字符串）、括号缺失、或混入了全角字符。');
    console.log('结果：' + errors.length + ' 段脚本阻断，修复后重跑本命令。');
    process.exit(1);
}

main();
