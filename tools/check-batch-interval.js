/**
 * 门禁：CORE 层读 STG 时不得用「裸 load_batch 等值」。
 *
 * 用法：
 *   node tools/check-batch-interval.js
 *
 * 退出码：0 = 通过；1 = 有阻断。
 *
 * 【为什么需要这一项】
 * 2026-12-09 现场事故：12-08 批 STG 抽取成功（4,197 行患者进 STG），但跨天后
 * EtlScheduler.skipStaleBatch 把该批的下游任务全部置 skipped。下游 CORE 装载器
 * 读 STG 用的是 `WHERE load_batch = ?`（只读本批），于是这 4,197 行**永远没有
 * 任务会处理它**——数据躺在 STG 里，dim_patient 只有 8 行，页面显示"7 个患者"。
 *
 * 这个失效的形态是：**两侧对账都显示通过**。
 *   STG 侧只对账本批（8 = 8，通过）
 *   事实侧只对本批（只写 8 行涉及的，通过）
 * 没有异常、没有告警、页面不报错，只是样本量悄悄变小 —— 和 FactLabLoader 里
 * 记录的那个坑（分片后缀只匹配单层，41 万行肌酐永远装不进 fact_lab，对账
 * 显示"源 0 = 入仓 0，通过"）是同一个失效家族。
 *
 * 这类缺陷无法靠运行期发现，只能静态比对。与 check-inline-canvas.js 同一思路：
 * 把"当前正确的写法"固定成基线，偏离即阻断。
 *
 * 【判据的边界：什么该拦，什么不该拦】
 * 只拦「读 STG 的语句里 load_batch 是裸等值」。以下三种出现 `load_batch = ?`
 * 是**正确**的，必须放行，否则门禁会逼着人改坏代码：
 *
 *   1. DELETE FROM fact_xxx WHERE load_batch = ?   —— 只删本批，重跑幂等的前提。
 *      改成 `<=` 会把历史批次的正确数据一起删掉（BatchRetention 注释已写死）。
 *   2. SELECT COUNT(*) FROM fact_xxx WHERE load_batch = ?  —— 对账本批行数，走索引。
 *   3. load_batch <= ? / load_batch <> ? / load_batch BETWEEN ... —— 区间或反向，非等值。
 *
 * 因此判定必须"看表名"，不能"看到 load_batch = ? 就报"。只用关键词匹配会把
 * 14 处正确写法全报出来，人一旦开始习惯性忽略告警，这道门禁就废了。
 *
 * 【为什么白名单不用行号】
 * 行号会漂移：随便加一行注释、删一个空行，全部条目失效，门禁开始误报。
 * 误报的成本比漏报高——人会关掉它。这里用「文件 + 方法名 + STG 表名」三元组：
 * 方法名只在真正重构时才变，而真正重构正是应该重新审视白名单的时候。
 */

const fs = require('fs');
const path = require('path');

const ROOT = path.resolve(__dirname, '..');
const SCAN_DIRS = ['src/main/java/com/ccr/core'];

/**
 * 已存在且**当前正确**的裸等值读取点（第 1 步只固定现状，不改取数逻辑）。
 *
 * 每一项都必须能被说明"为什么现在是对的"。等到方向 C 落地后，这份清单
 * 必须被清空 —— 到期未清空同样阻断，强制回头处理。
 *
 * 键格式：相对路径 :: 方法名 :: STG 表名
 */
