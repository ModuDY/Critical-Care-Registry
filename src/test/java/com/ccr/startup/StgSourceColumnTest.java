package com.ccr.startup;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 核对 STG DDL 的列名是否与源表真实列名一致（任务 T2.5）。
 *
 * <p><b>为什么需要这个测试：</b>我第一版 009 脚本凭语义猜过列名——
 * 把 {@code depart_code} 写成 {@code department_code}、
 * 把 {@code in_depart_time} 写成 {@code transfer_in_time}。
 * 两处都编译得过、{@code StgScriptTest} 也全绿，因为那些断言只看结构与命名，
 * 不看"这一列在源表里到底叫什么"。只有真的连库建表才会暴露。
 *
 * <p>而源库不是随时可达，所以把实测导出的列名清单固化成
 * {@code src/test/resources/stg/src-columns.txt}，让核对变成离线可跑的测试。
 *
 * <p>清单来源：{@code tools/dm-probe/DumpColumnNames.java} 直连 A 院 MariaDB
 * 查 {@code information_schema.COLUMNS}，不是手抄的。
 */
class StgSourceColumnTest {

    private static final Path SRC_COLUMNS =
            Paths.get("src/test/resources/stg/src-columns.txt");
    private static final Path DM_DIR = Paths.get("deploy/sql/dm");

    /** STG 映射：目标表 -> 源表 */
    private static final Map<String, String> MAPPING = new LinkedHashMap<>();

    static {
        MAPPING.put("stg_observe_module_item_record", "patient_observe_module_item_record");
        MAPPING.put("stg_io_module_item_record", "patient_io_module_item_record");
        MAPPING.put("stg_measure_module_item_record", "patient_measure_module_item_record");
        MAPPING.put("stg_crrt_module_item_record", "patient_crrt_module_item_record");
        MAPPING.put("stg_ecmo_module_item_record", "patient_ecmo_module_item_record");
        MAPPING.put("stg_abs_record_item", "patient_abs_record_item");
        MAPPING.put("stg_patient_info_lis_item", "patient_info_lis_item");
        MAPPING.put("stg_patient_info", "patient_info");
        MAPPING.put("stg_advice_execute", "patient_advice_execute");
        MAPPING.put("stg_tube_record", "patient_tube_record");
    }

    /**
     * STG 自有列：不来自源表，因此不需要在清单里。
     * 这张白名单本身就是一份设计说明——凡是出现在这里的列，
     * 都是本层新增的（代理键、重命名、批次、审计），而不是源表搬运。
     */
    private static final Set<String> STG_OWN_COLUMNS = Set.of(
            "id",              // 代理主键
            "src_record_id",   // 源主键改名
            "src_patient_id",  // 源 patient_id 改名
            "src_del_flag",    // 源 del_flag 改名（避免与本层 del_flag 混淆）
            "src_del_time",
            "src_abs_record_id",   // 源 record_id 改名
            "src_patient_tube_id", // 源 patient_tube_id 改名（加 src_ 前缀统一风格）
            "birth_time",      // 源 birthday 改名（规范 §3.3 时间列须 _time 结尾）
            // 血气：明细表无时间列，时点与标本号来自上级 patient_abs_record
            "sample_time",          // 回填自 patient_abs_record.simple_time
            "record_no",            // 来自上级 patient_abs_record
            // 上级同号的去重计数：源表没有这一列，是 JOIN 子查询算出来的。
            // 它存在的意义是让「跨患者共用单号」在事实层可见——
            // 实测 114 个重复 record_no 全部患者不一致，影响 480 条面板明细。
            "abs_patient_count",
            "load_batch",      // 批次
            "create_time",
            "create_by",
            "update_by",
            "update_time",
            "tenant_id",
            "del_flag",
            "del_by",
            "del_time",
            "sort_no",
            "status"
    );

    /** 读取源列名清单：格式为 "<源表> <列名>" */
    private static Map<String, Set<String>> readSourceColumns() throws IOException {
        Map<String, Set<String>> byTable = new LinkedHashMap<>();
        for (String line : Files.readAllLines(SRC_COLUMNS, StandardCharsets.UTF_8)) {
            String s = line.trim();
            if (s.isEmpty() || s.startsWith("#")) {
                continue;
            }
            int sp = s.indexOf(' ');
            if (sp <= 0) {
                continue;
            }
            byTable.computeIfAbsent(s.substring(0, sp), k -> new LinkedHashSet<>())
                    .add(s.substring(sp + 1).trim());
        }
        return byTable;
    }

