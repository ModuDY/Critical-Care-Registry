package com.ccr.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code fact_diagnosis} 装载链路的口径守护（<b>不连库</b>）。
 *
 * <p>这组用例守的是本表最容易「看起来对、实际错」的四处：
 * <ol>
 *   <li>{@code is_primary} 的唯一判据是源 {@code diag_type_name='主要诊断'}。
 *       {@code diag_level} 实测 100% 为 NULL，按它判会得到 0 条主要诊断；</li>
 *   <li>{@code diag_type_name} 为 NULL 时必须是 {@code '0'} 而不是异常——
 *       SQL 的 {@code NULL} 落到 Java 是 {@code null}，字符串 {@code equals} 会 NPE；</li>
 *   <li>建档停留查不到<b>必须隔离</b>，不能静默丢弃（丢弃后对账差额无法解释）；</li>
 *   <li>{@code is_primary_final} 每次住院至多一行为 {@code '1'}，
 *       排序 {@code (diag_time DESC, src_sort_no ASC, src_record_id DESC)}
 *       且 {@code diag_time} 为空视为最旧。</li>
 * </ol>
 *
 * <p>另有一项「列数与占位符数对齐」的静态检查：本项目出过
 * 「插一列不报错，之后每个值整体错一位」的事故，那种错误在库里表现为
 * 「诊断名跑到编码列里」，且不抛任何异常。
 */
class FactDiagnosisMapperTest {

    private static final Instant LOADED = Instant.parse("2026-11-01T00:00:00Z");
    private static final Instant T1 = Instant.parse("2026-01-05T08:00:00Z");
    private static final Instant T2 = Instant.parse("2026-01-08T09:30:00Z");
    private static final String SRC_STAY = "1846000000000000001";
    private static final long STAY_ID = 11L;
    private static final long PATIENT_ID = 22L;
    private static final long ENCOUNTER_ID = 33L;
    private static final String BATCH = "t-20261101";

    /** 只含一次住院的停留映射；故意不放时间窗——诊断不做时间判定 */
    private static Map<Long, FactDiagnosisMapper.StayRef> stays() {
        return Map.of(Long.valueOf(SRC_STAY),
                new FactDiagnosisMapper.StayRef(STAY_ID, PATIENT_ID, ENCOUNTER_ID));
    }

    private static FactDiagnosisMapper mapper(Map<Long, String> finalPrimary) {
        return new FactDiagnosisMapper(stays(), finalPrimary, BATCH);
    }

    /** 一行 STG 诊断；只关心本用例需要的字段 */
    private static FactDiagnosisMapper.SourceRow row(String srcRecordId, String diagTypeName,
                                                     Instant diagTime) {
        return new FactDiagnosisMapper.SourceRow(srcRecordId, SRC_STAY, "J18.900",
                "肺炎", diagTypeName, diagTypeName, "西医", null, diagTime, "1");
    }

    // ------------------------------------------------------------------
    // 1. is_primary 的唯一判据
    // ------------------------------------------------------------------

    @Test
    @DisplayName("is_primary：只有 diag_type_name='主要诊断' 为 '1'，其余取值域全部 '0'")
    void isPrimaryOnlyForMainDiagnosisTypeName() {
        FactDiagnosisMapper m = mapper(Map.of());

        FactDiagnosisMapper.Outcome main = m.map(row("d-1", "主要诊断", T2), LOADED);
        assertEquals(FactDiagnosisMapper.Status.ACCEPTED, main.status(), main.reason());
        assertEquals(FactDiagnosisMapper.FLAG_YES, main.fact().isPrimary(),
                "主要诊断必须标 '1'");

        // 源侧实测取值域：其它诊断 56,002 / 门诊诊断 4,619 / 入院初诊 4,610 /
        // 损伤和中毒的外部原因 118 / 根本死亡原因 12
        for (String other : List.of("其它诊断", "门诊诊断", "入住 ICU 诊断",
                "入院初诊", "损伤和中毒的外部原因", "根本死亡原因")) {
            FactDiagnosisMapper.Outcome out = m.map(row("d-2", other, T2), LOADED);
            assertEquals(FactDiagnosisMapper.Status.ACCEPTED, out.status(), out.reason());
            assertEquals(FactDiagnosisMapper.FLAG_NO, out.fact().isPrimary(),
                    "diag_type_name=" + other + " 不是主要诊断，必须是 '0'");
        }
    }

    @Test
    @DisplayName("diag_type_name 为 NULL：判 '0'，不抛异常")
    void nullDiagnosisTypeNameIsNotPrimary() {
        FactDiagnosisMapper.Outcome out = mapper(Map.of()).map(row("d-1", null, T2), LOADED);
        assertEquals(FactDiagnosisMapper.Status.ACCEPTED, out.status(), out.reason());
        assertEquals(FactDiagnosisMapper.FLAG_NO, out.fact().isPrimary(),
                "NULL 不是主要诊断；这里若 NPE，会表现为整批装载失败");
        assertNull(out.fact().diagTypeName());
    }