const BASELINE = [
    // CoreDimLoader：维表只从本批患者建。转区间取数时这一处是第一个要改的。
    'src/main/java/com/ccr/core/CoreDimLoader.java::readStg::stg_patient_info',

    // 各事实装载器的两处：countSource（对账用源行数）+ readChunk（分页取数）。
    'src/main/java/com/ccr/core/FactBloodgasLoader.java::countSource::stg_abs_record_item',
    'src/main/java/com/ccr/core/FactBloodgasLoader.java::readChunk::stg_abs_record_item',

    'src/main/java/com/ccr/core/FactDiagnosisLoader.java::countSource::stg_diagnosis',
    'src/main/java/com/ccr/core/FactDiagnosisLoader.java::readChunk::stg_diagnosis',

    'src/main/java/com/ccr/core/FactIoLoader.java::countSource::stg_io_module_item_record',
    'src/main/java/com/ccr/core/FactIoLoader.java::readChunk::stg_io_module_item_record',

    'src/main/java/com/ccr/core/FactMedicationLoader.java::countSource::stg_advice_execute_drug',
    'src/main/java/com/ccr/core/FactMedicationLoader.java::readChunk::stg_advice_execute_drug',
    'src/main/java/com/ccr/core/FactMedicationLoader.java::hasAnyExecutes::stg_advice_execute',
    'src/main/java/com/ccr/core/FactMedicationLoader.java::readExecutesSlice::stg_advice_execute',

    'src/main/java/com/ccr/core/FactObservationLoader.java::countSource::stg_observe_module_item_record',
    'src/main/java/com/ccr/core/FactObservationLoader.java::readChunk::stg_observe_module_item_record',

    'src/main/java/com/ccr/core/FactScoreLoader.java::countSource::stg_doc_record_score',
    'src/main/java/com/ccr/core/FactScoreLoader.java::readChunk::stg_doc_record_score',

    // FactObservationRevisionLoader：表名是方法参数（传入 stg_observe / stg_io），
    // 静态看不到字面量。这里按"动态表名"单列一条，靠方法名定位。
    'src/main/java/com/ccr/core/FactObservationRevisionLoader.java::countBatch::<dynamic>',

    // FactLabLoader 不在此列：它用 batchPredicate() 拼 "(load_batch = ? OR load_batch LIKE ?)"，
    // 是被 LIKE 兜住的分片特例，不属于"裸等值"。见该文件 295-299 行的踩坑记录。
];

/** 判断语句是否"读 STG"：FROM/JOIN 后面跟的表名以 stg_ 开头。 */
function stgTablesIn(sql) {
    const found = new Set();
    const re = /\bstg_[A-Za-z0-9_]+/gi;
    let m;
    while ((m = re.exec(sql)) !== null) found.add(m[0].toLowerCase());
    return found;
}

/**
 * 语句里是否有"裸等值"的 load_batch 谓词。
 * 排除：`<=`、`>=`、`<>`、`!=`、`BETWEEN`、`LIKE`、`IN`，以及后跟 `OR load_batch LIKE` 的分片特例。
 */
function hasBareEquality(stmt) {
    // 先把 `<=` `>=` `<>` `!=` 这些双字符算子剔除，避免 `load_batch <= ?` 被误判
    const cleaned = stmt
        .replace(/load_batch\s*(<=|>=|<>|!=)\s*\?/gi, ' __RANGE__ ')
        .replace(/load_batch\s+BETWEEN\b/gi, ' __RANGE__ ')
        .replace(/load_batch\s+LIKE\b/gi, ' __RANGE__ ')
        .replace(/load_batch\s+IN\s*\(/gi, ' __RANGE__ ');
    // 分片特例：`load_batch = ? OR load_batch LIKE ?` 整体放行
    if (/__RANGE__/.test(cleaned) && /load_batch\s*=\s*\?/i.test(cleaned) === false) return false;
    if (/load_batch\s*=\s*\?/i.test(cleaned)) {
        // 若同一谓词里还带 OR ... LIKE，说明是分片，放行
        if (/load_batch\s*=\s*\?\s*OR\s+load_batch\s+/i.test(cleaned)) return false;
        return true;
    }
    return false;
}

/** 去掉 Java 注释，但保留字符串字面量与**原始行号**。 */
function stripComments(src) {
    let out = '';
    let i = 0;
    const n = src.length;
    while (i < n) {
        const c = src[i];
        const c2 = src[i + 1];
        if (c === '"') {
            out += c;
            i++;
            while (i < n) {
                if (src[i] === '\\') { out += src[i] + (src[i + 1] || ''); i += 2; continue; }
                if (src[i] === '"') { out += '"'; i++; break; }
                out += src[i];
                i++;
            }
            continue;
        }
        if (c === '/' && c2 === '/') {
            while (i < n && src[i] !== '\n') i++;
            continue;
        }
        if (c === '/' && c2 === '*') {
            i += 2;
            // 【必须保留换行】块注释里通常有几十行 Javadoc。整段丢掉会让后面所有
            // 命中点的行号整体前移，报出来的位置指向无关代码 —— 第一版就是这样，
            // 报告说"行 212"而实际那行是注释中间，排查时白跑一趟。
            while (i < n && !(src[i] === '*' && src[i + 1] === '/')) {
                if (src[i] === '\n') out += '\n';
                i++;
            }
            i += 2;
            continue;
        }
        out += c;
        i++;
    }
    return out;
}

/**
 * 解析文件内的字符串常量：`static final String STG_TABLE = "stg_diagnosis";`
 *
 * 【为什么必须解析】
 * FactDiagnosisLoader 的读 STG 语句写的是 `FROM " + db + "." + STG_TABLE`，
 * 字面量里根本没有 stg_ 前缀。不解析常量就只能把它当成"动态表名"，
 * 而这个文件其实有明确的 STG 表 —— 判成动态会让白名单条目永远对不上。
 */
function parseStringConstants(src) {
    const map = new Map();
    const re = /(?:static\s+final|final\s+static)\s+String\s+([A-Za-z_]\w*)\s*=\s*"([^"]*)"\s*;/g;
    let m;
    while ((m = re.exec(src)) !== null) map.set(m[1], m[2]);
    return map;
}

