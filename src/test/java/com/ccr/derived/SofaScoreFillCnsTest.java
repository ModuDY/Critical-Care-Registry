package com.ccr.derived;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SofaScore#fillCns} 的用例。
 *
 * <p>焦点只有一个：<b>cns 分值与 missingItems 必须始终自洽</b>。
 * 二者若不同步，{@link SofaScore#researchUsable()} 会把"缺一项"当成"完整"，
 * 研究导出时把不可比的分数混进队列——这正是方案 §6.3 记录过的历史缺陷形态。
 */
class SofaScoreFillCnsTest {

    private static final Instant T0 = Instant.parse("2025-01-01T00:00:00Z");

    /** 造一个其余五项齐全、cns 记为缺失的基线 */
    private static SofaScore withoutCns() {
        return new SofaScore(2, 1, 1, 0, null, 1,
                new ArrayList<>(List.of("cns")), "sofa_1996", "first_24h_worst", "none");
    }

    /** 造一个其余五项齐全、cns 有值但未在 missingItems 里的不一致态 */
    private static SofaScore inconsistent() {
        return new SofaScore(2, 1, 1, 0, 3, 1,
                new ArrayList<>(), "sofa_1996", "first_24h_worst", "none");
    }

    private static CnsItemExtractor.Result result(Integer score) {
        return new CnsItemExtractor.Result(score, score == null ? null : 8,
                score == null ? null : T0, score == null ? 0 : 1, 0, 0, false, false);
    }

    @Test
    @DisplayName("取到 GCS 时回填分数，并从 missingItems 移除 cns")
    void fillsScoreAndRemovesMissing() {
        SofaScore s = withoutCns().fillCns(result(3));
        assertEquals(3, s.cns());
        assertFalse(s.missingItems().contains("cns"));
        assertEquals(0, s.missingItemCount());
        assertTrue(s.complete(), "五项齐全 + 回填 cns 后应为完整");
        assertTrue(s.researchUsable());
    }

    @Test
    @DisplayName("没取到时保持 null，并确保 cns 在 missingItems 里")
    void noDataKeepsMissing() {
        // 这是最容易被漏掉的一条：分数为 null 但 missingItems 忘了加 cns，
        // 会让 missingItemCount 少算一项，researchUsable 误判为可用。
        SofaScore s = withoutCns().fillCns(result(null));
        assertNull(s.cns());
        assertTrue(s.missingItems().contains("cns"), "无数据时 cns 必须在缺失清单里");
        assertEquals(1, s.missingItemCount());
        assertFalse(s.complete());
        assertTrue(s.researchUsable(), "缺 1 项仍可用（<=1 的折中口径）");
    }

    @Test
    @DisplayName("原本 cns 有值却取不到新值时，不静默清除——那是调用方逻辑错误")
    void doesNotSilentlyDropExistingValue() {
        // 场景：窗口内本无 GCS 数据，但调用方传进来的 SofaScore 已带了别的来源的 cns 分。
        // 静默清成 null 会丢掉有效信息；静默保留又不说明来源。
        // 这里选择保留，并在测试里钉住这个决定，避免以后被"顺手改成清除"。
        SofaScore s = inconsistent().fillCns(result(null));
        assertEquals(3, s.cns(), "已有 cns 分不应被无数据覆盖");
        assertEquals(0, s.missingItemCount());
    }

    @Test
    @DisplayName("回填后 missingItems 其余项保持不变")
    void otherMissingUntouched() {
        SofaScore base = new SofaScore(null, 1, 1, 0, null, 1,
                new ArrayList<>(List.of("resp", "cns")), "sofa_1996", "first_24h_worst", "none");

        SofaScore filled = base.fillCns(result(3));
        assertEquals(3, filled.cns());
        assertFalse(filled.missingItems().contains("cns"));
        assertTrue(filled.missingItems().contains("resp"), "resp 的缺失与 cns 无关，不能被顺手删掉");
        assertEquals(List.of("resp"), filled.missingItems());
    }

    @Test
    @DisplayName("两处都缺时 researchUsable 转为 false")
    void twoMissingBecomesUnusable() {
        SofaScore base = new SofaScore(null, 1, 1, 0, null, 1,
                new ArrayList<>(List.of("resp", "cns")), "sofa_1996", "first_24h_worst", "none");

        SofaScore filled = base.fillCns(result(null));
        assertEquals(2, filled.missingItemCount());
        assertFalse(filled.researchUsable(),
                "缺 2 项起阈值判断不可靠，DQ 规则 sofa_missing_rate 以 >=2 为告警线");
    }

    @Test
    @DisplayName("总分按已知项求和，缺项不参与")
    void totalExcludesMissing() {
        SofaScore s = withoutCns().fillCns(result(3));
        // resp2 + coag1 + liver1 + cardio0 + cns3 + renal1 = 8
        assertEquals(8, s.total());
    }
}
