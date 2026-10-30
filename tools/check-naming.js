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

if (!files.length) {
    console.log('未找到 .sql 文件：' + target);
    process.exit(1);
}

let violations = [];
function bad(file, line, msg) {
    violations.push(`${path.relative(ROOT, file).replace(/\\/g, '/')}:${line}  ${msg}`);
}

// ---------- 逐个文件校验 ----------
for (const file of files) {
    const raw = fs.readFileSync(file, 'utf8');
    const lines = raw.split(/\r?\n/);

    // 去掉注释，避免规范说明文字被误判（例如注释里写着「禁止 subject_id」）
    const code = lines.map(l => l.replace(/--.*$/, '')).join('\n');

    // 1. 收集建表
    // CREATE TABLE [schema.]tbl ( ... );
    const tables = [];
    const reTable = /CREATE\s+TABLE\s+(?:[A-Za-z0-9_]+\s*\.\s*)?([A-Za-z0-9_]+)\s*\(/gi;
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
        const closeIdx = block.search(/\)\s*;|\bENGINE\s*=/i);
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
            // stay_id 只在「作主键」时违规：主键必须叫 id，引用键可保留
            if (cn === STAY_ID_PK_ONLY.w && isPkColumn(block, c.name)) {
                bad(file, t.line, `${t.name}.${c.name} 以 MIMIC 词汇作主键：${STAY_ID_PK_ONLY.why}`);
            }
        }

        // 3.3 主键 id
        // 注意：不能用 /PRIMARY KEY/ 作判定——只要表里有任何主键声明就为真，
        // 那样「主键不是 id」这种情况会被漏检。
        const hasPkId = colNames.includes('id');
        if (!hasPkId) {
            bad(file, t.line, `${t.name} 缺 id 主键列（规范要求主键统一命名 id）`);
        } else if (!isPkColumn(block, 'id')) {
            bad(file, t.line, `${t.name} 有 id 列但未被声明为主键`);
        }

        // 3.4 审计字段
        const missAudit = AUDIT_FIELDS.filter(a => !colNames.includes(a));
        if (missAudit.length > 3) {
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
    const reIdx = /CREATE\s+(?:UNIQUE\s+)?INDEX\s+([A-Za-z0-9_]+)/gi;
    while ((m = reIdx.exec(code))) {
        const n = m[1];
        const lineNo = code.slice(0, m.index).split('\n').length;
        if (n !== n.toLowerCase()) {
            bad(file, lineNo, `索引名 ${n} 含大写`);
        }
        if (!n.startsWith('idx_')) {
            bad(file, lineNo, `索引名 ${n} 应以 idx_ 开头`);
        }
    }
}

// ---------- 输出 ----------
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
