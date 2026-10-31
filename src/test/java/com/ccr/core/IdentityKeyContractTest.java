package com.ccr.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 三层键的语义锁定（2026-10-31 两院实测后的订正）。
 *
 * <p><b>守的是什么：</b>dim_patient / dim_encounter / dim_stay 的键选错时
 * <b>不报错</b>，只是行数对不上，而且对账也平衡（源行数 vs 目标行数一致，
 * 因为错的是"哪些行是同一个实体"这件事）。
 *
 * <p>两院实测发现 in_hospital_no 的语义正好相反：
 * <pre>
 *   列               A 院 distinct   B 院 distinct   实际语义
 *   in_hospital_no        6,027           3,255      A：病案号／B：ICU 停留号
 *   in_hospital_serial_no 6,483           3,026      每住一次院一个
 *   in_hospital_his_no    6,279           3,027      患者注册号
 * </pre>
 * 因此本测试把「哪一列是哪一层」钉死在断言里，并核对 DDL 的唯一键，
 * 任何一侧被改回去都会在构建期失败。
 */
class IdentityKeyContractTest {

    private static final Path DM_DIMS = Path.of("deploy/sql/dm/004_p1_dims.sql");
    private static final Path MY_DIMS = Path.of("deploy/sql/mysql/004_p1_dims.sql");
    private static final Path DM_MAP = Path.of("deploy/sql/dm/002_p1_identity.sql");
    private static final Path MY_MAP = Path.of("deploy/sql/mysql/002_p1_identity.sql");

    @Test
    @DisplayName("患者级键必须是 in_hospital_his_no——SrcStay 的字段语义与 CrosswalkResolver 一致")
    void patientKeyIsHisNo() {
        // 患者由注册号唯一确定；两人注册号不同就该是两个人
        var m = new CrosswalkResolver().resolve(java.util.List.of(
                new SrcStay("1", "HIS-A", "SERIAL-1"),
                new SrcStay("2", "HIS-A", "SERIAL-2"),   // 同一患者、两次住院
                new SrcStay("3", "HIS-B", "SERIAL-3"))); // 另一患者

        assertEquals("HIS-A", m.get(0).patientKey());
        assertEquals("HIS-A", m.get(1).patientKey(), "同一注册号的两次住院必须归到同一患者");
        assertEquals("HIS-B", m.get(2).patientKey());
    }

    @Test
    @DisplayName("住院级键必须是 in_hospital_serial_no——同一患者换住院号就是另一次住院")
    void encounterKeyIsSerialNo() {
        var m = new CrosswalkResolver().resolve(java.util.List.of(
                new SrcStay("1", "HIS-A", "SERIAL-1"),
                new SrcStay("2", "HIS-A", "SERIAL-2")));

        assertEquals("SERIAL-1", m.get(0).encounterKey());
        assertEquals("SERIAL-2", m.get(1).encounterKey(),
                "两次住院的 encounterKey 必须不同；若都用 in_hospital_no 这类跨住院不变的列，"
                        + "两次住院会被合并成一次，再入院率永远算成 0");
    }

    @Test
    @DisplayName("dim_encounter 的唯一键必须是 serial_no，不能是 in_hospital_no")
    void dimEncounterUniqueKeyUsesSerialNo() throws IOException {
        for (Path p : new Path[]{DM_DIMS, MY_DIMS}) {
            String ddl = stripComments(Files.readString(p, StandardCharsets.UTF_8));
            String uk = uniqueKeyOf(ddl, "dim_encounter");

            assertNotNull(uk, p + " 的 dim_encounter 没有唯一键");
            assertTrue(uk.contains("in_hospital_serial_no"),
                    p + " 的 dim_encounter 唯一键 " + uk + " 未包含 in_hospital_serial_no。"
                            + "A 院 in_hospital_no 是病案号（一人跨年不变），用它建唯一键会把"
                            + "同一患者 12 次住院合并成 1 次，住院次数与再入院率全部算错且不报错");
            assertFalse(uk.contains("in_hospital_no ") || uk.endsWith("in_hospital_no)"),
                    p + " 的 dim_encounter 唯一键仍在用 in_hospital_no：" + uk);
        }
    }

    @Test
    @DisplayName("map_encounter 与 dim_encounter 必须用同一个住院键，否则两层对不上")
    void mapAndDimEncounterAgree() throws IOException {
        for (Path p : new Path[]{DM_MAP, MY_MAP}) {
            String ddl = stripComments(Files.readString(p, StandardCharsets.UTF_8));
            String uk = uniqueKeyOf(ddl, "map_encounter");

            assertNotNull(uk, p + " 的 map_encounter 没有唯一键");
            assertTrue(uk.contains("in_hospital_serial_no"),
                    p + " 的 map_encounter 唯一键 " + uk + " 未包含 in_hospital_serial_no；"
                            + "映射层与维表用不同住院键，会让 dim_stay.encounter_id 指向错的住院");
        }
    }

    @Test
    @DisplayName("dim_patient.patient_hash 的注释必须写明用 his_no，不能再写 in_hospital_no")
    void patientHashDocMentionsHisNo() throws IOException {
        for (Path p : new Path[]{DM_DIMS, MY_DIMS}) {
            String sql = Files.readString(p, StandardCharsets.UTF_8);
            int idx = sql.indexOf("patient_hash");
            assertTrue(idx >= 0, p + " 里找不到 patient_hash");
            // 取 patient_hash 附近 600 字符，覆盖列定义与其上下注释
            String window = sql.substring(idx, Math.min(sql.length(), idx + 600));

            assertTrue(window.contains("in_hospital_his_no"),
                    p + " 的 patient_hash 注释未说明用 in_hospital_his_no。"
                            + "A 院 in_hospital_no 是病案号（一人跨年不变），"
                            + "B 院是 ICU 停留号，两侧语义相反，只有 his_no 在两侧都稳定");
        }
    }

    /** 抽出某表的 UNIQUE 约束（含其后的列清单） */
    private static String uniqueKeyOf(String ddl, String table) {
        Matcher t = Pattern.compile(
                "(?is)create\\s+table\\s+\\S*\\." + Pattern.quote(table) + "\\b").matcher(ddl);
        if (!t.find()) {
            return null;
        }
        int end = ddl.indexOf(";", t.end());
        String body = ddl.substring(t.end(), end < 0 ? ddl.length() : end);

        Matcher u = Pattern.compile("(?is)unique\\s*(?:key|index)?\\s*\\w*\\s*\\(([^)]*)\\)")
                .matcher(body);
        return u.find() ? u.group(1).replaceAll("\\s+", " ").trim() : null;
    }

    private static String stripComments(String sql) {
        return sql.replaceAll("(?m)--.*$", "").replaceAll("(?s)/\\*.*?\\*/", "");
    }
}