    @Test
    @DisplayName("diag_level 不参与判定：即使它写着 01 主要诊断也不算主要诊断")
    void diagLevelNeverDecidesPrimary() {
        // 源注释说 diag_level 是 01主要/02次要，实测 69,974 行无一非空。
        // 这行故意把 diag_level 填成 '01'，验证它不会被当成判据。
        FactDiagnosisMapper.SourceRow withLevel = new FactDiagnosisMapper.SourceRow(
                "d-1", SRC_STAY, "J18.900", "肺炎", "其它诊断", "其它诊断", "西医",
                "01", T2, "1");
        FactDiagnosisMapper.Outcome out = mapper(Map.of()).map(withLevel, LOADED);
        assertEquals(FactDiagnosisMapper.Status.ACCEPTED, out.status(), out.reason());
        assertEquals(FactDiagnosisMapper.FLAG_NO, out.fact().isPrimary(),
                "判据只能是 diag_type_name；按 diag_level 判会得到 0 条主要诊断");
        assertEquals("01", out.fact().diagLevel(), "diag_level 原样搬入，仅作可验证性");
    }

    // ------------------------------------------------------------------
    // 2. 归属解析
    // ------------------------------------------------------------------

    @Test
    @DisplayName("建档停留查不到：隔离，不静默丢弃")
    void unknownStayIsQuarantined() {
        FactDiagnosisMapper m = mapper(Map.of());
        FactDiagnosisMapper.SourceRow orphan = new FactDiagnosisMapper.SourceRow(
                "d-9", "1846000000000000777", "J18.900", "肺炎", "主要诊断", "主要诊断",
                "西医", null, T2, "1");

        FactDiagnosisMapper.Outcome out = m.map(orphan, LOADED);
        assertEquals(FactDiagnosisMapper.Status.QUARANTINED, out.status(),
                "src_patient_id 不在 dim_stay 里必须隔离——静默丢弃会让对账差额无法解释");
        assertNull(out.fact(), "隔离行不得产生事实行");
        assertNotNull(out.reason());
        assertTrue(out.reason().contains("建档停留不存在于 dim_stay，无法定位住院"),
                "原因文案必须指明是停留缺失，而不是含糊的『无法归属』： " + out.reason());
    }

    @Test
    @DisplayName("src_patient_id 为空 / UUID 形态：隔离并说明形态不同域")
    void blankOrUuidPatientIdIsQuarantined() {
        FactDiagnosisMapper m = mapper(Map.of());

        FactDiagnosisMapper.Outcome blank = m.map(new FactDiagnosisMapper.SourceRow(
                "d-1", null, "J18.900", "肺炎", "主要诊断", "主要诊断", "西医", null, T2, "1"),
                LOADED);
        assertEquals(FactDiagnosisMapper.Status.QUARANTINED, blank.status());

        FactDiagnosisMapper.Outcome uuid = m.map(new FactDiagnosisMapper.SourceRow(
                "d-2", "3f2504e0-4f89-11d3-9a0c-0305e82c3301", "J18.900", "肺炎",
                "主要诊断", "主要诊断", "西医", null, T2, "1"), LOADED);
        assertEquals(FactDiagnosisMapper.Status.QUARANTINED, uuid.status(),
                "32 位 UUID 与 patient_info.id 的雪花形态不同域，结构性不可匹配");
        assertTrue(uuid.reason().contains("UUID"), uuid.reason());
    }

    @Test
    @DisplayName("正常行：归属取停留的 encounter_id/patient_id，stay_id 仅溯源")
    void mapsStayIntoEnoughKeys() {
        FactDiagnosisMapper.Outcome out = mapper(Map.of()).map(row("d-1", "主要诊断", T2), LOADED);
        assertEquals(FactDiagnosisMapper.Status.ACCEPTED, out.status(), out.reason());
        FactDiagnosisMapper.FactRow f = out.fact();
        assertEquals(ENCOUNTER_ID, f.encounterId(), "归属单位是住院");
        assertEquals(PATIENT_ID, f.patientId());
        assertEquals(STAY_ID, f.stayId().longValue(), "建档停留仅作溯源，仍要写入");
        assertEquals(BATCH, f.loadBatch());
        assertEquals(LOADED, f.createTime(), "create_time 是入库时间，不是 diag_time");
        assertEquals(T2, f.diagTime(), "diag_time 必须是临床时间且原样保留");
        assertEquals(FactDiagnosisMapper.DEL_FLAG_ACTIVE, f.delFlag(),
                "del_flag 是本平台的逻辑删除标记，不得抄入源侧删除状态");
    }

