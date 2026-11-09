package com.ccr.etl.stg;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * STG 映射与 DDL 的一致性守护（任务 T2.5）。
 * <p>
 * <b>这组用例守的是「两处同一事实」</b>：目标列写在 DDL 里，源列表达式写在
 * {@link StgMappings} 里。分开维护必然漂移，而漂移的后果很隐蔽——
 * 抽取能跑通、对账行数也平衡，只是某几列永远为空，直到写论文才发现。
 * <p>
 * 因此这里做双向核对：
 * <ol>
 *   <li>映射里出现的每个目标列，DL 里必须真有（防拼错列名）；</li>
 *   <li>DDL 里的每个业务列，映射里必须覆盖（防漏映射）；</li>
 *   <li>唯一允许不映射的是 id（自增）与审计字段（由 STG 层自己填）。</li>
 * </ol>
 */
class StgMappingTest {

    private static final Path DM_DIR = Path.of("deploy/sql/dm");
    private static final String[] SCRIPTS = {
            "007_stg_events.sql", "008_stg_pipeline_lab.sql", "009_stg_advice_tube_patient.sql",
            "010_stg_score.sql", "025_stg_diagnosis.sql"
    };

    /** 由 STG 层自己填、不需要从源映射的列 */
    private static final Set<String> NOT_MAPPED = Set.of(
            "id", "tenant_id", "del_flag", "del_by", "del_time",
            "create_by", "create_time", "update_by", "update_time", "sort_no", "status");

    private static String ddl() throws IOException {
        StringBuilder sb = new StringBuilder();
        for (String f : SCRIPTS) {
            Path p = DM_DIR.resolve(f);
            assertTrue(Files.exists(p), "脚本不存在: " + p);
            sb.append(stripComments(Files.readString(p, StandardCharsets.UTF_8))).append('\n');
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    private static String stripComments(String sql) {
        return sql.replaceAll("(?m)--.*$", "").replaceAll("(?s)/\\*.*?\\*/", "");
    }

    /** 取某张表的列定义（列名 -> 类型声明） */
    private static List<String[]> columnsOf(String ddl, String table) {
        Matcher m = Pattern.compile(
                "(?is)create\\s+table\\s+\\S+\\." + Pattern.quote(table) + "\\s*\\(").matcher(ddl);
        assertTrue(m.find(), "DDL 里找不到 " + table);
        int start = m.end();
        int depth = 1;
        int i = start;
        while (i < ddl.length() && depth > 0) {
            char c = ddl.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            }
            i++;
        }
        String body = ddl.substring(start, Math.max(start, i - 1));

        List<String[]> cols = new ArrayList<>();
        for (String line : body.split(",")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("constraint") || t.startsWith("primary")
                    || t.startsWith("unique") || t.startsWith("key") || t.startsWith("index")) {
                continue;
            }
            String[] parts = t.split("\\s+", 2);
            if (parts.length == 2 && parts[0].matches("\\w+")) {
                cols.add(new String[]{parts[0], parts[1]});
            }
        }
        return cols;
    }

    @Test
    @DisplayName("映射里的每个目标列都必须在 DDL 中存在——防拼错列名")
    void everyMappedColumnExistsInDdl() throws IOException {
        String ddl = ddl();
        for (StgMapping m : StgMappings.all()) {
            Set<String> actual = new LinkedHashSet<>();
            for (String[] c : columnsOf(ddl, m.stgTable())) {
                actual.add(c[0]);
            }
            for (StgMapping.Column c : m.columns()) {
                assertTrue(actual.contains(c.stgColumn()),
                        m.stgTable() + " 映射了列 " + c.stgColumn()
                                + "，但 DDL 里没有这一列。实际列: " + actual);
            }
        }
    }

