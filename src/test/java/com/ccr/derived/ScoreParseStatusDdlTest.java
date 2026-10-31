package com.ccr.derived;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code fact_score.parse_status} 的 DDL 取值域与 Java 枚举的一致性守护。
 *
 * <p><b>为什么需要它：</b>DDL 里那句注释原本写的是「取值域暂行 numeric/coded/text/empty，
 * 解析器落地后与 Java 枚举逐字对齐」——这是一句承诺，但没有任何机制保证它被兑现。
 * 枚举一旦加了新常量而 DDL 的 CHECK 没跟上，入库会报约束冲突；
 * 反过来 CHECK 里留了个枚举中不存在的值，则永远不会被触发却看着像有效域。
 *
 * <p>两边不一致时，最坏的后果不是报错，而是：解析器把某类值标成 {@code coded_partial}，
 * 而 CHECK 里只有 {@code coded}，于是整批入库失败——或者更糟，
 * CHECK 放宽后这类值被当成"正常但有值"流进 SOFA 打分。
 */
class ScoreParseStatusDdlTest {

    private static final Path DM = Path.of("deploy/sql/dm/005_p2_facts.sql");
    private static final Path MYSQL = Path.of("deploy/sql/mysql/005_p2_facts.sql");

    /** 去注释后转小写，避免把注释里的示例当成真实 DDL */
    private static String sql(Path p) throws IOException {
        assertTrue(Files.exists(p), "DDL 文件不存在: " + p);
        return Files.readString(p, StandardCharsets.UTF_8)
                .replaceAll("--.*$", "")
                .toLowerCase(Locale.ROOT);
    }

