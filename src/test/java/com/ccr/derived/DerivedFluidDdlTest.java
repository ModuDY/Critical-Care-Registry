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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code derived_fluid} 的 DDL 守护（课题 2）。
 *
 * <p>与 SOFA / KDIGO / APACHE II 的守护同构，但这些断言针对的是
 * <b>「液体平衡」这类指标特有的、一旦简化就会静默出错</b>的设计约束：
 * 轨迹三时点必须可空（数据不足时不能外推）、过负荷百分比必须可空（缺体重时不能兜底）、
 * 三项合计必须同时存在（只存净值无法区分「大进大出」与「小进小出」）。
 */
class DerivedFluidDdlTest {

    private static final Path DM = Path.of("deploy/sql/dm/006_p3_derived.sql");
    private static final Path MYSQL = Path.of("deploy/sql/mysql/006_p3_derived.sql");

    private static String sql(Path p) throws IOException {
        assertTrue(Files.exists(p), "DDL 文件不存在: " + p);
        // 去注释再断言：注释里也写着「不足时点写 NULL」，不去掉会被自己的说明文字测过
        return Files.readString(p, StandardCharsets.UTF_8)
                .replaceAll("--[^\\n]*", "")
                .toLowerCase(Locale.ROOT);
    }

    /** 取 derived_fluid 的建表块 */
    private static String block(String ddl) {
        Matcher m = Pattern.compile("create\\s+table\\s+\\S+\\.derived_fluid").matcher(ddl);
        assertTrue(m.find(), "未找到 derived_fluid 建表语句");
        int start = m.start();
        int end = ddl.indexOf(';', start);
        return ddl.substring(start, end < 0 ? ddl.length() : end);
    }

    @Test
    @DisplayName("两侧 DDL 都建 derived_fluid")
    void bothDialectsExist() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            assertTrue(Pattern.compile("create\\s+table\\s+\\S+\\.derived_fluid")
                            .matcher(sql(p)).find(),
                    p + " 未建 derived_fluid。算法（FluidBalance）早有 23 个用例，"
                            + "但没有这张表就产不出任何结果——与 KDIGO 当初完全一样");
        }
    }

    @Test
    @DisplayName("入量/出量/净三项合计必须同时存在")
    void allThreeTotalsPresent() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            String b = block(sql(p));
            for (String col : List.of("intake_total_ml", "output_total_ml", "net_total_ml")) {
                assertTrue(b.contains(col),
                        p + " 缺 " + col + "。只存净值无法区分「入 5000 出 5000」与「入 500 出 500」，"
                                + "而这两种状态的临床含义完全不同");
            }
        }
    }

    @Test
    @DisplayName("轨迹三时点必须可空——数据不足时不得外推")
    void trajectoryColumnsNullable() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            String b = block(sql(p));
            for (String col : List.of("net_24h_ml", "net_48h_ml", "net_72h_ml")) {
                assertFalse(b.matches("(?s).*" + col + "\\s+decimal\\([\\d,]+\\)\\s+not null.*"),
                        p + " 的 " + col + " 是 NOT NULL。只覆盖 30 小时的停留不能填 72 小时值；"
                                + "用更短窗口顶替会让不同停留之间不可比");
            }
        }
    }

    @Test
    @DisplayName("过负荷百分比与体重必须可空——缺体重时不得代入默认值")
    void overloadNullable() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            String b = block(sql(p));
            for (String col : List.of("overload_percent", "weight_kg")) {
                assertFalse(b.matches("(?s).*" + col + "\\s+decimal\\([\\d,]+\\)\\s+not null.*"),
                        p + " 的 " + col + " 是 NOT NULL。实测体重基本没录入"
                                + "（源 patient_info.weight 仅 0.6% 有值），"
                                + "用 70kg 兜底会让 45kg 患者的过负荷被低估 35%");
            }
        }
    }

    @Test
    @DisplayName("day_count / hours_covered / sparse_bucket_count 必须 NOT NULL")
    void countersRequired() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            String b = block(sql(p));
            assertTrue(b.matches("(?s).*day_count\\s+int\\s+not null.*"),
                    p + " 的 day_count 未 NOT NULL。它写 0 表示「确实没有可用日桶」，"
                            + "是可陈述的事实，与 NULL（「不知道」）不同");
            assertTrue(b.matches("(?s).*hours_covered\\s+decimal\\([\\d,]+\\)\\s+not null.*"),
                    p + " 的 hours_covered 未 NOT NULL");
            assertTrue(b.matches("(?s).*sparse_bucket_count\\s+int\\s+not null.*"),
                    p + " 的 sparse_bucket_count 未 NOT NULL");
        }
    }

    @Test
    @DisplayName("唯一键必须含版本化三列与 load_batch")
    void uniqueKeyCarriesVersionColumns() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            String b = block(sql(p));
            int uq = b.indexOf("uq_derived_fluid_ver");
            assertTrue(uq >= 0, p + " 缺唯一约束 uq_derived_fluid_ver");
            int open = b.indexOf('(', uq);
            int close = b.indexOf(')', open);
            String keys = open < 0 || close < 0 ? "" : b.substring(open + 1, close);

            for (String k : List.of("algorithm_version", "window_rule", "baseline_rule", "load_batch")) {
                assertTrue(keys.contains(k),
                        p + " 唯一键不含 " + k + "。换桶宽等于换口径，"
                                + "不参与唯一键会让两个「72 小时平衡」被当成同一个数。实际: " + keys);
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
    @DisplayName("derived_* 必须有 id 主键 + 审计字段全套")
    void hasIdPrimaryKey() throws IOException {
        for (Path p : List.of(DM, MYSQL)) {
            String b = block(sql(p));
            assertTrue(b.contains("primary key (id)") || b.contains("pk_derived_fluid primary key (id)"),
                    p + " 缺 id 主键（命名规范 §3.1 例外只给 fact_*）");
            for (String audit : List.of("tenant_id", "del_flag", "create_time", "update_time")) {
                assertTrue(b.contains(audit), p + " 缺审计字段 " + audit);
            }
        }
    }

    @Test
    @DisplayName("DM 侧 VARCHAR 长度为 MySQL 的 3 倍（LENGTH_IN_CHAR=0 按字节计）")
    void dmLengthsAreTripled() throws IOException {
        String dm = block(sql(DM));
        String my = block(sql(MYSQL));

        for (String col : List.of("algorithm_version", "window_rule", "baseline_rule",
                "missing_item_codes")) {
            int myLen = lengthOf(my, col);
            int dmLen = lengthOf(dm, col);
            assertTrue(myLen > 0 && dmLen > 0, "未取到长度: " + col);
            assertEquals(myLen * 3, dmLen,
                    col + " 的 DM 长度应为 MySQL 的 3 倍（" + myLen + " -> " + (myLen * 3)
                            + "），实际 " + dmLen + "。按字节声明不足会导致中文写入报 -6169。");
        }
    }

    private static int lengthOf(String block, String col) {
        Matcher m = Pattern.compile("\\b" + col + "\\s+varchar\\((\\d+)\\)").matcher(block);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }
}