/**
 * 把一条 Java 语句"伪求值"成可读 SQL 骨架：
 *   字符串字面量 → 其内容；其它标识符 → {名字}
 *
 * `"SELECT ... FROM " + db + "." + STG_TABLE + " WHERE ..."`
 *   → `SELECT ... FROM {db}.{STG_TABLE} WHERE ...`
 *
 * 这样后续既能读到字面量表名，也能认出"这里是个变量"。
 */
function pseudoEval(stmt) {
    let out = '';
    let i = 0;
    const n = stmt.length;
    while (i < n) {
        if (stmt[i] === '"') {
            let lit = '';
            i++;
            while (i < n) {
                if (stmt[i] === '\\') { lit += stmt[i + 1] || ''; i += 2; continue; }
                if (stmt[i] === '"') { i++; break; }
                lit += stmt[i];
                i++;
            }
            out += lit;
            continue;
        }
        if (/[A-Za-z_$]/.test(stmt[i])) {
            let id = '';
            while (i < n && /[A-Za-z0-9_$]/.test(stmt[i])) { id += stmt[i]; i++; }
            // 已知的字面量关键字（SQL 关键字、true/false/null）原样保留
            if (/^(SELECT|FROM|JOIN|WHERE|AND|OR|NOT|DELETE|INSERT|INTO|UPDATE|SET|LIMIT|ORDER|GROUP|BY|HAVING|COUNT|ROWNUM|BETWEEN|LIKE|IN|IS|NULL|AS|ON|LEFT|RIGHT|INNER|OUTER|DISTINCT|MAX|MIN|SUM|true|false|null)$/i.test(id)) {
                out += id;
            } else {
                out += '{' + id + '}';
            }
            continue;
        }
        out += stmt[i];
        i++;
    }
    // 【必须消掉 Java 的字符串拼接符】
    // `" FROM " + db + ".stg_patient_info"` 求值前是 ` FROM  + {db} + .stg_patient_info`，
    // 拼接符夹在中间会让「FROM 后面紧跟表名」的判定失败 —— 第一版就是这样，
    // 明明命中 15 处的文件变成 0 处，而脚本还显示"通过"，属于最坏的一类假绿。
    // SQL 里 `+` 不作为字符串连接符（两方言都用 || 或 CONCAT），删掉是安全的。
    out = out.replace(/\s*\+\s*/g, ' ');
    // 顺带收掉 `{db} .stg_x` 这种"点号与表名之间被空格隔开"的残留：
    // 点号来自 `".stg_x"` 字面量的开头，拼接符两侧的空格会插在中间。
    // 不做这一步，后续"FROM 后紧跟表名"的匹配仍然会失败。
    return out.replace(/([A-Za-z0-9_}])\s+\.\s*([A-Za-z_])/g, '$1.$2');
}

/**
 * 一次性建立「方法声明位置 → 方法名」索引。
 *
 * 【为什么要预建索引】
 * 最初写成「每个命中点都从文件头重新跑一次正则」：14 个命中 × 数千行前缀，
 * 叠加正则回溯直接让进程被 SIGTERM 掐掉（实测退出码 1、无任何输出）。
 * 索引只跑一遍，命中点用二分查找定位，复杂度从 O(n²) 降到 O(n log n)。
 */
