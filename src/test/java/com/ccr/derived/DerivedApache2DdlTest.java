package com.ccr.derived;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code derived_apache2} 的 DDL 守护（方案 §5.2）。
 * <p>
 * 与 SOFA / KDIGO 的守护同构，但多守两条 APACHE II 独有的约束：
 * <b>12 项生理分必须逐列保留</b>（否则与 doctor 88 条记录出现差异时无法定位是哪项错），
 * 以及 <b>predicted_mortality 必须可空</b>（缺项时不下发死亡率）。
 */
class DerivedApache2DdlTest {

    private static final Path DM = Path.of("deploy/sql/dm/006_p3_derived.sql");
    private static final Path MYSQL = Path.of("deploy/sql/mysql/006_p3_derived.sql");

    /** 12 项生理分列名，与 Apache2Score.PHYSIOLOGY_ITEMS 对应 */
    private static final List<String> PHYSIOLOGY_SCORE_COLUMNS = List.of(
            "temp_score", "map_score", "hr_score", "rr_score", "oxygenation_score", "ph_score",
            "sodium_score", "potassium_score", "creatinine_score", "hematocrit_score",
            "wbc_score", "gcs_score");

    private static String sql(Path p) throws IOException {
        assertTrue(Files.exists(p), "DDL 文件不存在: " + p);
        return Files.readString(p, StandardCharsets.UTF_8)
                .replaceAll("--[^\\n]*", "")
                .toLowerCase(Locale.ROOT);
    }

    private static String block(String ddl) {
        // 不写死 schema 前缀：单库方案下四层同库，库名还可能在部署时调整。
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("create\\s+table\\s+\\S+\\.derived_apache2").matcher(ddl);
        assertTrue(m.find(), "未找到 derived_apache2 建表语句");
        int start = m.start();
        int end = ddl.indexOf(';', start);
        return ddl.substring(start, end < 0 ? ddl.length() : end);
    }

    @Test
    @DisplayName("两侧 DDL 都建 derived_apache2")
    void bothDialectsExist() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            assertTrue(java.util.regex.Pattern
                            .compile("create\\s+table\\s+\\S+\\.derived_apache2")
                            .matcher(sql(p)).find(),
                    p + " 未建 derived_apache2");
        }
    }

    @Test
    @DisplayName("12 项生理分必须逐列保留——否则差异诊断无从定位")
    void allPhysiologyScoresPresent() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            String b = block(sql(p));
            for (String col : PHYSIOLOGY_SCORE_COLUMNS) {
                assertTrue(b.contains(col),
                        p + " 缺 " + col + "。方案 §5.2 要求与 doctor 的 88 条记录逐项核对，"
                                + "只存总分时出现差异无法定位是哪一项");
            }
        }
    }

    @Test
    @DisplayName("predicted_mortality 必须可空——缺项时不下发死亡率")
    void mortalityNullable() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            String b = block(sql(p));
            assertFalse(b.matches("(?s).*predicted_mortality\\s+decimal\\([\\d,]+\\)\\s+not null.*"),
                    p + " 的 predicted_mortality 是 NOT NULL。缺项时总分只是下界，"
                            + "代入原式会系统性低估死亡率，算法在这种情况下返回 null");
        }
    }

    @Test
    @DisplayName("creatinine_score 注释必须说明已含 ARF 加倍")
    void creatinineNotesArfDoubling() throws IOException {
        String dm = Files.readString(DM, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
        // 用正则跳过 schema 前缀：注释语句形如
        //   comment on column <schema>.derived_apache2.creatinine_score is '...'
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("comment\\s+on\\s+column\\s+\\S+\\.derived_apache2\\.creatinine_score")
                .matcher(dm);
        assertTrue(m.find(), "DM 侧缺 creatinine_score 的列注释");
        String line = dm.substring(m.start(), Math.min(m.start() + 220, dm.length()));
        assertTrue(line.contains("加倍") || line.contains("arf"),
                "注释须说明已含 ARF 加倍，否则复核者会重复加一次：" + line);
    }

    @Test
    @DisplayName("唯一键必须含版本化三列与 load_batch")
    void uniqueKeyCarriesVersionColumns() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            String b = block(sql(p));
            int uq = b.indexOf("uq_derived_apache2_ver");
            assertTrue(uq >= 0, p + " 缺唯一约束 uq_derived_apache2_ver");
            int open = b.indexOf('(', uq);
            int close = b.indexOf(')', open);
            String keys = open < 0 || close < 0 ? "" : b.substring(open + 1, close);

            for (String k : List.of("algorithm_version", "window_rule", "baseline_rule", "load_batch")) {
                assertTrue(keys.contains(k), p + " 唯一键不含 " + k + "：" + keys);
            }
        }
    }

    @Test
    @DisplayName("baseline_rule 三列必须 NOT NULL")
    void versionColumnsNotNull() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            String ddl = sql(p);
            for (String col : List.of("algorithm_version", "window_rule", "baseline_rule")) {
                assertTrue(ddl.matches("(?s).*" + col + "\\s+varchar\\(\\d+\\)\\s+not null.*"),
                        p + " 的 " + col + " 未声明 NOT NULL");
            }
        }
    }

    @Test
    @DisplayName("DM 侧 VARCHAR 长度为 MySQL 的 3 倍")
    void dmLengthsAreTripled() throws IOException {
        String dm = block(sql(DM));
        String my = block(sql(MYSQL));

        for (String col : List.of("algorithm_version", "window_rule", "baseline_rule", "missing_item_codes")) {
            int myLen = lengthOf(my, col);
            int dmLen = lengthOf(dm, col);
            assertTrue(myLen > 0 && dmLen > 0, "未取到长度: " + col);
            assertEquals(myLen * 3, dmLen,
                    col + " 的 DM 长度应为 MySQL 的 3 倍（" + myLen + " -> " + (myLen * 3) + "），实际 " + dmLen);
        }
    }

    private static int lengthOf(String block, String col) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\\b" + col + "\\s+varchar\\((\\d+)\\)")
                .matcher(block);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }
}
