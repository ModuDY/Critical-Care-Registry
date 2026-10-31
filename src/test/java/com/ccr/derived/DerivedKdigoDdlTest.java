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
 * {@code derived_kdigo} 的 DDL 守护（方案 §5.1、§13.5）。
 * <p>
 * 与 {@code DerivedSofaDdlTest} 同一思路，但多守一条 KDIGO 独有的约束：
 * <b>{@code baseline_rule} 必须单独成列且参与唯一键</b>。
 * 方案 §13.5 把「替代基线」列为 AKI 分类误差的主要来源——
 * 若把它合并进 {@code window_rule}，就无法按基线口径筛选队列，
 * 论文里也说不清「本研究的 AKI 是按哪种基线定义的」。
 */
class DerivedKdigoDdlTest {

    private static final Path DM = Path.of("deploy/sql/dm/006_p3_derived.sql");
    private static final Path MYSQL = Path.of("deploy/sql/mysql/006_p3_derived.sql");

    private static String sql(Path p) throws IOException {
        assertTrue(Files.exists(p), "DDL 文件不存在: " + p);
        // 去注释后再断言，避免自己的说明文字把测试测过
        return Files.readString(p, StandardCharsets.UTF_8)
                .replaceAll("--[^\\n]*", "")
                .toLowerCase(Locale.ROOT);
    }

    /** 取 derived_kdigo 建表块 */
    private static String block(String ddl) {
        // 不写死 schema 前缀：单库方案下四层同库，库名还可能在部署时调整。
        // 这里按「create table <任意schema>.derived_kdigo」定位，守的是表本身。
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("create\\s+table\\s+\\S+\\.derived_kdigo").matcher(ddl);
        assertTrue(m.find(), "未找到 derived_kdigo 建表语句");
        int start = m.start();
        int end = ddl.indexOf(';', start);
        return ddl.substring(start, end < 0 ? ddl.length() : end);
    }

    @Test
    @DisplayName("两侧 DDL 都建 derived_kdigo")
    void bothDialectsExist() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            assertTrue(java.util.regex.Pattern
                            .compile("create\\s+table\\s+\\S+\\.derived_kdigo")
                            .matcher(sql(p)).find(),
                    p + " 未建 derived_kdigo");
        }
    }

    @Test
    @DisplayName("baseline_rule 必须单独成列并参与唯一键——它是 AKI 分类误差的主要来源")
    void baselineRuleIsIndependentAndKeyed() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            String b = block(sql(p));

            assertTrue(b.contains("baseline_rule"),
                    p + " 缺 baseline_rule 列。§13.5：三种基线口径（入院首次 / 前3天最低 / MDRD 反推）"
                            + "不可合并，合并后无法按口径筛选队列");

            // 唯一键必须含 baseline_rule
            int uq = b.indexOf("uq_derived_kdigo_ver");
            assertTrue(uq >= 0, p + " 缺唯一约束 uq_derived_kdigo_ver");
            int open = b.indexOf('(', uq);
            int close = b.indexOf(')', open);
            String keys = open < 0 || close < 0 ? "" : b.substring(open + 1, close);

            assertTrue(keys.contains("baseline_rule"),
                    p + " 唯一键不含 baseline_rule，换基线口径会覆盖旧结果：" + keys);
            assertTrue(keys.contains("algorithm_version"),
                    p + " 唯一键不含 algorithm_version，kdigo_2025 会覆盖 kdigo_2012：" + keys);
            assertTrue(keys.contains("window_rule"),
                    p + " 唯一键不含 window_rule，rolling_48h 与 first_7d_worst 不等价：" + keys);
            assertTrue(keys.contains("load_batch"),
                    p + " 唯一键不含 load_batch，重跑会覆盖上一批：" + keys);
        }
    }

    @Test
    @DisplayName("保留肌酐与尿量两个分项——总期相同不代表病情相同")
    void keepsBothSubStages() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            String b = block(sql(p));
            assertTrue(b.contains("creatinine_stage"),
                    p + " 缺 creatinine_stage：无法看出是肌酐还是尿量触发的分期");
            assertTrue(b.contains("urine_stage"), p + " 缺 urine_stage");
        }
    }

    @Test
    @DisplayName("分期列不得 NOT NULL——缺项要能写 NULL，不能当 0 期")
    void stageColumnsNullable() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            String b = block(sql(p));
            for (String col : List.of("stage", "creatinine_stage", "urine_stage")) {
                assertFalse(b.matches("(?s).*\\s" + col + "\\s+int\\s+not null.*"),
                        p + " 的 " + col + " 是 NOT NULL。缺项写成 0 期会让未评估的病人"
                                + "看起来像「没发生 AKI」，直接污染发生率分母");
            }
        }
    }

    @Test
    @DisplayName("版本化三列必须 NOT NULL")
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
    @DisplayName("DM 侧 VARCHAR 长度为 MySQL 的 3 倍（LENGTH_IN_CHAR=0 按字节计）")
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