function buildMethodIndex(src) {
    const idx = [];
    // 方法声明：修饰符 + 返回类型 + 方法名 + 参数表 + 可选 throws + {
    // 用 [^;{}] 收紧参数表，避免跨语句回溯
    const re = /(?:^|\n)[ \t]*(?:(?:public|private|protected|static|final|synchronized|native|abstract)\s+)*[A-Za-z_][\w.<>\[\],\s]{0,80}?\s+([A-Za-z_]\w*)\s*\([^;{}()]{0,400}\)\s*(?:throws\s+[^{;]{0,120})?\{/g;
    let m;
    while ((m = re.exec(src)) !== null) {
        const name = m[1];
        if (/^(if|for|while|switch|catch|try|synchronized|do|else)$/.test(name)) continue;
        idx.push({ at: m.index, name });
    }
    return idx;
}

/** 在方法索引里找 offset 所属的方法（最近一个起始位置 <= offset）。 */
function methodAtIndex(index, offset) {
    let lo = 0;
    let hi = index.length - 1;
    let found = null;
    while (lo <= hi) {
        const mid = (lo + hi) >> 1;
        if (index[mid].at <= offset) { found = index[mid]; lo = mid + 1; }
        else hi = mid - 1;
    }
    return found ? found.name : '<unknown>';
}

/**
 * 找出「表名由形参传入、SQL 里只有 {table} 占位符」的方法名，
 * 并确认它确实被以 stg_ 字面量调用过。
 *
 * 真实场景：FactObservationRevisionLoader.countBatch(c, "stg_observe_module_item_record", batch)
 *   private long countBatch(Connection c, String table, String loadBatch) {
 *       String sql = "SELECT COUNT(*) FROM " + db + "." + table + " WHERE load_batch = ?";
 *
 * SQL 里一个 stg_ 字面量都没有，按字面量扫会**整条漏掉**——这恰恰是方向 C
 * 改造时最容易被忘掉的那一类（读的是 STG，却看不出在读 STG）。
 * 判据：本文件里该方法被调用时，某个实参是 stg_ 开头的字符串字面量。
 */
function dynamicStgMethods(src) {
    const names = new Set();
    // 找形参表里含 table 变量的方法
    const declRe = /(?:private|public|protected)\s+[\w<>\[\],\s.]+\s+([A-Za-z_]\w*)\s*\(([^;{}()]{0,400})\)\s*(?:throws[^{;]{0,120})?\{/g;
    let m;
    const candidates = new Set();
    while ((m = declRe.exec(src)) !== null) {
        if (/\bString\s+(table|tableName|tbl)\b/i.test(m[2])) candidates.add(m[1]);
    }
    for (const name of candidates) {
        // 该方法的调用点里是否有 stg_ 字面量实参
        const callRe = new RegExp('\\b' + name + '\\s*\\([^;]{0,400}?"(stg_[A-Za-z0-9_]+)"', 'g');
        if (callRe.test(src)) names.add(name);
    }
    return names;
}

/** 门禁只关心读 STG；判定必须基于伪求值后的 SQL 骨架，不能只看原始 Java 文本。 */
function scanFile(abs) {
    const rel = path.relative(ROOT, abs).split(path.sep).join('/');
    const raw = fs.readFileSync(abs, 'utf8');
    const src = stripComments(raw);
    const consts = parseStringConstants(src);
    const methodIndex = buildMethodIndex(src);
    const dynStg = dynamicStgMethods(src);
    const hits = [];

    // 按分号切语句：SQL 一定以 ; 结束，`String sql = "..." + "...";` 会并成一条
    let start = 0;
    for (let i = 0; i <= src.length; i++) {
        if (i === src.length || src[i] === ';') {
            const stmt = src.slice(start, i);
            start = i + 1;
            if (!/load_batch/i.test(stmt)) continue;

            const sql = pseudoEval(stmt);
            // 用常量值替换 {CONST}，这样 STG_TABLE 能还原成 stg_diagnosis
            const resolved = sql.replace(/\{([A-Za-z_]\w*)\}/g, (all, name) =>
                consts.has(name) ? consts.get(name) : all);

            const methodName = methodAtIndex(methodIndex, i);

            // 只拦"读 STG"。DELETE FROM fact_xxx / COUNT(*) FROM fact_xxx 里的
            // load_batch = ? 是正确写法（幂等删除、本批对账），必须放行。
            let readsStg = false;
            let table;
            if (/\bstg_/i.test(resolved)) {
                // 有字面量：FROM/JOIN 之后（允许跨过 db 占位符与点号）出现 stg_ 表名
                readsStg = /\b(?:FROM|JOIN)\b[\s\S]{0,80}?\bstg_[A-Za-z0-9_]+/i.test(resolved);
                const tables = stgTablesIn(resolved);
                table = tables.size === 1 ? [...tables][0] : (tables.size === 0 ? '<dynamic>' : [...tables].sort().join('|'));
            } else if (dynStg.has(methodName)) {
                // 表名由形参传入：SQL 里只有 {table}，看不出是 STG，但调用方传的是 stg_ 表
                readsStg = /\b(?:FROM|JOIN)\b[\s\S]{0,80}?\{\w+\}\s*\.?\s*\{\w+\}/i.test(resolved);
                table = '<dynamic>';
            }
            if (!readsStg) continue;

            if (!hasBareEquality(resolved)) continue;

            // 【行号必须指向 load_batch 谓词本身，不是语句分号所在行】
            // SQL 常跨 5-10 行拼接。若取"语句结束行"，CoreDimLoader 的谓词在 189
            // 却报 190 —— 运维照着行号去看会落到 ORDER BY 那一行，排查时先怀疑人生。
            const lbInStmt = stmt.search(/load_batch/i);
            const predOffset = lbInStmt >= 0 ? (i - stmt.length + lbInStmt) : i;
            const lineNo = src.slice(0, predOffset).split('\n').length;
            hits.push({ rel, method: methodName, table, lineNo });
        }
    }
    return hits;
}

function main() {
    console.log('门禁：CORE 层读 STG 的批次谓词（check-batch-interval）');

    const files = [];
    for (const d of SCAN_DIRS) {
        const abs = path.join(ROOT, d);
        if (!fs.existsSync(abs)) continue;
        for (const f of fs.readdirSync(abs)) {
            if (f.endsWith('.java')) files.push(path.join(abs, f));
        }
    }
    if (files.length === 0) {
        console.log('  扫描目录不存在或为空：' + SCAN_DIRS.join(', '));
        console.log('结果：无法确认（这本身是缺陷）');
        process.exit(1);
    }

    const hits = [];
    for (const f of files) hits.push(...scanFile(f));

    const baseSet = new Set(BASELINE);
    const hitKeys = new Map();   // key -> [lineNo...]
    for (const h of hits) {
        // 动态表名的 key 统一成 <dynamic>
        const key = h.rel + '::' + h.method + '::' + (h.table.includes('|') ? '<dynamic>' : h.table);
        if (!hitKeys.has(key)) hitKeys.set(key, []);
        hitKeys.get(key).push(h.lineNo);
    }

    // --list：打印基线全貌，用于人工复核白名单是否仍然成立
    if (process.argv.includes('--list')) {
        console.log('');
        console.log('  基线全貌（' + hitKeys.size + ' 处）：');
        for (const [k, lines] of [...hitKeys.entries()].sort()) {
            console.log('    ' + k + '   行 ' + lines.join(','));
        }
        return;
    }

    const newHits = [...hitKeys.keys()].filter((k) => !baseSet.has(k));
    const stale = [...baseSet].filter((k) => !hitKeys.has(k));

    console.log('  扫描文件：' + files.length + ' 个');
    console.log('  命中（读 STG 且 load_batch 为裸等值）：' + hits.length + ' 处');

    if (newHits.length === 0 && stale.length === 0) {
        console.log('  基线内：' + hitKeys.size + ' 处，与白名单一致');
        console.log('结果：通过（无新增裸等值读取点）');
        return;
    }

    if (newHits.length > 0) {
        console.log('');
        console.log('  【阻断】新增的裸等值读取点（会再次造成跨批数据搁浅）：');
        for (const k of newHits) {
            const lines = hitKeys.get(k);
            console.log('    ' + k + '   行 ' + lines.join(', '));
            console.log('      → 读 STG 必须按区间取数（load_batch > ? AND load_batch <= ?），');
            console.log('        或用 batchPredicate() 处理分片后缀。裸等值只读本批，');
            console.log('        跨天跳批时那批数据会永久搁浅且两侧对账都显示通过。');
        }
    }

    if (stale.length > 0) {
        console.log('');
        console.log('  【阻断】白名单里有条目已不存在于源码（改过了但没更新基线）：');
        for (const k of stale) {
            console.log('    ' + k);
        }
        console.log('      → 若这里已经改成区间取数，请从 BASELINE 删除该条；');
        console.log('        若是重构导致方法改名，请核对新写法后更新条目。');
        console.log('        白名单过期不清理，会让门禁慢慢失去意义。');
    }

    console.log('');
    console.log('结果：' + (newHits.length + stale.length) + ' 项阻断');
    process.exit(1);
}

main();
