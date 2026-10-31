package com.ccr.derived;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ScoreValueParser} 的用例。
 *
 * <p><b>所有取值都取自 A 院真实数据</b>（{@code zing_icu_db_prod} 实测，
 * 频次见各断言注释），不是构造的样例。这样测试与源库形态脱节时能立刻发现。
 */
class ScoreValueParserTest {

    @Nested
    @DisplayName("GCS 编码串解析")
    class GcsParsing {

        @ParameterizedTest(name = "{0} → E{1} V{2} M{3} = {4}")
        @CsvSource({
                // 真实取值与频次（A 院 Z_ICU_GCS）
                "E4V5M6, 4, 5, 6, 15",   // n=53,034 最常见的"完全清醒"
                "E4VTM3, 4, 1, 3,  8",   // n=45,216 插管，语言按 1 分
                "E4VTM6, 4, 1, 6, 11",   // n=24,997
                "E4VTM4, 4, 1, 4,  9",   // n=14,870
                "E1VTM1, 1, 1, 1,  3",   // n=12,213 理论下限
                "E4V2M4, 4, 2, 4, 10",   // n=7,353
                "E2VTM3, 2, 1, 3,  6",   // n=4,219
                "E3V5M6, 3, 5, 6, 14",   // n=631 非插管的高分
                "E4V3M4, 4, 3, 4, 11"
        })
        void parsesRealCodedValues(String raw, int eye, int verbal, int motor, int total) {
            GcsCode code = ScoreValueParser.parseGcs(raw);
            assertEquals(eye, code.eye(), "睁眼项");
            assertEquals(verbal, code.verbal(), "语言项");
            assertEquals(motor, code.motor(), "运动项");
            assertEquals(total, code.total(), "总分");
        }

        @Test
        @DisplayName("V=T 语言项按 1 分计入，不是跳过也不是 0 分")
        void intubatedVerbalCountsAsOne() {
            // {"item1":"4","item2":"1","item3":"3","item22":"T","totalScore":"E4VTM3"}
            // item2 存 "1"、item22 存 "T" —— 同一结构两处写法，分值以 item2 为准
            GcsCode code = ScoreValueParser.parseGcs("E4VTM3");
            assertTrue(code.intubated());
            assertEquals(1, code.verbal());
            assertEquals(8, code.total());
        }

        @Test
        @DisplayName("非插管与插管同分值必须可区分")
        void intubatedFlagDistinguishesSameScore() {
            // E4V1M3 与 E4VTM3 总分都是 8，临床含义不同：
            // 前者是"能发音但说不出话"，后者是"插管无法发声"。
            // 若只用总分做统计会混为一谈，故保留 intubated 标志。
            GcsCode nonIntubated = ScoreValueParser.parseGcs("E4V1M3");
            GcsCode intubated = ScoreValueParser.parseGcs("E4VTM3");
            assertEquals(nonIntubated.total(), intubated.total());
            assertEquals(false, nonIntubated.intubated());
            assertEquals(true, intubated.intubated());
        }

        @ParameterizedTest(name = "[{0}] 应解析失败")
        @ValueSource(strings = {
                "无谵妄",      // CAM 的值，误用 GCS 解析器
                "无法评估",    // 实测 n=48,459，属另一评分
                "15",         // 纯数值形态，不是编码串
                "E4V5",       // 缺运动项
                "E4V5M6X",    // 尾部多余字符
                "e4v5m6",     // 小写不合规范
                "E5V5M6",     // 睁眼项越界（最大 4）
                "E4V6M6",     // 语言项越界（最大 5）
                "E4V5M7",     // 运动项越界（最大 6）
                "E0V5M6",     // 睁眼项为 0
                ""
        })
        void rejectsMalformed(String raw) {
            assertNull(ScoreValueParser.parseGcs(raw));
            assertNull(ScoreValueParser.gcsTotal(raw));
        }

        @Test
        @DisplayName("null 输入返回 null 而不是抛异常")
        void nullReturnsNull() {
            // 抽取批里 IS NULL 行会传进来，抛异常会让整批回滚
            assertNull(ScoreValueParser.parseGcs(null));
            assertNull(ScoreValueParser.gcsTotal(null));
        }

        @Test
        @DisplayName("前后空格可以容忍")
        void trimsWhitespace() {
            // 源库是 varchar，实测存在尾部空格
            assertEquals(15, ScoreValueParser.gcsTotal(" E4V5M6 "));
        }

        @Test
        @DisplayName("超级化：所有 E1..E4 与 V1..V5、M1..M6 组合都能解析且总分在 3–15")
        void allValidCombinationsInRange() {
            int checked = 0;
            for (int e = 1; e <= 4; e++) {
                for (String v : new String[]{"1", "2", "3", "4", "5", "T"}) {
                    for (int m = 1; m <= 6; m++) {
                        GcsCode code = ScoreValueParser.parseGcs("E" + e + "V" + v + "M" + m);
                        assertTrue(code.inRange(), "越界: E" + e + "V" + v + "M" + m + " = " + code.total());
                        checked++;
                    }
                }
            }
            assertEquals(4 * 6 * 6, checked);
        }
    }

    @Nested
    @DisplayName("GCS 总分越界判定")
    class GcsRange {

