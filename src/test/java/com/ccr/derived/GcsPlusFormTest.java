package com.ccr.derived;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * GCS「加号分隔」形态的解析测试。
 *
 * <p><b>它防的是一整项静默归零。</b>实测两院 GCS 记法完全不同：
 * <pre>
 *   A 院  E4V5M6 / E4VTM3          编码串，45.5 万条
 *   B 院  4+5+6 / 2+VT+3 / 1+VT+1  加号分隔，5 万条
 * </pre>
 * 原解析器只认编码串，B 院的 GCS 于是在 {@code derived_apache2.gcs_value}
 * 里全为 NULL（实测 3,675 个停留填充率 0%）。GCS 在 APACHE II 里占 0–12 分，
 * 丢了它会让总分系统性偏低一大截，而缺项分布只显示「多缺一项」，
 * 看不出是解析器不认这种写法。
 */
class GcsPlusFormTest {

    @Test
    @DisplayName("完整三段 4+5+6 解析为 15")
    void fullTriple() {
        assertEquals(15, ScoreValueParser.gcsTotal("4+5+6"));
        assertEquals(13, ScoreValueParser.gcsTotal("3+5+5"));
    }

    @Test
    @DisplayName("插管 VT 按 1 分计入——标准约定，不补「可能正常」的分数")
    void intubatedMark() {
        // 2+VT+3：眼 2 + 语言 1（VT）+ 运动 3 = 6
        assertEquals(6, ScoreValueParser.gcsTotal("2+VT+3"));
        // 1+VT+1：眼 1 + VT 1 + 运动 1 = 3，即 GCS 理论最低分
        assertEquals(3, ScoreValueParser.gcsTotal("1+VT+1"),
                "GCS 理论最低 3 分（1+1+1）；插管患者记最低语言分是标准约定");
    }

    @Test
    @DisplayName("两段形态 4+5（运动项缺失）可解析但总分为空")
    void twoSegment() {
        GcsCode code = ScoreValueParser.parseGcs("4+5");
        assertNotNull(code, "两段形态要能解析，否则连已填好的眼/语言分值都丢了");
        assertNull(code.motor(), "运动项确实缺失");
        assertNull(ScoreValueParser.gcsTotal("4+5"),
                "缺运动项时总分为空——不能拿已有两项之和冒充总分");
    }

    @Test
    @DisplayName("镇静 D 与无法评估 C 也按 1 分计")
    void textMarks() {
        assertEquals(6, ScoreValueParser.gcsTotal("2+D+3"));
        assertEquals(6, ScoreValueParser.gcsTotal("2+C+3"));
    }

    @Test
    @DisplayName("原有编码串形态不受影响——不能为了加号形态而破坏 A 院")
    void codedFormStillWorks() {
        assertEquals(15, ScoreValueParser.gcsTotal("E4V5M6"));
        assertEquals(8, ScoreValueParser.gcsTotal("E4VTM3"));
        assertEquals(11, ScoreValueParser.gcsTotal("E4VTM6"));
    }

    @Test
    @DisplayName("脏值返回 null 而不是 0——「未记录」不能与「记为 0 分」混同")
    void garbageReturnsNull() {
        assertNull(ScoreValueParser.gcsTotal("无谵妄"));
        assertNull(ScoreValueParser.gcsTotal("+++"));
        assertNull(ScoreValueParser.gcsTotal("4++6"));
    }
}
