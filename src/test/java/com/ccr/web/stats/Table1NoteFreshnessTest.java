package com.ccr.web.stats;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Table 1 文案「不写实测数」的守卫。
 *
 * <p><b>守的是一个已经发生过两次的问题：</b>{@code Table1Variables} 的
 * {@code note} 是静态字符串，而派生层按批次累积。实测同一份 SOFA 口径
 * 在 {@code full-20261101} / {@code 20261108} / {@code 20261109} 三个批次上
 * 的可用例数分别是 <b>145 / 38 / 38</b>，而文案里写死了「仅 145/6623 例达标，
 * 缺失率 97.8%」。于是同一次响应里出现「注释说 145 例」而表格只有 38 例——
 * 两句话都在描述同一件事，读者无从判断该信哪一个。
 *
 * <p><b>为什么不写「别写错数字」这种软约定：</b>写错数字不会让任何东西变红。
 * 页面照渲染、CSV 照导出、SHA-256 照通过，只有人对着两处数字看才发现。
 * 故用正则把「千分位计数 / 分数式 / 百分比」三种形态拦在门外。
 * 口径描述（{@code §5.1}、{@code ≤1}、{@code 0 期}）不受影响。
 */
class Table1NoteFreshnessTest {

    /** 千分位计数，如「6,623」。 */
    private static final Pattern THOUSANDS = Pattern.compile("\\d{1,3}(,\\d{3})+");

    /** 分数式，如「145/6623」——只在描述样本占比时出现。 */
    private static final Pattern FRACTION = Pattern.compile("\\d+\\s*/\\s*\\d{3,}");

    /** 百分比，如「97.8%」「63%」。 */
    private static final Pattern PERCENT = Pattern.compile("\\d+(\\.\\d+)?\\s*%");

    @Test
    @DisplayName("变量说明里不得出现实测例数（会随装载批次失效）")
    void notesCarryNoMeasuredCounts() {
        List<String> bad = new ArrayList<>();
        for (Table1Variables.Variable v : Table1Variables.all()) {
            String note = v.note();
            if (THOUSANDS.matcher(note).find()
                    || FRACTION.matcher(note).find()
                    || PERCENT.matcher(note).find()) {
                bad.add(v.key() + "：「" + note + "」");
            }
        }
        assertTrue(bad.isEmpty(),
                "以下变量的 note 里写了实测例数/百分比：" + bad
                        + "。这些数字会随派生层重装失效，且会与同一次响应里的 n 自相矛盾——"
                        + "口径写进 note，例数由 Table1Service 运行时统计后附加。");
    }

    @Test
    @DisplayName("评分口径脚注的例数取自入参，不同批次给不同话")
    void scoreCaliberNoteUsesArguments() {
        String a = Table1Service.scoreCaliberNote(1000L, 25L);
        String b = Table1Service.scoreCaliberNote(2000L, 40L);

        assertTrue(a.contains("本批 1000 例中 25 例达标"), a);
        // 【缺失率是「没达标的占比」，不是「达标的占比」】
        // 这里曾经写成 percent(sofaUsable, total)，于是 1000 例中 25 例达标
        // 被写成「缺失率 2.5%」——方向反了，而数字本身看起来很合理。
        assertTrue(a.contains("缺失率 97.5%"), a);
        assertTrue(b.contains("本批 2000 例中 40 例达标"), b);
        assertTrue(b.contains("缺失率 98.0%"), b);
        assertNotEquals(a, b,
                "两批例数不同，脚注必须随之变化——写死数字时这两次调用会返回同一句话");

        // 历史值不得回潮：145 / 6,623 / 97.8 是 full-20261101 批次的实测，不是常量
        assertFalse(a.contains("145"), a);
        assertFalse(a.contains("6,623"), a);
        assertFalse(a.contains("97.8"), a);
    }

    @Test
    @DisplayName("总例数为 0 时只讲口径、不编缺失率")
    void scoreCaliberNoteOmitsRateForEmptyCohort() {
        String s = Table1Service.scoreCaliberNote(0L, 0L);
        assertFalse(s.contains("缺失率"),
                "空队列没有缺失率可言，写 0.0% 会被读成「测得很全」：" + s);
        assertTrue(s.contains("完整度 ≥5/6"),
                "即使没有例数，口径本身仍须写出：" + s);
        assertTrue(s.contains("APACHE II"),
                "APACHE II 不列的理由与例数无关，任何情况下都要出现：" + s);
    }

    @Test
    @DisplayName("SOFA 过滤阈值取自 ChartService 常量，三处不许各写一个 1")
    void sofaThresholdComesFromConstant() {
        Table1Variables.Variable sofa = Table1Variables.byKey("sofa")
                .orElseThrow(() -> new AssertionError("变量注册表里没有 sofa"));
        String expected = "<= " + ChartService.SOFA_USABLE_MISSING;
        assertTrue(sofa.sql().contains(expected),
                "SOFA 取数表达式必须写成「" + expected + "」，实际是：" + sofa.sql()
                        + "。阈值在 Table1Variables、ChartService、SofaScore.researchUsable() "
                        + "三处各写一个 1，改漏一处就会让「页面可用例数」与「图表可用例数」静默分叉。");
    }
}
