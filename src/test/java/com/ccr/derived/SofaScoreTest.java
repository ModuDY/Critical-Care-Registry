package com.ccr.derived;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link SofaScore} 的缺失项语义（方案 §5.1、§6.3）。
 * <p>
 * 守的是方案里记录的那个真实缺陷：84 条 SOFA 记录中 resp/coag/liver 原始值为 null，
 * 系统仍给 0 分且无缺失标记，于是「只有 2 项有数据」的患者拿到 SOFA 3 分，
 * 跨过 Sepsis-3 的 ≥2 阈值被误判为脓毒症。
 */
class SofaScoreTest {

    private static SofaScore full() {
        return new SofaScore(1, 2, 0, 3, 1, 2, List.of(),
                "sofa_1996", "first_24h_worst", "icu_admission");
    }

    private static SofaScore withMissing(List<String> missing) {
        // 缺项对应的分项必须为 null，与 missing 列表一致
        Integer resp = missing.contains("resp") ? null : 1;
        Integer coag = missing.contains("coag") ? null : 2;
        Integer liver = missing.contains("liver") ? null : 0;
        Integer cardio = missing.contains("cardio") ? null : 3;
        Integer cns = missing.contains("cns") ? null : 1;
        Integer renal = missing.contains("renal") ? null : 2;
        return new SofaScore(resp, coag, liver, cardio, cns, renal, missing,
                "sofa_1996", "first_24h_worst", "icu_admission");
    }

    @Test
    @DisplayName("齐全时总分为六项之和")
    void fullTotal() {
        SofaScore s = full();
        assertEquals(9, s.total());
        assertEquals(0, s.missingItemCount());
        assertTrue(s.complete());
        assertTrue(s.researchUsable());
    }

    @Test
    @DisplayName("缺项不计入总分——不能当 0 分算，那样会系统性低估")
    void missingNotCountedAsZero() {
        // 缺 resp 与 liver：已知 2+3+1+2 = 8
        SofaScore s = withMissing(List.of("resp", "liver"));

        assertEquals(8, s.total(), "缺失项不参与求和，不是 0 分");
        assertEquals(2, s.missingItemCount());
        assertFalse(s.complete());
    }

    @Test
    @DisplayName("方案 §6.3 的真实案例：3 项缺失却被算成 3 分")
    void theDocumentedCase() {
        // 原始值为 null 的三项（resp/coag/liver），真实分项 cardio=1、cns=2，其余缺失
        SofaScore buggy = new SofaScore(
                null, null, null, 1, 2, null,
                List.of("resp", "coag", "liver", "renal"),
                "sofa_1996", "first_24h_worst", "icu_admission");

        assertEquals(3, buggy.total(), "已知项之和为 3");
        assertEquals(4, buggy.missingItemCount(), "必须有缺失标记，否则无从区分「没测」与「正常」");
        assertFalse(buggy.complete(), "缺 4 项绝不可与完整评分并列比较");
        assertFalse(buggy.researchUsable(),
                "缺 4 项即便总分 3 也不得用于 Sepsis-3 判定：真实值只会更高");
    }

    @Test
    @DisplayName("缺 1 项仍可用于研究（5/6 完整度），缺 2 项起不可用")
    void researchUsableBoundary() {
        assertTrue(withMissing(List.of("resp")).researchUsable(), "缺 1 项：误差有界");
        assertFalse(withMissing(List.of("resp", "liver")).researchUsable(),
                "缺 2 项与 DQ sofa_missing_rate 的告警线一致（>=2）");
    }

    @Test
    @DisplayName("分项取值必须在 0–4，越界立即失败")
    void scoreRangeChecked() {
        assertThrows(IllegalArgumentException.class,
                () -> new SofaScore(5, 0, 0, 0, 0, 0, List.of(),
                        "sofa_1996", "w", "b"));
        assertThrows(IllegalArgumentException.class,
                () -> new SofaScore(-1, 0, 0, 0, 0, 0, List.of(),
                        "sofa_1996", "w", "b"));
    }

    @Test
    @DisplayName("版本化三列均不可为空——空版本号等于放弃可比性")
    void versionColumnsRequired() {
        assertThrows(IllegalArgumentException.class,
                () -> new SofaScore(0, 0, 0, 0, 0, 0, List.of(), null, "w", "b"));
        assertThrows(IllegalArgumentException.class,
                () -> new SofaScore(0, 0, 0, 0, 0, 0, List.of(), "sofa_1996", "", "b"));
        assertThrows(IllegalArgumentException.class,
                () -> new SofaScore(0, 0, 0, 0, 0, 0, List.of(), "sofa_1996", "w", "  "));
    }

    @Test
    @DisplayName("missingItems 不可为 null——无缺失要传空列表，null 会让 DQ 无法统计")
    void missingListNotNull() {
        assertThrows(IllegalArgumentException.class,
                () -> new SofaScore(0, 0, 0, 0, 0, 0, null, "sofa_1996", "w", "b"));
    }

    @Test
    @DisplayName("missingItems 不可变，防止调用方事后篡改已算出的结果")
    void missingListImmutable() {
        SofaScore s = withMissing(List.of("resp"));
        assertThrows(UnsupportedOperationException.class,
                () -> s.missingItems().add("coag"));
    }
}
