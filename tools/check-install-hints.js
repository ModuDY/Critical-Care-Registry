/**
 * 门禁：install.sh 里印给现场看的东西，必须与包里真实存在的东西对得上。
 *
 * 【为什么需要这道门禁】
 * NWSC-ICU-04 现场（v1.4.2）装到第 3 步被主键预检拦下 —— 拦得对，但报错最后一行写：
 *
 *     详细步骤与回滚方案：/data/zing-ccr/sql/020主键迁移作业单.md
 *
 * 那个文件不存在，实际在 docs/ 下。根因是拼路径用了 $(dirname "$SQL_DIR")：
 *   源码仓库：SQL_DIR=<repo>/deploy/sql/dm → deploy/   ← 作业单确实在这
 *   交付包  ：SQL_DIR=<pkg>/sql/dm         → <pkg>/     ← 作业单在 <pkg>/docs/
 * 只对源码仓库成立。现场照着找得到「文件不存在」，而这份单子恰好写着预检、
 * 维护窗口、逐条 ALTER 与回滚方案 —— 一个必须人工执行的迁移，作业指导就这么丢了。
 *
 * 【为什么此前所有门禁都没抓到】
 * 8 项门禁里没有一项检查「文案里印的路径是否存在」。这不是疏忽，是分工的空白：
 * 命名/行尾/版本/涉密/幂等/页面脚本/渲染/静态资源，各自都在查「代码对不对」，
 * 而「印出来告诉人怎么修的那句话对不对」不属于任何一项。而它的失效方式是
 * 静默的 —— 脚本照样 exit 1、照样拦得对，只是拦下后给的地图是错的。
 *
 * 【检查项】
 *   1) 引用了 020 作业单 → 文件必须真在仓库里，且打包配置必须带进包
 *   2) 引用了 sql/<方言>/<某个 .sql> → 两套方言都必须真有这个文件
 *   3) 不得再出现「跑第 1 节的 N 条 ALTER」这种整节全跑的指引（见下）
 *   4) 逐表小节号必须能真从 020 脚本里解析出来（真跑 awk，不是数注释）
 *   5) 不得用 $(dirname "$SQL_DIR") 拼文档路径
 *
 * 退出码：0 = 通过；1 = 阻断。
 */

const fs = require('fs');
const path = require('path');
const { spawnSync } = require('child_process');

const ROOT = path.resolve(__dirname, '..');
const INSTALL = path.join(ROOT, 'deploy', 'install.sh');
const SQL_DM = path.join(ROOT, 'deploy', 'sql', 'dm', '020_fact_pk_drop_batch.sql');
const SQL_MY = path.join(ROOT, 'deploy', 'sql', 'mysql', '020_fact_pk_drop_batch.sql');

// 与 install.sh 的 FACT_TABLES 同源。此处再列一份是刻意的：
// 门禁要能发现「install.sh 漏了某张表」这件事，就不能从被检查对象里取答案。
const FACT_TABLES = ['fact_observation', 'fact_lab', 'fact_bloodgas', 'fact_score',
                     'fact_input', 'fact_output', 'fact_medication'];

const problems = [];
const notes = [];

