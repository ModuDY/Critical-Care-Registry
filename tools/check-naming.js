/**
 * 表与字段命名校验。依据《表与字段命名规范》§7。
 *
 * 规律来自 zing_icu_db_prod / zing_doctor_db_prod 的 308 张实测表，非主观约定：
 *   - 表名/字段名 100% 全小写
 *   - 主键 id，关联键 xxx_id
 *   - 审计字段 11 件套
 *   - 时间字段以 _time / _date 结尾
 *
 * 用法：
 *   node tools/check-naming.js                 # 扫描 deploy/sql/**\/*.sql
 *   node tools/check-naming.js <文件或目录>
 *
 * 退出码：0 通过，1 有违规。
 */

const fs = require('fs');
const path = require('path');

const ROOT = path.resolve(__dirname, '..');

// ---------- 禁用词：MIMIC-IV 词汇 ----------
// 这些词在本院 HIS/重症系统里不存在，引入会让 DBA 与研究者两边都不认。
// 注意：按「整字段名精确匹配」判定，不做子串匹配——
//   src_stay_id 是合法的源侧引用（指向 patient_info.id），不该被误判。
const FORBIDDEN_WORDS = [
    { w: 'subject_id', why: '应改用 patient_id（重症系统无 subject 概念）' },
    { w: 'charttime', why: '应改用 item_time' },
    { w: 'careunit', why: '应改用 ward_code / ward_name' },
    { w: 'intime', why: '应改用 in_depart_time' },
    { w: 'outtime', why: '应改用 out_depart_time' },
    { w: 'valuenum', why: '应改用 item_value' },
    { w: 'valueuom', why: '应改用 item_unit' },
];

// stay_id 特殊处理：作主键时禁用（主键必须是 id）；作引用键时合法
const STAY_ID_PK_ONLY = {
    w: 'stay_id',
    why: '作主键时应用 id；作停留引用键时可保留 stay_id',
};

// 合法层前缀（规范 §2.2）
// job_ 不是数据层，是运维控制表（任务队列/调度状态），源系统没有对应概念。
const LAYER_PREFIX = ['stg_', 'map_', 'dim_', 'fact_', 'derived_', 'research_', 'job_'];

// 必备审计字段（规范 §3.1，实测覆盖率接近 100%）
const AUDIT_FIELDS = [
    'tenant_id', 'del_flag', 'del_by', 'del_time',
    'create_by', 'create_time', 'update_by', 'update_time',
    'sort_no', 'status',
];

/**
 * 取出表级 PRIMARY KEY 的列清单（支持复合主键）。
 * fact_* 表用它判断"是否声明了复合主键"，而不是判断"主键是否叫 id"。
 */
function extractPkColumns(block) {
    const re = /PRIMARY\s+KEY\s*\(([^)]*)\)/gi;
    let m;
    let found = [];
    while ((m = re.exec(block))) {
        found = found.concat(m[1].split(',').map(s => s.trim().toLowerCase()).filter(Boolean));
    }
    return found;
}

/**
 * 判断某列是否是本表主键。
 * 支持三种写法：
 *   1. 列级：col BIGINT PRIMARY KEY
 *   2. 表级：PRIMARY KEY (col)
 *   3. 复合：PRIMARY KEY (a, b) —— 任一成员都算主键列
 */
function isPkColumn(block, colName) {
    const c = colName.toLowerCase();
    // 列级
    const colLevel = new RegExp(
        '^\\s*' + colName + '\\s+[^,\\n]*\\bPRIMARY\\s+KEY\\b', 'im');
    if (colLevel.test(block)) return true;
    // 表级
    const re = /PRIMARY\s+KEY\s*\(([^)]*)\)/gi;
    let m;
    while ((m = re.exec(block))) {
        const parts = m[1].split(',').map(s => s.trim().toLowerCase());
        if (parts.includes(c)) return true;
    }
    return false;
}

// ---------- 收集文件 ----------
function collect(target) {
    const p = path.resolve(ROOT, target);
    if (!fs.existsSync(p)) return [];
    const st = fs.statSync(p);
    if (st.isFile()) return [p];
    const out = [];
    (function walk(d) {
        for (const f of fs.readdirSync(d)) {
            const fp = path.join(d, f);
            if (fs.statSync(fp).isDirectory()) walk(fp);
            else if (f.endsWith('.sql')) out.push(fp);
        }
    })(p);
    return out;
}

