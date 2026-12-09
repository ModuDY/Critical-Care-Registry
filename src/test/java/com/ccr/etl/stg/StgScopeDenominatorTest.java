package com.ccr.etl.stg;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * scope 表（LIS）的对账分母必须来自独立测量，不能由分子之和反推。
 *
 * <p><b>守的是一个把对账变成恒等式的改动。</b>本轮为了修「LIS 游标是
 * {@code check_time}、补录落在区间中间导致分母偏小」，写成了：
 * <pre>
 *   sourceTotal = loaded + filtered + quarantined;
 * </pre>
 * 而 {@code Reconciliation.unexplainedCount()} 是
 * <pre>
 *   sourceValid - loaded - explained
 *   = (loaded+filtered+quarantined) - loaded - (filtered+quarantined) ≡ 0
 * </pre>
 * 于是<b>对账永远通过</b>，丢多少行都看不出来。
 *
 * <p>那个观察本身是真的：{@code check_time} 圈不住已扫过的行，
 * 快照口径会报「入仓比源多」。但解法不能是放弃测量——
 * 正确做法是换一把更硬的尺：分母取插入结束时同口径实点数，
 * 同时回读目标表确认 {@code loaded} 真的落了库。
 * 只有两者都在，差额才可解释为「抽取期间新增」。
 *
 * <p>这里用源码断言守，因为该行为依赖真实数据库与计数器交互，
 * 单测无法端到端复现；而这类缺陷一旦回归，症状是「全绿但数据丢了」，
 * 只能靠结构性检查拦住。
 */
@DisplayName("scope 表对账分母契约")
class StgScopeDenominatorTest {

    private static final Path EXTRACTOR =
            Path.of("src/main/java/com/ccr/etl/stg/StgExtractor.java");

    @Test
    @DisplayName("分母不得写成 loaded+filtered+quarantined")
    void denominatorNotSumOfParts() throws Exception {
        String src = Files.readString(EXTRACTOR);

        // 目标写法会让人以为「自洽」，实际是恒等式。注释里提到它没关系
        // （甚至是好事：反面教材要留在代码旁边），所以先剥注释再查。
        //
        // 【必须同时剥块注释，否则守卫会误报】
        // 初版只剥 `//`，结果 checkCrossBatchDuplication 的 JavaDoc 里
        // 引用了这个错误写法作反面教材，守卫就把注释当成了真实代码并报红。
        // 一个会把「标注反面教材」判成缺陷的守卫，会逼着人删掉解释——
        // 最后留下的是一段没人懂为什么不能那么写的代码。
        String noComment = src
                .replaceAll("(?s)/\\*.*?\\*/", "")   // 块注释（含 JavaDoc）
                .replaceAll("(?m)^\\s*//.*$", "");    // 行注释

        assertFalse(noComment.contains("sourceTotal = loaded + filtered + quarantined"),
                "分母等于分子之和会让 unexplained 恒为 0，对账失去检测能力");
    }

    @Test
    @DisplayName("分母必须来自 countSourceScoped 实点数，且带游标下界")
    void denominatorFromMeasurement() throws Exception {
        String src = Files.readString(EXTRACTOR);
        // 增量模式（P1）后分母还必须带游标下界 startAfter：
        // 不带下界会把全部历史行数进分母，等式永远差一大截
        // （实测：正确搬入 2 行、分母按全 history 计 5 行 → NG → 水位线不推进）。
        // 断言按「参数序列」匹配而不是整行：换行位置会随格式化漂移。
        assertTrue(src.contains("countSourceScoped(c, mapping, source, effectiveScope,")
                        && src.replaceAll("\\s+", " ").contains("filter, startAfter)"),
                "插入结束后必须按同一 scope+filter+游标下界实点一次，作为对账分母");
        assertTrue(src.contains("sourceTotal = after"),
                "分母应取自实点结果 after，而不是由已插入行数反推");
    }

    @Test
    @DisplayName("必须回读目标表，确认 loaded 真的落了库")
    void targetReadBack() throws Exception {
        String src = Files.readString(EXTRACTOR);
        // 没有回读时，「实点数 − 已处理数」为正会被一律解释成「抽取期间新增」，
        // 丢数据就伪装成正常现象了。
        assertTrue(src.contains("countTargetBatch"),
                "必须回读目标表本批行数，否则写入被吞会被算成「期间新增」");
        assertTrue(src.contains("回读不一致"),
                "回读不符必须进 reasons，让人能看到「说插了 N 行、表里只有 M 行」");
    }
}