// 去掉整行注释后的代码，用于「现场会看到的指令」类判断。
// 注释里写「7 张表」「7 条」是解释，不是让人照着敲的命令，不能算违规。
function codeOnly(src) {
    return src.split(/\r?\n/).filter((ln) => !/^\s*#/.test(ln)).join('\n');
}

// ---------------------------------------------------------------------------
// 1) 020 作业单：被引用就必须存在于已知布局之一，且必须被打进交付包
// ---------------------------------------------------------------------------
function checkDocReference(src) {
    if (!src.includes('020主键迁移作业单')) {
        notes.push('未引用 020 作业单，跳过该项');
        return;
    }

    const inRepo = [
        path.join(ROOT, 'deploy', '020主键迁移作业单.md'),   // 源码仓库
        path.join(ROOT, 'docs', '020主键迁移作业单.md'),
    ].some((p) => fs.existsSync(p));

    if (!inRepo) {
        problems.push(
            '引用了「020主键迁移作业单.md」，但 deploy/ 与 docs/ 下都没有这个文件。\n' +
            '  现场按报错去找会得到「文件不存在」——一个必须人工执行的迁移会失去作业指导。');
        return;
    }

    // 反向：仓库里存在，还得打包带进去。漏带的话源码仓库一切正常，
    // 只有到现场才发现没有——这正是 v1.4.1 的真实状态（见 tools/pack.js 的那段注释）。
    const packSrc = fs.readFileSync(path.join(ROOT, 'tools', 'pack.js'), 'utf8');
    if (!/020主键迁移作业单/.test(packSrc)) {
        problems.push(
            'tools/pack.js 没有把「020主键迁移作业单.md」纳入交付包（docFiles 里找不到）。\n' +
            '  它在源码仓库里存在，但现场拿到的包里没有——B 院 v1.4.1 就是这么丢的。');
    }
}

// ---------------------------------------------------------------------------
// 2) 引用到的 .sql 必须双方言都存在
// ---------------------------------------------------------------------------
function checkSqlReferences(src) {
    const names = new Set();
    const re = /\b(\d{3}_[a-z0-9_]+\.sql)\b/g;
    let m;
    while ((m = re.exec(src)) !== null) names.add(m[1]);

    if (names.size === 0) {
        notes.push('未引用具体 .sql 文件名，跳过该项');
        return;
    }

    for (const name of [...names].sort()) {
        for (const dialect of ['mysql', 'dm']) {
            const p = path.join(ROOT, 'deploy', 'sql', dialect, name);
            if (!fs.existsSync(p)) {
                problems.push(
                    `引用了 ${name}，但 deploy/sql/${dialect}/ 下没有这个文件。\n` +
                    '  两套方言必须同时存在：现场是 A 院 MariaDB、B 院达梦，缺一套就有一半装不上。');
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 3) 不得再让现场「整节全跑」
// ---------------------------------------------------------------------------
// 【这条守的是什么】第 1 节是 7 张表的完整迁移清单，为「一个都没迁」的老库准备。
// 现场几乎都只差 1~3 张（B 院与 NWSC-ICU-04 都是 3 张）：照「整节 7 条全跑」执行，
// 其余已迁移的大表会被无谓重建（合计 1.25 GB，占 2.4 GB 的一半），白占维护窗口；
// 更关键的是每多跑一张就多一次「DROP 与 ADD 之间表无主键」的窗口 ——
// 那是这段迁移唯一的真实风险。多跑不给任何好处，已迁移的表重跑只是白重建一遍。
function checkNoFullRunInstruction(code) {
    // 【判据必须区分肯定与否定】直接搜「7 条全跑」会把「**不要**整节 7 条全跑」
    // 这条正确的警告也判成违规——否定句里恰好含有要禁的词。
    // 故先剥掉否定的那半句（「不要…7 条全跑」这一段整体去掉），再找祈使形态：
    // 引导动词（跑/执行/做/按）出现在「第 1 节」「7 条」之前，才是让人照做。
    const withoutNegation = code.replace(
        /(不要|切勿|禁止|勿|别)[^\n。；]{0,40}?7\s*条[^\n。；]{0,20}?(全跑|都跑|跑完|ALTER)?/g, '');

    const bad = [
        // 「跑/执行 + 第 1 节 + N 条」：让人整节执行
        /(跑|执行|做|按)[^\n。；]{0,10}第\s*1\s*节[^\n。；]{0,10}\d+\s*条/,
        // 「第 1 节的 N 条 ALTER」：把 N 条当成一个整体交给人
        /第\s*1\s*节\s*的\s*\d+\s*条\s*(ALTER|语句|DDL)/,
    ].find((re) => re.test(withoutNegation));

    if (bad) {
        problems.push(
            '处置指引让现场「整节全跑」（检索到「' + bad.source + '」），没有收窄到实际未迁移的表。\n' +
            '  现场通常只差 1~3 张，照此执行会重建其余已迁移的大表：白占维护窗口，\n' +
            '  且每多一张就多一次「DROP 与 ADD 之间表无主键」的窗口——那是这段迁移唯一的真实风险。');
        return;
    }

    // 只禁「全跑」还不够：必须真的走逐表收窄的路径，否则换个说法又绕回去了。
    if (!/_fact_pk_bad_tables/.test(code)) {
        problems.push(
            '报错未调用 _fact_pk_bad_tables 逐表收窄，现场拿到的仍是笼统的「跑第 1 节」。\n' +
            '  笼统指引的实际后果是运维只能整节全跑，见上。');
    }
}

// ---------------------------------------------------------------------------
// 4) 逐表小节号必须能从 020 脚本真实解析出来（真跑 awk）
// ---------------------------------------------------------------------------
// 【为什么要真跑】只检查「脚本里有 -- 1.5 入量」这种字符串，证明不了 install.sh
// 里那行 awk 能把它解出来。表名与行格式只要有一个字不同（改成 schema 带引号、
// 或 ALTER 后面多一个空格），awk 就静默返回空，报错里于是只剩
// 「第 1 节中该表对应的小节」——退化成不可执行的指引，而静态检查照样全绿。
function checkSectionResolution() {
    if (!fs.existsSync(SQL_DM) || !fs.existsSync(SQL_MY)) {
        problems.push('deploy/sql/{dm,mysql}/020_fact_pk_drop_batch.sql 缺一份，无法验证小节解析。');
        return;
    }

    // 与 install.sh 的 _fact_pk_section 里的 awk 程序逐字同源。
    // 【为什么写成 -f 临时文件而不是内联】内联要经 shell 才展开引号，
    // 而本门禁会同时跑在 Windows（Git Bash）与 Linux 上，两边引号规则不同；
    // 写成文件后 awk 拿到的是确定字节，不受宿主 shell 影响。
    const os = require('os');
    const tmp = path.join(os.tmpdir(), 'ccr-section-' + process.pid + '.awk');
    fs.writeFileSync(tmp, [
        '/^-- 1\\.[0-9]/ { sec = $2 }',
        '$0 ~ ("^ALTER TABLE [^ ]*\\\\." tbl "([[:space:]]|$)") { print sec; exit }',
    ].join('\n'), 'utf8');

    try {
        for (const [label, file] of [['dm', SQL_DM], ['mysql', SQL_MY]]) {
            for (const tbl of FACT_TABLES) {
                const r = spawnSync('awk', ['-v', 'tbl=' + tbl, '-f', tmp, file],
                    { encoding: 'utf8', maxBuffer: 4 * 1024 * 1024 });
                const sec = (r.stdout || '').trim();
                if (!/^1\.[0-9]+$/.test(sec)) {
                    problems.push(
                        `${label} 方言的 020 脚本里解析不出 ${tbl} 的小节号（awk 输出「${sec}」，stderr：${(r.stderr || '').trim()}）。\n` +
                        '  install.sh 报错时会退化成「第 1 节中该表对应的小节」，现场无法照着执行。');
                }
            }
        }
        if (problems.length === 0) {
            notes.push(`逐表小节号可解析（${FACT_TABLES.length} 张表 × 2 方言，均由 020 脚本实测得出）`);
        }
    } finally {
        fs.rmSync(tmp, { force: true });
    }
}

// ---------------------------------------------------------------------------
// 5) 不得用 $(dirname "$SQL_DIR") 拼文档路径
// ---------------------------------------------------------------------------
function checkNoDirnameDocPath(code) {
    if (/\$\(\s*dirname\s+"?\$SQL_DIR"?\s*\)/.test(code)) {
        problems.push(
            '用 $(dirname "$SQL_DIR") 拼路径。这个表达式的含义随布局而变：\n' +
            '    源码仓库 SQL_DIR=<repo>/deploy/sql/dm → deploy/\n' +
            '    交付包   SQL_DIR=<pkg>/sql/dm        → <pkg>/\n' +
            '  用它拼文档路径只对源码仓库成立，现场会得到「文件不存在」（NWSC-ICU-04 就是这样）。\n' +
            '  改用按存在性探测的辅助函数（见 _fact_pk_doc）。');
    }
}

// ---------------------------------------------------------------------------
// 6) 作业单不得教人用 pkill 停 systemd 托管的本服务
// ---------------------------------------------------------------------------
// 【这条守的是什么（NWSC-ICU-04 现场，v1.4.3）】
// install.sh 的报错说 `systemctl stop ccr-research`，但作业单 §5 同时写着
// 「java -jar 直连部署：找到进程并结束 pkill -f zing-ccr-platform」。
// 现场按作业单执行会出事：unit 里有 Restart=always + RestartSec=10，
// pkill 只杀进程，10 秒后 systemd 自己拉起来。而 DM 的 DROP CONSTRAINT 与
// ADD CONSTRAINT 是两条语句，那 10 秒正好落在「表已无主键、新主键未建」的窗口里 ——
// 写入即产生重复行，随后 ADD CONSTRAINT 必然失败。
//
// 危险之处在于「从回显上看不出错」：pkill 返回 0，进程当时确实没了，
// 运维会认为停服务成功。这类缺陷无法靠读代码发现，只能靠一条规则钉住。
function checkDocNoPkill() {
    const docCandidates = [
        path.join(ROOT, 'deploy', '020主键迁移作业单.md'),
        path.join(ROOT, 'docs', '020主键迁移作业单.md'),
    ];
    const docPath = docCandidates.find((p) => fs.existsSync(p));
    if (!docPath) return;   // 第 1 项已报「文件不存在」，这里不重复报

    const doc = fs.readFileSync(docPath, 'utf8');
    // 只看代码块里的行：正文里解释「为什么不能用 pkill」是必要的，不算违规。
    const codeLines = [];
    let inBlock = false;
    for (const ln of doc.split(/\r?\n/)) {
        if (/^\s*```/.test(ln)) { inBlock = !inBlock; continue; }
        if (inBlock) codeLines.push(ln);
    }
    const pkillLine = codeLines.find((ln) => /pkill\s+-f/.test(ln) && !/^\s*#/.test(ln));
    if (pkillLine) {
        problems.push(
            '020 作业单的代码块里让人用 pkill 停服务：' + pkillLine.trim() + '\n' +
            '  本服务由 systemd 托管（Restart=always + RestartSec=10），pkill 后 10 秒自动拉起，\n' +
            '  正好撞进「表已无主键、新主键未建」的窗口 → 写入即产生重复行，随后 ADD CONSTRAINT 必失败。\n' +
            '  改用 systemctl stop ccr-research，并以 is-active 为 inactive 作为验收。');
    }
}

// ---------------------------------------------------------------------------
// 7) 020 的 DM 版第 0 节：业务键判重不得依赖字符串拼接
// ---------------------------------------------------------------------------
// 【这条守的是什么（两次都踩过的同一个地方）】
// 第 0 节要精确回答「业务键有没有重复」，其结论直接决定运维要不要跑 018 去重
// ——那是会 DELETE 的脚本。判错的唯一有害方向是「没重复 → 说有重复」。
//
// 曾经有两种写法，都在 DM 上不成立：
//   ① 裸拼 `item_time || '|'`：DM8 的 || 要求操作数能隐式转字符型，TIMESTAMP
//      不在其列，报类型不匹配 → 第 0 节一条结果都出不来（迁移无从开工）。
//   ② 套 `TO_CHAR(t,'YYYY-MM-DD HH24:MI:SS')` 再拼：只到秒。主键里的 item_time
//      是完整精度，数据带亚秒时两个不同业务键会被截成同一个串，biz_keys 算少
//      → 看起来像有重复 → 引导运维去跑会删数据的 018。这个方向的错最危险，
//      且从结果完全看不出是截断造成的。
//
// 正解是 GROUP BY：直接按列的真实值分组，不经过任何字符串转换，
// 精度 / 格式 / 隐式转换都不参与判断。
function checkDmNoStringConcatDedup() {
    if (!fs.existsSync(SQL_DM)) return;   // 第 2 项已报缺文件

    const src = fs.readFileSync(SQL_DM, 'utf8');
    const sec0End = src.indexOf('第 1 节');
    const sec0 = sec0End > 0 ? src.slice(0, sec0End) : src;

    // 去掉注释行：注释里解释「曾经裸拼过什么」是必要的，不算违规。
    const code = sec0.split(/\r?\n/).filter((ln) => !/^\s*--/.test(ln)).join('\n');

    const timeCols = ['item_time', 'check_time', 'score_time', 'execute_time'];
    const naked = [];
    for (const col of timeCols) {
        if (new RegExp('\\|\\|\\s*' + col + '\\b').test(code)) naked.push(col);
    }

    if (naked.length > 0) {
        problems.push(
            '020 的 DM 版第 0 节仍用 || 拼接时间列（' + naked.join('、') + '）。\n' +
            '  裸拼 TIMESTAMP 在 DM8 上会报类型不匹配；套 TO_CHAR 截断到秒又会把不同业务键\n' +
            '  拼成同一个串，导致 biz_keys 算少 → 误判有重复 → 引导去跑会删数据的 018。\n' +
            '  改用 GROUP BY 业务键取组数：不经过字符串转换，精度与格式都不参与判断。');
    } else if (!/GROUP\s+BY/i.test(code)) {
        problems.push(
            '020 的 DM 版第 0 节既没有裸拼时间列，也没看到 GROUP BY —— 无法确认判重口径。\n' +
            '  这一节必须能精确回答「业务键有没有重复」，它的结论决定要不要跑会删数据的 018。');
    } else {
        notes.push('020 的 DM 版第 0 节：业务键判重用 GROUP BY 按列值分组，不依赖字符串拼接');
    }
}

// ---------------------------------------------------------------------------

function main() {
    if (!fs.existsSync(INSTALL)) {
        console.error('缺少 deploy/install.sh —— 现场唯一的安装入口');
        process.exit(1);
    }

    const src = fs.readFileSync(INSTALL, 'utf8');
    const code = codeOnly(src);

    checkDocReference(src);
    checkSqlReferences(src);
    checkNoFullRunInstruction(code);
    checkNoDirnameDocPath(code);
    checkSectionResolution();
    checkDocNoPkill();
    checkDmNoStringConcatDedup();

    if (problems.length > 0) {
        console.log('install.sh 的现场指引与包内容不一致：');
        problems.forEach((p, i) => console.log(`  ${i + 1}) ${p}`));
        console.log('');
        console.log(`结果：${problems.length} 处阻断`);
        process.exit(1);
    }

    notes.forEach((n) => console.log('  · ' + n));
    console.log('现场指引检查：通过（路径、数量、小节号均与包内实际文件一致）');
}

main();
