/**
 * 本地门禁聚合入口：一次跑完全部静态检查，部署/交付前用这一条命令即可。
 *
 * 用法：
 *   node tools/check-all.js              # 开发期（默认）
 *   node tools/check-all.js --release    # 出包前（版本检查启用 --release，禁止 SNAPSHOT）
 *
 * 退出码：0 = 全部通过；1 = 至少一项阻断。
 *
 * 【为什么需要这一层】
 * 各项检查散在 tools/ 下，各自都要单独记命令、单独看输出。实际后果是：
 * 部署前只跑了自己记得的那个，其余被漏掉——漏掉的恰好是最不容易想起来的
 * （行尾、涉密）。聚合后只有一条命令，且**任一项失败不影响其余项跑完**：
 * 一次就看到全部问题，而不是修一个跑一遍。
 *
 * 【为什么用子进程而不是 require】
 * 各检查脚本都以 `process.exit(1)` 表达阻断，直接 require 会把本进程一起退出，
 * 第 2 项失败后后面的项根本跑不到。子进程隔离后，每项都能独立完成并回报。
 */

const { spawnSync } = require('child_process');
const path = require('path');

const ROOT = path.resolve(__dirname, '..');

const release = process.argv.includes('--release');

/** 检查项。args 里放各自的必要参数，不在这里兜底猜。 */
const CHECKS = [
    {
        name: '表与字段命名',
        cmd: 'check-naming.js',
        args: [],
        why: '校验 deploy/sql 下的标识符写法与命名规范一致',
    },
    {
        name: '交付脚本行尾',
        cmd: 'check-eol.js',
        args: [],
        why: '仓库内必须为 LF；CRLF 会让 entrypoint.sh 在容器内报 bad interpreter',
    },
    {
        name: '版本一致性',
        cmd: 'check-version.js',
        args: release ? ['--release'] : [],
        why: release
            ? '出包模式：pom/镜像 tag/文档版本三者一致，且禁止 SNAPSHOT'
            : '开发模式：pom/镜像 tag/文档版本一致',
    },
    {
        name: '涉密与敏感信息',
        cmd: 'scan-secrets.js',
        args: [],
        why: '阻断项必须清零才能推送，确认项需人工判断',
    },
    {
        name: '建库可重复执行（幂等）',
        cmd: 'check-dbinit.js',
        args: [],
        why: 'install.sh「探测失败仍继续、重跑即修复」的全套简化都以此为前提',
    },
    {
        name: '页面脚本语法',
        cmd: 'check-page-scripts.js',
        args: [],
        // 这一项的判据是「让 V8 真解析一遍」，不是数括号：
        // StaticPageScriptTest 是靠括号失衡间接发现 986627b 那个漏引号的，
        // 换个不改变括号数量的字符（多一个分号、少一个引号在块尾）它照样绿，
        // 而页面已经整页白屏、控制台只有一行 SyntaxError。
        why: '内联脚本解析失败会整页白屏且几乎无从定位，提交前必须拦住',
    },
    {
        name: '页面渲染断言',
        cmd: 'check-render.js',
        args: [],
        // 与上一项分工不同：语法检查只证明「能解析」，证明不了「渲染出来的数对不对」。
        // 渲染断言真跑页面脚本 + 真跑 js/app.js 里的判据，断言的是「给定服务器数据，
        // 页面上写出哪个数、显示哪个按钮」。判据写错、两处口径分叉、开关反转，
        // 这些都解析得过、跑起来才现形。
        why: '真跑页面脚本验渲染结果——语法通过不代表页面上写对了数',
    },
    {
        name: '静态资源版本号',
        cmd: 'check-static-version.js',
        args: [],
        // 页面里写的是 /css/app.css?v=4.8 这种手写号，浏览器据此长期缓存。
        // 改了文件不升号 → 服务端是新文件、客户端永远取旧的，现场半新半旧。
        // 这一项不只看各页号是否一致，还记内容指纹基线：改了 css 却一个号都没动
        // 是最常见的失误，只比对 HTML 里的号抓不到。
        why: '改了 css/js 却没升 ?v= 会让现场新旧样式混杂，且清缓存未必管用',
    },
    {
        name: '首帧底色一致',
        cmd: 'check-inline-canvas.js',
        args: [],
        // app.css 里的 background-color 只在文件到达后才生效，而白闪正好发生在
        // 它到达之前那一帧。真正兜底的是每个页面 <head> 里的内联块，那份色值
        // 与 app.css 的 --canvas 必须逐字相同，否则每次进页面先闪一下另一种深色。
        // 这个失效只影响第一帧，稳定后完全看不出，截图回归抓不到，只能静态比对。
        why: 'HTML 内联兜底色与 app.css 的 --canvas 必须一致，且必须排在样式表之前',
    },
    {
        name: 'STG 批次取数区间',
        cmd: 'check-batch-interval.js',
        args: [],
        // 2026-12-09 现场：12-08 批 STG 抽取成功，跨天后下游任务被 skipStaleBatch
        // 置 skipped，而 CORE 装载器读 STG 用 `WHERE load_batch = ?`（只读本批）
        // → 那 4,197 行患者永久搁浅在 STG，dim_patient 只剩 8 行，页面显示"7 个患者"。
        // 失效形态是**两侧对账都通过**：STG 侧只对本批、事实侧只对本批，
        // 没有异常、没有告警，只是样本量悄悄变小 —— 运行期抓不到，只能静态比对。
        why: 'CORE 读 STG 必须按区间取数；裸等值只读本批，跨批数据会永久搁浅',
    },
    {
        name: '现场指引与包一致',
        cmd: 'check-install-hints.js',
        args: [],
        // 前八项查的是「代码对不对」，没有一项查「装不上时印给人看的那句话对不对」。
        // 而这个失效方式是静默的：脚本照样 exit 1、拦得也对，只是给的地图是错的。
        // NWSC-ICU-04 现场就撞上了 —— 报错让去找 sql/020主键迁移作业单.md，
        // 文件实际在 docs/ 下；而那份单子写着预检、维护窗口与回滚，
        // 一个必须人工执行的迁移，作业指导就这么丢了。
        why: '报错里印的路径/数量/小节号必须真与包内文件对得上——现场照着做不能落空',
    },
];

