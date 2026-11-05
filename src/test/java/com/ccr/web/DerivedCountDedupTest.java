package com.ccr.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 派生层统计口径的回归测试。
 *
 * <p><b>为什么测这个：</b>派生表（{@code derived_sofa} 等）的幂等只保证
 * 「同批重跑不重复」，换批号重跑会留下旧批——设计如此，历史可查。
 * 但派生层表达的是「当前计算结果」，不是历史流水。
 *
 * <p>实测踩到：{@code prod-20261101} 与 {@code full-20261101} 两批各写 6,623 行，
 * {@code COUNT(*)} 得到 13,246，页面上「SOFA 已算 13,246 例」与
 * 「ICU 停留 6,623 例」并列，看起来像两个不同的队列。
 * 这种错误不会报异常，只会让评审看到一个自相矛盾的数字。
 *
 * <p>本测试直接扫源码，钉住「派生层计数必须按 stay_id 去重」这一约定。
 * 用源码扫描而不是连库测试：连库测试需要真实数据，而这条约定是
 * 无论数据如何都必须成立的写法约束。
 */
class DerivedCountDedupTest {

    private static final Path SERVICE = Path.of(
            "src/main/java/com/ccr/web/ResearchQueryService.java");

    @Test
    @DisplayName("派生表计数必须按 stay_id 去重，不能用 COUNT(*)")
    void sofaCountsDedupByStay() throws Exception {
        String src = Files.readString(SERVICE, StandardCharsets.UTF_8);

        // 【本轮 P3 改了写法，但约定不变】kpis() 原先对 derived_sofa 发两条 SQL
        // （COUNT(DISTINCT stay_id) 与 COUNT(DISTINCT stay_id) WHERE missing=0），
        // 现在合并成一条多聚合语句，故第一个计数也写成了
        // COUNT(DISTINCT stay_id)，第二个写成
        // COUNT(DISTINCT CASE WHEN ... THEN stay_id END)。
        //
        // 断言随之改为「必须出现 DISTINCT stay_id 且针对 derived_sofa」，
        // 而不是钉死某一条 SQL 的字面形态 —— 后者会让任何合理重构都误报，
        // 而测试要守的是「去重」这个语义，不是字符串匹配。
        assertTrue(src.contains("COUNT(DISTINCT stay_id) AS sofa"),
                "derived_sofa 的总数必须按 stay_id 去重。"
                        + "用 COUNT(*) 会在换批号重跑后翻倍（实测 6,623 → 13,246）");

        // 齐全数的去重同样重要：六项齐全的停留可能有多个批次行，
        // 若用 SUM(CASE...) 代替 COUNT(DISTINCT ...) 会把同一停留数两次
        assertTrue(src.contains("COUNT(DISTINCT CASE WHEN missing_item_count = "),
                "齐全数必须用 COUNT(DISTINCT CASE WHEN...)，不能用 SUM(CASE...)");
        assertTrue(src.contains("missing_item_count = ")
                        && src.contains("THEN stay_id END"),
                "齐全数仍按缺项阈值判定");
    }

    @Test
    @DisplayName("不得对 derived_sofa 使用未去重的 COUNT(*)")
    void noRawCountOnDerivedTable() throws Exception {
        String src = Files.readString(SERVICE, StandardCharsets.UTF_8);
        // 允许出现在注释里，故先剥掉注释行再判断
        String code = src.lines()
                .filter(l -> !l.trim().startsWith("//") && !l.trim().startsWith("*"))
                .reduce("", (a, b) -> a + "\n" + b);

        assertTrue(!code.contains("SELECT COUNT(*) FROM \" + db + \".derived_sofa"),
                "派生表是「当前计算结果」，重复批次会让 COUNT(*) 翻倍。"
                        + "要么按 stay_id 去重，要么在装载时先清旧批（见 CleanDerivedBatch）");
    }
}
