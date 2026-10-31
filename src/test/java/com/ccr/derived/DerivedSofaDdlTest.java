package com.ccr.derived;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code derived_sofa} 的 DDL 守护（方案 §5.1、§13.5；列契约 §3.7）。
 * <p>
 * 这些断言针对的不是"列名拼写"，而是**两条会让研究结论不可复现的设计约束**：
 * 版本化三列必须参与唯一键、缺项必须写 NULL。
 * 两条都很容易在后续演化中被"顺手简化"掉，而简化后一切照常运行、只是结果错得悄无声息。
 */
class DerivedSofaDdlTest {

    private static final Path DM = Path.of("deploy/sql/dm/006_p3_derived.sql");
    private static final Path MYSQL = Path.of("deploy/sql/mysql/006_p3_derived.sql");

    private static String sql(Path p) throws IOException {
        assertTrue(Files.exists(p), "DDL 文件不存在: " + p);
        // 去注释后再断言：注释里也写着"缺项写 NULL"，不去掉会被自己的说明文字测过
        return Files.readString(p, StandardCharsets.UTF_8)
                .replaceAll("--.*$", "")
                .toLowerCase(Locale.ROOT);
    }

    /** 取 UNIQUE 约束内的列清单（可能有多条） */
    private static String uniqueClause(String ddl) {
        StringBuilder sb = new StringBuilder();
        int i = ddl.indexOf("uq_derived_sofa_ver");
        if (i < 0) {
            return "";
        }
        int open = ddl.indexOf('(', i);
        int close = ddl.indexOf(')', open);
        return open < 0 || close < 0 ? "" : ddl.substring(open + 1, close);
    }

    @Test
    @DisplayName("两张 DDL 必须存在且都建 derived_sofa")
    void bothDialectsExist() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            // 不写死 schema 前缀：单库方案下四层同库（zing_ccr_db_prod），
            // 再往后还可能再调整库名。这里守的是「建了这张表」，不是「库叫什么」。
            assertTrue(Pattern.compile("create\\s+table\\s+\\S+\\.derived_sofa")
                            .matcher(sql(p)).find(),
                    p + " 未建 derived_sofa");
        }
    }

    @Test
    @DisplayName("唯一键必须含 algorithm_version——否则两套 SOFA 会互相覆盖，老队列无法复现")
    void uniqueKeyCarriesAlgorithmVersion() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            String uq = uniqueClause(sql(p));

            assertFalse(uq.isBlank(), p + " 缺 uq_derived_sofa_ver 唯一约束");
            assertTrue(uq.contains("algorithm_version"),
                    p + " 的唯一键不含 algorithm_version。§5.1 要求两套版本并行计算，"
                            + "只按 (stay_id, score_time) 唯一会让 sofa2_2025 覆盖 sofa_1996。实际: " + uq);
            assertTrue(uq.contains("window_rule"),
                    p + " 唯一键不含 window_rule：24h-worst 与 daily-worst 学术上不等价，属不同结果");
            assertTrue(uq.contains("baseline_rule"),
                    p + " 唯一键不含 baseline_rule：KDIGO 基线肌酐有多种定义，是 AKI 分类误差主要来源");
        }
    }

    @Test
    @DisplayName("唯一键必须含 load_batch——同版本重跑要留痕而不是覆盖")
    void uniqueKeyCarriesLoadBatch() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            String uq = uniqueClause(sql(p));
            assertTrue(uq.contains("load_batch"),
                    p + " 唯一键不含 load_batch，重跑会覆盖上一批结果: " + uq);
        }
    }

    @Test
    @DisplayName("版本化三列必须 NOT NULL——空版本号等于放弃了可比性")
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
    @DisplayName("六项分项与总分都不得 NOT NULL——缺项必须能写 NULL，写 0 就分不清「没测」和「正常」")
    void scoreColumnsNullable() throws IOException {
        Set<String> scores = Set.of("sofa_total", "resp_score", "coag_score",
                "liver_score", "cardio_score", "cns_score", "renal_score");

        for (Path p : List.of(DM, MYSQL)) {
            String ddl = sql(p);
            for (String col : scores) {
                // 形如 "resp_score int not null" 即为违约（允许 int 后直接跟逗号或换行）
                String pattern = "(?s).*" + col + "\\s+int\\s+not null.*";
                assertFalse(ddl.matches(pattern),
                        p + " 的 " + col + " 是 NOT NULL。§6.3 实测过"
                                + "「resp/coag/liver 为 null 仍给 0 分」，缺 3 项者得 3 分误跨 Sepsis-3 阈值。"
                                + "分项缺失必须可写 NULL。");
            }
        }
    }

    @Test
    @DisplayName("missing_item_count 必须 NOT NULL——DQ 6 直接依赖它判 >=2")
    void missingCountRequired() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            assertTrue(sql(p).matches("(?s).*missing_item_count\\s+int\\s+not null.*"),
                    p + " 的 missing_item_count 未声明 NOT NULL，DQ 6 (sofa_missing_rate) 会漏判");
        }
    }

    @Test
    @DisplayName("derived_* 不享受 fact_* 例外：必须有 id 主键")
    void hasIdPrimaryKey() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            String ddl = sql(p);
            assertTrue(ddl.contains("primary key (id)") || ddl.contains("pk_derived_sofa primary key (id)"),
                    p + " 缺 id 主键（命名规范 §3.1 例外只给 fact_*）");
        }
    }

    @Test
    @DisplayName("DM 侧 VARCHAR 长度须为 MySQL 的 3 倍（LENGTH_IN_CHAR=0 按字节计）")
    void dmLengthsAreTripled() throws IOException {
        String dm = sql(DM), my = sql(MYSQL);

        // 抽 (列名, 长度) 对，跳过 CHAR(1) 定长标志位
        for (String col : List.of("algorithm_version", "window_rule", "baseline_rule",
                "missing_item_codes", "resp_data", "renal_data")) {
            int myLen = lengthOf(my, col);
            int dmLen = lengthOf(dm, col);
            assertTrue(myLen > 0 && dmLen > 0, "未取到长度: " + col);
            assertEquals(myLen * 3, dmLen,
                    col + " 的 DM 长度应为 MySQL 的 3 倍（" + myLen + " -> " + (myLen * 3)
                            + "），实际 " + dmLen + "。按字节声明不足会导致中文写入报 -6169。");
        }
    }

    private static int lengthOf(String ddl, String col) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile(col + "\\s+varchar\\((\\d+)\\)")
                .matcher(ddl);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }
}