const target = process.argv[2] || 'deploy/sql';
const files = collect(target);
// 【关键】只有默认全量扫描（deploy/sql 整目录）才允许更新注释基线。
// 指定单个文件/子目录时扫描集不完整，此时若把「扫到的文件里没出现」
// 误判为「已修好」，基线会被错误缩小——这正是 ratchet 要防的松动。
// 单文件模式仍照常检出「新增缺口」并阻断，只是不动基线。
const isFullScan = files.some(f => /deploy[\\/]sql[\\/]mysql/i.test(f))
    && files.some(f => /deploy[\\/]sql[\\/]dm[\\/]/i.test(f));

if (!files.length) {
    console.log('未找到 .sql 文件：' + target);
    process.exit(1);
}

let violations = [];
let commentDebt = [];
function bad(file, line, msg) {
    violations.push(`${path.relative(ROOT, file).replace(/\\/g, '/')}:${line}  ${msg}`);
}

/**
 * 字段注释缺口单独记账，不直接进 violations。
 *
 * <p>【为什么注释检查要单独处理，不能和其他项一样直接阻断】
 * 实测全仓库现状：1,621 个字段中 1,515 个缺注释，完整率<b>6.5%</b>。
 * 这不是某一张表的疏漏，而是整个项目从未把字段注释当成交付物。
 * 若直接把 1,515 条缺口设为阻断，门禁会第一时间就红——
 * 而红着的门禁等于<b>没有门禁</b>：所有人都会养成「看它报错是常态」的习惯，
 * 连真缺陷也一并忽略。这比不做检查更糟。
 *
 * <p>故采用 ratchet（棘轮）策略：
 * <ul>
 *   <li>存量缺口记入基线（tools/comment-baseline.json），本次不阻断</li>
 *   <li><b>新增</b>缺口立即阻断——新表、新列必须一次到位</li>
 *   <li>存量每修一个，基线就往下调一格，<b>只准减不准增</b></li>
 * </ul>
 * 这样检查从今天起就有效（拦住新债），又不至于因历史存量而失效。
 */
function commentDebtItem(file, table, col) {
    commentDebt.push({
        file: path.relative(ROOT, file).replace(/\\/g, '/'),
        table,
        col,
    });
}

const BASELINE_FILE = path.join(ROOT, 'tools', 'comment-baseline.json');

/** 读基线。文件不存在视为空基线（首次运行/基线尚未建立）。 */
function loadBaseline() {
    if (!fs.existsSync(BASELINE_FILE)) {
        return {};
    }
    try {
        return JSON.parse(fs.readFileSync(BASELINE_FILE, 'utf8'));
    } catch (e) {
        console.log('基线文件无法解析，按空基线处理：' + e.message);
        return {};
    }
}

/**
 * 校验注释缺口相对基线的变化，只阻断【新增】缺口。
 *
 * <p>键用 {@code 文件|表|列} 而不是只记数量。原因：只记数量时，
 * 「修好 A 列、同时弄坏 B 列」数量不变，检查会静默放行——
 * 那正是这类逐项质量检查最需要防住的情形。
 */