    /** 抽出某张 STG 表的 DDL 列定义（列名 + 类型行） */
    private static List<String> ddlColumns(String sql, String table) {
        Matcher m = Pattern.compile(
                "(?is)CREATE\\s+TABLE\\s+\\S+\\." + Pattern.quote(table) + "\\s*\\(").matcher(sql);
        if (!m.find()) {
            return List.of();
        }
        int start = m.end();
        int depth = 1;
        int i = start;
        while (i < sql.length() && depth > 0) {
            char c = sql.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            }
            i++;
        }
        String body = sql.substring(start, Math.min(i, sql.length()));

        List<String> cols = new ArrayList<>();
        for (String raw : body.split("\n")) {
            // 去掉行尾注释
            String line = raw.replaceAll("--.*$", "").trim();
            if (line.isEmpty() || line.startsWith("CONSTRAINT") || line.startsWith("PRIMARY KEY")
                    || line.startsWith("UNIQUE") || line.startsWith("KEY ")
                    || line.startsWith(")")) {
                continue;
            }
            Matcher cm = Pattern.compile("^([A-Za-z_][A-Za-z0-9_]*)\\s+([A-Za-z].*)$").matcher(line);
            if (cm.find()) {
                cols.add(cm.group(1).toLowerCase());
            }
        }
        return cols;
    }

    @Test
    @DisplayName("源列名清单必须存在且覆盖十张源表——缺失会让本测试静默全绿")
    void sourceColumnListIsPresentAndComplete() throws IOException {
        assertTrue(Files.exists(SRC_COLUMNS),
                "缺少 " + SRC_COLUMNS + "；该文件由 tools/dm-probe/DumpColumnNames.java 导出");

        Map<String, Set<String>> src = readSourceColumns();
        // 若清单为空，下面所有断言都会"全部通过"，这正是最该防的静默失效
        assertFalse(src.isEmpty(), "源列名清单为空，核对无意义");

        for (String srcTable : MAPPING.values()) {
            Set<String> cols = src.get(srcTable);
            assertTrue(cols != null && !cols.isEmpty(),
                    "清单里没有源表 " + srcTable + " 的列；请重新导出");
        }
    }

    @Test
    @DisplayName("STG DDL 里的每个列，要么是 STG 自有列，要么真实存在于源表")
    void everyDdlColumnExistsInSource() throws IOException {
        Map<String, Set<String>> src = readSourceColumns();

        List<String> violations = new ArrayList<>();
        for (Map.Entry<String, String> e : MAPPING.entrySet()) {
            String stgTable = e.getKey();
            String srcTable = e.getValue();
            Set<String> srcCols = src.getOrDefault(srcTable, Set.of());

            Path f = locateScript(stgTable);
            if (f == null) {
                violations.add(stgTable + "：找不到建表脚本");
                continue;
            }
            String sql = new String(Files.readAllBytes(f), StandardCharsets.UTF_8);

            for (String col : ddlColumns(sql, stgTable)) {
                if (STG_OWN_COLUMNS.contains(col)) {
                    continue;
                }
                if (!srcCols.contains(col)) {
                    // 这就是我上一版犯的错：凭空写了一个源表里不存在的列名
                    violations.add(stgTable + "." + col + " 在源表 " + srcTable + " 中不存在");
                }
            }
        }
        assertTrue(violations.isEmpty(),
                "以下列名与源表对不上（多半是按语义猜的名）：\n  "
                        + String.join("\n  ", violations));
    }

    @Test
    @DisplayName("DumpColumnNames 里的源表必须与源清单一致，防止导出器和测试漂移")
    void dumpPairsMatchMapping() throws IOException {
        // 导出器与测试各自维护一份映射，一旦有人只改了一边，
        // 就会导出 A 表的列却用来校验 B 表，且不会有任何报错。
        Path dump = Paths.get("tools/dm-probe/DumpColumnNames.java");
        assertTrue(Files.exists(dump), "缺少导出器 " + dump);
        String code = new String(Files.readAllBytes(dump), StandardCharsets.UTF_8);

        for (String srcTable : MAPPING.values()) {
            assertTrue(code.contains("\"" + srcTable + "\""),
                    "DumpColumnNames.java 未包含源表 " + srcTable
                            + "，导出器与 StgSourceColumnTest 已漂移");
        }
    }

    /** 在 007/008/009 中定位含该表的脚本 */
    private static Path locateScript(String stgTable) throws IOException {
        for (String name : List.of("007_stg_events.sql", "008_stg_pipeline_lab.sql",
                "009_stg_advice_tube_patient.sql")) {
            Path p = DM_DIR.resolve(name);
            if (!Files.exists(p)) {
                continue;
            }
            String sql = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
            if (sql.contains("." + stgTable + " (")) {
                return p;
            }
        }
        return null;
    }
}