    // ------------------------------------------------------------------
    // 3. is_primary_final
    // ------------------------------------------------------------------

    @Test
    @DisplayName("is_primary_final：同一次住院只有 winner 为 '1'，其它主要诊断行仍为 '0'")
    void onlyWinnerIsPrimaryFinal() {
        FactDiagnosisMapper m = mapper(Map.of(ENCOUNTER_ID, "d-2"));

        FactDiagnosisMapper.FactRow older = m.map(row("d-1", "主要诊断", T1), LOADED).fact();
        FactDiagnosisMapper.FactRow newer = m.map(row("d-2", "主要诊断", T2), LOADED).fact();

        assertEquals(FactDiagnosisMapper.FLAG_YES, older.isPrimary(),
                "两条都是主要诊断，is_primary 各自为真（源侧可多条）");
        assertEquals(FactDiagnosisMapper.FLAG_YES, newer.isPrimary());
        assertEquals(FactDiagnosisMapper.FLAG_NO, older.isPrimaryFinal(),
                "非 winner 的主要诊断行 is_primary_final 必须为 '0'");
        assertEquals(FactDiagnosisMapper.FLAG_YES, newer.isPrimaryFinal());
    }

    @Test
    @DisplayName("is_primary_final：该次住院本批无主要诊断时全部为 '0'（不抛异常）")
    void noFinalWhenEncounterHasNoPrimary() {
        FactDiagnosisMapper.FactRow f = mapper(Map.of())
                .map(row("d-1", "其它诊断", T2), LOADED).fact();
        assertEquals(FactDiagnosisMapper.FLAG_NO, f.isPrimaryFinal());
    }

    @Test
    @DisplayName("winner 挑选：diag_time DESC（空值最旧）→ src_sort_no ASC → src_record_id DESC")
    void pickFinalPrimaryOrdering() {
        // diag_time 为 NULL 的那条即使 sort_no 更小也不能当 winner：
        // 缺失时间不等于最新时间，否则一条无时间的补充诊断会顶掉出院诊断
        Map<Long, String> finals = FactDiagnosisLoader.pickFinalPrimary(List.of(
                new FactDiagnosisLoader.PrimaryCandidate(1L, "e-null", null, 0),
                new FactDiagnosisLoader.PrimaryCandidate(1L, "e-old", T1, 1),
                new FactDiagnosisLoader.PrimaryCandidate(1L, "e-new", T2, 9)));
        assertEquals("e-new", finals.get(1L), "最新 diag_time 胜出");

        // 时间相同：src_sort_no 小的胜出
        Map<Long, String> bySort = FactDiagnosisLoader.pickFinalPrimary(List.of(
                new FactDiagnosisLoader.PrimaryCandidate(2L, "f-2", T2, 2),
                new FactDiagnosisLoader.PrimaryCandidate(2L, "f-1", T2, 1),
                new FactDiagnosisLoader.PrimaryCandidate(2L, "f-null", T2, null)));
        assertEquals("f-1", bySort.get(2L), "src_sort_no ASC，空值排在已知序号之后");

        // 时间与序号都相同：src_record_id DESC 兜底，保证结论确定
        Map<Long, String> byId = FactDiagnosisLoader.pickFinalPrimary(List.of(
                new FactDiagnosisLoader.PrimaryCandidate(3L, "g-a", T2, 1),
                new FactDiagnosisLoader.PrimaryCandidate(3L, "g-b", T2, 1)));
        assertEquals("g-b", byId.get(3L),
                "前三键全相同时必须定序，否则两次装载会挑出不同的行");

        // 每次住院至多一个 winner；不同住院互不干扰
        Map<Long, String> multi = FactDiagnosisLoader.pickFinalPrimary(List.of(
                new FactDiagnosisLoader.PrimaryCandidate(4L, "h-1", T1, 1),
                new FactDiagnosisLoader.PrimaryCandidate(4L, "h-2", T2, 1),
                new FactDiagnosisLoader.PrimaryCandidate(5L, "h-3", T1, 1)));
        assertEquals(2, multi.size());
        assertEquals("h-2", multi.get(4L));
        assertEquals("h-3", multi.get(5L));
    }

    // ------------------------------------------------------------------
    // 4. 链路契约：列数与占位符数、任务号、前置
    // ------------------------------------------------------------------