function checkCommentDebt() {
    const baseline = loadBaseline();
    const baseKeys = new Set(Object.keys(baseline.items || {}));
    const nowKeys = new Set(
        commentDebt.map(d => `${d.file}|${d.table}|${d.col}`));

    const added = [...nowKeys].filter(k => !baseKeys.has(k));
    const fixed = [...baseKeys].filter(k => !nowKeys.has(k));

    if (!fs.existsSync(BASELINE_FILE)) {
        // 首次运行：把当前状态写成基线，本次不阻断。
        // 这是 ratchet 的起点——从这一刻起新债才被拦。
        // 【前提】必须扫的是完整目录。单文件模式下扫描集不全，
        // 写基线会把没扫到的文件记成「已修好」，ratchet 就松动了。
        if (!isFullScan) {
            console.log('字段注释：基线文件不存在，但当前非全量扫描，跳过建基线。'
                + '请先运行 node tools/check-naming.js（不带参数）建立基线。');
            return;
        }
        const items = {};
        commentDebt.forEach(d => { items[`${d.file}|${d.table}|${d.col}`] = 1; });
        fs.writeFileSync(BASELINE_FILE,
            JSON.stringify({ note: '字段注释存量基线，只准减不准增', total: commentDebt.length, items },
                null, 2) + '\n', 'utf8');
        console.log('');
        console.log('字段注释：首次建立基线，记录存量缺口 ' + commentDebt.length + ' 处。');
        console.log('  基线文件: tools/comment-baseline.json');
        console.log('  此后新增缺口将阻断；修复后基线自动缩小。');
        return;
    }

    if (added.length) {
        violations.push('字段注释新增缺口 ' + added.length + ' 处（基线 ' + baseKeys.size
            + '，当前 ' + nowKeys.size + '）：');
        added.slice(0, 20).forEach(k => {
            const [f, t, c] = k.split('|');
            violations.push('  ' + f + '  ' + t + '.' + c
                + ' 缺落库注释（-- 行注释不进 information_schema）');
        });
        if (added.length > 20) {
            violations.push('  … 另有 ' + (added.length - 20) + ' 处');
        }
        violations.push('  修法：MySQL 用内联 COMMENT \'…\'；DM8 用 COMMENT ON COLUMN <表>.<列> IS \'…\'');
    }

    if (fixed.length && isFullScan) {
        // 修复是好事：更新基线（缩小），并告知。
        // 不更新基线会让这个文件永远停在旧数字，"只准减"就无从体现。
        // 【仅全量扫描时才允许缩基线】单文件扫描集不全，
        // 「没扫到」不等于「已修好」，此时缩基线等于放水。
        const items = {};
        nowKeys.forEach(k => { items[k] = 1; });
        fs.writeFileSync(BASELINE_FILE,
            JSON.stringify({ note: '字段注释存量基线，只准减不准增', total: nowKeys.size, items },
                null, 2) + '\n', 'utf8');
        console.log('字段注释：存量缺口已从 ' + baseKeys.size + ' 减到 ' + nowKeys.size
            + '（修好 ' + fixed.length + ' 处），基线已同步缩小。');
    } else if (fixed.length && !isFullScan) {
        // 单文件扫描只负责「拦新增」（见上），不负责「缩基线」。
        // 这里没扫到的列不代表已修好，故只报状态，不动基线。
        console.log('字段注释：当前文件内未见新增缺口；'
            + '基线保持 ' + baseKeys.size + ' 不变（非全量扫描，不更新基线）。'
            + (added.length ? ' 但发现新增 ' + added.length + ' 处，已阻断。' : ''));
    } else {
        console.log('字段注释：存量缺口 ' + nowKeys.size + ' 处（基线内，未新增）。');
    }
}

