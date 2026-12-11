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
 *   <li><b>{@code is_primary} 的判据只有一处</b>：{@code DiagnosisProperties.rankOf(...) > 0}，
 *       也就是「这一行的类型在 {@code diagnosis.primary-type-priority} 列表内」。
 *       <b>它不是「源侧写了『主要诊断』」</b>——那个写死的判据在 B 院命中 0 行，
 *       曾让队列页主要诊断覆盖变成 0/148。<b>显式排除「初步诊断」</b>（它是一个真实取舍：
 *       占源表 49%、覆盖 2,697/2,735 个住院，纳进来覆盖率会从 0 跳到 100% 而看不出异常）。
 *       {@code diag_level} 实测 100% 为 NULL、{@code diag_type} 实测是西医/中医标记，
 *       两者都不可用作判据；</li>
 *   <li>{@code diag_type_name} 为 NULL 时必须是 {@code '0'} 而不是异常——
 *       SQL 的 {@code NULL} 落到 Java 是 {@code null}，字符串 {@code equals} 会 NPE。
 *       但 {@code name} 为 null、{@code code} 命中时必须是 {@code '1'}（B 院主路径）；</li>
 *   <li>建档停留查不到<b>必须隔离</b>，不能静默丢弃（丢弃后对账差额无法解释）；</li>
 *   <li><b>时间过滤只能用住院窗 {@code [admit, discharge+1天]}，不能用 ICU 停留窗。</b>
 *       住院窗切掉的是「上一次住院」（A 院实测行级 50.7%，必须切）；
 *       停留窗切掉的是出院诊断与门诊诊断（90.7%，绝不能切）。两者搞反是本表最大的坑；</li>
 *   <li>{@code is_primary_final} 每次住院至多一行为 {@code '1'}，
 *       排序 {@code (type_rank ASC, diag_time DESC, src_sort_no ASC, src_record_id DESC)}，
 *       即<b>类型优先于时间</b>；且 winner 只能从<b>会入表的候选</b>里挑
 *       （窗外候选不得参与竞争）。</li>
 * </ol>
 *
 * <p>另有两项静态检查：①「列数与占位符数对齐」——本项目出过
 * 「插一列不报错，之后每个值整体错一位」的事故，那种错误在库里表现为
 * 「诊断名跑到编码列里」，且不抛任何异常；②「判据只有一个来源」——
 * 若 Mapper 与 Loader 各写一份类型比较逻辑，{@code is_primary_final ⊆ is_primary}
 * 会破裂，而页面上看不出问题。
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

    /** 用自定义规则构造一份优先级配置（默认值之外的口径只在这类用例里出现） */
    private static com.ccr.config.DiagnosisProperties propsWith(
            com.ccr.config.DiagnosisProperties.TypeRule... rules) {
        com.ccr.config.DiagnosisProperties props = new com.ccr.config.DiagnosisProperties();
        props.setPrimaryTypePriority(new java.util.ArrayList<>(List.of(rules)));
        return props;
    }

    /** 一行 STG 诊断；只关心本用例需要的字段 */
    private static FactDiagnosisMapper.SourceRow row(String srcRecordId, String diagTypeName,
                                                     Instant diagTime) {
        return new FactDiagnosisMapper.SourceRow(srcRecordId, SRC_STAY, "J18.900",
                "肺炎", diagTypeName, diagTypeName, "西医", null, diagTime, "1");
    }

    /** 一行 STG 诊断，name 与 code <b>分开给</b> —— B 院的主路径是「名为空、码命中」 */
    private static FactDiagnosisMapper.SourceRow rowWithCode(String srcRecordId,
                                                             String diagTypeName,
                                                             String diagTypeCode,
                                                             Instant diagTime) {
        return new FactDiagnosisMapper.SourceRow(srcRecordId, SRC_STAY, "J18.900",
                "肺炎", diagTypeName, diagTypeCode, "西医", null, diagTime, "1");
    }

    // ------------------------------------------------------------------
    // 1. is_primary 的判据：类型优先级列表
    // ------------------------------------------------------------------

    @Test
    @DisplayName("is_primary：默认配置下『主要诊断』为 '1'，『其它诊断』/『初步诊断』为 '0'")
    void isPrimaryOnlyForMainDiagnosisTypeName() {
        // 【这条用例改造前守的是「写死的 diag_type_name='主要诊断' 是唯一判据」，
        //  现在守的是「判据来自可配置列表」+「初步诊断被显式排除」两件事。】
        //
        // 为什么不再逐个断言 A 院的 6 个取值：那等于把 A 院的取值域写死进断言，
        // 而 B 院的取值是「门(急)诊诊断」而非「门诊诊断」——两院取值域本来就不同，
        // 钉死 A 院的那套只会让测试在 B 院环境里红，却证明不了任何口径。
        FactDiagnosisMapper m = mapper(Map.of());

        FactDiagnosisMapper.Outcome main = m.map(row("d-1", "主要诊断", T2), LOADED);
        assertEquals(FactDiagnosisMapper.Status.ACCEPTED, main.status(), main.reason());
        assertEquals(FactDiagnosisMapper.FLAG_YES, main.fact().isPrimary(),
                "默认配置第 1 条就是 name:主要诊断，A 院必须命中");

        // 【显式排除「初步诊断」—— 这是一个真实取舍，不是随手漏配】
        // 它占源表 40,535 行（49%）、覆盖 2,697/2,735 个住院。一旦纳入且排在前面，
        // winner 就退化成「入院第一印象」（实测临床合理率仅 27/104），
        // 而覆盖率会从 0 直接跳到 100%，看不出任何异常。
        FactDiagnosisMapper.Outcome initial = m.map(row("d-2", "初步诊断", T2), LOADED);
        assertEquals(FactDiagnosisMapper.Status.ACCEPTED, initial.status(), initial.reason());
        assertEquals(FactDiagnosisMapper.FLAG_NO, initial.fact().isPrimary(),
                "初步诊断必须被排除：纳入它会让 2,697 个住院的 winner 变成入院第一印象");

        // 列表外的其它取值同样为 '0'
        FactDiagnosisMapper.Outcome other = m.map(row("d-3", "其它诊断", T2), LOADED);
        assertEquals(FactDiagnosisMapper.Status.ACCEPTED, other.status(), other.reason());
        assertEquals(FactDiagnosisMapper.FLAG_NO, other.fact().isPrimary(),
                "『其它诊断』不在优先级列表内，必须是 '0'");
    }

    @Test
    @DisplayName("is_primary：B 院主路径 —— name 为 null 但 code='2' 必须为 '1'")
    void primaryByCode() {
        // 这是本次改造要救的那条路径：B 院 diag_type_name 的 18 个取值里没有
        // 「主要诊断」，但 diag_type_code 是稳定编码（2=出院诊断）。
        // 改造前按写死名称判，这一行会落成 '0'，于是整个库 is_primary_final 恒 '0'。
        FactDiagnosisMapper.Outcome out = mapper(Map.of())
                .map(rowWithCode("d-1", null, "2", T2), LOADED);
        assertEquals(FactDiagnosisMapper.Status.ACCEPTED, out.status(), out.reason());
        assertEquals(FactDiagnosisMapper.FLAG_YES, out.fact().isPrimary(),
                "name 为空、code='2'（出院诊断）必须判 '1' —— B 院就靠这条路径");
        assertNull(out.fact().diagTypeName(), "name 为空就落 null，不许为了让判据通过而造一个名字");

        // 名称与编码都能命中同一条规则（B 院实测 code→name 一对一）
        FactDiagnosisMapper.Outcome byName = mapper(Map.of())
                .map(rowWithCode("d-2", "出院诊断", "2", T2), LOADED);
        assertEquals(FactDiagnosisMapper.FLAG_YES, byName.fact().isPrimary());
    }

    @Test
    @DisplayName("is_primary：code 比较忽略大小写（实测存在 'A' 这一个字母编码）")
    void primaryCodeIgnoresCase() {
        // 实测取值域里有 code='A'（其它诊断），但它是被排除的；这里用 '2' 与 '2'
        // 的等价形式验证「配置侧」的大小写容忍度，避免将来把 A 院的其它字母编码漏掉。
        FactDiagnosisMapper m = new FactDiagnosisMapper(
                Map.of(Long.valueOf(SRC_STAY),
                        new FactDiagnosisMapper.StayRef(STAY_ID, PATIENT_ID, ENCOUNTER_ID)),
                Map.of(ENCOUNTER_ID,
                        new FactDiagnosisMapper.EncounterWindow(T_ADMIT, T_DISCHARGE)),
                Map.of(), BATCH, propsWith(new com.ccr.config.DiagnosisProperties.TypeRule(null, "a")));

        assertEquals(FactDiagnosisMapper.FLAG_YES,
                m.map(rowWithCode("d-1", null, "A", T2), LOADED).fact().isPrimary());
        assertEquals(FactDiagnosisMapper.FLAG_YES,
                m.map(rowWithCode("d-2", null, "a", T2), LOADED).fact().isPrimary());
    }

    @Test
    @DisplayName("diag_type_name 为 NULL：name 与 code 都为空时判 '0'，不抛异常")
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
                "判据只能是 diagnosis.primary-type-priority；按 diag_level 判会得到 0 条主要诊断");
        assertEquals("01", out.fact().diagLevel(), "diag_level 原样搬入，仅作可验证性");

        // 补一条：diag_level='01' 但 code='6'（初诊，被显式排除）仍必须是 '0'，
        // 守住「不借其它列、也不把初诊混进来」这两件事。
        FactDiagnosisMapper.SourceRow initialWithLevel = new FactDiagnosisMapper.SourceRow(
                "d-2", SRC_STAY, "J18.900", "肺炎", "初步诊断", "6", "西医",
                "01", T2, "1");
        FactDiagnosisMapper.Outcome initial = mapper(Map.of()).map(initialWithLevel, LOADED);
        assertEquals(FactDiagnosisMapper.FLAG_NO, initial.fact().isPrimary(),
                "diag_level='01' + code='6'（初诊）必须仍为 '0'：既不借其它列，也不把初诊当主诊断");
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

        // 补一条：code 带空白（' 2 '）也必须命中。B 院按 code 配，
        // 源侧出现带空白的 code 时同样会静默落成 '0'。
        FactDiagnosisMapper.Outcome byCode = mapper(Map.of()).map(
                rowWithCode("d-2", null, " 2 ", T2), LOADED);
        assertEquals(FactDiagnosisMapper.FLAG_YES, byCode.fact().isPrimary(),
                "带空白的 code（' 2 '）必须仍判 '1'：源侧存在这种形态，不 trim 会静默消失");
        assertEquals("2", byCode.fact().diagTypeCode(), "落库的是 trim 后的值");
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
        // 属源侧没给「优先级列表里的任何类型」，不是装载丢行。
        // 若把状态断言省掉（只留 isPrimaryFinal），实现若改成 FILTERED 会先 NPE，
        // 报错信息变成「空指针」而不是「该入表却没入表」，排查方向会被带偏。
        FactDiagnosisMapper.Outcome out = mapper(Map.of()).map(row("d-1", "其它诊断", T2), LOADED);
        assertEquals(FactDiagnosisMapper.Status.ACCEPTED, out.status(),
                "窗内、非候选类型：必须入表（本类不按类型取舍），"
                        + "否则「有诊断但没主要诊断」的住院会在事实表里一行都没有");
        assertNotNull(out.fact(), "ACCEPTED 必须有事实行");
        assertEquals(FactDiagnosisMapper.FLAG_NO, out.fact().isPrimary(),
                "它不在优先级列表内，不是候选");
        assertEquals(FactDiagnosisMapper.FLAG_NO, out.fact().isPrimaryFinal(),
                "本批该住院无候选类型 → 全部 '0'");
        assertEquals(T2, out.fact().diagTime(), "诊断时间原样保留");
    }

    @Test
    @DisplayName("winner 挑选：type_rank ASC 优先，其余三键作同类型内 tie-breaker")
    void pickFinalPrimaryOrdering() {
        // 【四键的第一键是 type_rank（越小越优先），其余三键与改造前逐位相同】
        // 下面第 1 组用 4 参构造（所有候选 typeRank = UNRANKED，同 rank），
        // 于是四键退化为原来的三键行为 —— 这正是「既有 9 处调用点不必改」的依据。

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
                "三键全相同时必须定序，否则两次装载会挑出不同的行");

        // 每次住院至多一个 winner；不同住院互不干扰
        Map<Long, String> multi = FactDiagnosisLoader.pickFinalPrimary(List.of(
                new FactDiagnosisLoader.PrimaryCandidate(4L, "h-1", T1, 1),
                new FactDiagnosisLoader.PrimaryCandidate(4L, "h-2", T2, 1),
                new FactDiagnosisLoader.PrimaryCandidate(5L, "h-3", T1, 1)));
        assertEquals(2, multi.size());
        assertEquals("h-2", multi.get(4L));
        assertEquals("h-3", multi.get(5L));
    }

    @Test
    @DisplayName("winner 挑选：type_rank 必须压过 diag_time（新口径唯一的行为证明）")
    void typeRankBeatsDiagTime() {
        // 【这是本次口径改造唯一真正的行为变更，缺这条用例等于新逻辑零测试】
        //
        // 改造前 diag_time DESC 是最强键，于是「一条晚录的补充诊断会顶掉出院诊断」。
        // 改造后类型优先于时间：一次住院的主要诊断由它在病案首页的**类别**决定，
        // 不由「最后被录入」决定。实测影响面 83.9%（出院诊断成为 2,294/2,735 个
        // 住院的 winner），所以这条不是细节，是主结论。
        //
        // 下面这条数据刻意做成「rank=1 的时间更早、rank=2 的时间更晚」：
        // 旧口径会选 late（rank 2），新口径必须选 early（rank 1）。
        Map<Long, String> byRank = FactDiagnosisLoader.pickFinalPrimary(List.of(
                new FactDiagnosisLoader.PrimaryCandidate(9L, "late-rank2", T2, 1, 2),
                new FactDiagnosisLoader.PrimaryCandidate(9L, "early-rank1", T1, 9, 1)));
        assertEquals("early-rank1", byRank.get(9L),
                "rank=1（出院诊断）的时间更早，也必须压过 rank=2 的 late 行："
                        + "类型优先于时间是新口径的全部内容");

        // 反过来再验一次（顺序无关）：把列表顺序颠倒，结论必须不变
        Map<Long, String> reversed = FactDiagnosisLoader.pickFinalPrimary(List.of(
                new FactDiagnosisLoader.PrimaryCandidate(9L, "early-rank1", T1, 9, 1),
                new FactDiagnosisLoader.PrimaryCandidate(9L, "late-rank2", T2, 1, 2)));
        assertEquals("early-rank1", reversed.get(9L), "结论与候选的输入顺序无关");

        // 同 rank 内仍按三键：这一条守「rank 不是万能的，同类内时间/序号/ID 照样生效」
        Map<Long, String> sameRank = FactDiagnosisLoader.pickFinalPrimary(List.of(
                new FactDiagnosisLoader.PrimaryCandidate(10L, "r2-old", T1, 1, 2),
                new FactDiagnosisLoader.PrimaryCandidate(10L, "r2-new", T2, 1, 2)));
        assertEquals("r2-new", sameRank.get(10L),
                "同 rank（都是出院诊断）内部仍按 diag_time DESC");

        // 三个 rank 混杂：最小的 rank 恒定胜出，与时间完全无关
        Map<Long, String> three = FactDiagnosisLoader.pickFinalPrimary(List.of(
                new FactDiagnosisLoader.PrimaryCandidate(11L, "r3-newest", T2, 1, 3),
                new FactDiagnosisLoader.PrimaryCandidate(11L, "r1-mid", T1, 5, 1),
                new FactDiagnosisLoader.PrimaryCandidate(11L, "r2-mid", T2, 3, 2)));
        assertEquals("r1-mid", three.get(11L), "rank 最小者胜出，与 diag_time / sort_no 无关");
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
                new FactDiagnosisHandler(new FactDiagnosisLoader(() -> null, "db", true,
                        new com.ccr.config.DiagnosisProperties()))
                        .taskCode());
        Set<String> predecessors = new FactDiagnosisHandler(
                new FactDiagnosisLoader(() -> null, "db", true,
                        new com.ccr.config.DiagnosisProperties())).requiredPredecessors();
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
        //   ① winner 索引不能按 load_batch 过滤（否则新增更高优先级的候选会顶掉真正的 winner）；
        //   ② 每块写入后要把旧批次残留的 '1' 降级（REPLACE 不会碰业务键不同的旧行）。
        String loader = Files.readString(
                Path.of("src/main/java/com/ccr/core/FactDiagnosisLoader.java"));

        // 【这里必须断言「候选 SQL 不带 load_batch」，而不是断言某一段具体 SQL 串】
        // 原先写的是 loader.contains("WHERE diag_type_name = ?")。那是把实现细节钉死：
        // 2026-12 口径改造把等值改成 (name IN … OR code IN …) 之后它就必红，
        // 而红的原因与这条用例要守的东西（跨批次唯一性）毫无关系。
        // 下一次再改 SQL 又会红一次 —— 这种红会训练出「这条红了先不管」的习惯。
        //
        // 真正要守的是**语义**：候选取数必须是全表（不带批号条件）。
        // 所以这里断言的是「出现 diag_type 的 IN 列表」+「绝不出现 load_batch 与
        // diag_type 在同一处 AND 起来」这两件事。
        assertTrue(loader.contains("diag_type_name IN ("),
                "winner 索引的取数条件必须是按类型列表（IN），"
                        + "加上 load_batch 会让同一住院出现两行 is_primary_final='1'");
        assertFalse(loader.contains("WHERE load_batch = ? AND diag_type_name"),
                "winner 索引不得按本批过滤，理由见 FactDiagnosisLoader#readFinalPrimary");
        // 候选 SQL 里出现 load_batch 一律是错的：它读的是全表累积的 STG
        // （注：deleteBatch / countSource / readChunk 里出现 load_batch 是对的，
        //  所以这里限定在 readFinalPrimary 方法体内判定，不做全文件搜索）
        String readFinalPrimary = methodBody(loader, "readFinalPrimary");
        assertFalse(readFinalPrimary.contains("load_batch"),
                "readFinalPrimary 的候选 SQL 不得带任何 load_batch 条件——"
                        + "is_primary_final 是住院级派生属性，不属于任何一批");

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

        // 【候选为空且源非空必须 ERROR】改造前这里是一行 INFO，N=0 时照样 INFO，
        // 混在几百行日志里没人看 —— 那正是「0/148 没被发现」的直接原因。
        assertTrue(readFinalPrimary.contains("log.error"),
                "候选为空且源行 > 0 时必须打 ERROR（INFO 会静默），"
                        + "否则下一个院换第三套命名时没人知道口径没命中");
        assertTrue(readFinalPrimary.contains("diagnosis.primary-type-priority"),
                "ERROR 文案必须点名配置键，否则运维不知道该改哪里");
    }

    @Test
    @DisplayName("判据只有一个来源：Mapper 与 Loader 都只调 DiagnosisProperties.rankOf")
    void primaryJudgementHasSingleSource() throws Exception {
        // 【为什么这条必须是静态检查】两处判定若各写一份，最典型的错法是
        // 「SQL 用 IN 列表筛候选、Mapper 用写死字符串判 is_primary」：
        // 于是 winner 落在一条 is_primary='0' 的行上，is_primary_final ⊆ is_primary
        // 这条硬不变式破裂 —— 而页面上诊断列有内容，看起来完全正常，
        // 只有升级作业单的判据 5（final_without_candidate 应为 0）会红。
        // 排查方向会被完全带偏，所以必须在代码层把「只有一个来源」钉住。
        String mapper = Files.readString(
                Path.of("src/main/java/com/ccr/core/FactDiagnosisMapper.java"));
        String loader = Files.readString(
                Path.of("src/main/java/com/ccr/core/FactDiagnosisLoader.java"));

        assertTrue(mapper.contains("diagnosis.rankOf("),
                "FactDiagnosisMapper 必须调 DiagnosisProperties#rankOf 判 is_primary");
        assertTrue(loader.contains("diagnosis.rankOf("),
                "FactDiagnosisLoader 必须调同一个 rankOf 判候选资格（与 Mapper 同源）");
        assertTrue(mapper.contains("DiagnosisProperties.UNRANKED"),
                "候选资格必须以 > UNRANKED 判定，不要写 == 1");

        // 反向：Mapper 里不许再出现「拿常量与 diagTypeName 比」的判据。
        // TYPE_NAME_PRIMARY 常量本身保留（A 院取值的具名出处，文档与探针都按名字引用），
        // 但它**不是**判据：默认值第一条写在 DiagnosisProperties#defaultPriority() 里
        // （config 不能反向 import core，否则成环），本类内不许再拿它做比较。
        String mapBody = methodBody(mapper, "map");
        assertFalse(mapBody.contains("TYPE_NAME_PRIMARY.equals"),
                "map() 里不得再用写死字符串判 is_primary —— 那是 B 院命中 0 行的原判据");
    }

    /**
     * 取某个方法的方法体文本（从声明行到下一个同级的收尾括号）。
     *
     * <p><b>【为什么用语法锚点而不是固定字符窗口】** 2026-12-09 的教训：
     * 「固定取某方法后 N 个字符」这种写法，一加注释就漂，源码是对的、测试却假红。
     * 那种假红比不写测试更糟（会把人训练成「这条红了先不管」）。
     * 这里按「方法声明行 → 下一个顶格 {@code }} 收尾，与注释长度解耦。
     *
     * @param source     源码全文
     * @param methodName 方法名（不带括号）
     * @return 方法体；找不到则返回空串（调用方的断言会因此失败并给出可读消息）
     */
    private static String methodBody(String source, String methodName) {
        Matcher m = Pattern.compile(
                "(?m)^[ \\t]*(?:public|private|protected|static|final|\\s)*[\\w<>\\[\\],. ?]+\\s+"
                        + Pattern.quote(methodName) + "\\s*\\(").matcher(source);
        if (!m.find()) {
            return "";
        }
        int start = m.start();
        // 从声明行开始，找到方法体结束的那个顶格 '}'（Java 源码里方法以 0/4 缩进的 } 收尾）
        int from = source.indexOf('{', m.end());
        if (from < 0) {
            return "";
        }
        int depth = 0;
        for (int i = from; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return source.substring(start, i + 1);
                }
            }
        }
        return source.substring(start);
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