    @Test
    @DisplayName("写入列必须与 026 两侧 DDL 逐列一致，且列数 = 占位符数")
    void insertColumnsMatchDdl() throws Exception {
        List<String> columns = FactDiagnosisLoader.INSERT_COLUMNS;
        assertEquals(17, columns.size(), "026 是 17 列；列数一变就必须同步改 bind 的下标");

        // 占位符个数必须由 INSERT_COLUMNS 生成，不能是手写的 '?' 串：
        // 手写串与列清单是两个来源，改一处忘另一处就是「整体错一位」
        String loader = Files.readString(
                Path.of("src/main/java/com/ccr/core/FactDiagnosisLoader.java"));
        assertTrue(loader.contains("INSERT_COLUMNS.size()"),
                "占位符必须按 INSERT_COLUMNS.size() 生成");
        assertFalse(loader.contains("VALUES (?, ?, ?, ?,"),
                "不得出现手写的占位符串——那会与 INSERT_COLUMNS 形成两个来源");

        Set<String> mysql = ddlColumns("deploy/sql/mysql/026_fact_diagnosis.sql");
        Set<String> dm = ddlColumns("deploy/sql/dm/026_fact_diagnosis.sql");
        assertEquals(17, mysql.size(), "MySQL 侧 026 应解析出 17 列，实际: " + mysql);
        assertEquals(mysql, dm, "两侧 026 的列集合必须完全一致，否则 DM 环境装载会整体错位");
        assertEquals(mysql, new LinkedHashSet<>(columns),
                "INSERT_COLUMNS 必须与 DDL 列集合一致；"
                        + "本项目出过『插一列不报错，之后每个值整体错一位』的事故");
        assertEquals(columns.size(), mysql.size());

        // 主键只含业务键（load_batch 不参与判重），REPLACE INTO 的幂等性依赖它
        String ddl = Files.readString(Path.of("deploy/sql/mysql/026_fact_diagnosis.sql"));
        Matcher pk = Pattern.compile("PRIMARY KEY\\s*\\(([^)]*)\\)").matcher(ddl);
        assertTrue(pk.find(), "026 应声明主键");
        String pkColumns = pk.group(1).replaceAll("\\s+", "");
        assertEquals("encounter_id,src_record_id", pkColumns,
                "主键必须是 (encounter_id, src_record_id)：行粒度是住院，"
                        + "且 load_batch 不得进入主键（否则同业务行跨批次合法共存）");
        assertFalse(pkColumns.contains("load_batch"), "load_batch 不得进入主键");
    }

    @Test
    @DisplayName("任务号与前置：缺 dim_stay 或缺 STG 都必须失败")
    void taskCodeAndPredecessors() {
        assertEquals("etl_fact_diagnosis", FactDiagnosisLoader.TASK_CODE);
        assertEquals(FactDiagnosisLoader.TASK_CODE,
                new FactDiagnosisHandler(new FactDiagnosisLoader(() -> null, "db", true))
                        .taskCode());
        Set<String> predecessors = new FactDiagnosisHandler(
                new FactDiagnosisLoader(() -> null, "db", true)).requiredPredecessors();
        assertEquals(Set.of("etl_core_dims", "etl_stg_diagnosis"), predecessors,
                "没 dim_stay 无法定位住院（encounter_id NOT NULL），没 STG 就没有源");
        assertEquals(2, predecessors.size());
        assertNotEquals(FactDiagnosisHandler.PREDECESSOR_CORE_DIMS,
                FactDiagnosisHandler.PREDECESSOR_STG_DIAGNOSIS,
                "两个前置各须有独立常量，避免 copy-paste 后两者变成同一个字符串");
    }

    /**
     * 从 DDL 文本解析出一张表实际声明的列名（去掉约束行与注释行）。
     *
     * <p>按行扫描而不是找 {@code ")"} 子串：MySQL 侧的表尾是
     * {@code ) ENGINE=InnoDB ...}，DM 侧是 {@code );}，用子串匹配会两侧都漏。
     */
    private static Set<String> ddlColumns(String file) throws Exception {
        String[] lines = Files.readString(Path.of(file)).split("\n");
        int start = -1;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].contains("CREATE TABLE") && lines[i].contains("fact_diagnosis")) {
                start = i;
                break;
            }
        }
        assertTrue(start >= 0, file + " 里找不到 fact_diagnosis 的 CREATE TABLE");

        Set<String> columns = new LinkedHashSet<>();
        for (int i = start + 1; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.startsWith(")")) {
                break;  // 表定义结束
            }
            if (line.isEmpty() || line.startsWith("--")) {
                continue;
            }
            if (line.matches("(?i)^(PRIMARY KEY|UNIQUE|KEY|INDEX|CONSTRAINT|CHECK|"
                    + "PARTITION|FOREIGN KEY)\\b.*")) {
                continue;
            }
            Matcher m = Pattern.compile("^([A-Za-z_][A-Za-z0-9_]*)\\s+[A-Z]").matcher(line);
            if (m.find()) {
                columns.add(m.group(1).toLowerCase());
            }
        }
        assertFalse(columns.isEmpty(), file + " 一个列都没解析出来，解析逻辑已失效");
        return columns;
    }
}