// ---------- 逐个文件校验 ----------
for (const file of files) {
    const raw = fs.readFileSync(file, 'utf8');
    const lines = raw.split(/\r?\n/);

    // 去掉注释，避免规范说明文字被误判（例如注释里写着「禁止 subject_id」）
    const code = lines.map(l => l.replace(/--.*$/, '')).join('\n');

    // 1. 收集建表
    // CREATE TABLE [IF NOT EXISTS] [schema.]tbl ( ... );
    //
    // 【`IF NOT EXISTS` 必须显式吃掉，否则整张表被静默跳过】
    // 实测踩到：早期正则没有这一段，导致 deploy/sql/mysql/016_research_export.sql
    // 与 mysql/021_dataset_manifest.sql 两张表被识别为 0 张——
    // 表名、字段、注释三项校验对它们全部没跑，而门禁照样报「通过」。
    // 这比缺注释更坏：缺注释至少看得见，漏检是「检查器替你签了字」。
    // DM 侧不写 IF NOT EXISTS，故实际只影响 MySQL，但正则两侧通用。
    const tables = [];
    const reTable = /CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?(?:[A-Za-z0-9_]+\s*\.\s*)?([A-Za-z0-9_]+)\s*\(/gi;
    let m;
    while ((m = reTable.exec(code))) {
        const lineNo = code.slice(0, m.index).split('\n').length;
        tables.push({ name: m[1], line: lineNo, start: m.index + m[0].length });
    }

    // 2. 表名校验
    for (const t of tables) {
        const n = t.name;

        if (n !== n.toLowerCase()) {
            bad(file, t.line, `表名 ${n} 含大写，规范要求全小写（A 院 MariaDB 大写表名报 1146）`);
        }
        if (!/^[a-z0-9_]+$/.test(n)) {
            bad(file, t.line, `表名 ${n} 含非法字符，仅允许 [a-z0-9_]`);
        }
        const okPrefix = LAYER_PREFIX.some(p => n.startsWith(p));
        if (!okPrefix) {
            bad(file, t.line, `表名 ${n} 缺层前缀（应为 ${LAYER_PREFIX.join(' / ')} 之一）`);
        }
        if (n.split('_').length > 6) {
            bad(file, t.line, `表名 ${n} 分段过多（>6），规范上限 5 段`);
        }
    }

    // 3. 字段校验：取每个建表块内的列定义
    for (let i = 0; i < tables.length; i++) {
        const t = tables[i];
        const blockEnd = i + 1 < tables.length ? tables[i + 1].start : code.length;
        let block = code.slice(t.start, blockEnd);

        // 截到本表右括号为止（粗略：遇到 ); 结束）
        // PARTITION BY 也要作为终止标记：分区子句里的 PARTITION p_xxx 会被
        // 误当成列定义（首单词=列名、次单词=类型），产生一串假违规。
        const closeIdx = block.search(/\)\s*;|\bENGINE\s*=|\bPARTITION\s+BY\b/i);
        if (closeIdx > 0) block = block.slice(0, closeIdx);

        const cols = [];
        for (const line of block.split(/\n/)) {
            const s = line.trim();
            if (!s) continue;
            // 跳过约束定义
            if (/^(PRIMARY\s+KEY|CONSTRAINT|UNIQUE|FOREIGN|KEY\s|INDEX|CHECK)\b/i.test(s)) continue;
            const cm = s.match(/^([A-Za-z_][A-Za-z0-9_]*)\s+([A-Za-z]+)\s*\(?/);
            if (cm) cols.push({ name: cm[1], type: cm[2], raw: s });
        }

        const colNames = cols.map(c => c.name);

        // 3.1 全小写
        for (const c of cols) {
            if (c.name !== c.name.toLowerCase()) {
                bad(file, t.line, `${t.name}.${c.name} 含大写，规范要求全小写`);
            }
            // 3.2 禁用词：按整字段名精确匹配，不做子串匹配——
            // src_stay_id 是合法的源侧引用（指向 patient_info.id），不该被误判。
            const cn = c.name.toLowerCase();
            for (const f of FORBIDDEN_WORDS) {
                if (cn === f.w) {
                    bad(file, t.line, `${t.name}.${c.name} 用了 MIMIC 词汇 ${f.w}：${f.why}`);
                }
            }
            // stay_id 只在「作主键」时违规：主键必须叫 id，引用键可保留。
            // fact_* 表例外：§3.1 允许事实表用复合业务主键，
            // 而事实表的主键本就是 (stay_id, item_id, item_time, ...) 这类组合，
            // 要求它改名会与规范 §3.2「停留引用键用 stay_id」直接冲突。
            const isFactTable = t.name.startsWith('fact_');
            if (cn === STAY_ID_PK_ONLY.w && !isFactTable && isPkColumn(block, c.name)) {
                bad(file, t.line, `${t.name}.${c.name} 以 MIMIC 词汇作主键：${STAY_ID_PK_ONLY.why}`);
            }
        }

        // 3.3 主键 id
        // 规范 §3.1 例外条款：fact_* 表允许复合业务主键，不强制 id 代理键。
        // 理由：3000 万行的分区事实表多一列 8 字节自增 + 一套索引，
        // 换来的只是"写法统一"，代价是实打实的存储与维护成本。
        // 但例外有前提：必须另有 uq_ 唯一约束保证可去重，否则重跑会产生重复行。
        const isFact = t.name.startsWith('fact_');
        // 注意：不能用 /PRIMARY KEY/ 作判定——只要表里有任何主键声明就为真，
        // 那样「主键不是 id」这种情况会被漏检。
        const hasPkId = colNames.includes('id');

        if (isFact && !hasPkId) {
            // 事实表的例外路径：必须声明了主键（复合即可），且列名合规
            const pkCols = extractPkColumns(block);
            if (pkCols.length === 0) {
                bad(file, t.line,
                    `${t.name} 是 fact_* 表且无 id，必须声明复合 PRIMARY KEY 或 uq_ 唯一约束以保证可去重`);
            }
        } else if (!hasPkId) {
            bad(file, t.line, `${t.name} 缺 id 主键列（规范要求主键统一命名 id）`);
        } else if (!isPkColumn(block, 'id')) {
            bad(file, t.line, `${t.name} 有 id 列但未被声明为主键`);
        }

        // 3.4 审计字段
        // 事实表例外：§3.1 的十项审计字段是给维表/源侧落地表用的。
        // fact_* 按业务键去重、由 ETL 全量重建，tenant_id（实测恒为 '1'）与
        // del_by/del_time/sort_no/status 在事实层没有语义，加上去只是空列。
        // 仍必须保留 del_flag 与 load_batch —— 前者是源侧软删标记，后者是重跑幂等的依据。
        const missAudit = AUDIT_FIELDS.filter(a => !colNames.includes(a));
        if (isFact) {
            const factRequired = ['del_flag', 'load_batch'];
            const missFact = factRequired.filter(a => !colNames.includes(a));
            if (missFact.length) {
                bad(file, t.line, `${t.name} 缺事实表必备字段：${missFact.join(', ')}`);
            }
        } else if (missAudit.length > 3) {
            // 允许少量缺失但不得大面积缺
            bad(file, t.line,
                `${t.name} 缺 ${missAudit.length} 个审计字段：${missAudit.join(', ')}（规范 §3.1 要求全套）`);
        }

        // 3.5 时间字段后缀
        for (const c of cols) {
            const t2 = c.type.toUpperCase();
            if ((t2 === 'TIMESTAMP' || t2 === 'DATETIME') &&
                !/_time$|_date$|_at$/.test(c.name) &&
                !['valid_from', 'valid_to'].includes(c.name)) {
                bad(file, t.line,
                    `${t.name}.${c.name} 是时间类型但未以 _time/_date 结尾（规范 §3.3）`);
            }
        }
    }

    // 4. 约束命名
    const reCon = /CONSTRAINT\s+([A-Za-z0-9_]+)/gi;
    while ((m = reCon.exec(code))) {
        const n = m[1];
        const lineNo = code.slice(0, m.index).split('\n').length;
        if (n !== n.toLowerCase()) {
            bad(file, lineNo, `约束名 ${n} 含大写，规范要求小写（pk_/uq_/fk_/idx_）`);
        }
        if (!/^(pk_|uq_|fk_|idx_|ck_)/.test(n)) {
            bad(file, lineNo, `约束名 ${n} 缺类型前缀（pk_/uq_/fk_/idx_/ck_）`);
        }
    }

    // 5. 索引命名
    // 唯一索引用 uq_ 前缀，普通索引用 idx_（规范 §3.3「约束命名」表）。
    // 第一版对所有 CREATE INDEX 一律要求 idx_，把 uq_ 唯一索引误判为违规——
    // 而唯一索引在本项目里是重跑幂等的关键（uq_<表>_src），
    // 若为过检查改名为 idx_，会让人误以为它只是普通检索索引，从而不敢依赖其唯一性。
    const reIdx = /CREATE\s+(UNIQUE\s+)?INDEX\s+([A-Za-z0-9_]+)/gi;
    while ((m = reIdx.exec(code))) {
        const isUnique = Boolean(m[1]);
        const n = m[2];
        const lineNo = code.slice(0, m.index).split('\n').length;
        if (n !== n.toLowerCase()) {
            bad(file, lineNo, `索引名 ${n} 含大写`);
        }
        const wantPrefix = isUnique ? 'uq_' : 'idx_';
        if (!n.startsWith(wantPrefix)) {
            bad(file, lineNo, `索引名 ${n} 应以 ${wantPrefix} 开头`
                    + (isUnique ? '（唯一索引）' : '（普通索引）'));
        }
    }

    // 6. 字段注释必须落库
    checkColumnComments(file, raw, code, tables, bad);
}

/**
 * 校验每个字段都有「会落库」的注释。
 *
 * <p>【为什么这条检查必须存在】
 * `--` 行注释只是给人读的文本，**不进 information_schema**。
 * 实测真库：`fact_score` 14 列、`job_etl_checkpoint` 15 列、
 * `job_sys_user` 全部字段的 `COLUMN_COMMENT` 都是空——
 * 也就是说这些表从未真正带上字段说明，查看库结构的人看到的是一片空白。
 * 代码里写得再详细，DBA 和研究者用客户端看表时都看不到。
 *
 * <p>这个缺陷能长期存在，是因为静态检查一条都没管注释：
 * 命名、行尾、版本、涉密全都不涉及。新增本项后它才会被拦住。
 *
 * <p>【两种方言的注释写法必须分开判】
 * | 方言 | 写法 | 是否落库 |
 * |---|---|---|
 * | MariaDB/MySQL | 列定义内联 {@code COMMENT '...'} | 是 |
 * | DM8 | {@code COMMENT ON COLUMN 表.列 IS '...'} | 是 |
 * | 任一 | `--` 行注释 | **否** |
 * DM8 不认内联 COMMENT（§4.1 方言对照实测），故两侧判法不同。
 */
function checkColumnComments(file, raw, code, tables, bad) {
    // 判方言必须用【已剥掉 `--` 行注释】的 code，不能用 raw。
    // 实测踩到过：MySQL 侧文件的表头说明里写着「COMMENT ON COLUMN 独立语句」
    // 这类解释性文字，用 raw 匹配会把 MySQL 文件误判成 DM 方言，
    // 进而要求它用 COMMENT ON COLUMN，给出完全错误的方向。
    const isDm = /COMMENT\s+ON\s+(TABLE|COLUMN)/i.test(code);

    for (let i = 0; i < tables.length; i++) {
        const t = tables[i];
        const blockEnd = i + 1 < tables.length ? tables[i + 1].start : code.length;
        let block = code.slice(t.start, blockEnd);
        const closeIdx = block.search(/\)\s*;|\bENGINE\s*=|\bPARTITION\s+BY\b/i);
        if (closeIdx > 0) block = block.slice(0, closeIdx);

        // 收集本表的列名（与第 3 步同一套解析规则）
        const colNames = [];
        for (const line of block.split(/\n/)) {
            const s = line.trim();
            if (!s) continue;
            if (/^(PRIMARY\s+KEY|CONSTRAINT|UNIQUE|FOREIGN|KEY\s|INDEX|CHECK)\b/i.test(s)) continue;
            const cm = s.match(/^([A-Za-z_][A-Za-z0-9_]*)\s+([A-Za-z]+)\s*\(?/);
            if (cm) colNames.push({ name: cm[1], raw: s });
        }
        if (!colNames.length) continue;

        let lacking;
        if (isDm) {
            // DM：必须在文件里有 `COMMENT ON COLUMN <表>.<列> IS` 语句。
            // 只判表名匹配不够——多表文件里 `COMMENT ON COLUMN x.id` 可能属于别的表，
            // 故按「表名.列名」整体匹配。
            const commented = new Set();
            const reCol = /COMMENT\s+ON\s+COLUMN\s+(?:[A-Za-z0-9_]+\s*\.\s*)?([A-Za-z0-9_]+)\s*\.\s*([A-Za-z0-9_]+)/gi;
            let mm;
            // 同样用 code：注释里若举例写了 `COMMENT ON COLUMN t.c IS ...`，
            // 用 raw 会把那行当作"该列已有注释"，从而漏检。
            while ((mm = reCol.exec(code))) {
                const tbl = mm[1].toLowerCase();
                const col = mm[2].toLowerCase();
                if (tbl === t.name.toLowerCase()) commented.add(col);
            }
            lacking = colNames.filter(c => !commented.has(c.name.toLowerCase()));
        } else {
            // MySQL：列定义那一行必须带 COMMENT '...'
            lacking = colNames.filter(c => !/\bCOMMENT\s+'/i.test(c.raw));
        }

        for (const c of lacking) {
            commentDebtItem(file, t.name, c.name, isDm);
        }
    }
}

// ---------- 输出 ----------
// 注释缺口的 ratchet 校验必须在任何输出前跑完：
// 它可能写入/更新基线文件，也把新增缺口推进 violations。
checkCommentDebt();

console.log('表与字段命名校验');
console.log('  依据: 重症系统 308 张实测表');
console.log('  扫描: ' + files.length + ' 个 SQL 文件');
console.log('');

if (violations.length) {
    console.log('违规 ' + violations.length + ' 处：');
    violations.forEach(v => console.log('  - ' + v));
} else {
    console.log('结果：全部通过');
}

process.exit(violations.length ? 1 : 0);