    /**
     * 取出 fact_score 的 parse_status CHECK 里声明的取值集合。
     *
     * <p>只从这个约束名后面找，不全文找 {@code '...'}——
     * 全文找会把 {@code fact_lab} 的取值域（numeric/below_limit/...）也扫进来，
     * 两个表的值域本来就不该相同。
     */
    private static Set<String> declaredValues(Path path) throws IOException {
        String ddl = sql(path);
        int idx = ddl.indexOf("ck_fact_score_parse_status");
        assertTrue(idx > 0, path + " 缺 ck_fact_score_parse_status 约束");

        // 用括号配对找约束块结尾，不能用 indexOf(';')：
        // 本文件的建表语句后紧跟 COMMENT ON ... IS '...'，注释文本里含分号，
        // 按分号截断会把整条 COMMENT 的中文说明当成取值域（第一次就是这样误报的）。
        int open = ddl.indexOf('(', idx);
        assertTrue(open > 0, path + " 的约束没有括号");
        int depth = 0;
        int i = open;
        for (; i < ddl.length(); i++) {
            char c = ddl.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    break;
                }
            }
        }
        String clause = ddl.substring(open, i + 1);

        Set<String> values = new TreeSet<>();
        Matcher m = Pattern.compile("'([^']+)'").matcher(clause);
        while (m.find()) {
            values.add(m.group(1));
        }
        return values;
    }

    private static Set<String> enumCodes() {
        return Arrays.stream(ScoreParseStatus.values())
                .map(ScoreParseStatus::code)
                .collect(Collectors.toCollection(TreeSet::new));
    }

    @Test
    @DisplayName("两侧 DDL 的 CHECK 取值必须与 ScoreParseStatus 枚举逐字一致")
    void checkConstraintMatchesEnumExactly() throws IOException {
        Set<String> expected = enumCodes();
        List<String> bad = new ArrayList<>();

        for (Path p : List.of(DM, MYSQL)) {
            Set<String> actual = declaredValues(p);
            if (!actual.equals(expected)) {
                Set<String> missing = new TreeSet<>(expected);
                missing.removeAll(actual);
                Set<String> extra = new TreeSet<>(actual);
                extra.removeAll(expected);
                bad.add(p.getFileName() + " 枚举缺: " + missing + " / DDL 多: " + extra);
            }
        }
        assertTrue(bad.isEmpty(), "parse_status 值域与枚举不一致：\n  " + String.join("\n  ", bad));
    }

    @Test
    @DisplayName("枚举自检：8 种状态都存在，code 无重复、无空串、无大写")
    void enumIsWellFormed() {
        assertEquals(8, ScoreParseStatus.values().length, "状态数量变化时须同步更新 DDL 与本文档");
        assertEquals(8, enumCodes().size(), "code 出现重复");

        for (ScoreParseStatus s : ScoreParseStatus.values()) {
            String c = s.code();
            assertFalse(c.isBlank(), s + " 的 code 为空");
            assertEquals(c.toLowerCase(Locale.ROOT), c, s + " 的 code 含大写，DDL 里是小写");
            assertFalse(c.contains("'"), s + " 的 code 含引号，会破坏 SQL 字面量");
        }
    }

    @Test
    @DisplayName("CODED 与 CODED_PARTIAL 必须分开——缺项不能算作完整评分")
    void partialIsDistinctFromComplete() {
        // 实测 Z_ICU_GCS 下同时有 E4V5M6（齐全，n=53,034）与 E4V5/E4VT（缺运动项）。
        // 若两者都标 CODED，下游按 score_value 求平均时，
        // 缺项记录（score_value 为 NULL）会以"有值但为0"或直接被算进分母的形态污染统计。
        assertTrue(ScoreParseStatus.CODED.usable());
        assertFalse(ScoreParseStatus.CODED_PARTIAL.usable());
        assertTrue(ScoreParseStatus.CODED_PARTIAL.needsDataQualityFlag(),
                "缺项应进 DQ 报告：这是录入不完整，不是正常的空值");
    }

    @Test
    @DisplayName("OUT_OF_RANGE 不算可用数值——16 分的 GCS 不能直接进 SOFA 打分")
    void outOfRangeIsNotUsable() {
        // 实测 3 条 GCS=16（4+6+6），语言项被录成 6（上限为 5）。
        // 若把它当成可用值，SofaCalculator.cns(16) 会走 else 分支给 0 分，
        // 即"最清醒"，而这条记录恰恰可能是录入出错的危重患者。
        assertFalse(ScoreParseStatus.OUT_OF_RANGE.usable());
        assertTrue(ScoreParseStatus.OUT_OF_RANGE.needsDataQualityFlag());
    }

    @Test
    @DisplayName("MALFORMED 必须进 DQ 报告——EundefinedMundefined 这类不能静默当空值")
    void malformedNeedsFlag() {
        // 实测 n=1，是程序把变量名当字面量写进去了。
        // 单条不影响统计，但它证明源头存在 bug，应当被点出来而不是吞掉。
        assertFalse(ScoreParseStatus.MALFORMED.usable());
        assertTrue(ScoreParseStatus.MALFORMED.needsDataQualityFlag());
    }

    @Test
    @DisplayName("TEXT 与 EMPTY 不触发 DQ 告警——无谵妄、未填写都是正常的业务空值")
    void textAndEmptyAreNotAlarms() {
        // CAM 的「无谵妄」实测 67,236 条，占 98%，若每一条都报 DQ 告警，
        // 真正的缺陷（malformed 的 1 条）会被淹没在噪声里。
        assertFalse(ScoreParseStatus.TEXT.needsDataQualityFlag());
        assertFalse(ScoreParseStatus.EMPTY.needsDataQualityFlag());
        assertFalse(ScoreParseStatus.TEXT.usable());
        assertFalse(ScoreParseStatus.EMPTY.usable());
    }

    @Test
    @DisplayName("DDL 注释不再写「暂行」——解析器已落地，承诺需兑现")
    void commentNoLongerSaysTemporary() throws IOException {
        String raw = Files.readString(DM, StandardCharsets.UTF_8);

        int idx = raw.indexOf("fact_score.parse_status");
        assertTrue(idx > 0, "找不到 fact_score.parse_status 的注释");
        String line = raw.substring(idx, Math.min(idx + 200, raw.length()));

        assertFalse(line.contains("暂行"),
                "注释仍写「暂行」。ScoreValueParser 已落地，取值域应指向 ScoreParseStatus，"
                        + "而不是留一句过期的承诺。实际: " + line.split("\n")[0]);
    }
}