        @Test
        @DisplayName("16 分判为越界——源库确有此类历史脏数据，不能静默改成 15")
        void sixteenIsOutOfRange() {
            // 上一轮实测 max=16，对应 E4V5M6 之外的历史记录
            // 若 DDL 加 CHECK 或解析时夹紧，这条缺陷就查不出来了
            assertFalse(ScoreValueParser.isGcsTotalInRange(16));
            assertFalse(ScoreValueParser.isGcsTotalInRange(2));
            assertFalse(ScoreValueParser.isGcsTotalInRange(0));
        }

        @Test
        @DisplayName("3 与 15 都是合法边界")
        void boundariesInclusive() {
            assertTrue(ScoreValueParser.isGcsTotalInRange(GcsCode.MIN_TOTAL));
            assertTrue(ScoreValueParser.isGcsTotalInRange(GcsCode.MAX_TOTAL));
        }
    }

    @Nested
    @DisplayName("纯数值解析（RASS / CPOT 等）")
    class PlainInt {

        @ParameterizedTest(name = "[{0}] → {1}")
        @CsvSource({
                // RASS 真实取值（n 为实测频次）
                "0, 0", "-1, -1", "-2, -2", "-3, -3", "-4, -4",   // 合计 6.1 万
                "1, 1", "2, 2", "3, 3", "4, 4", "-5, -5",
                // CPOT 真实取值
                "5, 5", "6, 6", "7, 7"
        })
        void parsesSignedIntegers(String raw, int expected) {
            assertEquals(expected, ScoreValueParser.parsePlainInt(raw));
        }

        @Test
        @DisplayName("负号必须保留——镇静深度不能反向")
        void negativeSignPreserved() {
            // RASS 的 -4 是深镇静，+4 是躁动攻击性。
            // 若用 abs() 解析，两者会变成同一个值，临床含义完全相反。
            assertEquals(-4, ScoreValueParser.parsePlainInt("-4"));
            assertEquals(4, ScoreValueParser.parsePlainInt("4"));
            assertFalse(ScoreValueParser.parsePlainInt("-4")
                    .equals(ScoreValueParser.parsePlainInt("4")));
        }

        @ParameterizedTest(name = "[{0}] 应解析失败")
        @ValueSource(strings = {"E4V5M6", "无谵妄", "谵妄", "3,4,7", "分母", "分子", "--2", ""})
        void rejectsNonIntegers(String raw) {
            // "3,4,7" 实测 n=3,105，"分母"/"分子" 实测 n=5,903 / 2,559
            // 这些混在同一张明细表里，但属于其他 doc_code，不该被当成数值
            assertNull(ScoreValueParser.parsePlainInt(raw));
        }

        @Test
        @DisplayName("超长数字串不抛异常，按无法解析返回 null")
        void overflowReturnsNull() {
            assertNull(ScoreValueParser.parsePlainInt("99999999999999999999"));
        }
    }

    @Nested
    @DisplayName("CAM-ICU 谵妄判定")
    class Cam {

        @Test
        @DisplayName("无谵妄为阴性（n=67,236）")
        void noDeliriumIsFalse() {
            assertEquals(Boolean.FALSE, ScoreValueParser.camDelirium("无谵妄"));
        }

        @Test
        @DisplayName("谵妄为阳性（n=1,107）")
        void deliriumIsTrue() {
            assertEquals(Boolean.TRUE, ScoreValueParser.camDelirium("谵妄"));
        }

        @Test
        @DisplayName("谵妄存在也必须是阳性——换了个写法，不能漏")
        void deliriumExistsIsTrue() {
            // 实测 n=1。只认"谵妄"两个字会漏掉这一条明确阳性的记录。
            assertEquals(Boolean.TRUE, ScoreValueParser.camDelirium("谵妄存在"));
        }

        @Test
        @DisplayName("含'无谵妄'不被'谵妄'子串误判为阳性")
        void substringOrderMatters() {
            // "无谵妄".contains("谵妄") 为 true，判断顺序错了就会把阴性全判成阳性，
            // 阳性率会从 1.6% 暴涨到 100%
            assertEquals(Boolean.FALSE, ScoreValueParser.camDelirium("无谵妄"));
            assertEquals(Boolean.FALSE, ScoreValueParser.camDelirium("未谵妄"));
        }

        @Test
        @DisplayName("无法判定的取值返回 null")
        void unknownReturnsNull() {
            assertNull(ScoreValueParser.camDelirium("0"));
            assertNull(ScoreValueParser.camDelirium(""));
            assertNull(ScoreValueParser.camDelirium(null));
        }
    }

    @Nested
    @DisplayName("GcsCode 构造约束")
    class Construction {

        @Test
        @DisplayName("越界分项立即抛异常，避免脏值流入下游")
        void rejectsOutOfRangeParts() {
            assertThrows(IllegalArgumentException.class, () -> new GcsCode(5, 5, 6, false));
            assertThrows(IllegalArgumentException.class, () -> new GcsCode(4, 6, 6, false));
            assertThrows(IllegalArgumentException.class, () -> new GcsCode(4, 5, 7, false));
            assertThrows(IllegalArgumentException.class, () -> new GcsCode(0, 5, 6, false));
        }
    }
}
