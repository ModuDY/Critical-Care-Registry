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
 * <p>这组用例守的是本表最容易「看起来对、实际错」的五处：
 * <ol>
 *   <li>{@code is_primary} 的唯一判据是源 {@code diag_type_name='主要诊断'}。
 *       {@code diag_level} 实测 100% 为 NULL，按它判会得到 0 条主要诊断；</li>
 *   <li>{@code diag_type_name} 为 NULL 时必须是 {@code '0'} 而不是异常——
 *       SQL 的 {@code NULL} 落到 Java 是 {@code null}，字符串 {@code equals} 会 NPE；</li>
 *   <li>建档停留查不到<b>必须隔离</b>，不能静默丢弃（丢弃后对账差额无法解释）；</li>
 *   <li><b>时间过滤只能用住院窗 {@code [admit, discharge+1天]}，不能用 ICU 停留窗。</b>
 *       住院窗切掉的是「上一次住院」（A 院实测行级 50.7%，必须切）；
 *       停留窗切掉的是出院诊断与门诊诊断（90.7%，绝不能切）。两者搞反是本表最大的坑；</li>
 *   <li>{@code is_primary_final} 每次住院至多一行为 {@code '1'}，
 *       排序 {@code (diag_time DESC, src_sort_no ASC, src_record_id DESC)}，
 *       且 winner 只能从<b>会入表的候选</b>里挑（窗外候选不得参与竞争）。</li>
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
    /** 住院窗：入院 T_ADMIT，出院 T_DISCHARGE；T1/T2 都在窗内 */
    private static final Instant T_ADMIT = Instant.parse("2026-01-05T00:00:00Z");
    private static final Instant T_DISCHARGE = Instant.parse("2026-01-10T00:00:00Z");
    private static final String SRC_STAY = "1846000000000000001";
    private static final long STAY_ID = 11L;
    private static final long PATIENT_ID = 22L;
    private static final long ENCOUNTER_ID = 33L;
    private static final String BATCH = "t-20261101";

    /** 只含一次住院的停留映射；刻意不带停留时间——本表按住院窗判定，不按停留窗 */
    private static Map<Long, FactDiagnosisMapper.StayRef> stays() {
        return Map.of(Long.valueOf(SRC_STAY),
                new FactDiagnosisMapper.StayRef(STAY_ID, PATIENT_ID, ENCOUNTER_ID));
    }

    /** 该次住院的时间窗 */
    private static Map<Long, FactDiagnosisMapper.EncounterWindow> windows() {
        return Map.of(ENCOUNTER_ID,
                new FactDiagnosisMapper.EncounterWindow(T_ADMIT, T_DISCHARGE));
    }

    private static FactDiagnosisMapper mapper(Map<Long, String> finalPrimary) {
        return new FactDiagnosisMapper(stays(), windows(), finalPrimary, BATCH);
    }

    private static FactDiagnosisMapper mapper(Map<Long, FactDiagnosisMapper.EncounterWindow> w,
                                              Map<Long, String> finalPrimary) {
        return new FactDiagnosisMapper(stays(), w, finalPrimary, BATCH);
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
    // 2b. 住院窗过滤（本表唯一的「主动不收」）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("住院窗内：入表；早于入院 / 晚于出院+1天：过滤（不是隔离）")
    void encounterWindowFiltersOutOtherAdmissions() {
        FactDiagnosisMapper m = mapper(Map.of());

        // 窗内
        assertEquals(FactDiagnosisMapper.Status.ACCEPTED,
                m.map(row("d-1", "主要诊断", T1), LOADED).status());

        // 早于入院 —— 这类是「上一次住院」的诊断，实测行级占 50.7%，是必须切掉的主体
        FactDiagnosisMapper.Outcome before = m.map(
                row("d-2", "主要诊断", T_ADMIT.minusSeconds(1)), LOADED);
        assertEquals(FactDiagnosisMapper.Status.FILTERED, before.status(),
                "早于入院时间必须过滤；若判隔离，会让院方去查一个并不存在的源缺陷");
        assertTrue(before.reason().contains("早于"), before.reason());

        // 出院 +1 天是闭区间：正好 1 天整仍在窗内（出院诊断常落在这一天）
        assertEquals(FactDiagnosisMapper.Status.ACCEPTED, m.map(
                row("d-3", "出院诊断", T_DISCHARGE.plusSeconds(86_400)), LOADED).status(),
                "上界是 discharge_time + 1 天且闭区间；卡死在 discharge_time 会把出院诊断全切掉");
        assertEquals(FactDiagnosisMapper.Status.FILTERED, m.map(
                row("d-4", "主要诊断", T_DISCHARGE.plusSeconds(86_401)), LOADED).status(),
                "超过出院+1 天 1 秒即出窗");
    }

    @Test
    @DisplayName("早于入院：过滤，原因指向上一次住院档案（不是源数据缺陷）")
    void diagTimeBeforeAdmitIsFiltered() {
        // 这是本表 filtered 的主体（A 院批号 20261109：35,507 / 69,973 = 50.7%）。
        // 判成隔离的后果是院方被要求去修一批「其实没错」的源数据；
        // 判成入表的后果是把上一次住院的「股骨粗隆间骨折」写成这次因脓毒症入院的主要诊断。
        FactDiagnosisMapper.Outcome out = mapper(Map.of())
                .map(row("d-1", "主要诊断", T_ADMIT.minusSeconds(3600)), LOADED);
        assertEquals(FactDiagnosisMapper.Status.FILTERED, out.status(), out.reason());
        assertTrue(out.reason().contains("早于"), out.reason());
        assertTrue(out.reason().contains("历次住院"), out.reason());
        assertNull(out.fact(), "过滤行不得产生事实行");
    }

    @Test
    @DisplayName("窗内：入表（含两端闭区间与出院+1天尾巴）")
    void diagTimeInsideWindowIsAccepted() {
        FactDiagnosisMapper m = mapper(Map.of());
        for (Instant inside : List.of(T_ADMIT, T1, T2, T_DISCHARGE,
                T_DISCHARGE.plusSeconds(86_400))) {
            FactDiagnosisMapper.Outcome out = m.map(row("d-1", "主要诊断", inside), LOADED);
            assertEquals(FactDiagnosisMapper.Status.ACCEPTED, out.status(),
                    "窗内时间必须入表: " + inside + " / " + out.reason());
            assertEquals(inside, out.fact().diagTime(), "diag_time 原样保留，不裁剪也不改写");
        }
    }

    @Test
    @DisplayName("过滤与诊断类别无关：非主要诊断在窗外同样过滤")
    void windowAppliesToAllDiagnosisTypes() {
        FactDiagnosisMapper.Outcome out = mapper(Map.of())
                .map(row("d-1", "其它诊断", T_ADMIT.minusSeconds(3600)), LOADED);
        assertEquals(FactDiagnosisMapper.Status.FILTERED, out.status(),
                "窗过滤是按时间判归属，不按 diag_type_name；"
                        + "只滤主要诊断会让旧住院的并发症混进本次住院");
    }

    @Test
    @DisplayName("diag_time 为空：过滤（不是隔离），且原因独立可辨")
    void nullDiagTimeIsFiltered() {
        FactDiagnosisMapper.Outcome out = mapper(Map.of()).map(row("d-1", "主要诊断", null), LOADED);
        assertEquals(FactDiagnosisMapper.Status.FILTERED, out.status(),
                "没有时间就无法证明属于本次住院，本表只存窗内行");
        assertNotEquals(FactDiagnosisMapper.Status.QUARANTINED, out.status(),
                "缺时间不是源数据缺陷（源表 diag_time 本就可空），判隔离会让院方被要求修一份修不了的数");
        assertTrue(out.reason().contains("诊断时间为空"), out.reason());
        assertFalse(out.reason().contains("早于"),
                "「时间为空」必须与「早于入院」分开归因，否则院方修数据时找不到方向");
    }

    @Test
    @DisplayName("住院在 dim_encounter 里查不到：不设界全收（维表缺口，装载器 warn 计数）")
    void missingEncounterWindowIsAcceptedOpenEnded() {
        // 【团队裁决过的口径】缺 window 行是维表缺口（dim_encounter 没同步到这次住院），
        // 不是源侧诊断有问题。按「主动不收」处理会把一整次住院的真实诊断抹掉，
        // 而原因记成「无窗可判」——没人会因此去修维表。
        // 缺口由 FactDiagnosisLoader#warnMissingWindows 统计并 warn 一次。
        FactDiagnosisMapper noWindow = mapper(Map.of(), Map.of());
        FactDiagnosisMapper.Outcome out = noWindow.map(row("d-1", "主要诊断", T2), LOADED);
        assertEquals(FactDiagnosisMapper.Status.ACCEPTED, out.status(),
                "缺 window 时按 OPEN_ENDED（两端不设界）放开，不是过滤");
        assertNull(out.reason());
        assertEquals(ENCOUNTER_ID, out.fact().encounterId());
    }

    @Test
    @DisplayName("窗两侧只有一端为空：只按非空那端判，另一端不设界")
    void halfOpenWindowBoundsOnlyOneSide() {
        FactDiagnosisMapper onlyAdmit = mapper(
                Map.of(ENCOUNTER_ID, new FactDiagnosisMapper.EncounterWindow(T_ADMIT, null)),
                Map.of());
        assertEquals(FactDiagnosisMapper.Status.ACCEPTED, onlyAdmit.map(
                row("d-1", "主要诊断", T_DISCHARGE.plusSeconds(86_400 * 30)), LOADED).status(),
                "没有出院时间表示仍在院，上界不设界");
        assertEquals(FactDiagnosisMapper.Status.FILTERED, onlyAdmit.map(
                row("d-2", "主要诊断", T_ADMIT.minusSeconds(1)), LOADED).status(),
                "入院时间存在时下界照旧生效");

        FactDiagnosisMapper onlyDischarge = mapper(
                Map.of(ENCOUNTER_ID, new FactDiagnosisMapper.EncounterWindow(null, T_DISCHARGE)),
                Map.of());
        assertEquals(FactDiagnosisMapper.Status.ACCEPTED, onlyDischarge.map(
                row("d-3", "主要诊断", Instant.parse("2019-01-01T00:00:00Z")), LOADED).status(),
                "没有入院时间表示下界不设界");
        assertEquals(FactDiagnosisMapper.Status.FILTERED, onlyDischarge.map(
                row("d-4", "主要诊断", T_DISCHARGE.plusSeconds(86_401)), LOADED).status(),
                "出院时间存在时上界照旧生效");
    }

    @Test
    @DisplayName("住院窗两侧为空：表示该侧不设界，而不是「窗口不存在」")
    void openEndedWindowAcceptsEverything() {
        FactDiagnosisMapper openEnded = mapper(
                Map.of(ENCOUNTER_ID, new FactDiagnosisMapper.EncounterWindow(null, null)),
                Map.of());
        assertEquals(FactDiagnosisMapper.Status.ACCEPTED,
                openEnded.map(row("d-1", "主要诊断", Instant.parse("2019-01-01T00:00:00Z")),
                        LOADED).status(),
                "实测 dim_encounter 存在 admit_time/discharge_time 为空的行；"
                        + "把空值当「窗口不存在」会把在院患者（无出院时间）的诊断全滤掉");
    }

    // ------------------------------------------------------------------
    // 2c. 字符串归一：空串归 null、判主要诊断前先 trim
    // ------------------------------------------------------------------

    @Test
    @DisplayName("diag_name 为空白：入表后为 null（不是空串）")
    void diagNameBlankBecomesNull() {
        // 源表 diag_name 允许 NULL，也存在全空白值。「有编码、没名称」是合法的一行，
        // 但空串会在下游变成两个空括号「(%)」和一个没有名字的基线表分组——都不报错。
        // 归一必须在映射这一层做一次，不能让每个消费者各自设防。
        FactDiagnosisMapper m = mapper(Map.of());

        FactDiagnosisMapper.Outcome blank = m.map(new FactDiagnosisMapper.SourceRow(
                "d-1", SRC_STAY, "J18.900", "   ", "主要诊断", "主要诊断", "西医", null,
                T2, "1"), LOADED);
        assertEquals(FactDiagnosisMapper.Status.ACCEPTED, blank.status(), blank.reason());
        assertNull(blank.fact().diagName(), "空白 diag_name 必须归成 null，不能是空串");
        assertEquals("J18.900", blank.fact().diagCode(),
                "名称归 null 不影响编码：这一行仍然可用");

        FactDiagnosisMapper.Outcome nullName = m.map(new FactDiagnosisMapper.SourceRow(
                "d-2", SRC_STAY, "J18.900", null, "主要诊断", "主要诊断", "西医", null,
                T2, "1"), LOADED);
        assertNull(nullName.fact().diagName(), "原本就是 null 的保持 null");

        FactDiagnosisMapper.Outcome padded = m.map(new FactDiagnosisMapper.SourceRow(
                "d-3", SRC_STAY, "J18.900", "  肺炎  ", "主要诊断", "主要诊断", "西医", null,
                T2, "1"), LOADED);
        assertEquals("肺炎", padded.fact().diagName(), "有内容的名称要 trim 掉两侧空白");
    }

    @Test
    @DisplayName("diag_type_name 为 ' 主要诊断 '：判 is_primary='1'")
    void diagTypeNameTrimmedBeforePrimaryDecision() {
        // 不 trim 就判的后果不是报错，是主要诊断<b>静默消失</b>：
        // is_primary 全 '0'，页面上「主要诊断」一栏空着，而数据看起来完好。
        FactDiagnosisMapper.Outcome out = mapper(Map.of(ENCOUNTER_ID, "d-1")).map(
                new FactDiagnosisMapper.SourceRow("d-1", SRC_STAY, "J18.900", "肺炎",
                        " 主要诊断 ", " 主要诊断 ", "西医", null, T2, "1"), LOADED);
        assertEquals(FactDiagnosisMapper.Status.ACCEPTED, out.status(), out.reason());
        assertEquals(FactDiagnosisMapper.FLAG_YES, out.fact().isPrimary(),
                "带空白的主要诊断必须仍判 '1'");
        assertEquals("主要诊断", out.fact().diagTypeName(), "落库的是 trim 后的值");
        assertEquals(FactDiagnosisMapper.FLAG_YES, out.fact().isPrimaryFinal(),
                "winner 判定看的是 src_record_id，与该行是否被 trim 无关");
    }

    // ------------------------------------------------------------------
    // 3. is_primary_final
    // ------------------------------------------------------------------

    @Test
    @DisplayName("is_primary_final：同住院两条窗内主要诊断，只有 winner 为 '1'")
    void onlyWinnerIsPrimaryFinal() {
        // 加住院窗后实测仍有 29 个住院有 2 条主要诊断（同一窗内多重修正/补充；
        // A 院批号 20261109：1 条 1,803 个住院 / 2 条 29 个），
        // 所以这个标志不能因为「窗内基本只有一条」就省掉。
        FactDiagnosisMapper m = mapper(Map.of(ENCOUNTER_ID, "d-2"));

        FactDiagnosisMapper.Outcome olderOut = m.map(row("d-1", "主要诊断", T1), LOADED);
        FactDiagnosisMapper.Outcome newerOut = m.map(row("d-2", "主要诊断", T2), LOADED);
        assertEquals(FactDiagnosisMapper.Status.ACCEPTED, olderOut.status(), olderOut.reason());
        assertEquals(FactDiagnosisMapper.Status.ACCEPTED, newerOut.status(), newerOut.reason());

        FactDiagnosisMapper.FactRow older = olderOut.fact();
        FactDiagnosisMapper.FactRow newer = newerOut.fact();
        assertEquals(FactDiagnosisMapper.FLAG_YES, older.isPrimary(),
                "两条都是主要诊断，is_primary 各自为真（源侧可多条）");
        assertEquals(FactDiagnosisMapper.FLAG_YES, newer.isPrimary());
        assertEquals(FactDiagnosisMapper.FLAG_NO, older.isPrimaryFinal(),
                "非 winner 的主要诊断行 is_primary_final 必须为 '0'");
        assertEquals(FactDiagnosisMapper.FLAG_YES, newer.isPrimaryFinal());
    }

    @Test
    @DisplayName("窗内只有非主要诊断：照常入表，但 is_primary_final 为 '0'（不是过滤）")
    void noFinalWhenEncounterHasNoPrimary() {
        // 【这条是装载器行为的关键证据，别简化成只断言 flag】
        // 它证明：窗内只有「其它诊断」的住院<b>照样有行</b>，只是没有一行 '1'。
        // 后果：页面上那次住院的「主要诊断」列是空的，但诊断列本身有内容 ——
        // 属源侧没给「主要诊断」这个类别，不是装载丢行。
        // 若把状态断言省掉（只留 isPrimaryFinal），实现若改成 FILTERED 会先 NPE，
        // 报错信息变成「空指针」而不是「该入表却没入表」，排查方向会被带偏。
        FactDiagnosisMapper.Outcome out = mapper(Map.of()).map(row("d-1", "其它诊断", T2), LOADED);
        assertEquals(FactDiagnosisMapper.Status.ACCEPTED, out.status(),
                "窗内、非主要诊断：必须入表（本类不按 diag_type_name 取舍），"
                        + "否则「有诊断但没主要诊断」的住院会在事实表里一行都没有");
        assertNotNull(out.fact(), "ACCEPTED 必须有事实行");
        assertEquals(FactDiagnosisMapper.FLAG_NO, out.fact().isPrimary(),
                "它不是主要诊断");
        assertEquals(FactDiagnosisMapper.FLAG_NO, out.fact().isPrimaryFinal(),
                "本批该住院无主要诊断 → 全部 '0'");
        assertEquals(T2, out.fact().diagTime(), "诊断时间原样保留");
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

        // 主键只含业务键（load_batch 不参与判重），DELETE+INSERT 幂等覆盖依赖它
        // （达梦不支持 REPLACE INTO）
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

    @Test
    @DisplayName("is_primary_final 必须跨批次唯一：winner 按全表挑 + 旧 '1' 降级")
    void finalPrimaryIsUniqueAcrossBatches() throws Exception {
        // 026 表头承诺「每次住院至多一行 is_primary_final='1'」，而事实表是跨批次累积的。
        // 两条实现要求缺一不可，任一退回去都会让一次住院出现两行 '1'，
        // 而队列页取主要诊断是 MAX(diag_name) —— 随机命中，且看不出来：
        //   ① winner 索引不能按 load_batch 过滤（否则新增更早的诊断会顶掉真正的 winner）；
        //   ② 每块写入后要把旧批次残留的 '1' 降级（REPLACE 不会碰业务键不同的旧行）。
        String loader = Files.readString(
                Path.of("src/main/java/com/ccr/core/FactDiagnosisLoader.java"));

        assertTrue(loader.contains("WHERE diag_type_name = ?"),
                "winner 索引的取数条件必须是 diag_type_name=?（全表），"
                        + "加上 load_batch=? 会让同一住院出现两行 is_primary_final='1'");
        assertFalse(loader.contains("WHERE load_batch = ? AND diag_type_name = ?"),
                "winner 索引不得按本批过滤，理由见 FactDiagnosisLoader#readFinalPrimary");

        assertTrue(loader.contains("demoteStaleFinal"),
                "必须把跨批次残留的 is_primary_final='1' 降级，否则 '至多一行' 不成立");
        assertTrue(loader.contains("AND src_record_id <> ?"),
                "降级语句必须排除当前 winner，否则会把正确的那行也清掉");
        assertTrue(loader.contains("tally.demoted"), "降级行数要留痕（INFO 日志，不进对账）");

        // winner 只能从「会入表」的候选里挑：去掉这条限制、纯按 diag_time DESC 挑，
        // 会有一档住院的 winner 落在一条最终不入表的行上 → 该住院一条 '1' 都没有。
        // 量级没有落盘产物、无法由实测基数复算，故此处不写数字（见 readFinalPrimary 注释）。
        // 对账仍然完全平衡、页面只表现为受影响的住院「主要诊断」为空 —— 没人会发现，
        // 所以它是代码保证，不是事后核对项。
        assertTrue(loader.contains("!window.contains(diagTime)"),
                "readFinalPrimary 必须把窗外/无窗的候选排除在竞争之外"
                        + "（不排除会让 winner 落在一条不进事实表的行上）");
    }

    @Test
    @DisplayName("缺住院窗：装载器与映射器必须同一口径（放开 + 缺口 warn 一次）")
    void missingWindowHandlingIsConsistentBetweenLoaderAndMapper() throws Exception {
        // 两处各写一份窗判定（装载器挑 winner、映射器判入表），口径一旦分叉就会出
        // 「winner 是 A、入表的是 B」这种对账平衡但结果错的情形。
        // 这里用静态检查把两条要求钉住：
        //   ① 两侧缺窗都退化成 OPEN_ENDED（不设界），不得写成「无窗即过滤」；
        //   ② 缺口要 warn 一次计数，否则「filtered 掉到 0」只表现为一个数字变小。
        String loader = Files.readString(
                Path.of("src/main/java/com/ccr/core/FactDiagnosisLoader.java"));
        String mapper = Files.readString(
                Path.of("src/main/java/com/ccr/core/FactDiagnosisMapper.java"));

        assertTrue(loader.contains("EncounterWindow.OPEN_ENDED"),
                "装载器挑 winner 时缺窗必须按 OPEN_ENDED 放开，与映射器同口径");
        assertTrue(mapper.contains("EncounterWindow.OPEN_ENDED"),
                "映射器缺窗必须按 OPEN_ENDED 放开（维表缺口不丢数据）");
        assertTrue(loader.contains("warnMissingWindows"),
                "缺口必须统计并 warn，否则维表缺失永远没人发现");
        assertTrue(loader.contains("windows.containsKey"),
                "缺口判定要用 keySet 语义：窗值为 (null,null) 属『有记录、两端不设界』，"
                        + "不能与『没有记录』混算");
        // 缺口必须有独立的日志出口：dim_encounter 为空是「整批不设界」的极端情形，
        // 装载器会在读维表后直接抛错，而「部分住院缺窗」只能靠这条 warn 暴露
        assertTrue(loader.contains("dim_encounter 缺少"),
                "缺口 warn 的文案要点明是 dim_encounter 缺行，否则运维看不懂该修哪张维表");
    }

    @Test
    @DisplayName("对账口径：filtered 占多数是正常形态，且必须能在报告里被看见")
    void filteredIsExpectedToBeTheMajority() throws Exception {
        // 本表 filtered 约占五成是设计使然（源表把历次住院的诊断堆在一个停留 id 下），
        // A 院批号 20261109 实测 35,508 / 69,973 = 50.7%。
        // 若某天它变成 0，只可能是住院窗没生效——对账仍平衡、界面无异常，
        // 只有这一个数字变了，所以它必须出现在对账报告里（Reconciliation.filteredCount）。
        String loader = Files.readString(
                Path.of("src/main/java/com/ccr/core/FactDiagnosisLoader.java"));
        // 措辞被收紧过（「占多数」→「约占五成」，因为后者可核），所以这里不能钉死
        // 某一个词：这条要守的是「比例量级」和「这是正常形态不是缺陷」两件事同时
        // 出现在注释里。按原句钉死的结果是，别人把措辞改得更准，测试反而变红——
        // 那种红会训练出「这条红了先不管」的习惯，比不写这条断言更糟。
        boolean hasRatio = loader.contains("占多数") || loader.contains("五成");
        assertTrue(hasRatio && loader.contains("正常形态"),
                "load() 的注释里必须写清『filtered 占多数/五成是正常形态』，"
                        + "否则接手的人会把大部分过滤当成 bug 去『修』");
        assertTrue(loader.contains("tally.filtered"),
                "filtered 必须独立计数并进对账，不能被并进 loaded 或被丢掉");
        // 三条原因文案住在 Mapper 里（Tally 用它当分组键），必须逐条可辨：
        // 拼行级时间戳会让每行成为独立原因，撞上 20 种上限后汇总量就出不来
        String mapper = Files.readString(
                Path.of("src/main/java/com/ccr/core/FactDiagnosisMapper.java"));
        assertTrue(mapper.contains("诊断时间为空，无法判断归属住院"), "原因一：时间为空");
        assertTrue(mapper.contains("诊断时间早于本次住院入院时间"), "原因二：早于入院");
        assertTrue(mapper.contains("诊断时间晚于出院后 1 天"), "原因三：晚于出院+1天");
    }

    /** 从 DDL 文本解析出一张表实际声明的列名（去掉约束行与注释行）。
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