    @Test
    @DisplayName("DDL 里的业务列都必须被映射覆盖——防漏映射导致某列永远为空")
    void everyBusinessColumnIsMapped() throws IOException {
        String ddl = ddl();
        for (StgMapping m : StgMappings.all()) {
            Set<String> mapped = new LinkedHashSet<>();
            for (StgMapping.Column c : m.columns()) {
                mapped.add(c.stgColumn());
            }
            for (String[] col : columnsOf(ddl, m.stgTable())) {
                String name = col[0];
                if (NOT_MAPPED.contains(name)) {
                    continue;
                }
                assertTrue(mapped.contains(name),
                        m.stgTable() + " 的 DDL 列 " + name + " 没有映射。"
                                + "漏映射不会报错，只会让该列永远为空，直到分析时才发现");
            }
        }
    }

    @Test
    @DisplayName("每张表都必须映射 load_batch——没有它就无法按批次重做与对账")
    void everyTableMapsLoadBatch() {
        for (StgMapping m : StgMappings.all()) {
            boolean has = m.columns().stream()
                    .anyMatch(c -> "load_batch".equals(c.stgColumn()));
            assertTrue(has, m.stgTable() + " 未映射 load_batch");
        }
    }

    @Test
    @DisplayName("load_batch 的源表达式必须是 {batch} 占位符，不能映射成某个源列")
    void loadBatchUsesPlaceholder() {
        for (StgMapping m : StgMappings.all()) {
            String expr = m.columns().stream()
                    .filter(c -> "load_batch".equals(c.stgColumn()))
                    .map(StgMapping.Column::srcExpr)
                    .findFirst().orElse("");
            assertEquals(StgMappings.batchPlaceholder(), expr,
                    m.stgTable() + " 的 load_batch 应写成占位符，由抽取器在执行时替换；"
                            + "若映射成源列，同一次抽取里所有行会用源值而非批次号，"
                            + "重跑时就无法按批清理");
        }
    }

    @Test
    @DisplayName("每张表都必须映射 src_record_id——它是 (src_record_id, load_batch) 唯一键的一半")
    void everyTableMapsSourceRecordId() {
        for (StgMapping m : StgMappings.all()) {
            boolean has = m.columns().stream()
                    .anyMatch(c -> "src_record_id".equals(c.stgColumn()));
            assertTrue(has, m.stgTable() + " 未映射 src_record_id，重跑幂等的唯一键就缺了一半");
        }
    }

    /**
     * 允许在 STG 阶段<b>不</b>做 {@code del_flag} 过滤的表——显式例外清单，不是「允许忘记」。
     *
     * <p>{@code stg_patient_info_lis_item}：源表 8,125 万行。干净连接逐项实测，
     * 同一数据、同行数，唯一差别是 WHERE 里有没有 del_flag：
     * 无 1.3–3.1 秒，带 232–334 秒（<b>77–260 倍</b>）。行数完全相同说明
     * 该表几乎没有已删除行，过滤什么都没排除却极贵。
     *
     * <p>替代做法：{@code del_flag} 原样搬到 {@code src_del_flag}，由 CORE 层
     * （{@code FactLabLoader.readChunk}）在已落库的 STG 上过滤。语义不变，
     * 但<b>必须有人真的在那里过滤</b>——下面 {@code lisFiltersDelFlagInCore} 守住这点。
     */
    private static final java.util.Set<String> DEL_FLAG_FILTERED_IN_CORE =
            java.util.Set.of("stg_patient_info_lis_item");

    @Test
    @DisplayName("除显式例外外，所有源表过滤条件都必须排除逻辑删除的行")
    void everyFilterExcludesDeleted() {
        for (StgMapping m : StgMappings.all()) {
            if (DEL_FLAG_FILTERED_IN_CORE.contains(m.stgTable())) {
                assertTrue(m.sourceFilter().isEmpty(),
                        m.stgTable() + " 在例外清单里，过滤条件就必须真的为空，实际: "
                                + m.sourceFilter());
                continue;
            }
            assertTrue(m.sourceFilter().contains("del_flag"),
                    m.stgTable() + " 的过滤条件 " + m.sourceFilter()
                            + " 没排除 del_flag。源侧已删除的行进了 STG，"
                            + "CORE 的每处查询都要记得再过滤一遍，漏一处就是统计错误");
            assertTrue(m.sourceFilter().contains("0"),
                    m.stgTable() + " 的过滤条件应取 del_flag = 0，实际: " + m.sourceFilter());
        }
    }