function runOne(item) {
    const script = path.join(ROOT, 'tools', item.cmd);
    const started = Date.now();
    const r = spawnSync(process.execPath, [script].concat(item.args), {
        cwd: ROOT,
        encoding: 'utf8',
        // 输出可能较长；涉密扫描会列明细，不设上限避免截断关键行
        maxBuffer: 32 * 1024 * 1024,
    });

    return {
        item,
        status: r.status,
        stdout: r.stdout || '',
        stderr: r.stderr || '',
        ms: Date.now() - started,
        missing: r.error && r.error.code === 'ENOENT',
    };
}

function main() {
    console.log('本地门禁检查' + (release ? '（出包模式）' : '（开发模式）'));
    console.log('  根目录: ' + ROOT);
    console.log('  共 ' + CHECKS.length + ' 项\n');

    const results = CHECKS.map(runOne);

    let failed = 0;
    for (const r of results) {
        const ok = r.status === 0;
        if (!ok) failed++;
        console.log((ok ? '[通过] ' : '[阻断] ') + r.item.name + '  (' + r.item.cmd + ', ' + r.ms + ' ms)');

        if (r.missing) {
            console.log('  脚本不存在，无法执行该项——这本身就是缺陷，不能当作通过。');
            continue;
        }
        if (r.error) {
            console.log('  无法启动: ' + r.error.message);
            continue;
        }

        if (ok) {
            // 通过时只显示结论行。
            // 不能简单取最后两行：scan-secrets 的【确认】明细正好排在末尾，
            // 直接取尾巴会把 17 条待人工确认项当成结论展示，看着像阻断。
            // 优先认「结果：/通过/可出包」这类结论行，取不到才退回最后一行并标注。
            const lines = r.stdout.trim().split(/\r?\n/).filter(Boolean);
            // 各脚本结论措辞不统一（"全部通过"/"通过"/"可出包"/"无阻断"），
            // 这里放宽到含「通过/可出包/结果」即可。曾用「全部通过」精确匹配，
            // 结果 check-eol 的「行尾检查：通过」被判定为"未见结论行"。
            const verdict = lines.filter((ln) =>
                /结果[：:]|通过|可出包|无阻断|未发现/.test(ln));
            if (verdict.length > 0) {
                console.log('  ' + verdict[verdict.length - 1].trim());
            } else if (lines.length > 0) {
                console.log('  ' + lines[lines.length - 1].trim() + '（未见结论行）');
            }
        } else {
            // 失败时给全量输出：此时明细就是修复线索，不能截断
            const lines = r.stdout.trim().split(/\r?\n/).filter(Boolean);
            lines.forEach((ln) => console.log('  ' + ln.replace(/\r/g, '').trim()));
            if (r.stderr.trim()) {
                console.log('  [stderr] ' + r.stderr.trim().split(/\r?\n/).slice(0, 5).join('\n  '));
            }
        }
        console.log('');
    }

    if (failed === 0) {
        console.log('结果：全部通过（' + results.length + ' 项）');
        return;
    }

    console.log('结果：' + failed + ' / ' + results.length + ' 项阻断，修复后重跑本命令。');
    // 各检查自己的退出码语义保持独立，这里只汇总
    process.exit(1);
}

main();