    @Test
    @DisplayName("例外清单里的表，CORE 层必须真的在做 del_flag 过滤")
    void lisFiltersDelFlagInCore() throws Exception {
        // 例外清单是「换了个地方过滤」，不是「不过滤」。
        // 若 CORE 那边忘了，源侧已删除的检验会静默进入事实层且不报错。
        String src = java.nio.file.Files.readString(java.nio.file.Paths.get(
                "src/main/java/com/ccr/core/FactLabLoader.java"));
        assertTrue(src.contains("src_del_flag"),
                "FactLabLoader 必须在读取 STG 时按 src_del_flag 过滤——"
                        + "这是 LIS 例外清单成立的前提");
    }

    @Test
    @DisplayName("不得映射直接标识列——隐私红线在映射层就要守住")
    void neverMapsDirectIdentifiers() {
        String[] forbidden = {"name", "idcard", "contact_phone", "contact_address",
                "contact_people", "phone", "mobile", "address"};
        for (StgMapping m : StgMappings.all()) {
            for (StgMapping.Column c : m.columns()) {
                String expr = c.srcExpr().toLowerCase(Locale.ROOT);
                for (String bad : forbidden) {
                    // "name" 要精确比对表达式里的列名，避免误伤 item_name / lis_item_name
                    if (expr.contains(bad)) {
                        assertFalse(
                                expr.matches(".*[\\s(.（]" + Pattern.quote(bad) + "[\\s,)]*"),
                                m.stgTable() + " 映射了直接标识列 " + bad + "（表达式 " + c.srcExpr()
                                        + "）。患者姓名/身份证/电话/地址不得进入 STG");
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("stg_patient_info 的科室列必须来自 depart_code/depart_name，不是 department_*")
    void patientInfoUsesRealColumnNames() {
        StgMapping m = StgMappings.patientInfo();
        // 目标列名与源列同名，都是 depart_code/depart_name。
        // 这里原先按 department_code 筛，永远筛不到，orElse("") 让断言以
        // 「实际: 空串」的形式失败——看起来像映射有问题，其实是筛错了名字。
        String deptCode = m.columns().stream()
                .filter(c -> "depart_code".equals(c.stgColumn()))
                .map(StgMapping.Column::srcExpr).findFirst().orElse("");
        String deptName = m.columns().stream()
                .filter(c -> "depart_name".equals(c.stgColumn()))
                .map(StgMapping.Column::srcExpr).findFirst().orElse("");
        String birth = m.columns().stream()
                .filter(c -> "birth_time".equals(c.stgColumn()))
                .map(StgMapping.Column::srcExpr).findFirst().orElse("");

        assertTrue(deptCode.contains("depart_code"),
                "科室编码应来自源列 depart_code，实际: " + deptCode);
        assertTrue(deptName.contains("depart_name"),
                "科室名称应来自源列 depart_name，实际: " + deptName);
        assertEquals("birthday", birth,
                "出生日期源列名是 birthday，映射到 birth_time；写错会报列不存在");
    }

    @Test
    @DisplayName("stg_abs_record_item 必须含 src_patient_id 与 abs_patient_count")
    void absCarriesPatientIdAndAmbiguityCount() {
        // 【决策反转】本表最初刻意不含 src_patient_id，理由是「STG 加 JOIN 补患者
        // 会把 JOIN 漏行变成丢血气记录」。那个前提在实现 abs() 时被推翻：
        //   1. 标量子查询关联上级表实测 200 行要 8.1 秒（record_no 无索引），
        //      全量 153 万外推约 17 小时 → JOIN 是唯一可行方案，不是可选项；
        //   2. JOIN 既然已在做，漏行风险已存在且必须靠 unmatchedRules 计数，
        //      此时再不取 patient_id 只剩「事实层无法完成归属」这一个结果。
        // 因此改为必须含这两列，并保留原记录用于溯源。
        StgMapping m = StgMappings.abs();
        assertTrue(m.columns().stream().anyMatch(c -> "src_abs_record_id".equals(c.stgColumn())),
                "stg_abs_record_item 必须有 src_abs_record_id 指向上级血气单");
        assertTrue(m.columns().stream().anyMatch(c -> "src_patient_id".equals(c.stgColumn())),
                "缺 src_patient_id 会让 fact_bloodgas 整段丢失患者维度，且不报错");
        assertTrue(m.columns().stream().anyMatch(c -> "abs_patient_count".equals(c.stgColumn())),
                "缺 abs_patient_count 无法识别跨患者共用单号（实测 114/114 患者不一致），"
                        + "事实层会把 A 的化验静默挂到 B 名下");
    }

    @Test
    @DisplayName("stg_patient_info 必须映射患者级键与性别——CORE 三个维表全靠这两列")
    void patientInfoCarriesPatientKeyAndGender() {
        StgMapping m = StgMappings.patientInfo();

        String hisNo = m.columns().stream()
                .filter(c -> "in_hospital_his_no".equals(c.stgColumn()))
                .map(StgMapping.Column::srcExpr).findFirst().orElse("");
        String gender = m.columns().stream()
                .filter(c -> "gender".equals(c.stgColumn()))
                .map(StgMapping.Column::srcExpr).findFirst().orElse("");

        assertTrue(hisNo.contains("in_hospital_his_no"),
                "必须映射患者注册号 in_hospital_his_no：CrosswalkResolver 判患者级用的是它，"
                        + "不是 in_hospital_no。实测 6,623 次停留只有 6,279 个注册号，"
                        + "两者粒度不同——用住院号当患者键会把多次入院算成多个人。实际: " + hisNo);
        assertTrue(gender.contains("gender"),
                "必须映射 gender：dim_patient 的性别只能来自源表这一列。实际: " + gender);

        // 两列都必须在 DDL 里真的存在，否则映射写了也插不进去
        assertTrue(ddlColumnsContain("stg_patient_info", "in_hospital_his_no"),
                "DDL 里缺 in_hospital_his_no 列");
        assertTrue(ddlColumnsContain("stg_patient_info", "gender"),
                "DDL 里缺 gender 列");
    }

    /** 某张表在 DDL 里是否有某列（供上面那条用例做双向核对） */
    private static boolean ddlColumnsContain(String table, String column) {
        try {
            for (String[] c : columnsOf(ddl(), table)) {
                if (column.equals(c[0])) {
                    return true;
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return false;
    }

    @Test
    @DisplayName("不得用 CAST(... AS CHAR(n))——DM 的 CHAR 定长补空格，逐值比对会全不一致")
    void neverCastsToChar() {
        for (StgMapping m : StgMappings.all()) {
            for (StgMapping.Column c : m.columns()) {
                String expr = c.srcExpr().toUpperCase(Locale.ROOT);
                assertFalse(expr.matches(".*AS\\s+CHAR\\s*\\(.*"),
                        m.stgTable() + "." + c.stgColumn() + " 用了 CAST AS CHAR："
                                + "DM 的 CHAR 定长、不足补空格，读回来 'abc' 会变成 'abc   '，"
                                + "逐值核对会全部不一致。改用 VARCHAR。实际: " + c.srcExpr());
            }
        }
    }

    @Test
    @DisplayName("十三张 STG 表必须全部有映射——少一张就是某层数据缺失")
    void allTenTablesMapped() {
        Set<String> expected = Set.of(
                "stg_observe_module_item_record", "stg_io_module_item_record",
                "stg_measure_module_item_record", "stg_abs_record_item",
                "stg_crrt_module_item_record", "stg_ecmo_module_item_record",
                "stg_patient_info_lis_item", "stg_advice_execute",
                "stg_advice_execute_drug", "stg_tube_record", "stg_patient_info",
                "stg_doc_record_score", "stg_diagnosis");
        Set<String> actual = new LinkedHashSet<>();
        for (StgMapping m : StgMappings.all()) {
            actual.add(m.stgTable());
        }
        assertEquals(expected, actual, "STG 表映射集合与 DDL 不一致");
    }
}
